package dev.pintiv.feedback.core

import android.graphics.Rect

/**
 * Where feedback-compose's `Modifier.pintivFeedbackButton(placement)` hands a tap to the feedback UI (which sets
 * [handler] in `Pintiv.configure`): feedback-compose depends on feedback-core only. Apps call `Pintiv.feedback` or the
 * modifier, never this. Main thread; never throws.
 */
@PintivDebugApi
public object PintivFeedbackButtons {
    /** The feedback UI's receiver: the button's bounds on screen (or null) and its placement name (or null). */
    @Volatile
    public var handler: ((boundsOnScreen: Rect?, placement: String?) -> Unit)? = null

    /** A Send feedback button drawn with Compose was tapped. Nothing happens before `Pintiv.configure`. */
    public fun tapped(boundsOnScreen: Rect?, placement: String?) {
        try {
            handler?.invoke(boundsOnScreen, placement)
        } catch (_: Throwable) {
        }
    }
}
