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

    /**
     * The person the app identified is covered for update emails by its identity (the config's `updates`): where they
     * go. Null: pintiv's own sign-in, as before. Read when feedback opens and on each tap of Updates. The person's own:
     * memory only, never logged.
     */
    var appUpdatesEmail: String? = null

    /** The Updates popover ("Updates go to …") shows above the dock. */
    var updatesPopover: Boolean = false

    /** The app's name, for the popover ("From your … account"); read off the main thread when feedback opens. */
    @Volatile
    var appName: String? = null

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

    /** Offline: updates the note above Send when the network changes (removed when the flow closes). */
    var connectivityListener: (() -> Unit)? = null

    /**
     * The decoded masked screenshot: shown full screen in screenshot mode, and in the composer's thumbnail and review.
     * Recycled when the flow closes or the screenshot is dropped.
     */
    var bitmap: Bitmap? = null
    var pins: PinState? = null

    /** The activity window's box on screen when it was captured, and the screen's orientation then. */
    var canvasOnScreen: Box? = null
    var captureFacts: CaptureFacts? = null

    /** The Screenshot privacy level this open's capture used (`standard`, `secure_fields_only` or `none`). */
    var screenshotHiding: String = "standard"
    var captureOrientation: Int = 0

    /** Zoom and pan relative to the resting position, restored after a recreation. */
    var relative: OverlayGeometry.Relative = OverlayGeometry.Relative.NONE
    var sheetUp: Boolean = false

    var dialog: OverlayDialog? = null

    /** The app's version name (read off the main thread at open), for the pins' version filter. */
    @Volatile
    var appVersion: String? = null

    /** Pins on for this pin mode, decided once at open (config, level and any `feature_off`). */
    var pinsSetup: PinsSetup? = null

    /** App Review in pin mode, decided once per open; null: off. */
    var reviewSetup: ReviewSetup? = null

    /** The switchable features (drawing, similar, the footer), decided once at open. */
    var features: FeaturesSetup = FeaturesSetup.NONE

    /** Sample feedback for this pin mode (a sandbox key, the config's `sandboxSamples`), decided once at open; null: none. */
    var samples: SandboxSamplesSetup? = null

    /**
     * Sample feedback showed in this pin mode and nothing has taken the screen since (pins): it shows again after the
     * overlay is rebuilt (a configuration change), even beside the person's own sent pin.
     */
    var samplesShowing: Boolean = false

    /** `sandboxSamplesShown` was counted in this pin mode (once, when they first show). */
    var samplesShownCounted: Boolean = false

    /** The app's tab bar's top on the screen (pixels) when pin mode opened, for Sample feedback's label; null: none. */
    var navBarTopOnScreen: Float? = null

    /** The drawing tools' marks and choices (kept across a recreation). */
    val drawing: DrawingModel = DrawingModel()

    /** Whether the drawing tools are open. */
    var toolboxOpen: Boolean = false

    /** Similar feedback's debounce, while the comment sheet can show it. */
    var similar: SimilarController? = null

    /** A similar item's upvote is on its way: Send and the other upvotes wait for its answer. */
    var upvoting: Boolean = false

    /** The flow ends with an upvote instead of a send ("Upvoted. Thanks!"). */
    var upvotedInstead: Boolean = false

    /** "Sounds like…"'s Upvote instead, and the comment it holds for Undo; made at the first Upvote. */
    var upvoteInstead: UpvoteInstead? = null

    /** Another person was identified (or nobody any more) while this flow was open: its comment is never kept. */
    var personChanged: Boolean = false
    /** How feedback was opened: `open`, `point_out`, `pin_here` or `placement`. */
    var entry: OpenEntry = OpenEntry.OPEN

    /**
     * pinHere's flow: pin mode spreads from [spreadFrom] (or the middle): `pinHere()`, and a Send feedback
     * button whose dashboard setting is "the screen they're on" without Ask first (the floating button and shake too).
     */
    var spread: Boolean = false

    /** `pinHere(from)`: the app's button on screen; pin mode spreads from it and the prompt points at it. */
    var spreadFrom: android.graphics.Rect? = null

    /** The comments sent in this pin-mode session (their pins stay on the frozen screen; Undo), newest last. */
    val sent: MutableList<SentComment> = ArrayList()

    /** The comment held behind the Sent toast (Undo puts it back); null once it's released. */
    var held: SentComment? = null

    /** Whether the comment was empty at its last change (the screen's taps move the pin while it is). */
    var commentWasBlank: Boolean = true

    /** The drawing tools were opened from the comment field's Draw (with a pin down); Done goes back to the field. */
    var drawingFromDock: Boolean = false

    /** The person removed the screenshot (`commentSent`'s `screenshot`: removed, not none). */
    var screenshotRemovedByPerson: Boolean = false

    /** Hides the Sent toast when its time is up. */
    var toastHide: Runnable? = null

    /**
     * The comment sheet was closed with × or its grabber: the pin lifted and waits to drop again,
     * with the draft kept; how, for `pinRedropped`. Null otherwise (cleared when pin mode moves on from placing).
     */
    var redrop: RedropVia? = null

    /**
     * "Discard your comment?" asks now: the comment sheet was swiped down (or Back) with something in the comment. The
     * sheet and the keyboard are down, the pin stays where it was, and nothing else responds until it's answered.
     */
    var discardPrompt: Boolean = false

    /** The next show is a fresh config's rebuild with the keyboard down: the comment field doesn't take focus. */
    var rebuildKeepsKeyboardDown: Boolean = false

    /** The comment sheet is lowered to a bar so the pin can move. */
    var lowered: Boolean = false

    /** The pin moved while the sheet was lowered (`pinMovedBeforeSend`, once per lowering). */
    var movedWhileLowered: Boolean = false

    /**
     * The view tree's identities and frames when the screen was captured: pins are anchored and placed against
     * the layout the frozen screenshot shows. Dropped with the session.
     */
    var anchors: dev.pintiv.feedback.core.AnchorSnapshot? = null

    /** On a dialog or bottom sheet with no name of its own: the screen's key under it (see `FeedbackFlow.open`). */
    var sharedScreen: String? = null

    /** Which frozen screen pin mode shows: 0 when it opened, one more each time it froze again after a scroll. */
    var frame: Int = 0

    /** pinHere's spread has run (it runs once, when the frozen screen first shows). */
    var spreadDone: Boolean = false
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

/** The flow's screens, from placing a pin to sent. */
internal enum class Stage {
    /** The frozen screenshot, waiting for a pin. */
    PLACING,

    /** A pin, and the compact comment sheet. */
    PINNED,

    /** The full composer; sending and failure show inside it. */
    COMPOSING,

    /** Screenshot review. */
    REVIEW,

    /** Sign-in for updates. */
    SIGN_IN,

    /** Sent. */
    SUCCESS,
}

/** Figures the debug API reads. Main thread. */
internal object FlowStats {
    @Volatile
    var lastOpenToVisibleMillis: Long = -1

    @Volatile
    var lastScreenshotRecycled: Boolean = false
}
