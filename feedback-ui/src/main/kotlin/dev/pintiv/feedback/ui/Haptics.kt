package dev.pintiv.feedback.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * pintiv's haptics (M2q2, part G): a few deliberate moments, one function each, never on typing, scrolling, the
 * magnifier's movement or animation frames, and at most one per action. Each calls `View.performHapticFeedback` on the
 * view being touched (or pintiv's overlay), without `FLAG_IGNORE_GLOBAL_SETTING`, so the phone's touch-feedback
 * setting turns them off; no `VIBRATE` permission. Below API 30, the listed fallback. The app turns them all off with
 * `Pintiv.configure(…, haptics = false)`. Main thread; never throws.
 */
internal object Haptics {
    /** `Pintiv.configure`'s `haptics` option (on by default). */
    @Volatile
    var enabled: Boolean = true

    /** Performs one haptic constant on a view (the framework's; a fake in the JVM tests). */
    @Volatile
    var performer: (Any, Int) -> Unit = { v, c -> (v as? View)?.performHapticFeedback(c) }

    /** The API level (a fake in the JVM tests). */
    @Volatile
    var sdkInt: () -> Int = { Build.VERSION.SDK_INT }

    /** The moments (part G's table). */
    enum class Moment {
        PIN_DROPPED, DRAG_STARTED, SNAPPED, LANDED, SPREAD_SETTLED, STEPPED, SENT, FAILED,

        // Choosing a drawing tool, undo, upvoting a similar item, and drag to scroll's switch.
        TOOL_CHOSEN, UNDONE, SIMILAR_UPVOTED, LEFT_TO_SCROLL,
    }

    /** Each moment's constant, with its fallback below API 30. Pure. */
    fun constant(m: Moment, sdk: Int): Int = when (m) {
        Moment.PIN_DROPPED -> HapticFeedbackConstants.CONTEXT_CLICK
        Moment.DRAG_STARTED -> if (sdk >= 30) GESTURE_START else HapticFeedbackConstants.CLOCK_TICK
        Moment.SNAPPED -> if (sdk >= 30) GESTURE_END else HapticFeedbackConstants.CLOCK_TICK
        Moment.LANDED, Moment.SPREAD_SETTLED, Moment.STEPPED -> HapticFeedbackConstants.CLOCK_TICK
        Moment.SENT -> if (sdk >= 30) CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK
        Moment.FAILED -> if (sdk >= 30) REJECT else HapticFeedbackConstants.LONG_PRESS
        Moment.TOOL_CHOSEN, Moment.LEFT_TO_SCROLL -> HapticFeedbackConstants.CLOCK_TICK
        Moment.UNDONE -> HapticFeedbackConstants.VIRTUAL_KEY
        Moment.SIMILAR_UPVOTED -> HapticFeedbackConstants.CONTEXT_CLICK
    }

    /** A pin drops: a tap in pin mode, or moving it with the sheet lowered. */
    fun pinDropped(v: View?) = fire(v, Moment.PIN_DROPPED)

    /** A drag starts on a pin or on the pintiv pin. */
    fun dragStarted(v: View?) = fire(v, Moment.DRAG_STARTED)

    /** The pintiv pin snaps to its side on release. */
    fun snapped(v: View?) = fire(v, Moment.SNAPPED)

    /** The pintiv pin lands after its flight. */
    fun landed(v: View?) = fire(v, Moment.LANDED)

    /** pinHere's spread settles and pin mode is ready. */
    fun spreadSettled(v: View?) = fire(v, Moment.SPREAD_SETTLED)

    /** ‹ › steps to another pin, or an edge marker is tapped. */
    fun tick(v: View?) = fire(v, Moment.STEPPED)

    /** Feedback sent. */
    fun sent(v: View?) = fire(v, Moment.SENT)

    /** Sending failed. */
    fun failed(v: View?) = fire(v, Moment.FAILED)

    /** A drawing tool is chosen (not a color). */
    fun toolChosen(v: View?) = fire(v, Moment.TOOL_CHOSEN)

    /** Undo in the drawing tools. */
    fun undone(v: View?) = fire(v, Moment.UNDONE)

    /** A similar item is upvoted. */
    fun similarUpvoted(v: View?) = fire(v, Moment.SIMILAR_UPVOTED)

    /** Pin mode hands the screen back to scroll (drag to scroll). */
    fun leftToScroll(v: View?) = fire(v, Moment.LEFT_TO_SCROLL)

    /** Performs [m] on [target] (a view), unless the app turned haptics off. Never throws. */
    fun fire(target: Any?, m: Moment) {
        if (!enabled || target == null) return
        try {
            performer(target, constant(m, sdkInt()))
        } catch (_: Throwable) {
        }
    }

    // API 30's constants, as numbers: the library compiles against API 36, but they're named here so a JVM test can
    // check each moment's value without the framework.
    const val GESTURE_START: Int = 12
    const val GESTURE_END: Int = 13
    const val CONFIRM: Int = 16
    const val REJECT: Int = 17
}
