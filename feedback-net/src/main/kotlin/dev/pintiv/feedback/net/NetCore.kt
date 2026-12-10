package dev.pintiv.feedback.net

import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The networking engine: config, the draft and its submission, identity, and the sign-in client. Free of Android
 * classes so the JVM tests run it with a fake clock, scheduler and transport.
 *
 * Threads: public methods may be called from any thread and return at once; network and storage work runs on
 * [scheduler]; callbacks, events and draft changes are posted to [main]. Nothing here throws to the caller.
 */
internal class NetCore(
    private val projectKey: String,
    val baseUrl: String,
    private val transport: HttpTransport,
    private val scheduler: Scheduler,
    private val main: MainThread,
    private val clock: Clock,
    private val store: SecureStore,
    private val device: () -> DeviceInfo,
    /** The host app's application ID, for the config's `X-Pintiv-App-Id`: read on the executor, at the first fetch. */
    private val appId: () -> String? = { null },
    private val retry: RetryPolicy = RetryPolicy(),
    private val pkce: Pkce = Pkce(),
    /** What kind of build is calling ([SdkBuild.of]): sent as `X-Pintiv-Build` on every request. */
    val build: SdkBuild = SdkBuild.STORE,
    /** The config requests' bounds: `PintivNetwork` shares one across cores, so a project or host switch keeps them. */
    private val configBounds: ConfigBounds = ConfigBounds(),
    /**
     * Runs the config request's timeout after a delay, off the network threads (the main thread's timer in the app), so
     * the 10 s bound holds even while every network thread is busy with a blocking call.
     */
    private val configTimer: (delayMillis: Long, task: Runnable) -> Unit = { d, t -> scheduler.schedule(d, t) },
    /** Offline: the reports saved with no connection (one for every core: it keeps each report's project and server). */
    private val outbox: Outbox? = null,
) {
    val api = ApiClient(baseUrl, build)

    fun matches(key: String, base: String): Boolean = projectKey == key && baseUrl == base

    /** The session belongs to one project on one server: it's never read or sent under another key or base URL. */
    private val sessionScope = "$projectKey|$baseUrl"

    /** This core's project key and server (`key|baseUrl`): the feedback UI keeps and sends its drafts under it. */
    val scope: String get() = sessionScope

    /**
     * Replaced by a core for another key or base URL: it keeps no new session and cancels its pending sign-in, so
     * nothing of this project reaches the next one.
     */
    fun retire() {
        // A send still running answers for the old project: its events are delivered as stale (never counted).
        retired = true
        sessionEpoch.incrementAndGet()
        session = null
        sessionLoaded = true
        signedInCustomer = null
        cancelPendingSignIn(PintivError(PintivError.Kind.CANCELLED), emitFailed = false)
        discardDraft()
        // Its config (and the off switch it set) was this project's or server's only.
        synchronized(configLock) {
            config = null
            configAt = 0
            // A request still running answers for the old project: its answer is dropped, its waiters told now.
            if (configInFlight) configExpired = true
        }
        releaseConfigWaiters()
        disabledByServer = false
    }
    val drafts = DraftStore(clock)

    @Volatile
    var events: ((NetEvent) -> Unit)? = null

    @Volatile
    var draftListener: DraftListener? = null

    // --- Identity ---

    @Volatile
    private var identityToken: String? = null

    @Volatile
    private var context: Map<String, String> = emptyMap()

    fun identify(token: String?) {
        identityToken = token?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_IDENTITY_TOKEN && isHeaderToken(it) }
        if (token != null && identityToken == null) NetLog.d("identify: token ignored (empty, too long or not a header value)")
    }

    /**
     * At most 20 entries; an entry whose key is empty, whose key or value is over 100 code points, or that holds a NUL
     * is dropped, silently (the spec's limits). Kept in memory and sent as `meta.context` with each new draft.
     */
    fun setContext(values: Map<String, String>?) {
        val kept = LinkedHashMap<String, String>()
        for ((k, v) in values.orEmpty()) {
            if (kept.size >= MAX_CONTEXT_KEYS) break
            if (ApiClient.codePoints(k) !in 1..MAX_CONTEXT_CHARS || ApiClient.codePoints(v) > MAX_CONTEXT_CHARS) continue
            if (k.indexOf('\u0000') >= 0 || v.indexOf('\u0000') >= 0) continue
            kept[k] = v
        }
        context = kept
    }

    fun context(): Map<String, String> = context

    fun identityToken(): String? = identityToken

    /**
     * Whether this caller is a tester, as the server decides it: a debug or internal build, or an identity token whose
     * payload has `tester: true` (read unverified; the server checks the signature). Never throws.
     */
    fun isTester(): Boolean = build.isTester || IdentityClaims.isTester(identityToken)

    /**
     * Clears identity, context, the session (also revoking it on the server, best effort) and the draft, and forgets
     * what is kept for the other API hosts.
     */
    fun reset() {
        identityToken = null
        context = emptyMap()
        // A new installation ID: nothing sent after a reset links back to the user before it. In memory at once (every
        // request reads it from here), saved on the executor.
        val fresh = UUID.randomUUID().toString()
        // A send begun before is the user before's: its late events are delivered as stale (never counted).
        resetEpoch.incrementAndGet()
        synchronized(installIdLock) { installId = fresh }
        scheduler.execute {
            store.replaceInstallId(fresh)
            // The other hosts' sessions and IDs go too (locally): nothing kept for this user survives a reset.
            store.forgetOtherHosts()
        }
        cancelPendingSignIn(PintivError(PintivError.Kind.CANCELLED), emitFailed = false)
        discardDraft()
        clearSession(revoke = true)
        // The reports saved offline go too (at once in memory, then on disk), and with them the hashing key.
        dropOutbox(OutboxExpiry.SIGN_OUT, forgetKey = true)
    }

    private fun dropOutbox(reason: OutboxExpiry, forgetKey: Boolean) {
        val o = outbox ?: return
        val e = o.markDropped(forgetKey)
        scheduler.execute { o.removeDropped(reason, e) }
    }

    // --- Session ---

    /**
     * Bumped by every sign-out and reset: a sign-in or a session read that started before one is dropped. The memory
     * copy ([session], [sessionLoaded]) is volatile so a sign-out takes effect at once on any thread, without waiting
     * for [sessionLock] (held on the executor during the slow Keystore work).
     */
    private val sessionEpoch = AtomicInteger()
    private val sessionLock = Any()

    @Volatile
    private var sessionLoaded = false

    @Volatile
    private var session: StoredSession? = null

    @Volatile
    private var installId: String? = null
    private val installIdLock = Any()

    /** The customer who signed in, as last known in memory (null before the session is first read). */
    @Volatile
    var signedInCustomer: SignedInCustomer? = null
        private set

    /** Worker only. */
    private fun currentSession(): StoredSession? {
        if (sessionLoaded) return session
        return synchronized(sessionLock) {
            if (!sessionLoaded) {
                val epoch = sessionEpoch.get()
                val s = store.loadSession(sessionScope)
                if (sessionEpoch.get() == epoch) {
                    session = s
                    sessionLoaded = true
                    signedInCustomer = s?.let { SignedInCustomer(it.method, it.email) }
                }
            }
            session
        }
    }

    /** Worker only: keeps [s] unless the session was reset or signed out since [epoch]. */
    private fun keepSession(s: StoredSession, epoch: Int): Boolean = synchronized(sessionLock) {
        if (sessionEpoch.get() != epoch) return false
        if (!store.saveSession(s, sessionScope)) NetLog.d("session kept in memory only")
        session = s
        sessionLoaded = true
        signedInCustomer = SignedInCustomer(s.method, s.email)
        true
    }

    /** Worker only: a `401 invalid_session` clears the session it was sent with (not a newer one). */
    private fun dropSession(token: String) {
        synchronized(sessionLock) {
            if (session?.token != token) return
            session = null
            signedInCustomer = null
            store.clearSession()
        }
        NetLog.d("session refused (401): cleared")
    }

    /**
     * Forgets the session at once in memory (any thread), then clears the file and, with [revoke], revokes it on the
     * server (best effort) on the executor. [done] runs on the main thread after.
     */
    private fun clearSession(revoke: Boolean, done: (() -> Unit)? = null) {
        val epoch = sessionEpoch.incrementAndGet()
        val known = if (sessionLoaded) session else null
        val wasLoaded = sessionLoaded
        session = null
        sessionLoaded = true
        signedInCustomer = null
        scheduler.execute {
            val old = synchronized(sessionLock) {
                // Not read yet: read it now, only to revoke it.
                val s = known ?: if (!wasLoaded) store.loadSession(sessionScope) else null
                store.clearSession()
                // A sign-in that passed its check just before this sign-out: undo it too.
                if (sessionEpoch.get() == epoch) {
                    session = null
                    signedInCustomer = null
                }
                s
            }
            if (revoke && old != null) {
                try {
                    val r = transport.execute(api.deleteSession(credentials(), old.token))
                    NetLog.d("sign-out: ${r.status}")
                } catch (t: Throwable) {
                    NetLog.d("sign-out: ${t.javaClass.simpleName} (cleared locally)")
                }
            }
            done?.let { main.post(guarded(Runnable { it() })) }
        }
    }

    /** Worker only. */
    private fun credentials(withSession: Boolean = false, withIdentity: Boolean = false): Credentials {
        // The stored ID is loaded once; a reset() that ran meanwhile wins (its new ID is never overwritten).
        val id = installId ?: store.installId().let { loaded -> synchronized(installIdLock) { installId ?: loaded.also { installId = it } } }
        return Credentials(
            projectKey = projectKey,
            installId = id,
            identityToken = if (withIdentity) identityToken else null,
            sessionToken = if (withSession) currentSession()?.token else null,
        )
    }

    /** Reads the stored session (off the main thread) and reports who is signed in, or null. */
    fun loadSignedInCustomer(cb: PintivCallback<SignedInCustomer?>) {
        scheduler.execute {
            val s = currentSession()
            deliver(cb, PintivResult.Success(s?.let { SignedInCustomer(it.method, it.email) }))
        }
    }

    // --- Config ---

    private val configLock = Any()
    private var config: SdkConfig? = null
    private var configAt: Long = 0

    /** A request's thread is running (one at a time, even past its timeout: the executor keeps a thread for the rest). */
    private var configInFlight = false

    /** The running request has passed its timeout (or its core was retired): its waiters went on, its answer is dropped. */
    private var configExpired = false

    /** The running request's number: an answer or a timeout for another number is stale. */
    private var configRequestId = 0L

    /** The request [configRequestId] started with: its open's named button, or null. Under [configLock]. */
    private var configHints: ConfigHints? = null
    private val configWaiters = ArrayList<PintivCallback<SdkConfig?>>()

    /** Set by a `403` on any route (but `feature_off`), until a config says feedback is on. */
    @Volatile
    private var disabledByServer = false

    fun cachedConfig(): SdkConfig? = synchronized(configLock) { config }

    /** The remote off switch: the last config said `enabled: false`, or a route answered `403`. */
    val isRemotelyDisabled: Boolean
        get() = disabledByServer || synchronized(configLock) { config?.enabled == false }

    /** How long ago the config in use was fetched, in milliseconds (null without one). */
    fun configAgeMillis(): Long? = synchronized(configLock) { if (config == null) null else clock.nowMillis() - configAt }

    /**
     * The config for the first open, the tour and a trigger with none in memory: the copy in memory while it's fresh
     * (10 minutes, or `cacheSeconds` when shorter), else the API's: the request already running, or a new one within
     * [ConfigBounds]. Past the bounds, or when a request fails, the last copy (even stale) is kept and reported. [cb]
     * (optional) gets the config or null, on the main thread. Every other open asks again through [requestConfig].
     */
    fun refreshConfig(cb: PintivCallback<SdkConfig?>?, hints: ConfigHints? = null) {
        var asked = Ask.REFUSED
        val inUse = synchronized(configLock) {
            val c = config
            if (c == null || clock.nowMillis() - configAt >= ttlMillis(c)) asked = askLocked(cb, joinRunning = true, hints)
            c
        }
        if (asked != Ask.REFUSED) return startIfNeeded(asked)
        cb?.let { deliver(it, PintivResult.Success(inUse)) }
    }

    /**
     * Asks the API for the config again, whatever the copy in memory's age, so a change made in the dashboard shows on
     * the next open: the request already running (unless [joinRunning] is false: a capture that continues a flow whose
     * open asked already), or a new one within [ConfigBounds]. True when it asked: [cb] (optional) then gets the config
     * now in use (the fresh one, or the last copy after a failure, a `429` or the 10-second timeout), on the main
     * thread. False when the bounds refuse (or a request is running and [joinRunning] is false): [cb] is never called
     * and the copy in memory stays. Cheap on any thread: a lock and the bounds' check; the request runs on [scheduler].
     */
    fun requestConfig(cb: PintivCallback<SdkConfig?>?, joinRunning: Boolean = true, hints: ConfigHints? = null): Boolean {
        val asked = synchronized(configLock) { askLocked(cb, joinRunning, hints) }
        if (asked == Ask.REFUSED) return false
        startIfNeeded(asked)
        return true
    }

    /**
     * The app came back to the foreground: a config in memory [FOREGROUND_REFRESH_MILLIS] old or more is asked for
     * again, in the background, within the bounds. Nothing without a config. True when it asked.
     */
    fun refreshConfigOnForeground(): Boolean {
        val asked = synchronized(configLock) {
            if (config == null || clock.nowMillis() - configAt < FOREGROUND_REFRESH_MILLIS) return false
            askLocked(null, joinRunning = true)
        }
        if (asked == Ask.REFUSED) return false
        startIfNeeded(asked)
        return true
    }

    private enum class Ask { REFUSED, JOINED, STARTED }

    /**
     * The lock held: joins the running request or starts one (recording it, with [hints]: an open's named button,
     * sent on the request it starts only), or refuses.
     */
    private fun askLocked(cb: PintivCallback<SdkConfig?>?, joinRunning: Boolean, hints: ConfigHints? = null): Ask {
        if (configInFlight) {
            // A timed-out request's answer is dropped: waiting for it would be waiting for nothing.
            if (!joinRunning || configExpired) return Ask.REFUSED
            if (cb != null && configWaiters.size < MAX_CONFIG_WAITERS) configWaiters.add(cb)
            return Ask.JOINED
        }
        val now = clock.nowMillis()
        if (!configBounds.mayStart(now, config)) {
            NetLog.d("config request skipped: within the bounds")
            return Ask.REFUSED
        }
        configBounds.record(now)
        configInFlight = true
        configExpired = false
        configRequestId++
        configHints = hints
        if (cb != null) configWaiters.add(cb)
        return Ask.STARTED
    }

    /** Outside the lock: starts the request [askLocked] recorded, and its timeout. */
    private fun startIfNeeded(asked: Ask) {
        if (asked != Ask.STARTED) return
        val (id, hints) = synchronized(configLock) { configRequestId to configHints }
        scheduler.execute { fetchConfig(id, hints) }
        configTimer(ConfigBounds.TIMEOUT_MILLIS, guarded(Runnable { expireConfigRequest(id) }))
    }

    /** The request [id] hasn't answered within the timeout: its waiters go on with the config in use. */
    private fun expireConfigRequest(id: Long) {
        val expired = synchronized(configLock) {
            if (!configInFlight || configExpired || configRequestId != id) return
            configExpired = true
            true
        }
        if (expired) {
            NetLog.d("config: timed out (kept the last copy)")
            releaseConfigWaiters()
        }
    }

    /** Tells every waiter the config in use now. */
    private fun releaseConfigWaiters() {
        val (result, waiters) = synchronized(configLock) {
            val w = ArrayList(configWaiters)
            configWaiters.clear()
            config to w
        }
        for (w in waiters) deliver(w, PintivResult.Success(result))
    }

    private fun ttlMillis(c: SdkConfig): Long = minOf(CONFIG_TTL_MILLIS, c.cacheSeconds * 1000L)

    private fun fetchConfig(id: Long, hints: ConfigHints? = null) {
        var fetched: SdkConfig? = null
        var turnedOff = false
        try {
            val appIdValue = try {
                appId()
            } catch (_: Throwable) {
                null
            }
            val r = transport.execute(api.config(credentials(), appIdValue, hints))
            if (r.isSuccess) {
                fetched = ApiClient.parseConfig(r.body)
                if (fetched == null) NetLog.d("config: malformed answer (kept the last copy)")
            } else {
                // A 429 (the API's limit) or any other status: the config in use stays.
                NetLog.d("config: ${r.status} ${ApiClient.errorCode(r.body) ?: ""}")
                turnedOff = PintivError.turnsFeedbackOff(r.status, ApiClient.errorCode(r.body))
            }
        } catch (_: IOException) {
            NetLog.d("config: network error (kept the last copy)")
        } catch (t: Throwable) {
            NetLog.d("config: failed (${t.javaClass.simpleName})")
        }
        val (result, waiters) = synchronized(configLock) {
            if (configRequestId != id) return
            configInFlight = false
            // Past its timeout (or retired): the answer comes too late and is dropped; its waiters were told.
            if (configExpired) return
            if (fetched != null) {
                config = fetched
                configAt = clock.nowMillis()
                disabledByServer = !fetched.enabled
            } else if (turnedOff) {
                disabledByServer = true
            }
            val w = ArrayList(configWaiters)
            configWaiters.clear()
            config to w
        }
        for (w in waiters) deliver(w, PintivResult.Success(result))
        configListener?.let { l -> main.post(guarded(Runnable { l(result) })) }
    }

    /**
     * Worker only: `POST /v1/sdk/events` carrying [body], with this core's credentials as they are now, and the transport
     * to send it with; null when the network is off (the batch is dropped).
     */
    fun usageRequest(body: ByteArray): UsageChannel.Prepared? {
        if (baseUrl == BaseUrls.OFF) return null
        val appIdValue = try {
            appId()
        } catch (_: Throwable) {
            null
        }
        return UsageChannel.Prepared(api.sdkEvents(credentials(), body, appIdValue), transport)
    }

    /** Told (on the main thread) after each config fetch, with the config now in use. */
    @Volatile
    var configListener: ((SdkConfig?) -> Unit)? = null

    // --- Draft ---

    fun newDraft(screenshot: DraftScreenshot?, screenId: String?): PintivDraft {
        val d = drafts.create(screenshot, screenId, context)
        notifyDraft(d, d.version)
        // Gone at 24 hours even if nothing reads it, and the composer is told.
        val id = d.id
        scheduler.schedule(DraftStore.MAX_AGE_MILLIS, Runnable { drafts.expireIfOld(id)?.let { v -> notifyDraft(null, v) } })
        return d
    }

    fun updateDraft(change: (DraftContent) -> Unit): PintivDraft? {
        val d = drafts.update(change)
        if (d != null) notifyDraft(d, d.version)
        return d
    }

    /**
     * The draft's images: at most [ApiClient.MAX_IMAGES], each 1 byte to 2 MB, in order (others left out). The
     * same bytes again change nothing, so the draft keeps its key (Try again resends the same body).
     */
    fun setImages(images: List<ByteArray>): PintivDraft? = updateDraft { d ->
        val next = images.filter { it.size in 1..ApiClient.MAX_IMAGE_BYTES }.take(ApiClient.MAX_IMAGES)
        val same = next.size == d.images.size && next.indices.all { next[it].contentEquals(d.images[it]) }
        // Not copied (review finding, memory): the SDK's own UI hands over JPEGs it made and never changes them.
        if (!same) d.images = next
    }

    fun discardDraft() {
        notifyDraft(null, drafts.discard())
    }

    /** Main thread only: the newest change delivered, so a late older one (from the executor) is dropped. */
    private var deliveredDraftVersion = -1L

    private fun notifyDraft(d: PintivDraft?, version: Long) {
        val l = draftListener ?: return
        main.post(guarded(Runnable {
            if (version < deliveredDraftVersion) return@Runnable
            deliveredDraftVersion = version
            l.onDraftChanged(d)
        }))
    }

    /**
     * Sends the draft: `POST /v1/submissions` with one idempotency key for the draft, the same on every retry. 3
     * automatic retries ([RetryPolicy]) on network errors, `5xx` and `429`; any other `4xx` fails at once. Success only
     * on a `2xx`, which drops the draft. [cb] gets the submission's ID (null when the server's answer had none).
     */
    fun submit(cb: PintivCallback<String?>?) = submit(saveOffline = false, cb = cb)

    /**
     * [submit]; with [saveOffline], a send that finds no connection (no answer at all, at once; `408`; `429` or
     * `5xx` once the retries are spent) is saved in the outbox exactly as sent and [cb] gets
     * [PintivError.Kind.SAVED_OFFLINE]. Any other refusal fails as before and is never saved.
     */
    fun submit(saveOffline: Boolean, cb: PintivCallback<String?>?) {
        val saving = saveOffline && outbox != null
        val outboxEpoch = outbox?.currentEpoch ?: 0
        val begun = drafts.beginSend()
        if (begun == null) {
            val error = if (drafts.current() == null) PintivError(PintivError.Kind.EXPIRED) else PintivError(PintivError.Kind.INVALID_REQUEST)
            cb?.let { deliver(it, PintivResult.Failure(error)) }
            return
        }
        drafts.current()?.let { notifyDraft(it, it.version) }
        val (key, content) = begun
        // The reset epoch the send began in: its events are stale once a reset() came after.
        if (sendEpochs.size < MAX_SEND_EPOCHS) sendEpochs[key] = resetEpoch.get()
        // Offline, the report is saved with its screenshot and images, and sends itself later.
        val save = if (saving) SaveOffline(outboxEpoch) else null
        scheduler.execute { firstAttempt(key, content, cb, save) }
    }

    /** What a send that may be saved offline keeps: the outbox epoch it began in, and the bytes it sent. */
    private class SaveOffline(val epoch: Int) {
        @Volatile
        var meta: ByteArray? = null

        @Volatile
        var jpeg: ByteArray? = null

        @Volatile
        var comment: String = ""

        @Volatile
        var images: List<ByteArray> = emptyList()
    }

    private fun firstAttempt(key: String, content: DraftContent, cb: PintivCallback<String?>?, save: SaveOffline? = null) {
        val remote = cachedConfig()?.excludedScreenIds.orEmpty()
        if (content.screenshot != null && content.screenId != null && content.screenId in remote) {
            // A screen the project excludes (its config may have arrived after the capture): text only.
            NetLog.d("submit: screenshot left out (excluded screen)")
            content.screenshot = null
            content.pinX = null
            content.pinY = null
            content.anchorJson = null
        }
        val problem = localProblem(content)
        if (problem != null) return finish(key, problem, null, cb)
        val request = try {
            val meta = api.submissionMeta(content, device())
            save?.meta = meta
            save?.jpeg = content.screenshot?.jpeg
            save?.images = content.images
            save?.comment = content.comment
            api.submission(credentials(), key, meta, content.screenshot?.jpeg, images = content.images)
        } catch (t: Throwable) {
            NetLog.d("submit: couldn't build the request (${t.javaClass.simpleName})")
            return finish(key, PintivError(PintivError.Kind.UNKNOWN), null, cb)
        }
        attempt(key, request, 0, cb, save)
    }

    /** What makes a draft unsendable before any network call. */
    private fun localProblem(content: DraftContent): PintivError? {
        val chars = ApiClient.codePoints(content.comment)
        if (content.comment.isBlank() || chars > MAX_COMMENT) return PintivError(PintivError.Kind.INVALID_REQUEST)
        if (isRemotelyDisabled) return PintivError(PintivError.Kind.DISABLED)
        val shot = content.screenshot
        val c = cachedConfig()
        if (shot != null && c != null) {
            if (shot.byteCount > c.uploadMaxBytes) return PintivError(PintivError.Kind.TOO_LARGE)
            if ("image/jpeg" !in c.uploadAllowedTypes) return PintivError(PintivError.Kind.INVALID_REQUEST)
        }
        return null
    }

    /** Worker only. [retries] is how many retries were made before this try. */
    private fun attempt(key: String, base: HttpRequest, retries: Int, cb: PintivCallback<String?>?, save: SaveOffline? = null) {
        if (!drafts.isLive(key)) {
            NetLog.d("submit: draft gone (discarded or expired), stopped")
            return finish(key, PintivError(PintivError.Kind.EXPIRED), null, cb)
        }
        // The session and identity token as they are now (a 401 or reset() may have cleared them between tries).
        val c = credentials(withSession = true, withIdentity = true)
        val headers = base.headers.toMutableMap()
        headers.remove("Authorization")
        headers.remove("X-Pintiv-Session")
        c.identityToken?.let { headers["Authorization"] = "Bearer $it" }
        c.sessionToken?.let { headers["X-Pintiv-Session"] = it }
        val request = HttpRequest(base.method, base.url, headers, base.body, base.contentType)

        var status: Int? = null
        var retryAfter: String? = null
        var error: PintivError
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                NetLog.d("submit: ${r.status} after $retries retries")
                return finish(key, null, ApiClient.parseSubmissionId(r.body), cb)
            }
            status = r.status
            retryAfter = r.header("Retry-After")
            val code = ApiClient.errorCode(r.body)
            error = PintivError.fromHttp(r.status, code)
            NetLog.d("submit: ${r.status} ${code ?: ""}")
            if (error.kind == PintivError.Kind.INVALID_SESSION) c.sessionToken?.let { dropSession(it) }
            if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
        } catch (_: IOException) {
            NetLog.d("submit: network error")
            error = PintivError.network()
        } catch (t: Throwable) {
            // Not a network failure (a refused header value, a missing permission): retrying can't help.
            NetLog.d("submit: failed (${t.javaClass.simpleName})")
            return finish(key, PintivError(PintivError.Kind.UNKNOWN), null, cb)
        }
        // Saving offline: no answer at all is saved at once (the person isn't kept waiting through the retries).
        if (!retry.isRetriable(status) || (save != null && status == null)) return finish(key, error, null, cb, save)
        val delay = retry.delayMillis(retries + 1, retryAfter) ?: return finish(key, error, null, cb, save)
        emit(NetEvent.RETRIED, key)
        scheduler.schedule(delay, Runnable { attempt(key, base, retries + 1, cb, save) })
    }

    /** Worker: saves the send in the outbox when it found no connection. True when it was saved (the draft is gone). */
    private fun savedOffline(key: String, error: PintivError, save: SaveOffline?): Boolean {
        val o = outbox ?: return false
        if (save == null || !isOffline(error)) return false
        val meta = save.meta ?: return false
        // Discarded, expired, or a reset or another project meanwhile: nothing is kept.
        if (!drafts.isLive(key)) return false
        val saved = o.save(outboxUser(), key, meta, save.jpeg, save.comment, save.epoch, save.images)
        if (saved) NetLog.d("submit: saved offline")
        return saved
    }

    /** Whether a failed send counts as "no connection": no answer, `408`, `429` or `5xx` (after the retries). */
    private fun isOffline(error: PintivError): Boolean {
        val status = error.httpStatus ?: return error.kind == PintivError.Kind.NETWORK
        return status == 408 || status == 429 || status in 500..599
    }

    private fun finish(key: String, error: PintivError?, submissionId: String?, cb: PintivCallback<String?>?, save: SaveOffline? = null) {
        if (error != null && savedOffline(key, error, save)) {
            // Saved: the draft goes (the outbox has it now), and the caller closes as sent.
            drafts.endSend(key, error, null)
            discardDraft()
            cb?.let { deliver(it, PintivResult.Failure(PintivError(PintivError.Kind.SAVED_OFFLINE))) }
            sendEpochs.remove(key)
            return
        }
        val snapshot = drafts.endSend(key, error, submissionId)
        // A sent draft's last change is its SENT snapshot; then there's no draft.
        if (snapshot != null) notifyDraft(snapshot, snapshot.version)
        if (error == null) {
            emit(NetEvent.SUBMITTED, key)
            cb?.let { deliver(it, PintivResult.Success(submissionId)) }
        } else {
            emit(NetEvent.SUBMIT_FAILED, key)
            cb?.let { deliver(it, PintivResult.Failure(error)) }
        }
        sendEpochs.remove(key)
    }

    // --- Outbox ---

    /** Worker only: who is using the app now, as the outbox matches it. */
    private fun outboxUser(): OutboxUser {
        val c = credentials()
        val s = currentSession()
        return OutboxUser(
            projectKey = projectKey,
            scope = sessionScope,
            installId = c.installId,
            identityToken = identityToken,
            // The person, not the session: a newer session of the same person sends their saved reports.
            customerId = s?.let { it.email?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf { e -> e.isNotEmpty() } ?: "session:${it.token}" },
            sessionToken = s?.token,
        )
    }

    /** Worker only: one resend, once, with the report's own key and install ID, and the credentials given. */
    /** Sends saved reports for a flush begun in reset epoch [epoch] (its failures are stale after a reset). */
    private fun outboxDeliverer(epoch: Int) = OutboxDeliverer { item, jpeg, images, identity, session ->
        val request = try {
            api.submission(Credentials(projectKey, item.installId, identity, session), item.idempotencyKey, item.meta, jpeg, images = images)
        } catch (_: IllegalArgumentException) {
            return@OutboxDeliverer Delivery.Invalid
        } catch (_: Throwable) {
            // Low memory building the body: this report waits a while, the others still go.
            return@OutboxDeliverer Delivery.Later
        }
        try {
            val r = transport.execute(request)
            if (r.isSuccess || r.status == 409) {
                NetLog.d("outbox: ${r.status}")
                Delivery.Sent
            } else {
                val code = ApiClient.errorCode(r.body)
                NetLog.d("outbox: ${r.status} ${code ?: ""}")
                if (r.status == 401 && code == "invalid_session") session?.let { dropSession(it) }
                if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
                val transient = r.status == 408 || r.status == 429 || r.status == 401 || r.status in 500..599
                if (!transient && !(r.status == 403 && code != PintivError.FEATURE_OFF_CODE)) emit(NetEvent.SUBMIT_FAILED, startEpoch = epoch)
                Delivery.Status(r.status, code)
            }
        } catch (_: IOException) {
            NetLog.d("outbox: network error")
            Delivery.NoNetwork
        } catch (t: Throwable) {
            // Not a refusal (low memory, the platform's HTTP stack): kept, and it backs off; the others still go.
            NetLog.d("outbox: failed (${t.javaClass.simpleName})")
            Delivery.Later
        }
    }

    /** Sends the saved reports this user made (see [Outbox.flush]); [cb] gets the number sent (-1: one is running). */
    fun flushOutbox(cb: PintivCallback<Int>?) {
        val o = outbox ?: return cb?.let { deliver(it, PintivResult.Success(0)) } ?: Unit
        scheduler.execute {
            // The flush's events are stale once a reset() or another key or host came after it began.
            val epoch = resetEpoch.get()
            val n = o.flush({ outboxUser() }, outboxDeliverer(epoch), { isRemotelyDisabled }, { retired || resetEpoch.get() != epoch })
            cb?.let { deliver(it, PintivResult.Success(n)) }
        }
    }

    /** The current user's saved reports, oldest first, read from the device. */
    fun savedReports(cb: PintivCallback<List<SavedReport>>) {
        val o = outbox ?: return deliver(cb, PintivResult.Success(emptyList()))
        scheduler.execute { deliver(cb, PintivResult.Success(o.savedReports(outboxUser()))) }
    }

    /** A saved report's masked JPEG, for its thumbnail (in memory). */
    fun savedScreenshot(id: String, cb: PintivCallback<ByteArray?>) {
        val o = outbox ?: return deliver(cb, PintivResult.Success(null))
        scheduler.execute { deliver(cb, PintivResult.Success(o.screenshot(outboxUser(), id))) }
    }

    /** Discards a saved report (false: not this user's, gone, or on its way now). */
    fun discardSavedReport(id: String, cb: PintivCallback<Boolean>?) {
        val o = outbox ?: return cb?.let { deliver(it, PintivResult.Success(false)) } ?: Unit
        scheduler.execute {
            val done = o.discard(outboxUser(), id)
            cb?.let { deliver(it, PintivResult.Success(done)) }
        }
    }

    // --- Sign-in ---

    private class PendingSignIn(val verifier: String, val startedAt: Long, val epoch: Int, val cb: PintivCallback<SignedInCustomer>?)

    private val pendingLock = Any()
    private var pending: PendingSignIn? = null

    private fun offered(method: SignInMethod): Boolean {
        val c = cachedConfig() ?: return true // Unknown yet: the server decides.
        return method in c.signInMethods
    }

    /** `POST /v1/auth/email/start`: sends a 6-digit code to [email]. */
    fun requestEmailCode(email: String, cb: PintivCallback<EmailCodeSent>?) {
        val address = email.trim()
        if (!ApiClient.isPlausibleEmail(address)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_REQUEST))
        if (!offered(SignInMethod.EMAIL)) return signInFailed(cb, PintivError(PintivError.Kind.METHOD_UNAVAILABLE))
        emit(NetEvent.SIGN_IN_STARTED)
        val started = resetEpoch.get()
        scheduler.execute {
            call(api.emailStart(credentials(), address), cb, started) { ApiClient.parseEmailCodeSent(it) }
        }
    }

    /** `POST /v1/auth/email/verify`: signs in with the emailed code and keeps the session. */
    fun verifyEmailCode(email: String, code: String, cb: PintivCallback<SignedInCustomer>?) {
        val address = email.trim()
        val digits = code.trim()
        if (!ApiClient.isPlausibleEmail(address)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_REQUEST))
        if (!Regex("^[0-9]{6}$").matches(digits)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_CODE))
        val epoch = sessionEpoch.get()
        val started = resetEpoch.get()
        scheduler.execute { signInCall(api.emailVerify(credentials(), address, digits), epoch, cb, started) }
    }

    /**
     * Starts Google sign-in: a fresh PKCE verifier, kept in memory only, and the start URL for the in-app browser,
     * handed to [open] on the main thread ([open] returns false when no browser could open). The answer comes through
     * [handleRedirect], or [cancelPendingSignIn] when the user closes the browser.
     */
    fun startGoogleSignIn(open: (String) -> Boolean, cb: PintivCallback<SignedInCustomer>?) {
        if (!offered(SignInMethod.GOOGLE)) return signInFailed(cb, PintivError(PintivError.Kind.METHOD_UNAVAILABLE))
        val verifier = pkce.newVerifier()
        val p = PendingSignIn(verifier, clock.nowMillis(), sessionEpoch.get(), cb)
        val replaced = synchronized(pendingLock) { pending.also { pending = p } }
        replaced?.let { old -> old.cb?.let { deliver(it, PintivResult.Failure(PintivError(PintivError.Kind.CANCELLED))) } }
        emit(NetEvent.SIGN_IN_STARTED)
        scheduler.execute {
            val url = api.googleStartUrl(credentials(), Pkce.challenge(verifier))
            main.post(guarded(Runnable {
                val opened = try {
                    open(url)
                } catch (_: Throwable) {
                    false
                }
                if (!opened && takePending(p)) signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN))
            }))
        }
    }

    /** Whether a browser sign-in is waiting for its redirect. */
    fun hasPendingSignIn(): Boolean = synchronized(pendingLock) { pending != null }

    /**
     * The return URL's query, from the redirect activity. Only a pending, unexpired sign-in started by this process
     * takes it, once: anything else is ignored (returns false). `code` is traded with the pending verifier
     * (`POST /v1/auth/exchange`); `error` fails the sign-in.
     */
    fun handleRedirect(code: String?, error: String?): Boolean {
        val p = synchronized(pendingLock) { pending.also { pending = null } }
        if (p == null) {
            NetLog.d("sign-in redirect ignored: no sign-in pending")
            return false
        }
        if (clock.nowMillis() - p.startedAt > PENDING_MAX_MILLIS) {
            signInFailed(p.cb, PintivError(PintivError.Kind.EXPIRED))
            return true
        }
        if (error != null || code == null) {
            val kind = when (error) {
                "access_denied" -> PintivError.Kind.CANCELLED
                "server_error" -> PintivError.Kind.SERVER
                else -> PintivError.Kind.UNKNOWN
            }
            signInFailed(p.cb, PintivError(kind, code = error?.takeIf { it.length <= 64 }))
            return true
        }
        if (code.isEmpty() || code.length > 256) {
            signInFailed(p.cb, PintivError(PintivError.Kind.INVALID_CODE))
            return true
        }
        scheduler.execute { signInCall(api.exchange(credentials(), code, p.verifier), p.epoch, p.cb) }
        return true
    }

    /** The user left the browser without finishing: the pending sign-in fails (cancelled). */
    fun cancelPendingSignIn(error: PintivError = PintivError(PintivError.Kind.CANCELLED), emitFailed: Boolean = true) {
        val p = synchronized(pendingLock) { pending.also { pending = null } } ?: return
        if (emitFailed) {
            signInFailed(p.cb, error)
        } else {
            p.cb?.let { deliver(it, PintivResult.Failure(error)) }
        }
    }

    private fun takePending(p: PendingSignIn): Boolean = synchronized(pendingLock) {
        if (pending === p) {
            pending = null
            true
        } else {
            false
        }
    }

    /** Signs out: forgets the session at once and revokes it on the server (best effort). */
    fun signOut(cb: PintivCallback<Unit>?) {
        dropOutbox(OutboxExpiry.SIGN_OUT, forgetKey = false)
        clearSession(revoke = true) { cb?.onResult(PintivResult.Success(Unit)) }
    }

    /** Worker only. */
    private fun signInCall(request: HttpRequest, epoch: Int, cb: PintivCallback<SignedInCustomer>?, started: Int? = null) {
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                val s = ApiClient.parseSessionCreated(r.body)
                    ?: return signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN, httpStatus = r.status), started)
                if (!keepSession(s, epoch)) {
                    return signInFailed(cb, PintivError(PintivError.Kind.CANCELLED), started)
                }
                emit(NetEvent.SIGN_IN_COMPLETED, startEpoch = started)
                cb?.let { deliver(it, PintivResult.Success(SignedInCustomer(s.method, s.email))) }
                return
            }
            val code = ApiClient.errorCode(r.body)
            if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
            signInFailed(cb, PintivError.fromHttp(r.status, code), started)
        } catch (_: IOException) {
            signInFailed(cb, PintivError.network(), started)
        } catch (t: Throwable) {
            NetLog.d("sign-in call failed (${t.javaClass.simpleName})")
            signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN), started)
        }
    }

    /** Worker only: a sign-in call that returns no session (the email start). */
    private fun <T> call(request: HttpRequest, cb: PintivCallback<T>?, started: Int?, parse: (ByteArray) -> T) {
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                cb?.let { deliver(it, PintivResult.Success(parse(r.body))) }
                return
            }
            val code = ApiClient.errorCode(r.body)
            if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
            signInFailed(cb, PintivError.fromHttp(r.status, code), started)
        } catch (_: IOException) {
            signInFailed(cb, PintivError.network(), started)
        } catch (t: Throwable) {
            NetLog.d("sign-in call failed (${t.javaClass.simpleName})")
            signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN), started)
        }
    }

    /** [started]: the reset epoch the call began in (its failure is stale after a reset), or null. */
    private fun <T> signInFailed(cb: PintivCallback<T>?, error: PintivError, started: Int? = null) {
        NetLog.d("sign-in failed: ${error.kind} ${error.httpStatus ?: ""}")
        emit(NetEvent.SIGN_IN_FAILED, startEpoch = started)
        cb?.let { deliver(it, PintivResult.Failure(error)) }
    }

    // --- Pins, threads, replies, upvotes ---

    /**
     * `GET /v1/sdk/pins`: the pins on [query]'s screen. One attempt, no retries. [cb] gets the [PinList], or the
     * failure: [PintivError.Kind.INVALID_REQUEST] for an empty screen (nothing sent), [PintivError.Kind.FEATURE_OFF],
     * [PintivError.Kind.NETWORK] (no connection, or an unreadable answer) and the rest of [PintivError.fromHttp].
     */
    fun fetchPins(query: PinsQuery, cb: PintivCallback<PinList>) {
        sdkCall("pins", cb, PinsParser::pinList) { c -> api.pins(c, query) }
    }

    /** `GET /v1/sdk/feedback/{id}/thread`. An [id] that isn't a UUID fails [PintivError.Kind.NOT_FOUND], with nothing sent. */
    fun fetchThread(id: String, cb: PintivCallback<SdkThread>) {
        if (!PinsParser.isUuid(id)) return failLocally("thread", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("thread", cb, PinsParser::thread) { c -> api.thread(c, id) }
    }

    /**
     * `POST /v1/sdk/feedback/{id}/replies`. Text that isn't 1 to 2,000 characters, is only white space or holds a NUL
     * fails [PintivError.Kind.INVALID_REQUEST], and an [id] that isn't a UUID [PintivError.Kind.NOT_FOUND], with
     * nothing sent. [cb] gets the reply as the thread lists it.
     */
    fun sendReply(id: String, text: String, cb: PintivCallback<SdkThreadReply>) {
        if (!PinsParser.isUuid(id)) return failLocally("reply", cb, PintivError.Kind.NOT_FOUND)
        if (!PinsParser.isValidReply(text)) return failLocally("reply", cb, PintivError.Kind.INVALID_REQUEST)
        sdkCall("reply", cb, PinsParser::reply) { c -> api.reply(c, id, text) }
    }

    /** `PUT` ([upvoted]) or `DELETE` `/v1/sdk/feedback/{id}/upvote`. [cb] gets the upvotes now. */
    fun setUpvote(id: String, upvoted: Boolean, cb: PintivCallback<UpvoteState>) {
        if (!PinsParser.isUuid(id)) return failLocally("upvote", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("upvote", cb, PinsParser::upvote) { c -> api.upvote(c, id, upvoted) }
    }

    /**
     * `PUT` ([on]) or `DELETE` `/v1/sdk/feedback/{id}/reactions/{reaction}`. An [id] that isn't a UUID fails
     * [PintivError.Kind.NOT_FOUND], with nothing sent. [cb] gets the reactions and upvotes now.
     */
    fun setReaction(id: String, key: ReactionKey, on: Boolean, cb: PintivCallback<ReactionState>) {
        if (!PinsParser.isUuid(id)) return failLocally("reaction", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("reaction", cb, PinsParser::reactionState) { c -> api.reaction(c, id, key, on) }
    }

    /**
     * `POST /v1/sdk/similar`: up to 3 items like [text] on [screen]. An empty screen or text fails
     * [PintivError.Kind.INVALID_REQUEST] with nothing sent. The text is never logged.
     */
    fun findSimilar(screen: String?, text: String?, cb: PintivCallback<List<SimilarItem>>) {
        sdkCall("similar", cb, FeedbackParser::similar) { c -> api.similar(c, screen, text) }
    }

    /** `GET /v1/sdk/me/feedback`: the caller's own feedback, newest first. */
    fun fetchMyFeedback(cb: PintivCallback<List<MyFeedbackItem>>) {
        sdkCall("my feedback", cb, { body -> FeedbackParser.myFeedback(body, baseUrl) }) { c -> api.myFeedback(c) }
    }

    /** `POST /v1/sdk/me/feedback/{id}/seen`. */
    fun markSeen(id: String, cb: PintivCallback<Unit>) {
        if (!PinsParser.isUuid(id)) return failLocally("seen", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("seen", cb, { Unit }) { c -> api.seen(c, id) }
    }

    /** A My feedback thumbnail's bytes (the API's own server only, no redirects, capped). */
    /** An image on your own comment or reply, from the thread's link (the API's own server only, capped at 2 MB). */
    fun fetchOwnImage(url: String, cb: PintivCallback<ByteArray>) {
        sdkCall("image", cb, { body -> body.takeIf { it.isNotEmpty() } }) { c -> api.ownImage(c, url) }
    }

    fun fetchThumbnail(url: String, cb: PintivCallback<ByteArray>) {
        sdkCall("thumbnail", cb, { body -> body.takeIf { it.isNotEmpty() } }) { c -> api.thumbnail(c, url) }
    }

    private fun <T> failLocally(route: String, cb: PintivCallback<T>, kind: PintivError.Kind) {
        NetLog.d("$route: not sent ($kind)")
        deliver(cb, PintivResult.Failure(PintivError(kind)))
    }

    /**
     * Runs one SDK route on the executor, with the identity token and session as they are then: one attempt. A `404`
     * is [PintivError.Kind.NOT_FOUND] whatever its code; a `403` other than `feature_off` turns the remote off switch
     * on, as on every route; a `401 invalid_session` clears the session it was sent with.
     */
    private fun <T> sdkCall(route: String, cb: PintivCallback<T>, parse: (ByteArray) -> T?, request: (Credentials) -> HttpRequest?) {
        if (isRemotelyDisabled) return failLocally(route, cb, PintivError.Kind.DISABLED)
        scheduler.execute {
            val result: PintivResult<T> = try {
                val c = credentials(withSession = true, withIdentity = true)
                val req = request(c)
                if (req == null) {
                    NetLog.d("$route: not sent (invalid request)")
                    PintivResult.Failure(PintivError(PintivError.Kind.INVALID_REQUEST))
                } else {
                    val r = transport.execute(req)
                    if (r.isSuccess) {
                        val value = parse(r.body)
                        NetLog.d("$route: ${r.status}${if (value == null) " (malformed answer)" else ""}")
                        if (value == null) PintivResult.Failure(PintivError(PintivError.Kind.NETWORK, httpStatus = r.status)) else PintivResult.Success(value)
                    } else {
                        val code = ApiClient.errorCode(r.body)
                        NetLog.d("$route: ${r.status} ${code ?: ""}")
                        val error = if (r.status == 404) PintivError(PintivError.Kind.NOT_FOUND, code, 404) else PintivError.fromHttp(r.status, code)
                        if (error.kind == PintivError.Kind.INVALID_SESSION) c.sessionToken?.let { dropSession(it) }
                        if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
                        PintivResult.Failure(error)
                    }
                }
            } catch (_: IOException) {
                NetLog.d("$route: network error")
                PintivResult.Failure(PintivError.network())
            } catch (t: Throwable) {
                NetLog.d("$route: failed (${t.javaClass.simpleName})")
                PintivResult.Failure(PintivError(PintivError.Kind.UNKNOWN))
            }
            deliver(cb, result)
        }
    }

    // --- Delivery ---

    /** Set by [retire]: this core's late events are stale. */
    @Volatile
    private var retired = false

    /** Bumped by [reset]: a send begun before it is the user before's. */
    private val resetEpoch = AtomicInteger()

    /** Each send under way: the reset epoch it began in. */
    private val sendEpochs = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Posts [event] to the sink. It's delivered as stale ([NetEvents.deliveringStale], read by the usage counts) when
     * this core was retired (another key or host), or when [sendKey]'s send (or the call begun in reset epoch
     * [startEpoch]) began before a [reset]: the host app still
     * gets it, pintiv's own counts don't.
     */
    private fun emit(event: NetEvent, sendKey: String? = null, startEpoch: Int? = null) {
        val sink = events ?: return
        val stale = retired || (sendKey != null && sendEpochs[sendKey].let { it != null && it != resetEpoch.get() }) ||
            (startEpoch != null && startEpoch != resetEpoch.get())
        main.post(guarded(Runnable { NetEvents.deliver(stale) { sink(event) } }))
    }

    private fun <T> deliver(cb: PintivCallback<T>, result: PintivResult<T>) {
        main.post(guarded(Runnable { cb.onResult(result) }))
    }

    companion object {
        const val CONFIG_TTL_MILLIS: Long = 10 * 60 * 1000

        /** The app coming back to the foreground asks for a config this old or older again. */
        const val FOREGROUND_REFRESH_MILLIS: Long = 60_000
        const val PENDING_MAX_MILLIS: Long = 10 * 60 * 1000
        const val MAX_COMMENT: Int = 5000
        const val MAX_CONTEXT_KEYS: Int = 20
        const val MAX_CONTEXT_CHARS: Int = 100
        const val MAX_IDENTITY_TOKEN: Int = 8 * 1024
        private const val MAX_CONFIG_WAITERS = 16

        /** Sends tracked for staleness at once (one draft sends at a time; a bound all the same). */
        private const val MAX_SEND_EPOCHS = 64

        /** Visible ASCII only: what an HTTP header value may hold without the platform refusing it. */
        fun isHeaderToken(s: String): Boolean = s.all { it.code in 0x21..0x7E }
    }
}
