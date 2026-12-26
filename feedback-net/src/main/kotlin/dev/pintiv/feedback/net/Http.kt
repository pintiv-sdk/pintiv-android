package dev.pintiv.feedback.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

internal class HttpRequest(
    val method: String,
    val url: String,
    /** Header names as sent. */
    val headers: Map<String, String>,
    val body: ByteArray? = null,
    val contentType: String? = null,
    /** The largest answer body read (a larger one fails as a network error). */
    val maxResponseBytes: Int = UrlConnectionTransport.MAX_RESPONSE_BYTES,
    /** The connect and read timeouts, each (the config's request: its own 10-second bound). */
    val timeoutMillis: Int = UrlConnectionTransport.TIMEOUT_MILLIS,
    /**
     * Never sent twice by the platform's HTTP stack (a stale pooled connection retried silently): the body streams
     * with a fixed length, which the stack never replays. For at-most-once requests (Where users may get stuck).
     */
    val noResend: Boolean = false,
    /** The connect timeout (the read timeout is [timeoutMillis]): the same unless a request needs a longer read. */
    val connectTimeoutMillis: Int = timeoutMillis,
    /**
     * Keep the connection for the next request (the change signal's long poll): a successful answer is read in full and
     * its stream closed, without `disconnect()`, so the platform pools the connection. False: disconnected after.
     */
    val keepAlive: Boolean = false,
    /** Ends the request from another thread ([CancelHandle.cancel]); null: it can't be cancelled. */
    val cancel: CancelHandle? = null,
)

/**
 * Cancels one request from another thread: the transport attaches its connection, and [cancel] disconnects it (the
 * blocked read then fails with an [IOException]). A request cancelled before it connects never connects. Never throws.
 */
internal class CancelHandle {
    @Volatile
    var isCancelled: Boolean = false
        private set

    private var connection: HttpURLConnection? = null
    private val lock = Any()

    /** Cancels the request: its connection is disconnected now (when there is one), or never made. */
    fun cancel() {
        val c = synchronized(lock) {
            isCancelled = true
            connection.also { connection = null }
        }
        try {
            c?.disconnect()
        } catch (_: Throwable) {
        }
    }

    /** The transport's: [c] is the request's connection; false when cancelled already (then it's disconnected). */
    fun attach(c: HttpURLConnection): Boolean {
        synchronized(lock) {
            if (!isCancelled) {
                connection = c
                return true
            }
        }
        try {
            c.disconnect()
        } catch (_: Throwable) {
        }
        return false
    }

    /** The transport's: the request is over, nothing left to disconnect. */
    fun detach() {
        synchronized(lock) { connection = null }
    }
}

internal class HttpResponse(
    val status: Int,
    /** Header names lower-cased. */
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
    val isSuccess: Boolean get() = status in 200..299
}

/**
 * The app's own switch (`Pintiv.isEnabled`), as the network sees it: while it's off ([isWithdrawn]), the real
 * transport refuses every request before it opens a connection, whatever asked for it (a comment, a reply, a reaction,
 * an upvote, similar-feedback text, saved reports, error reports, usage counts, the config). Set by the feedback UI on
 * every change of the switch; read on any thread.
 */
@PintivInternalApi
public object HostConsent {
    @Volatile
    private var withdrawn: Boolean = false

    /**
     * Set false to true: from now on no request starts, and the requests under way are disconnected at once (on a
     * thread of their own), so a comment or screenshot on its way stops uploading. Never throws.
     */
    @JvmStatic
    public var isWithdrawn: Boolean
        get() = withdrawn
        set(value) {
            withdrawn = value
            if (value) UrlConnectionTransport.disconnectAll()
        }
}

/** A request refused because the app turned pintiv off (see [HostConsent]): nothing was sent. */
internal class ConsentWithdrawnException : IOException("pintiv is off")

/** [inner], refusing every request while the app has turned pintiv off ([HostConsent]): nothing is sent then. */
internal class ConsentGatedTransport(private val inner: HttpTransport) : HttpTransport {
    override fun execute(request: HttpRequest): HttpResponse {
        if (HostConsent.isWithdrawn) throw ConsentWithdrawnException()
        return inner.execute(request)
    }
}

/** Sends one request. Throws [IOException] on a network failure; any HTTP status is a response. */
internal fun interface HttpTransport {
    @Throws(IOException::class)
    fun execute(request: HttpRequest): HttpResponse
}

/**
 * The real transport: `HttpURLConnection` with no response cache, no redirects, 15-second connect and read timeouts
 * and response bodies capped at 64 KB (a thread's or the pins' larger cap, [HttpRequest.maxResponseBytes]). Always
 * called on the SDK's executor.
 *
 * Cookies: pintiv sets none and reads none. `HttpURLConnection` only touches cookies when the host app installed a
 * process-wide `CookieHandler`; pintiv's API sets no cookies.
 */
internal object UrlConnectionTransport : HttpTransport {
    const val TIMEOUT_MILLIS: Int = 15_000
    const val MAX_RESPONSE_BYTES: Int = 64 * 1024
    const val STREAMING_THRESHOLD: Int = 64 * 1024

    /** The connections under way (at most a few at once: the SDK's own threads), for [disconnectAll]. */
    private val open = HashSet<HttpURLConnection>()

    /**
     * The app turned pintiv off: every connection under way is disconnected, so nothing more of its body goes. On a
     * short thread of its own (closing a socket is network work, never on the caller's thread, which may be the main
     * one). Never throws.
     */
    fun disconnectAll() {
        val now = synchronized(open) { open.toList() }
        if (now.isEmpty()) return
        try {
            Thread({
                for (c in now) {
                    try {
                        c.disconnect()
                    } catch (_: Throwable) {
                    }
                }
            }, "pintiv-off").apply { isDaemon = true }.start()
        } catch (_: Throwable) {
        }
    }

    override fun execute(request: HttpRequest): HttpResponse {
        val cancel = request.cancel
        if (cancel?.isCancelled == true) throw IOException("cancelled")
        // The last check before anything leaves the device: with the app's `isEnabled` false, no request is made.
        if (HostConsent.isWithdrawn) throw ConsentWithdrawnException()
        val connection = URL(request.url).openConnection() as? HttpURLConnection
            ?: throw IOException("not an HTTP URL")
        // Kept for the next request only after a successful answer read in full.
        var keep = false
        synchronized(open) { open.add(connection) }
        try {
            // Off between the check above and now: never connected.
            if (HostConsent.isWithdrawn) throw ConsentWithdrawnException()
            if (cancel != null && !cancel.attach(connection)) throw IOException("cancelled")
            connection.requestMethod = request.method
            // This connection only. (`defaultUseCaches` is one value for the whole process: setting it would turn the
            // HTTP cache off for every connection the host app opens after, so pintiv never touches it.)
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.connectTimeout = request.connectTimeoutMillis
            connection.readTimeout = request.timeoutMillis
            connection.doInput = true
            for ((name, value) in request.headers) connection.setRequestProperty(name, value)
            val body = request.body
            if (body != null) {
                connection.doOutput = true
                request.contentType?.let { connection.setRequestProperty("Content-Type", it) }
                // Large bodies (a screenshot) stream instead of being copied again in memory. Small ones are
                // buffered, so an error answer's body (its code) can always be read, whatever the status.
                if (body.size > STREAMING_THRESHOLD || request.noResend) connection.setFixedLengthStreamingMode(body.size)
                // The last check before the body leaves the device.
                if (HostConsent.isWithdrawn) throw ConsentWithdrawnException()
                try {
                    // One write (so an early answer, a 413, is still read after a broken write). An upload the app
                    // turns pintiv off during stops as its connection is disconnected ([disconnectAll]).
                    connection.outputStream.use { it.write(body) }
                } catch (e: IOException) {
                    // Disconnected because the app turned pintiv off: nothing more is read from it.
                    if (HostConsent.isWithdrawn) throw ConsentWithdrawnException()
                    // The server may answer (413, 401, 403) and close before taking the whole body: its answer,
                    // when there is one, wins over the broken write.
                    val status = try {
                        connection.responseCode
                    } catch (_: IOException) {
                        -1
                    }
                    if (status < 100) throw e
                }
            }
            val status = connection.responseCode
            val headers = HashMap<String, String>()
            for ((name, values) in connection.headerFields) {
                if (name != null && values != null && values.isNotEmpty()) headers[name.lowercase(Locale.ROOT)] = values.first()
            }
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val bytes = try {
                stream?.use { readCapped(it, request.maxResponseBytes) } ?: ByteArray(0)
            } catch (e: IOException) {
                // An error answer whose body can't be read still has its status.
                if (status >= 400) ByteArray(0) else throw e
            }
            if (cancel?.isCancelled == true) throw IOException("cancelled")
            keep = request.keepAlive && status in 200..299
            return HttpResponse(status, headers, bytes)
        } finally {
            synchronized(open) { open.remove(connection) }
            cancel?.detach()
            // A kept connection's stream was read to its end and closed above: the platform pools it.
            if (!keep) {
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun readCapped(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > max) throw IOException("response over ${max / 1024} KB")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}

/** The network off: every request fails as a network error, nothing leaves the device. */
internal object OffTransport : HttpTransport {
    override fun execute(request: HttpRequest): HttpResponse = throw IOException("pintiv's network is off")
}

/**
 * The pintiv servers a build may talk to, in any build type: production or staging. An enum, so no other host can be
 * chosen; a local server is a debug build's [PintivNetwork.setBaseUrlForDebug] only.
 */
@PintivInternalApi
public enum class NetHost(public val baseUrl: String, internal val slot: StoreSlot) {
    PRODUCTION(BaseUrls.PRODUCTION, StoreSlot.PRODUCTION),
    STAGING(BaseUrls.STAGING, StoreSlot.STAGING),
}

/**
 * Where a host's session and installation ID are kept in the SDK's file: each host has its own, so switching hosts
 * never mixes them. Production keeps the names used before hosts existed (an installed app keeps its ID and session).
 */
internal enum class StoreSlot(val suffix: String) {
    PRODUCTION(""),
    STAGING("_staging"),

    /** A debug build's own server ([PintivNetwork.setBaseUrlForDebug]), or the network off. */
    DEBUG("_debug"),
}

/** Where the API lives: always HTTPS, except a loopback HTTP address that a debug-only override sets. */
internal object BaseUrls {
    const val PRODUCTION: String = "https://api.pintiv.com"
    const val STAGING: String = "https://staging.api.pintiv.com"

    /** The base URL of a core whose network is off (see [OffTransport]). */
    const val OFF: String = "off:"

    /**
     * The base URL to use: [host]'s without an override; the override in a debug build when it's allowed; null
     * (network off) otherwise, so a debug override never falls back to a pintiv server.
     */
    fun resolve(override: String?, debuggable: Boolean, host: NetHost = NetHost.PRODUCTION): String? {
        if (override == null) return host.baseUrl
        if (!debuggable) return null
        return normalize(override, allowLoopbackHttp = true)
    }

    /**
     * The storage slot for a core on [base]: a pintiv host's own when [base] is that host's URL (however it was chosen,
     * so one server always gets the same ID and session), the debug one for a debug build's own server or `off:`.
     */
    fun slot(base: String): StoreSlot = NetHost.entries.firstOrNull { sameServer(it.baseUrl, base) }?.slot ?: StoreSlot.DEBUG

    /** Whether two base URLs name the same server: scheme and host in any case, the default port written or not. */
    fun sameServer(a: String, b: String): Boolean {
        val x = origin(a) ?: return false
        return x == origin(b)
    }

    private fun origin(url: String): Triple<String, String, Int>? = try {
        val u = URI(url.trim())
        val scheme = u.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = u.host?.lowercase(Locale.ROOT) ?: return null
        val port = if (u.port != -1) u.port else if (scheme == "https") 443 else if (scheme == "http") 80 else -1
        val path = (u.rawPath ?: "").trimEnd('/')
        if (path.isNotEmpty()) null else Triple(scheme, host, port)
    } catch (_: Throwable) {
        null
    }

    /** Hosts a debug build may reach over plain HTTP: this machine, and the emulator's alias for its host. */
    private val loopbackHosts = setOf("127.0.0.1", "localhost", "10.0.2.2", "[::1]", "::1")

    /**
     * Returns the normalized base URL (no trailing slash), or null when it isn't allowed: HTTPS with a host, or HTTP to
     * a loopback host only when [allowLoopbackHttp]. No user info, query or fragment.
     */
    fun normalize(url: String, allowLoopbackHttp: Boolean): String? {
        val uri = try {
            URI(url.trim())
        } catch (_: Throwable) {
            return null
        }
        val host = uri.host ?: return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val ok = when (scheme) {
            "https" -> true
            "http" -> allowLoopbackHttp && host.lowercase(Locale.ROOT) in loopbackHosts
            else -> false
        }
        if (!ok) return null
        return url.trim().trimEnd('/')
    }
}
