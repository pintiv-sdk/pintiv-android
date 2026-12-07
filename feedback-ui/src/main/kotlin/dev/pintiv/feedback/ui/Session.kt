package dev.pintiv.feedback.ui

import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import java.lang.ref.WeakReference

/**
 * One open feedback flow: the screenshot, the pin and the view state, kept apart from the overlay's views so it
 * survives the host activity being recreated (a configuration change) without a new capture. Main thread only.
 *
 * It holds the activity weakly; the overlay's dialog holds it only while it's shown.
 */
internal class Session(activity: Activity) {
    var activityRef: WeakReference<Activity> = WeakReference(activity)
    val activityClass: Class<out Activity> = activity.javaClass
    val taskId: Int = try { activity.taskId } catch (_: Throwable) { -1 }
    val openedAtNanos: Long = SystemClock.elapsedRealtimeNanos()

    /** null while the capture runs. */
    var mode: OverlayMode? = null
    var textOnlyReason: TextOnlyReason? = null

    /** Where the person is in the flow. */
    var stage: Stage = Stage.PLACING

    /** The feedback being written: made when the overlay first shows, or restored from [DraftStore]. */
    var draft: Draft? = null

    /** The send in progress, if any; made with the session. */
    var send: SendController? = null

    /** The sign-in sheet's step and the address the code went to (on screen only). */
    var signInStep: SignInView.Step = SignInView.Step.CHOOSE
    var signInEmail: String = ""
    var signedIn: Boolean = false

    /** The boxes being drawn in review, until Done, back or close. */
    val review: ReviewEdit = ReviewEdit()

    /** Whether this session's send went through a sender that counts "submitted" and "submitFailed" itself. */
    var sendCountsItself: Boolean = false

    /** A browser sign-in (Google) is under way: cancelled if the flow closes first. */
    var browserSignIn: Boolean = false

    /** Whether TalkBack was told why the flow is text-only (once, not on every recreation). */
    var reasonAnnounced: Boolean = false

    /** Whether "composer shown" was counted in this session. */
    var composerCounted: Boolean = false

    /** The success sheet's timer, cancelled if the flow closes first. */
    var successClose: Runnable? = null

    /**
     * The decoded masked screenshot: shown full screen in screenshot mode, and in the composer's thumbnail and review.
     * Recycled when the flow closes or the screenshot is dropped.
     */
    var bitmap: Bitmap? = null
    var pins: PinState? = null

    /** The activity window's box on screen when it was captured, and the screen's orientation then. */
    var canvasOnScreen: Box? = null
    var captureFacts: CaptureFacts? = null
    var captureOrientation: Int = 0

    /** Zoom and pan relative to the resting position, restored after a recreation. */
    var relative: OverlayGeometry.Relative = OverlayGeometry.Relative.NONE
    var sheetUp: Boolean = false

    var dialog: OverlayDialog? = null
    var closed: Boolean = false

    /** The open-to-visible time was recorded. */
    var measured: Boolean = false

    /** The activity was destroyed for a configuration change; the overlay comes back on its new instance. */
    var awaitingRecreation: Boolean = false

    /** The activity's requested orientation before the overlay locked it, restored when the flow closes. */
    var savedOrientation: Int? = null

    val activity: Activity? get() = activityRef.get()

    /** Drops the screenshot at once (the overlay's views must have let go of it first). */
    fun releaseBitmap() {
        val b = bitmap ?: return
        bitmap = null
        try {
            b.recycle()
        } catch (_: Throwable) {
        }
        FlowStats.lastScreenshotRecycled = true
    }
}

/** The flow's screens (core states 2 to 8 and 4b). */
internal enum class Stage {
    /** State 2: the frozen screenshot, waiting for a pin. */
    PLACING,

    /** State 3: a pin, and the compact comment sheet. */
    PINNED,

    /** State 4 (and 6, 8): the full composer; sending and failure show inside it. */
    COMPOSING,

    /** State 5: screenshot review. */
    REVIEW,

    /** State 4b: sign-in for updates. */
    SIGN_IN,

    /** State 7: sent. */
    SUCCESS,
}

/** Figures the debug API reads. Main thread. */
internal object FlowStats {
    @Volatile
    var lastOpenToVisibleMillis: Long = -1

    @Volatile
    var lastScreenshotRecycled: Boolean = false
}
