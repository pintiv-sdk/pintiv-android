package dev.pintiv.feedback.core

/**
 * pintiv's own errors stay inside pintiv.
 *
 * Every public entry point, the SDK's own view setup and listeners (its views' touch, draw, layout and accessibility
 * callbacks, its click listeners, posted runnables, animator and sensor callbacks) and its background tasks run inside
 * [run] (or [value]): any [Throwable] thrown there (a `NoSuchMethodError` or another `LinkageError` too, as 0.3.1's
 * crash on Android 7 was) is caught and never reaches the host app. On the first one in a process:
 *
 * - feedback turns off until the process restarts ([isTripped]): what pintiv shows closes, the floating button hides,
 *   shake and the screenshot prompt stop, and every way into feedback does nothing (the feedback UI's [onTripped]);
 * - unless the app passed `diagnostics = false`, pintiv is told ([reporter]): the SDK and Android versions, the error's
 *   type, the SDK part and pintiv's own frames, once per fingerprint per process, in the background.
 *
 * The host app's own code is never caught as pintiv's: a call into it (an event listener the app set) runs inside
 * [host], and what it throws passes through pintiv's guards to the app, as it would without them.
 *
 * Shared by pintiv's modules (feedback-core has no dependency, so the capture, the Compose modifiers, the network and
 * the feedback UI all use this one). Apps never call it. Every member may be called from any thread and never throws
 * (except [host] and [caught], which rethrow the host app's own throwable).
 */
@PintivDebugApi
public object PintivFailSafe {
    /** The SDK part an error happened in: the API's `where` (`SdkDiagnosticsReport.where`, every platform's). */
    public enum class Part(public val wire: String) {
        START("start"),
        CONFIG("config"),
        BUTTON("button"),
        SHORTCUT("shortcut"),
        OPEN("open"),
        CAPTURE("capture"),
        MASK("mask"),
        SHEET("sheet"),
        DRAW("draw"),
        PINS("pins"),
        THREAD("thread"),
        UPLOAD("upload"),
        OUTBOX("outbox"),
        IDENTITY("identity"),
        STORAGE("storage"),
        NETWORK("network"),
        OTHER("other"),
    }

    /** Receives each caught error: the part, the throwable and the guarded site's name (pintiv's own words). */
    public fun interface Reporter {
        public fun report(part: Part, error: Throwable, site: String)
    }

    @Volatile
    private var tripped = false

    /** Whether an error of pintiv's own was caught in this process: feedback stays off until it restarts. */
    @JvmStatic
    public val isTripped: Boolean get() = tripped

    /** Where caught errors go (the feedback UI sets the network's diagnostics reporter). Null: none are reported. */
    @Volatile
    public var reporter: Reporter? = null

    /** Runs once, on the first caught error, on the thread that caught it (the feedback UI posts its shutdown). */
    @Volatile
    public var onTripped: (() -> Unit)? = null

    /** Tests only: a throwable to throw at the start of the guarded site it names (null: none). */
    @Volatile
    public var faultForTests: ((site: String) -> Throwable?)? = null

    /** The host app's throwable passing through on this thread (see [host]). */
    private val hostThrowable = ThreadLocal<Throwable?>()

    /** Debug logging, set by the feedback UI (silent in a release host app). */
    @Volatile
    public var log: ((String) -> Unit)? = null

    /**
     * Runs [block], keeping anything it throws inside pintiv (see the type's notes). [site] names the guarded place in
     * pintiv's own words (a debug log and the report's frame when pintiv's frames are gone); [part] is the API's `where`.
     */
    public inline fun run(part: Part, site: String, block: () -> Unit) {
        try {
            checkFault(site)
            block()
        } catch (t: Throwable) {
            caught(part, t, site)
        }
    }

    /** [run] for a call with a result: [fallback] when it fails. */
    public inline fun <T> value(part: Part, site: String, fallback: T, block: () -> T): T {
        return try {
            checkFault(site)
            block()
        } catch (t: Throwable) {
            caught(part, t, site)
            fallback
        }
    }

    /** [task], guarded: for a runnable pintiv posts or hands to an executor. */
    @JvmStatic
    public fun runnable(part: Part, site: String, task: Runnable): Runnable = Runnable { run(part, site) { task.run() } }

    /**
     * Calls into the host app's own code (a listener it set): what it throws is the app's, and passes through every
     * pintiv guard on the way out (they rethrow it), as it would without them.
     */
    public inline fun <T> host(block: () -> T): T {
        try {
            val result = block()
            clearHost()
            return result
        } catch (t: Throwable) {
            markHost(t)
            throw t
        }
    }

    /** Throws the test fault for [site], when one is set (a volatile read otherwise). */
    @JvmStatic
    public fun checkFault(site: String) {
        val fault = faultForTests ?: return
        val error = try {
            fault(site)
        } catch (_: Throwable) {
            null
        }
        if (error != null) throw error
    }

    @PublishedApi
    internal fun markHost(t: Throwable) {
        try {
            hostThrowable.set(t)
        } catch (_: Throwable) {
        }
    }

    /** Forgets the host app's last throwable on this thread (a later call into its code returned normally). */
    @PublishedApi
    internal fun clearHost() {
        try {
            hostThrowable.remove()
        } catch (_: Throwable) {
        }
    }

    /** Whether [t] is the host app's own throwable passing through (see [host]). */
    @JvmStatic
    public fun isHost(t: Throwable): Boolean = try {
        hostThrowable.get() === t
    } catch (_: Throwable) {
        false
    }

    /**
     * An error was caught at [site]: the host app's own throwable is rethrown (see [host]); pintiv's is reported (unless
     * off) and turns feedback off for this process. Never throws anything else.
     */
    @JvmStatic
    public fun caught(part: Part, error: Throwable, site: String) {
        if (isHost(error)) throw error
        val first = synchronized(this) {
            val first = !tripped
            tripped = true
            first
        }
        try {
            log?.invoke("pintiv caught its own error (${error.javaClass.simpleName} in ${part.wire}, $site): feedback is off until the app restarts")
        } catch (_: Throwable) {
        }
        // Every error is handed over (the reporter keeps one per fingerprint), whichever thread caught it.
        try {
            reporter?.report(part, error, site)
        } catch (_: Throwable) {
        }
        if (first) {
            try {
                onTripped?.invoke()
            } catch (_: Throwable) {
            }
        }
    }

    /** Tests only: back to a fresh process (not tripped, no fault, no host throwable on this thread). */
    @JvmStatic
    public fun resetForTests() {
        synchronized(this) { tripped = false }
        faultForTests = null
        try {
            hostThrowable.remove()
        } catch (_: Throwable) {
        }
    }
}
