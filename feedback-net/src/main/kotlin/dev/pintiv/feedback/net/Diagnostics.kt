package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * One of pintiv's own stack frames, as the API's `SdkDiagnosticsFrame` takes it: the file's name (never a path), the
 * function (`ComposerView.onDraw`) and the line. Values the API's patterns wouldn't take are left out (the function)
 * or replaced (the file: [DiagnosticsReport.FALLBACK_FILE]).
 */
internal class DiagnosticsFrame(function: String?, file: String?, line: Int) {
    val function: String? = function?.take(200)?.takeIf { DiagnosticsReport.FUNCTION.matches(it) }
    val file: String = file?.takeIf { DiagnosticsReport.FILE.matches(it) } ?: DiagnosticsReport.FALLBACK_FILE
    val line: Int = line.coerceIn(0, DiagnosticsReport.MAX_LINE)

    val key: String get() = "$file:$line:${function.orEmpty()}"
}

/**
 * One report, as `POST /v1/sdk/diagnostics` takes it (the API's `SdkDiagnosticsReport`): the SDK and its version
 * (`android` and this SDK's, or, under one of pintiv's wrapper SDKs, the wrapper's key and version, as the API's
 * `platform` asks: "a wrapper's own, not its native SDK's"), the OS's name (`Android`) and version, the error's type, the
 * SDK part, pintiv's own frames, how many times it happened in this process, and `severity` `crash` (every error this
 * SDK reports turns feedback off for the process: what it was doing failed). Never a message (an exception's message
 * can hold the app's or the person's text), and nothing about the app, the device or the person.
 */
internal class DiagnosticsReport(
    kind: String,
    part: String,
    val frames: List<DiagnosticsFrame>,
    count: Int = 1,
    wrapper: PintivWrapper? = currentWrapper(),
    osVersion: String? = currentOsVersion(),
) {
    /** `android`, or the wrapper's key (`react_native`, `flutter`, `capacitor`, `kmp`). */
    val platform: String = wrapper?.platform ?: PLATFORM

    /** This SDK's version, or the wrapper's. */
    val sdkVersion: String = wrapper?.version ?: ApiClient.SDK_VERSION

    val kind: String = if (KIND.matches(kind)) kind else "java.lang.Throwable"
    val part: String = if (part in PARTS) part else "other"
    val osVersion: String = osVersion?.takeIf { it.length <= 23 && OS_VERSION.matches(it) } ?: "unknown"

    @Volatile
    var count: Int = count.coerceIn(1, MAX_COUNT)

    /** The report's identity for "once per process": its type, part and top frame. */
    val fingerprint: String get() = "$kind|$part|${frames.firstOrNull()?.key.orEmpty()}"

    /** The JSON body: exactly the spec's fields, nothing else. */
    fun body(): ByteArray {
        val o = JSONObject()
        o.put("platform", platform)
        o.put("sdkVersion", sdkVersion)
        o.put("osName", OS_NAME)
        o.put("osVersion", osVersion)
        o.put("kind", kind)
        o.put("where", part)
        if (frames.isNotEmpty()) {
            val stack = JSONArray()
            for (f in frames.take(MAX_FRAMES)) {
                val item = JSONObject()
                f.function?.let { item.put("function", it) }
                item.put("file", f.file)
                item.put("line", f.line)
                stack.put(item)
            }
            o.put("stack", stack)
        }
        o.put("count", count.coerceIn(1, MAX_COUNT))
        o.put("severity", SEVERITY)
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val PLATFORM: String = "android"

        /**
         * Every report's `severity`: `crash`. pintiv's fail-safe turns feedback off for the process on each error it
         * reports, so what the SDK was doing failed; it never reports one it went on from.
         */
        const val SEVERITY: String = "crash"
        const val OS_NAME: String = "Android"
        const val MAX_FRAMES: Int = 20
        const val MAX_COUNT: Int = 1_000_000
        const val MAX_LINE: Int = 10_000_000

        /** A frame's file when its own name is gone (a minified host app) or isn't one the API takes. */
        const val FALLBACK_FILE: String = "pintiv-android"

        /** pintiv's own classes: the only frames a report carries. */
        const val PINTIV_PACKAGE: String = "dev.pintiv.feedback."

        /** The fail-safe's own class (and its lambdas): never a report's frame. */
        const val GUARD_CLASS: String = "dev.pintiv.feedback.core.PintivFailSafe"

        /** The API's patterns for the report's fields. */
        val KIND = Regex("^[A-Za-z_][A-Za-z0-9_.$]{0,99}$")
        val FILE = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$")
        val FUNCTION = Regex("^[A-Za-z0-9_$.<>()\\[\\]#:, -]{1,200}$")
        val OS_VERSION = Regex("^(?:[0-9]{1,5}(?:\\.[0-9]{1,5}){0,3}|unknown)$")
        val PARTS: Set<String> = setOf(
            "start", "config", "button", "shortcut", "open", "capture", "mask", "sheet", "draw", "pins", "thread",
            "upload", "outbox", "identity", "storage", "network", "other",
        )

        /**
         * Class names a report may carry as `kind`: the platform's, Kotlin's and pintiv's. Any other (the host app's
         * own exception class, a library's) is named by its nearest such superclass, so a report never names the app.
         */
        private val KIND_PREFIXES = listOf(
            "java.", "javax.", "kotlin.", "android.", "androidx.", "dalvik.", "libcore.", "org.json.", PINTIV_PACKAGE,
        )

        /** The wrapper SDK this app runs under, or null (a native app, or it can't be read). */
        fun currentWrapper(): PintivWrapper? = try {
            PintivWrapper.current
        } catch (_: Throwable) {
            null
        }

        /** `Build.VERSION.RELEASE` (`7.0`, `14`), or null. */
        fun currentOsVersion(): String? = try {
            android.os.Build.VERSION.RELEASE
        } catch (_: Throwable) {
            null
        }

        /** [t]'s type, as a report names it (see [KIND_PREFIXES]). */
        fun kindOf(t: Throwable): String {
            var c: Class<*>? = t.javaClass
            var depth = 0
            while (c != null && depth < 16) {
                val name = c.name
                if (KIND_PREFIXES.any { name.startsWith(it) } && KIND.matches(name)) return name
                c = c.superclass
                depth++
            }
            return "java.lang.Throwable"
        }

        /**
         * pintiv's own frames of [t], from the top, at most [MAX_FRAMES]: never the host app's, the platform's or a
         * library's. None survive in a host app that minifies pintiv's classes: then the guarded [site] stands in, as one
         * frame of [FALLBACK_FILE].
         */
        fun framesOf(t: Throwable, site: String): List<DiagnosticsFrame> {
            val trace = try {
                t.stackTrace
            } catch (_: Throwable) {
                null
            } ?: emptyArray()
            val out = ArrayList<DiagnosticsFrame>()
            for (e in trace) {
                if (out.size >= MAX_FRAMES) break
                val cls = e.className ?: continue
                // pintiv's own frames only, and not the guard's own (where it was caught, not where it happened).
                if (!cls.startsWith(PINTIV_PACKAGE) || cls.startsWith(GUARD_CLASS)) continue
                val simple = cls.substringAfterLast('.')
                out.add(DiagnosticsFrame("$simple.${e.methodName}", e.fileName, e.lineNumber))
            }
            if (out.isEmpty()) out.add(DiagnosticsFrame(site, FALLBACK_FILE, 0))
            return out
        }

        /** A report of [t], caught at [site] in [part]. */
        fun of(t: Throwable, part: String, site: String): DiagnosticsReport =
            DiagnosticsReport(kindOf(t), part, framesOf(t, site))
    }
}

/**
 * Sends pintiv's own errors to pintiv (`POST /v1/sdk/diagnostics`), so a bad SDK release shows before a customer
 * reports it.
 *
 * - **Once per fingerprint per process:** the first time an error (type, part, top frame) happens, a report is
 *   scheduled [SEND_DELAY_MILLIS] later, off the main thread; repeats before then add to its `count`, and repeats after
 *   it are only counted (never sent again). At most [MAX_REPORTS] fingerprints per process: past them, nothing more is
 *   kept or sent.
 * - **Never retried, never stored:** one attempt; offline, refused or failed, it is dropped. Nothing is written to disk.
 * - **Off:** [setEnabled] false (the app's `diagnostics = false`) drops what waits and takes nothing more. Without a
 *   project key, or with the network off, a report is dropped.
 * - **Where it goes:** the project key and the API base are read when the error is recorded and kept with it, so a
 *   report never goes to a project or host the app switched to afterwards.
 *
 * Every member may be called from any thread and never throws; nothing blocks the caller beyond a short lock.
 */
internal class DiagnosticsReporter(
    /** Where a report goes, read when it is recorded; null: dropped. */
    private val target: () -> Target?,
    private val scheduler: Scheduler,
    /** The app's switch, read again just before a send (so `diagnostics = false` wins over a report already waiting). */
    private val allowed: () -> Boolean = { true },
) {
    /** The project key, the API base and the transport to send with. */
    class Target(val projectKey: String, val baseUrl: String, val transport: HttpTransport)

    private class Entry(val report: DiagnosticsReport, val target: Target, var sent: Boolean)

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private var enabled = true

    /** Bumped by [setEnabled] false: a report scheduled before isn't sent. */
    private var generation = 0

    /** Attempts made (tests). */
    @Volatile
    var attempts: Int = 0
        private set

    val isEnabled: Boolean get() = synchronized(lock) { enabled }

    /** On (the default) or off. Off drops what waits and takes nothing until on again. */
    fun setEnabled(on: Boolean) {
        synchronized(lock) {
            if (enabled == on) return
            enabled = on
            if (!on) {
                val waiting = entries.filterValues { !it.sent }.keys
                for (k in waiting) entries.remove(k)
                generation++
            }
        }
    }

    /** Records [report]: a new fingerprint is scheduled for sending; a known one only counts. Whether one was scheduled. */
    fun record(report: DiagnosticsReport): Boolean {
        return try {
            val key = report.fingerprint
            // Read before the lock: the target's own locks are never taken inside this one.
            val destination = if (isEnabled) target() else null
            val started: Int = synchronized(lock) {
                if (!enabled) return false
                val existing = entries[key]
                if (existing != null) {
                    if (!existing.sent) existing.report.count = (existing.report.count + 1).coerceAtMost(DiagnosticsReport.MAX_COUNT)
                    return false
                }
                if (entries.size >= MAX_REPORTS || destination == null || destination.projectKey.isEmpty()) return false
                entries[key] = Entry(report, destination, sent = false)
                generation
            }
            scheduler.schedule(SEND_DELAY_MILLIS, Runnable { send(key, started) })
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** The reports recorded in this process, sent or waiting (tests). */
    val recorded: List<DiagnosticsReport> get() = synchronized(lock) { entries.values.map { it.report } }

    /** Sends the waiting report for [key], once; dropped on any failure. Worker thread. */
    fun send(key: String, started: Int) {
        val entry = synchronized(lock) {
            val e = entries[key]
            if (!enabled || generation != started || e == null || e.sent) return
            e.sent = true
            e
        }
        if (!allowed()) return
        try {
            attempts++
            val request = request(entry.target, entry.report.body())
            val response = entry.target.transport.execute(request)
            NetLog.d(if (response.isSuccess) "diagnostics: report sent" else "diagnostics: report dropped (${response.status})")
        } catch (t: Throwable) {
            NetLog.d("diagnostics: report dropped (${t.javaClass.simpleName})")
        }
    }

    companion object {
        const val MAX_REPORTS: Int = 10
        const val SEND_DELAY_MILLIS: Long = 3_000
        const val TIMEOUT_MILLIS: Int = 10_000

        /**
         * `POST /v1/sdk/diagnostics`: the project key alone (no install ID, identity token or session), a fixed
         * `User-Agent` (so the platform's, which names the device, isn't sent), and the report.
         */
        fun request(target: Target, body: ByteArray): HttpRequest = HttpRequest(
            "POST",
            "${target.baseUrl}/v1/sdk/diagnostics",
            mapOf(
                "X-Project-Key" to target.projectKey,
                "Accept" to ApiClient.JSON,
                "User-Agent" to "pintiv-android/${ApiClient.SDK_VERSION}",
            ),
            body,
            "application/json; charset=utf-8",
            maxResponseBytes = 16 * 1024,
            timeoutMillis = TIMEOUT_MILLIS,
        )
    }
}
