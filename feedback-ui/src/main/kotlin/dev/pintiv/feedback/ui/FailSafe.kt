@file:OptIn(PintivDebugApi::class, dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.os.Handler
import android.os.Looper
import dev.pintiv.feedback.core.PintivDebugApi
import dev.pintiv.feedback.core.PintivFailSafe
import dev.pintiv.feedback.core.PintivFailSafe.Part
import dev.pintiv.feedback.net.PintivNetwork
import java.util.Locale

/**
 * The SDK part (the API's `where`) for a guarded place named in pintiv's words ([safely]'s `what`), by its words:
 * coarse, as the report's frames say exactly where.
 */
internal object FailSafeParts {
    private val rules: List<Pair<List<String>, Part>> = listOf(
        // Where users may get stuck (its words hold "sign", which isn't sign-in): a part of its own in no API part.
        listOf("stuck") to Part.OTHER,
        // Only configure and the activity callbacks: "start" alone also names a part's own start (a capture's, the
        // review pins', a dialog's), which belongs to that part.
        listOf("configure", "lifecycle") to Part.START,
        listOf("floating", "button") to Part.BUTTON,
        listOf("shake", "trigger", "screenshot prompt", "banner") to Part.SHORTCUT,
        listOf("mask") to Part.MASK,
        listOf("capture", "screenshot") to Part.CAPTURE,
        // "Is this fixed for you?": its card is a sheet (its capture, above, is a capture).
        listOf("fix ask", "fix answer") to Part.SHEET,
        listOf("outbox", "saved") to Part.OUTBOX,
        listOf("upload", "send", "submit", "image") to Part.UPLOAD,
        listOf("thread", "reply", "my feedback", "reaction") to Part.THREAD,
        listOf("pin") to Part.PINS,
        listOf("draw", "pen", "stroke") to Part.DRAW,
        listOf("sign", "identity", "identify", "session") to Part.IDENTITY,
        listOf("config", "features", "branding") to Part.CONFIG,
        listOf("draft", "store", "storage", "settings") to Part.STORAGE,
        listOf("network", "connectivity") to Part.NETWORK,
        listOf("sheet", "composer", "dialog", "dock", "review", "chooser", "pill", "toast") to Part.SHEET,
        listOf("open", "entry", "feedback") to Part.OPEN,
    )

    fun of(what: String): Part = try {
        val w = what.lowercase(Locale.ROOT)
        rules.firstOrNull { (words, _) -> words.any { w.contains(it) } }?.second ?: Part.OTHER
    } catch (_: Throwable) {
        Part.OTHER
    }
}

/**
 * The feedback UI's side of [PintivFailSafe]: reports go to the network's diagnostics reporter, and the first caught
 * error shuts pintiv's UI down on the main thread ([shutDown], set by `Pintiv`). Installed once, when `Pintiv` loads.
 */
internal object UiFailSafe {
    @Volatile
    private var installed = false

    /** Closes what pintiv shows and stops what could open it (main thread); `Pintiv` sets it. */
    @Volatile
    var shutDown: (() -> Unit)? = null

    private val main: Handler? by lazy {
        try {
            Handler(Looper.getMainLooper())
        } catch (_: Throwable) {
            null
        }
    }

    /** Whether an error of pintiv's own was caught in this process (feedback off until it restarts). */
    val isTripped: Boolean get() = PintivFailSafe.isTripped

    fun install() {
        if (installed) return
        installed = true
        PintivFailSafe.log = { m -> UiLog.w(m) }
        PintivFailSafe.reporter = PintivFailSafe.Reporter { part, error, site -> PintivNetwork.reportSdkError(part.wire, error, site) }
        PintivFailSafe.onTripped = { postShutDown() }
        // The network's background tasks (config, sends, the outbox): an error there is pintiv's too.
        PintivNetwork.setBackgroundErrorSink { t ->
            if (!PintivFailSafe.isHost(t)) PintivFailSafe.caught(Part.NETWORK, t, "network background task")
        }
    }

    /** The shutdown, on the main thread's next turn (never inside the guard that caught the error). */
    private fun postShutDown() {
        val run = Runnable { runShutDown() }
        try {
            main?.post(run)
        } catch (_: Throwable) {
        }
    }

    /** Runs [shutDown] (each of its steps guards itself); an error there is dropped, never re-reported in a loop. */
    fun runShutDown() {
        try {
            shutDown?.invoke()
        } catch (_: Throwable) {
        }
    }

    /** One step of the shutdown: an error in it is dropped (it doesn't keep the other steps from running). */
    inline fun step(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }
}
