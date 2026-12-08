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
        dev.pintiv.feedback.ui.EntryFlow.controlCenterOnScreen(name) ?: dev.pintiv.feedback.ui.Triggers.controlCenterOnScreen(name)
            ?: FeedbackFlow.session?.dialog?.root?.controlCenterOnScreen(name)
    }

    /** Whether the drawing tools are open (frame 1b). */
    @JvmStatic
    public val isToolboxOpen: Boolean get() = onMain { FeedbackFlow.session?.toolboxOpen } ?: false

    /** The drawing's marks so far (hidden areas included). */
    @JvmStatic
    public val drawnMarks: Int get() = onMain { FeedbackFlow.session?.drawing?.marks?.size } ?: 0

    /** The similar items the comment sheet shows. */
    @JvmStatic
    public val similarShown: Int get() = onMain { FeedbackFlow.session?.similar?.items?.size } ?: 0

    /** Whether My feedback's sheet shows. */
    @JvmStatic
    public val isMyFeedbackShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isMyFeedbackShowing } ?: false

    /** Whether the screenshot prompt's banner shows. */
    @JvmStatic
    public val isScreenshotPromptShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.Triggers.isBannerShowing } ?: false

    /** Shows the screenshot prompt as after a system screenshot (Android 14+ delivers the real one). */
    @JvmStatic
    public fun simulateScreenshot() {
        onMain {
            val a = dev.pintiv.feedback.ui.EntryFlow.host?.resumedActivity() ?: return@onMain
            dev.pintiv.feedback.ui.Triggers.onScreenCaptured(a)
        }
    }

    /** Scrolls the comment sheet to its end (the PR's evidence: Send and the footer in view). */
    @JvmStatic
    public fun scrollSheetToEnd() {
        onMain { FeedbackFlow.session?.dialog?.root?.scrollSheetToEnd() }
    }

    /** The chooser's My feedback pill text ("1 reply"), or null when it's hidden or there's no chooser. */
    @JvmStatic
    public val myFeedbackPill: String? get() = onMain { dev.pintiv.feedback.ui.EntryFlow.myFeedbackPillText() }

    /** Whether the screenshot prompt's callback is registered for the resumed activity (Android 14+). */
    @JvmStatic
    public val isScreenshotPromptRegistered: Boolean get() = onMain {
        dev.pintiv.feedback.ui.EntryFlow.host?.resumedActivity()?.let { dev.pintiv.feedback.ui.Triggers.isPromptRegistered(it) }
    } ?: false

    /** The "Go to the screen" pin's hint text while it shows, else null. */
    @JvmStatic
    public val pickHintText: String? get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.hintText() }

    /** Whether the accelerometer listener for shake is registered. */
    @JvmStatic
    public val isListeningForShake: Boolean get() = onMain { dev.pintiv.feedback.ui.Triggers.isListeningForShake } ?: false

    /** A shake, as the detector would report it. */
    @JvmStatic
    public fun simulateShake() {
        onMain { dev.pintiv.feedback.ui.Triggers.onShake() }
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

    /**
     * Goes back to the SDK's own network (`feedback-net`) after a debug fake. Main thread. The fake itself,
     * `PintivFakeNetwork` and `useFakeNetwork`, is in the library's debug build only: never in what apps get.
     */
    @JvmStatic
    public fun useRealNetwork() {
        onMain {
            FeedbackFlow.sender = dev.pintiv.feedback.ui.NetworkSender
            FeedbackFlow.signInClient = dev.pintiv.feedback.ui.NetworkSignIn
            dev.pintiv.feedback.ui.EntryFlow.entryOverride = null
            dev.pintiv.feedback.ui.EntryFlow.displayOverride = null
            dev.pintiv.feedback.ui.PinsEnvironment.override = null
            dev.pintiv.feedback.ui.FeaturesEnvironment.override = null
            dev.pintiv.feedback.ui.FeaturesEnvironment.clientOverride = null
            dev.pintiv.feedback.ui.FeaturesEnvironment.upvoteClient = null
            dev.pintiv.feedback.ui.TourOverrides.readConfig = null
            dev.pintiv.feedback.ui.TourOverrides.fetchConfig = null
        }
    }

    // --- The intro tour ---

    /**
     * Debuggable apps only (the samples' device tests and screenshots): replaces the tour's saved state. [visits]: the
     * visits counted so far (the next counted one is `visits + 1`); [seenAll]: every tip seen (the older suites start so,
     * they predate the tour); [text] and [shake]: a config kept from an earlier open for this project, with
     * `whereToFindText` and shake on (null: none kept). T1b's fetch may run again in this process. Main thread.
     */
    @JvmStatic
    @JvmOverloads
    public fun setTourState(visits: Int, seenAll: Boolean = false, text: String? = null, shake: Boolean = false) {
        onMain {
            if (!dev.pintiv.feedback.ui.UiLog.isDebuggable) return@onMain
            val t = dev.pintiv.feedback.ui.Tour
            val scope = t.environment?.currentScope()
            val kept = text?.let {
                dev.pintiv.feedback.ui.KeptTourConfig(scope, settings = dev.pintiv.feedback.ui.TourSettings(whereToFindText = it), fetchedAtMillis = System.currentTimeMillis())
            }
            t.replaceStateForDebug(
                dev.pintiv.feedback.ui.TourState(
                    visits = visits.coerceIn(0, dev.pintiv.feedback.ui.TourRules.MAX_VISITS),
                    seen = if (seenAll) dev.pintiv.feedback.ui.TourTip.entries.toSet() else emptySet(),
                    config = kept,
                    shakeOn = shake && kept != null,
                ),
                allowFetchAgain = true,
            )
        }
    }

    /**
     * Debuggable apps only: whether `Pintiv.reset()` starts the tour over with every tip seen (the suites from before the
     * tour expect pin mode's own hint). Off by default.
     */
    @JvmStatic
    public fun setTourSeenOnReset(seen: Boolean) {
        onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) dev.pintiv.feedback.ui.Tour.debugSeenOnReset = seen }
    }

    /** Debuggable apps only: a new visit, as a return to the foreground after 30 minutes would count it. Main thread. */
    @JvmStatic
    public fun simulateTourVisit() {
        onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) dev.pintiv.feedback.ui.Tour.simulateNewVisitForDebug() }
    }

    /** The visits the tour counted on this install (-1 before its state is read). */
    @JvmStatic
    public val tourVisits: Int get() = onMain { dev.pintiv.feedback.ui.Tour.state?.visits } ?: -1

    /** The tips the tour has shown on this install (their `tip` names), sorted. */
    @JvmStatic
    public val tourSeen: List<String> get() = onMain { dev.pintiv.feedback.ui.Tour.state?.seen?.map { it.wire }?.sorted() } ?: emptyList()

    /** Whether T1b's config fetch started in this process. */
    @JvmStatic
    public val tourConfigFetchStarted: Boolean get() = onMain { dev.pintiv.feedback.ui.Tour.configFetchStarted } ?: false

    private val tourPresenter: dev.pintiv.feedback.ui.TourWindowPresenter?
        get() = dev.pintiv.feedback.ui.Tour.presenterProvider() as? dev.pintiv.feedback.ui.TourWindowPresenter

    private fun tourBubble(): dev.pintiv.feedback.ui.TourBubbleView? {
        val root = FeedbackFlow.session?.dialog?.root
        return root?.tapTip?.takeIf { it.isShown } ?: root?.adjustTip?.takeIf { it.isShown }
            ?: dev.pintiv.feedback.ui.PickScreenPin.tourTip?.takeIf { it.isShown }
            ?: tourPresenter?.bubbleView?.takeIf { dev.pintiv.feedback.ui.Tour.showingTip != null && it.isAttachedToWindow }
    }

    /** The tour tip on show (`where_to_find`, `where_to_find_text`, `tap`, `adjust` or `after_send`), or null. */
    @JvmStatic
    public val tourTipShowing: String? get() = onMain { tourBubble()?.tip?.wire }

    /** The tip's words on show (both lines, joined by a space), or null. */
    @JvmStatic
    public val tourTipText: String? get() = onMain { tourBubble()?.fullText }

    /** The tip's dots (0 for T1 and T1b, 3 for T2 to T4). */
    @JvmStatic
    public val tourTipDots: Int get() = onMain { tourBubble()?.dots?.size } ?: 0

    /** What TalkBack reads for the tip's text (its words and "Tip N of 3"), or null. */
    @JvmStatic
    public val tourTipDescription: String? get() = onMain {
        val b = tourBubble() ?: return@onMain null
        (b.getChildAt(0)?.contentDescription)?.toString()
    }

    /** The tip's bubble on screen (`[left, top, right, bottom]`, its pointer included), or null. */
    @JvmStatic
    public fun tourTipBounds(): IntArray? = onMain {
        val b = tourBubble() ?: return@onMain null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        intArrayOf(loc[0], loc[1], loc[0] + b.width, loc[1] + b.height)
    }

    /** The tip's button ("Got it" or "Skip tips") on screen, its center, or null. */
    @JvmStatic
    public fun tourTipButtonCenter(): IntArray? = onMain {
        val v = tourBubble()?.button ?: return@onMain null
        if (!v.isShown || v.width == 0) return@onMain null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /** Taps the tip's button (as a click). True when there was one. Main thread. */
    @JvmStatic
    public fun tapTourTipButton(): Boolean = onMain { tourBubble()?.button?.performClick() } ?: false

    /** The tour's anchor on screen (`[left, top, right, bottom]`) while it's at least half visible, else null. */
    @JvmStatic
    public fun tourAnchorBounds(): IntArray? = onMain {
        val s = dev.pintiv.feedback.ui.Tour.currentAnchor?.spotlightIfVisible() ?: return@onMain null
        intArrayOf(Math.round(s.left), Math.round(s.top), Math.round(s.right), Math.round(s.bottom))
    }

    /** Whether T1's scrim (the app dimmed around the anchor) shows. */
    @JvmStatic
    public val isTourScrimShowing: Boolean get() = onMain { tourPresenter?.isScrimShowing } ?: false

    // --- Anchors and the pintiv pin ---

    /** The pins counted in the edge markers now: [above, below]. */
    @JvmStatic
    public fun pinsOffScreen(): IntArray = onMain { pins?.let { intArrayOf(it.lastAbove, it.lastBelow) } } ?: intArrayOf(0, 0)

    /** How long the last anchor capture took on the main thread, in microseconds (the 5 ms budget). */
    @JvmStatic
    public val lastAnchorCaptureMicros: Long get() = dev.pintiv.feedback.core.AnchorCapture.lastCaptureMicros

    /** How long the last view-tree snapshot (taken with the capture) took on the main thread, in microseconds. */
    @JvmStatic
    public val lastAnchorSnapshotMicros: Long get() = dev.pintiv.feedback.core.AnchorCapture.lastSnapshotMicros

    /** The draft's anchor (`meta.anchor`) as JSON, or null. */
    @JvmStatic
    public val draftAnchorJson: String? get() = onMain { FeedbackFlow.session?.draft?.anchorJson }

    /** Whether the comment sheet is lowered to its bar. */
    @JvmStatic
    public val isComposerLowered: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isLowered } ?: false

    /** Whether "Discard this feedback?" shows. */
    @JvmStatic
    public val isDiscardAsking: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isDiscardAsking } ?: false

    /** The pintiv pin's side ("left" or "right") while "Go to the screen" shows, else null. */
    @JvmStatic
    public val pickPinSide: String? get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.currentSpot?.side?.wire }

    /** Whether the pintiv pin is flying in now. */
    @JvmStatic
    public val isPickPinFlying: Boolean get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.isFlying } ?: false

    /** Whether the pintiv pin's × shows now. */
    @JvmStatic
    public val isPickCloseShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.isCloseShowing } ?: false

    /** Moves the pintiv pin to "left" or "right", as TalkBack's actions do. */
    @JvmStatic
    public fun movePickPin(side: String): Boolean = onMain {
        dev.pintiv.feedback.ui.PickScreenPin.moveTo(if (side == "left") dev.pintiv.feedback.ui.PickPinSide.LEFT else dev.pintiv.feedback.ui.PickPinSide.RIGHT)
    } ?: false

    /** Lowers the comment sheet, as TalkBack's "Lower" does. */
    @JvmStatic
    public fun lowerComposer(): Boolean = onMain {
        val s = FeedbackFlow.session ?: return@onMain false
        FeedbackFlow.lowerForDebug(s)
        true
    } ?: false

    // --- Pins ---

    private val pins: dev.pintiv.feedback.ui.PinsLayer? get() = FeedbackFlow.session?.dialog?.root?.pinsLayer

    /** The pins shown in pin mode now (0 with pins off or none). */
    @JvmStatic
    public val pinsShown: Int get() = onMain { pins?.pinCount } ?: 0

    /** Whether pin mode has pins on now (the filter button is in the strip). */
    @JvmStatic
    public val pinsOn: Boolean get() = onMain { pins != null } ?: false

    @JvmStatic
    public val isPinThreadOpen: Boolean get() = onMain { pins?.isThreadOpen } ?: false

    /** Whether the open thread shows the reply's failure state. */
    @JvmStatic
    public val isPinReplyFailed: Boolean get() = onMain { pins?.isReplyFailed } ?: false

    @JvmStatic
    public val isPinFiltersOpen: Boolean get() = onMain { pins?.isFiltersOpen } ?: false

    /** The filter button's badge count. */
    @JvmStatic
    public val pinFiltersBadge: Int get() = onMain { pins?.filterButton?.badgeCount } ?: 0

    /** The stepper's text ("2 of 5"). */
    @JvmStatic
    public val pinStepperText: String? get() = onMain { pins?.stepper?.text }

    /** Types [text] into the open thread's "Add to this…" field. */
    @JvmStatic
    public fun typePinReply(text: String): Boolean = onMain { pins?.typeReply(text) } ?: false

    /** Whether "Go to the screen"'s hint shows now. */
    @JvmStatic
    public val isPickHintShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isPickHintShowing } ?: false

    /**
     * The strip's controls and the cutout, in the overlay's pixels: `[left, top, right, bottom]` for "cancel", "filter"
     * and each "cutout<i>"; for the device test that fails when a strip control sits below the cutout.
     */
    @JvmStatic
    public fun stripRects(): Map<String, FloatArray> = onMain {
        val root = FeedbackFlow.session?.dialog?.root ?: return@onMain emptyMap<String, FloatArray>()
        val out = LinkedHashMap<String, FloatArray>()
        root.lastStrip?.let { p ->
            out["cancel"] = floatArrayOf(p.cancel.left, p.cancel.top, p.cancel.right, p.cancel.bottom)
            p.filter?.let { out["filter"] = floatArrayOf(it.left, it.top, it.right, it.bottom) }
        }
        root.cutoutBoxes.forEachIndexed { i, b -> out["cutout$i"] = floatArrayOf(b.left, b.top, b.right, b.bottom) }
        out
    } ?: emptyMap()

    /** The border's corner radii (top left, top right, bottom right, bottom left), in pixels. */
    @JvmStatic
    public val borderCornerRadii: FloatArray? get() = onMain { FeedbackFlow.session?.dialog?.root?.borderCornerRadii }

    /** The comment sheet's heading on screen (`[left, top, right, bottom]`), or null when it isn't shown. */
    @JvmStatic
    public fun sheetHeadingOnScreen(): IntArray? = onMain { FeedbackFlow.session?.dialog?.root?.sheetHeadingOnScreen() }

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
