package dev.pintiv.feedback

import android.os.Handler
import android.os.Looper
import android.view.View
import dev.pintiv.feedback.ui.Tour
import dev.pintiv.feedback.ui.ViewTourAnchor
import dev.pintiv.feedback.ui.safely
import java.lang.ref.WeakReference

/**
 * `Pintiv.tour`: the intro tour's two calls. pintiv shows the tour itself (the project's settings turn its parts on or
 * off): one tip saying where your app's Send feedback is, from someone's third visit, and three quick tips the first
 * time someone uses pin mode. Each shows once per install. Every method may be called from any thread and never throws.
 */
public object PintivTour {
    private val main = Handler(Looper.getMainLooper())

    /**
     * Your app's own Send feedback row or button: the first tip ("Spot a problem or have an idea? Tap Send feedback…")
     * points at it, from the third visit, the first time it is at least half on screen, with the rest of the app dimmed
     * around it. Taps on it reach your app as usual. Held weakly; pass null to clear it (then, when the project gives
     * the words for where Send feedback is, a tip at the bottom says them instead). For Compose, use
     * `Modifier.pintivTourAnchor()` from `com.pintiv:pintiv-compose`.
     */
    @JvmStatic
    public fun anchor(view: View?): Unit = safely("tour anchor") {
        val ref = view?.let { WeakReference(it) }
        onMain {
            val v = ref?.get()
            Tour.setAnchor(v?.let { ViewTourAnchor(it) })
        }
    }

    /**
     * Forgets that the pin mode tips were seen or skipped, so they show again the next time pin mode opens. The first
     * tip (where to find Send feedback) isn't shown again.
     */
    @JvmStatic
    public fun show() {
        onMain { Tour.showAgain() }
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        val run = Runnable { safely("tour") { block() } }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
        } catch (_: Throwable) {
        }
    }
}
