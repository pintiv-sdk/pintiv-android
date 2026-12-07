package dev.pintiv.feedback.ui

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import java.lang.ref.WeakReference

/**
 * The exit without a jump. Feedback mode hides the status bar, so the host lays itself out
 * without it underneath the frozen screen. Removing the overlay at once showed that layout for a few frames, until the
 * bar came back and the host moved down again (a 142 px jump on the emulator). So on exit the overlay asks for the bar
 * back first, and goes once the host has settled: a frame where its window's insets have the bar again and nothing is
 * left to lay out, then one more frame (drawn), or [MAX_WAIT_MS] at most. Main thread.
 */
internal object HostSettle {
    const val MAX_WAIT_MS: Long = 500

    /** Before API 30 the insets can't say whether the bar is back: at least this many frames, for the host's relayout. */
    const val MIN_FRAMES_BEFORE_30: Int = 3

    enum class Step { WAIT, READY, DONE }

    /**
     * One frame's decision. [barBack] is null when the insets can't tell (before API 30). READY: this frame is settled,
     * the next one finishes; DONE: finish now (settled earlier, out of time, or the host is gone).
     */
    fun step(barBack: Boolean?, layoutRequested: Boolean, frames: Int, elapsedMs: Long, wasReady: Boolean, hostGone: Boolean): Step = when {
        hostGone || wasReady || elapsedMs >= MAX_WAIT_MS -> Step.DONE
        layoutRequested -> Step.WAIT
        barBack == true -> Step.READY
        barBack == null && frames >= MIN_FRAMES_BEFORE_30 -> Step.READY
        else -> Step.WAIT
    }

    /** Runs [done] once [activity] has settled (or at most [MAX_WAIT_MS] later). Never throws; [done] runs once. */
    fun await(activity: Activity, done: () -> Unit) {
        val ref = WeakReference(activity)
        val start = SystemClock.uptimeMillis()
        var finished = false
        fun finish() {
            if (finished) return
            finished = true
            safely("exit") { done() }
        }
        try {
            val choreographer = Choreographer.getInstance()
            var frames = 0
            var ready = false
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    try {
                        frames++
                        val a = ref.get()
                        val decor = a?.window?.peekDecorView()
                        val gone = a == null || a.isFinishing || a.isDestroyed || decor == null
                        val barBack: Boolean? = if (Build.VERSION.SDK_INT >= 30) {
                            decor?.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.statusBars())
                        } else {
                            null
                        }
                        when (step(barBack, decor?.isLayoutRequested == true, frames, SystemClock.uptimeMillis() - start, ready, gone)) {
                            Step.DONE -> finish()
                            Step.READY -> {
                                ready = true
                                choreographer.postFrameCallback(this)
                            }
                            Step.WAIT -> choreographer.postFrameCallback(this)
                        }
                    } catch (t: Throwable) {
                        UiLog.w("exit wait: ${t.javaClass.simpleName}")
                        finish()
                    }
                }
            }
            choreographer.postFrameCallback(callback)
        } catch (t: Throwable) {
            UiLog.w("exit wait: ${t.javaClass.simpleName}")
            finish()
        }
    }
}
