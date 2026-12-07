@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback

import android.os.Looper
import dev.pintiv.feedback.core.PintivDebugApi
import dev.pintiv.feedback.ui.FeedbackFlow
import dev.pintiv.feedback.ui.FlowStats
import dev.pintiv.feedback.ui.OverlayMode
import dev.pintiv.feedback.ui.SendState
import dev.pintiv.feedback.ui.SignInView
import dev.pintiv.feedback.ui.Stage

/** Debug only: a pin's position, 0 to 1 across and down the masked screenshot, rounded to four decimals. */
@PintivDebugApi
public class PintivPin internal constructor(public val x: Double, public val y: Double) {
    override fun toString(): String = "PintivPin($x, $y)"
}

/**
 * Debug only: the overlay's state and measurements, for pintiv's samples and instrumented tests. Read it on the
 * main thread.
 */
@PintivDebugApi
public object PintivDebug {
    /** Whether the feedback overlay is open (capturing, or shown). */
    @JvmStatic
    public val isOpen: Boolean get() = onMain { FeedbackFlow.isOpen } ?: false

    /** "capturing", "screenshot" or "textOnly", or null when closed. */
    @JvmStatic
    public val mode: String? get() = onMain {
        val s = FeedbackFlow.session ?: return@onMain null
        when (s.mode) {
            null -> "capturing"
            OverlayMode.SCREENSHOT -> "screenshot"
            OverlayMode.TEXT_ONLY -> "textOnly"
        }
    }

    /** Whether the overlay is shown and has drawn its first frame (it takes touches from then on). */
    @JvmStatic
    public val isOverlayVisible: Boolean get() = onMain {
        val s = FeedbackFlow.session
        s != null && s.measured && s.dialog?.isShowing == true
    } ?: false

    /**
     * Whether the overlay is shown and its window has input focus: a key event (the back key) goes to it from then on.
     * Tests wait for it before sending one, since the window is drawn before it gets focus, and another window (a
     * system dialog) can hold focus over it.
     */
    @JvmStatic
    public val overlayHasWindowFocus: Boolean get() = onMain {
        val d = FeedbackFlow.session?.dialog
        d != null && d.isShowing && d.root.hasWindowFocus()
    } ?: false

    /** The pin, or null. */
    @JvmStatic
    public val pin: PintivPin? get() = onMain { FeedbackFlow.session?.pins?.normalized()?.let { PintivPin(it.x, it.y) } }

    /** The pin's tip on screen, in pixels ([x, y]), or null. */
    @JvmStatic
    public fun pinTipOnScreen(): IntArray? = onMain { FeedbackFlow.session?.dialog?.root?.pinTipOnScreen() }

    /** Whether the floating button's window is attached. */
    @JvmStatic
    public val isFloatingButtonShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.FloatingButton.isShowing } ?: false

    /** Milliseconds from the last [Pintiv.open] to the overlay's first frame; -1 before any. */
    @JvmStatic
    public val lastOpenToVisibleMillis: Long get() = FlowStats.lastOpenToVisibleMillis

    /**
     * The flow's screen: "placing", "pinned", "composer", "review", "signIn", "signInCode" or "success"; null when
     * closed or capturing.
     */
    @JvmStatic
    public val stage: String? get() = onMain {
        val s = FeedbackFlow.session ?: return@onMain null
        if (s.mode == null) return@onMain null
        when (s.stage) {
            Stage.PLACING -> "placing"
            Stage.PINNED -> "pinned"
            Stage.COMPOSING -> "composer"
            Stage.REVIEW -> "review"
            Stage.SIGN_IN -> if (s.signInStep == SignInView.Step.CODE) "signInCode" else "signIn"
            Stage.SUCCESS -> "success"
        }
    }

    /** The send's state: "idle", "sending", "stillSending", "sent" or "failed"; null when closed. */
    @JvmStatic
    public val sendState: String? get() = onMain {
        when (FeedbackFlow.session?.send?.state ?: return@onMain null) {
            SendState.IDLE -> "idle"
            SendState.SENDING -> "sending"
            SendState.STILL_SENDING -> "stillSending"
            SendState.SENT -> "sent"
            SendState.FAILED -> "failed"
        }
    }

    /** Whether a closed draft is kept (and would be restored by the next open). */
    @JvmStatic
    public val hasKeptDraft: Boolean get() = onMain { FeedbackFlow.drafts.peek(FeedbackFlow.scope) != null } ?: false

    /** The open draft's comment length, the person's mask count and whether it has a screenshot; null when closed. */
    @JvmStatic
    public val draftSummary: IntArray? get() = onMain {
        val d = FeedbackFlow.session?.draft ?: return@onMain null
        intArrayOf(d.comment.length, d.customerMasks.size, if (d.hasScreenshot) 1 else 0)
    }

    /**
     * The on-screen center ([x, y], pixels) of one of the overlay's controls when it's shown, else null: "cancel",
     * "noScreenshot", "comment", "thumbnail", "send", "tryAgain", "close", "chipIdea", "chipProblem", "updates",
     * "reviewImage", "reviewDone", "hideArea", "removeScreenshot", "signInField", "signInPrimary", "notNow", "google"; the
     * chooser's "chooserOption0" to "chooserOption3" and "chooserClose" ("chooserCancel" too); the pick-a-screen pin's "pickPin" and "pickClose".
     */
    @JvmStatic
    public fun controlCenterOnScreen(name: String): IntArray? = onMain {
        dev.pintiv.feedback.ui.EntryFlow.controlCenterOnScreen(name) ?: FeedbackFlow.session?.dialog?.root?.controlCenterOnScreen(name)
    }

    /** Whether a closed feedback overlay is still on screen, waiting for the app to settle before it goes. */
    @JvmStatic
    public val isOverlayExiting: Boolean get() = onMain { FeedbackFlow.exiting > 0 } ?: false

    /** Whether the pin's magnifier shows (while the pin is dragged). */
    @JvmStatic
    public val isMagnifierShowing: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isMagnifierShowing } ?: false

    /** The magnifier's center on screen ([x, y], pixels) while it shows, else null. */
    @JvmStatic
    public fun magnifierCenterOnScreen(): IntArray? = onMain { FeedbackFlow.session?.dialog?.root?.magnifierCenterOnScreen() }

    /** Whether feedback mode's top controls are faded out (a finger is down on the screenshot). */
    @JvmStatic
    public val controlsFaded: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.controlsFaded } ?: false

    /** Whether the feedback chooser's sheet is showing. */
    @JvmStatic
    public val isChooserShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isChooserShowing } ?: false

    /** Whether the pick-a-screen pin is waiting for a tap (its window may be detached between activities). */
    @JvmStatic
    public val isPickScreenActive: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isPickActive } ?: false

    /** Whether the pick-a-screen pin's window is attached to the resumed activity. */
    @JvmStatic
    public val isPickScreenShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.isShowing } ?: false

    /** Replaces the network with [fake], or, with null, goes back to the SDK's own (`feedback-net`). Main thread. */
    @JvmStatic
    public fun useFakeNetwork(fake: PintivFakeNetwork?) {
        onMain {
            if (fake != null) {
                fake.install()
            } else {
                FeedbackFlow.sender = dev.pintiv.feedback.ui.NetworkSender
                FeedbackFlow.signInClient = dev.pintiv.feedback.ui.NetworkSignIn
                dev.pintiv.feedback.ui.EntryFlow.entryOverride = null
                dev.pintiv.feedback.ui.EntryFlow.displayOverride = null
            }
        }
    }

    /** Drops a kept draft. Main thread. */
    @JvmStatic
    public fun clearKeptDraft() {
        onMain { FeedbackFlow.drafts.clear() }
    }

    /** Whether the last screenshot's bitmap has been recycled. */
    @JvmStatic
    public val lastScreenshotRecycled: Boolean get() = FlowStats.lastScreenshotRecycled

    private inline fun <T> onMain(block: () -> T): T? =
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                block()
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
}
