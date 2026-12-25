@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui


import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import dev.pintiv.feedback.ui.R

/**
 * The overlay's content. Screenshot mode: the frozen screenshot with Cancel (and, with pins on, the filter button and the
 * pins) and the hint pill, the pin and the compact comment sheet, then the composer, review, sign-in,
 * sending, success and failure in the bottom sheet. Text-only mode: a scrim over the app with the same
 * sheet, without the screenshot.
 */
@SuppressLint("ViewConstructor")
internal class OverlayRootView(
    context: Context,
    private val session: Session,
    private val theme: PintivTheme,
    private val callbacks: Callbacks,
    /** The frozen screen's theme (the pin, the border, the tint, the controls over it): the app's, in both modes. */
    private val screenTheme: PintivTheme = theme,
    /** Whether the app showed the status bar when feedback opened: when it hid the bar itself, pintiv leaves it be. */
    private val hostShowsStatusBar: Boolean = true,
) : FrameLayout(context), ScreenshotView.Listener {
    interface Callbacks : ComposerView.Callbacks, DockView.Callbacks, ReviewView.Callbacks, SignInView.Callbacks {
        fun onCancel()

        /** The Sent toast's Undo and its ✕. */
        fun onUndo() = Unit
        fun onToastDismissed() = Unit

        /** The screenshot confirm's answer. */
        fun onScreenshotChoice(choice: ScreenshotChoice) = Unit

        /** The drawing tools folded (Done). */
        fun onToolboxClosed() = Unit

        /** Your initial for your pins (identified), or null for a person icon. */
        fun yourInitial(): String? = null

        /** "Discard your comment?" answered: Keep it ([keep]) or Discard. */
        fun onDiscardCommentAnswered(keep: Boolean) = Unit

        /** The round Cancel button, on every screen of the flow but review. */
        fun onCancelButton()
        fun onPinPlaced()
        fun onPinRemoved()

        /** The sheet's handle was dragged down (or TalkBack's "Lower"): the sheet lowers to a bar. */
        fun onLower()

        /** "Continue", a tap on the bar, a drag up or TalkBack's "Expand": the full sheet comes back. */
        fun onRestore()

        /** The pin moved while the sheet was lowered. */
        fun onPinMovedWhileLowered()

        /** The pin was dragged somewhere else with the dock up, or TalkBack's "Move pin" moved it. */
        fun onPinNudged() = Unit
        fun onCollapse()
        fun onFirstDraw()
        fun signInMethods(): List<SignInMethod>

        /** How the dock's Updates chip shows (pintiv's sign-in, or the app's identity covering the person). */
        fun updatesChip(): UpdatesChip

        /** The Updates popover's two lines ("Updates go to …", "From your … account. Tap to turn off."), or null. */
        fun updatesPopoverText(): Pair<String, String>? = null

        /** A tap on the Updates popover: updates off for this feedback. */
        fun onUpdatesPopoverTapped() = Unit

        /** A touch outside the Updates popover and its chip: the popover closes, nothing changes. */
        fun onUpdatesPopoverDismissed() = Unit

        /** Pins on for this pin mode (config and level), with its client; null: pins-off pin mode. */
        fun pinsSetup(): PinsSetup?

        /** App Review in pin mode (a tester build with it on), with its client; null: none. */
        fun reviewSetup(): ReviewSetup? = null

        /** The screen's name (`setScreen`), for the pins' query. */
        fun pinsScreen(): String?

        /** On a dialog or bottom sheet with no name of its own, the screen's key under it (its older pins); else null. */
        fun pinsSharedScreen(): String? = null

        /** A snapshot of the activity's own window under the sheet on show (main thread), or null. */
        fun anchorsUnderSheet(): dev.pintiv.feedback.core.AnchorSnapshot? = null

        /** The app's version, when known. */
        fun runningVersion(): String?

        /** A pins event with its properties (counts only). */
        fun emit(event: dev.pintiv.feedback.PintivEvent, properties: dev.pintiv.feedback.PintivEventProperties)

        /** Whether the comment field's Draw opens the drawing tools (`features.drawing`). */
        fun drawingOn(): Boolean = false

        /** The drawing tools' Done: the tools close and the comment field comes back with the keyboard. */
        fun onDrawingNext() = Unit

        /** Drag to scroll: pin mode hands the screen back to the app. True when it did. */
        /** The app began scrolling under pin mode (a drag, TalkBack's scroll, or pintiv's own: the stepper, a marker). */
        fun onScrollStarted() = Unit

        /** A scroll of the person's ended: counted (`pinModeScrolled`), [axis] the way it mostly went (`x` or `y`). */
        fun onScrollCounted(axis: String) = Unit

        /** The scroll settled: the screen freezes again ([frozenAgain] follows). */
        fun onScrollSettled() = Unit
    }

    private var screenshot: ScreenshotView? = null

    /** The drawing tools, with `features.drawing` on; null otherwise. */
    var drawingLayer: DrawingLayer? = null
        private set
    private var pinProxy: PinAccessibilityView? = null
    private var catcher: View? = null
    private var nudge: PinNudge? = null
    private var borderView: BorderView? = null
    private val cancel = CancelButton(context, screenTheme) { safely("cancel") { callbacks.onCancelButton() } }
    private var pill: TextView? = null

    /** The pill while the pin waits to drop again after × or the grabber, near the bottom. */
    private var redropPill: TextView? = null

    /**
     * Whether the comment sheet's buttons sit above the keyboard (or the navigation bar) now, laid out: null when the
     * sheet doesn't show (debug API and device tests).
     */
    fun sheetButtonsAboveKeyboard(): Boolean? {
        if (dock.visibility != VISIBLE || !dock.isShown || height <= 0) return null
        val at = IntArray(2)
        val me = IntArray(2)
        dock.send.getLocationInWindow(at)
        getLocationInWindow(me)
        val sendBottom = at[1] - me[1] + dock.send.height
        return sendBottom <= height - maxOf(safe.bottom, safe.ime) && at[1] - me[1] >= 0
    }

    /**
     * The strip's round × steps aside while the comment sheet reaches over it (landscape with the keyboard up): it would
     * sit on the field's top left. Back still cancels, and it comes back once the sheet goes down.
     */
    private fun updateCancelUnderSheet() {
        if (!FlowRules.cancelVisible(session.stage)) return
        val covered = CommentSheetLook.coversStrip(
            sheetShown = dock.visibility == VISIBLE && dock.height > 0, sheetTop = dock.top, stripBottom = cancel.bottom.takeIf { cancel.height > 0 },
        )
        val want = if (covered) INVISIBLE else VISIBLE
        if (cancel.visibility != want) cancel.visibility = want
        // The pins' filter button too, while the pins show it.
        stripFilter?.let { f -> if (f.visibility != GONE && f.visibility != want) f.visibility = want }
    }

    /** Whether the strip's round × is hidden under the comment sheet now (debug API). */
    val isCancelUnderSheet: Boolean get() = cancel.visibility == INVISIBLE && dock.visibility == VISIBLE

    /** [redropPill], for the debug API. */
    val redropPillView: TextView? get() = redropPill
    private val sheet = SheetView(context, theme)
    private val composer = ComposerView(context, theme, callbacks)

    /** The dock on the keyboard (no comment sheet), and the Sent toast, the sent pins, the confirm. */
    val dock = DockView(context, theme, callbacks, onPoweredBy = { callbacks.onPoweredBy() }, onSimilarUpvote = { callbacks.onSimilarUpvote(it) })
    private var toast: SentToastView? = null
    private var sentMarkers: SentMarkersView? = null

    /** The sent pins' tap targets: one per pin that opens, over its marker, while placing. */
    private val sentTargets = ArrayList<SentPinTarget>()
    private var shotConfirm: ScreenshotConfirmView? = null

    /**
     * Something open over the overlay that a rebuild would close: a question (the screenshot's, discard's), the pin-mode
     * tip, a pin's or a sample's thread, a menu or the filters sheet; or the app scrolling under pin mode (the person's
     * drag or fling, the stepper's own scroll, from its start until the screen has frozen again), which a rebuild would
     * cut off. A fresh config waits for it.
     */
    val isLiveBusy: Boolean
        get() = isScrolling || shotConfirm != null || discardComment != null || tapTip != null || adjustTip != null || pinsLayer?.isBusy == true ||
            reviewLayer?.isBusy == true || samplesLayer?.isBusy == true

    /** "Discard your comment?" while it asks ([Session.discardPrompt]). */
    private var discardComment: DiscardCommentPrompt? = null

    /** pinHere(from)'s prompt pointer: a small triangle at the button's centre. */
    private var promptPointer: View? = null

    /** The window's size when the prompt was first placed at the button. */
    private var promptSize: Pair<Int, Int>? = null
    /** The lowered sheet's bar, and its hint above it. */
    private val loweredBar = LoweredBar(context, theme, onContinue = { safely("restore") { callbacks.onRestore() } }, onDragUp = { safely("restore") { callbacks.onRestore() } })
    private var loweredHint: TextView? = null
    private var signIn: SignInView? = null
    private var success: SuccessView? = null
    private var review: ReviewView? = null
    private var safe = SafeInsets.ZERO

    /** The safe insets now (system bars, cutout, keyboard). */
    val currentSafe: SafeInsets get() = safe

    /** Pins on: the pins, the filter button and the stepper; null with pins off. */
    var pinsLayer: PinsLayer? = null
        private set

    /** App Review on (a tester build): the team's review pins, their threads and the open-a-screen tip; else null. */
    var reviewLayer: ReviewPinsLayer? = null
        private set

    /** The review pins moved or the tip came or went: the strip and the stepper keep clear of them. */
    fun reviewLayoutChanged() {
        val p = pinsLayer
        if (p != null) p.reposition() else stripObstacles = reviewLayer?.obstacles.orEmpty()
    }

    /** Sample feedback (a sandbox key only, on screen only): null unless it shows now. */
    var samplesLayer: SandboxSamplesLayer? = null
        private set

    /** The pins' filter button in the strip (pins on), placed by [StripLayout]. */
    var stripFilter: View? = null
        set(value) {
            if (field === value) return
            field?.let { removeView(it) }
            field = value
            if (value != null) addView(value, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.LEFT))
            applyInsets()
        }

    /** The pins' rectangles (view pixels) the strip's controls slide clear of (pins win). */
    var stripObstacles: List<Box> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            applyInsets()
        }

    /** The strip's last placement (debug API and the device tests). */
    var lastStrip: StripLayout.Placement? = null
        private set

    /** The view tree as the frozen screen shows it: the pins' anchors are found in it. */
    fun anchorSnapshot(): dev.pintiv.feedback.core.AnchorSnapshot? = session.anchors

    /** The strip's bottom edge (× and the filter button), for the "↑ n above" marker under it; 0 before layout. */
    fun stripBottom(): Float = lastStrip?.cancel?.bottom ?: 0f

    /** The pins' controls (filter button, stepper), which fade with the strip while a finger is down. */
    var extraFadeViews: () -> List<View> = { listOfNotNull(stripFilter) }

    /** The display cutout's bounding rectangles (window pixels), for where the top controls go. */
    private var cutouts: List<PxRect> = emptyList()
    /** The display's corner radii (top left, top right, bottom right, bottom left), for the border. */
    private var cornerRadii = FloatArray(4)
    /** How the frozen screen looks (the tint and the border, from the config): display only. */
    private val look = DisplayLook.of(EntryFlow.display(), screenTheme)
    private var reportedFirstDraw = false
    private var sheetShown = false

    init {
        pintivExcludedFromCapture = true
        // "Powered by pintiv" follows the config from the first bind (render() below binds the composer).
        composer.poweredByShown = session.features.poweredBy
        dock.poweredByShown = session.features.poweredBy
        clipChildren = false
        setOnApplyWindowInsetsListener { _, insets ->
            safelyOr("sheet insets", insets) {
                safe = SafeInsets.of(insets)
                cutouts = cutoutRects(insets)
                cornerRadii = cornerRadiiOf(insets)
                applyInsets()
                insets
            }
        }
        viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean = safelyOr("open first frame", true) {
                try {
                    viewTreeObserver.removeOnPreDrawListener(this)
                } catch (_: Throwable) {
                }
                if (!reportedFirstDraw) {
                    reportedFirstDraw = true
                    post {
                        safely("open first frame") {
                            callbacks.onFirstDraw()
                            if (session.spread && !session.spreadDone && screenshot != null) {
                                session.spreadDone = true
                                safely("spread") { startSpread() }
                            } else {
                                borderView?.reveal()
                            }
                            // The status bar as the app has it (the window asked for it before it showed; again here).
                            safely("status bar") { applyStatusBar() }
                        }
                    }
                }
                true
            }
        })
        sheet.onDragDown = { dy, done -> safely("sheet drag") { onSheetDrag(dy, done) } }
        sheet.onLowerAction = { safely("lower") { callbacks.onLower() } }
        sheet.addOnLayoutChangeListener { _, _, top, _, _, _, oldTop, _, _ ->
            if (top != oldTop) post { safely("sheet top") { updateSheetTop(animate = true) } }
        }
        dock.onKeyboardSettled = { updateSheetTop(animate = true); placeToast(); placeUpdatesPopover() }
        followKeyboardAnimation()
        dock.addOnLayoutChangeListener { _, _, top, _, _, _, oldTop, _, _ ->
            // While the keyboard slides (API 30+) the frozen screen follows frame by frame, with no animator of its own.
            if (top != oldTop) post {
                safely("dock top") { updateSheetTop(animate = imeAnimating == null); placeToast(); placeAdjustTip(); placeUpdatesPopover(); updateCancelUnderSheet() }
            }
        }
        render()
    }

    /** Builds the children for the session's mode, then shows its stage. */
    fun render() {
        endScrolling()
        tapHintSuppressed = false
        reviewLayer?.release()
        reviewLayer = null
        samplesLayer.also { samplesLayer = null }?.release()
        pinsLayer?.release()
        pinsLayer = null
        removeAllViews()
        // A question that showed is built again by applyStage when the session still asks it.
        discardComment = null
        hiddenForDiscardComment = emptyList()
        loweredHint = null
        screenshot = null
        drawingLayer = null
        pinProxy = null
        catcher = null
        nudge = null
        borderView = null
        pill = null
        redropPill = null
        promptPointer = null
        review = null
        toast = null
        sentMarkers = null
        sentTargets.clear()
        shotConfirm = null
        sheetShown = false
        // The tour's tips go with the old children (a mode change); each is offered once per overlay.
        tapTip = null
        adjustTip = null
        updatesPopover = null
        if (session.mode == OverlayMode.SCREENSHOT && session.bitmap != null) {
            setBackgroundColor(Color.BLACK)
            setOnClickListener(null)
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
            val shot = ScreenshotView(context, session, screenTheme, this, look)
            screenshot = shot
            addView(shot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            // The faded pintiv-blue border, when the config keeps it on: display only.
            if (look.border) {
                val b = BorderView(context, screenTheme.primary)
                borderView = b
                addView(b, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                if (reportedFirstDraw) b.reveal()
            }
            if (callbacks.drawingOn()) {
                val d = DrawingLayer(context, session, shot, drawingListener())
                drawingLayer = d
                addView(d, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            shot.scrollDrag = { down, move -> scrollDrag(shot, down, move) }
            shot.scrollForward = { ev -> pinScroll?.forward(shot, ev) }
            shot.accessibilityScroll = { forward -> accessibilityScroll(forward) }
            shot.touchesBlocked = { isScrolling }
            // The comments sent in this session, where their pins were.
            val markers = SentMarkersView(
                context, screenTheme,
                initial = { callbacks.yourInitial() },
                place = { p, out -> shot.normalizedToViewInto(p.x.toFloat(), p.y.toFloat(), out) },
            )
            markers.markers = session.sent
            sentMarkers = markers
            addView(markers, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            val proxy = PinAccessibilityView(context, shot)
            pinProxy = proxy
            addView(proxy, LayoutParams(dp(48), dp(48)))
            // In the full composer, a tap above the sheet lowers it again, so the pin can move.
            catcher = View(context).apply {
                isClickable = true
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                setOnClickListener { safely("collapse") { callbacks.onCollapse() } }
            }
            addView(catcher, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            // The pin can be held and dragged with the dock up (and TalkBack's "Move pin").
            nudge = PinNudge(context, session, shot, screenTheme.primary, catcher, keyboardUp = { keyboardUp() }) { callbacks.onPinNudged() }
                .also { it.attach() }
            pill = TextView(context).apply {
                setText(R.string.pintiv_tap_hint)
                style(Type.LABEL_LARGE, screenTheme.inverseOnSurface)
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(20), dp(8), dp(20), dp(8))
                background = rounded(screenTheme.inverseSurface, dpF(24f))
                elevation = dpF(3f)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            redropPill = TextView(context).apply {
                setText(R.string.pintiv_redrop_pill)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, CommentSheetLook.PILL_TEXT_SP)
                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(CommentSheetLook.PILL_PAD_H), dp(CommentSheetLook.PILL_PAD_V), dp(CommentSheetLook.PILL_PAD_H), dp(CommentSheetLook.PILL_PAD_V))
                background = rounded(CommentSheetLook.PILL_FILL, dpF(CommentSheetLook.PILL_CORNER))
                elevation = dpF(3f)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
                // Taps go through it: the next tap anywhere drops the pin.
                isClickable = false
                visibility = GONE
            }
            addView(redropPill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        } else {
            setBackgroundColor(Color.argb((theme.scrimDim.coerceIn(0f, 1f) * 255).toInt(), 0, 0, 0))
            // Tapping the scrim above the sheet cancels, as on a Material modal sheet.
            setOnClickListener { safely("scrim") { callbacks.onCancel() } }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        (dock.parent as? ViewGroup)?.removeView(dock)
        addView(dock, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        if (screenshot != null) {
            val t = SentToastView(context, screenTheme, onUndo = { callbacks.onUndo() }, onDismiss = { callbacks.onToastDismissed() })
            t.visibility = GONE
            toast = t
            addView(t, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            loweredHint = TextView(context).apply {
                setText(R.string.pintiv_lowered_hint)
                style(Type.LABEL_LARGE, screenTheme.inverseOnSurface)
                gravity = Gravity.CENTER
                minHeight = dp(40)
                setPadding(dp(20), dp(8), dp(20), dp(8))
                background = rounded(screenTheme.inverseSurface, dpF(20f))
                elevation = dpF(3f)
                visibility = GONE
            }
            addView(loweredHint, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            addView(loweredBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            loweredBar.visibility = GONE
        }
        addView(cancel, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START))
        // "Continue your comment?" at the bottom of pin mode, when it shows.
        if (screenshot != null) DraftOffers.attach(this, session, theme)
        val shot = screenshot
        if (shot != null) startPins(shot)
        shot?.samplesTapInterceptor = { samplesLayer?.handleCanvasTap() == true }
        // pinHere's spread: from the very first frame, nothing of the tint, the border or the strip yet.
        if (shot != null && session.spread && !session.spreadDone && animationsEnabled(context)) {
            shot.setSpread(0f, 0f, 0f)
            borderView?.visibility = INVISIBLE
            cancel.alpha = 0f
            stripFilter?.alpha = 0f
            drawingLayer?.alpha = 0f
        }
        applyInsets()
        applyStage(animate = session.mode != OverlayMode.SCREENSHOT)
        applyStatusBar()
        requestApplyInsets()
    }


    /** Whether the sheet is lowered to its bar now (debug API and tests). */
    val isLowered: Boolean get() = loweredBar.visibility == VISIBLE && loweredBar.isAttachedToWindow

    /** The lowered bar's "Continue", for the debug API. */
    fun loweredControlCenterOnScreen(name: String): IntArray? {
        val v: View = when (name) {
            "loweredContinue" -> loweredBar.continueButton
            "loweredBar" -> loweredBar
            "sheetHandle" -> sheet.handleView
            else -> return null
        }
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    private fun placeLoweredHint() {
        val hint = loweredHint ?: return
        val barH = loweredBar.height.takeIf { it > 0 } ?: return
        (hint.layoutParams as? LayoutParams)?.let {
            it.bottomMargin = barH + dp(12)
            hint.layoutParams = it
        }
    }

    /** The sheet's handle follows the finger down; released far enough (or flung), the sheet lowers, else springs back. */
    private fun onSheetDrag(dy: Float, done: Boolean) {
        val stage = session.stage
        val canLower = screenshot != null && (stage == Stage.COMPOSING || stage == Stage.PINNED) && session.send?.isBusy != true &&
            session.send?.state != SendState.FAILED && session.pins?.hasPin == true
        if (!canLower) {
            sheet.translationY = 0f
            return
        }
        if (!done) {
            sheet.translationY = dy.coerceAtLeast(0f)
            return
        }
        if (dy > LoweredRules.lowerThresholdPx(sheet.height, resources.displayMetrics.density)) {
            callbacks.onLower()
        } else {
            sheet.animate().translationY(0f).setDuration(150).start()
        }
    }

    /** Shows or removes "Discard your comment?" as [Session.discardPrompt] says. */
    private fun syncDiscardComment() {
        if (!session.discardPrompt || screenshot == null) {
            closeDiscardComment()
            return
        }
        if (discardComment != null) return
        val prompt = DiscardCommentPrompt(
            context, SheetTheme.isDark(theme), dock.colors.send, dock.colors.sendIcon, session.draft?.comment.orEmpty(),
            onKeep = { callbacks.onDiscardCommentAnswered(true) },
            onDiscard = { callbacks.onDiscardCommentAnswered(false) },
        )
        prompt.setSafe(safe.top, safe.bottom, safe.left, safe.right)
        hideKeyboard()
        // Modal for TalkBack too: everything else is hidden from it while the question shows.
        hiddenForDiscardComment = (0 until childCount).map { getChildAt(it) }
            .filter { it.importantForAccessibility != IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
            .map { it to it.importantForAccessibility }
        for ((v, _) in hiddenForDiscardComment) v.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        discardComment = prompt
        addView(prompt, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        prompt.post { safely("discard comment a11y") { if (discardComment === prompt) prompt.announce() } }
    }

    private var hiddenForDiscardComment: List<Pair<View, Int>> = emptyList()

    /** Removes "Discard your comment?" (once answered). True when it showed. */
    fun closeDiscardComment(): Boolean {
        val p = discardComment ?: return false
        discardComment = null
        for ((v, mode) in hiddenForDiscardComment) v.importantForAccessibility = mode
        hiddenForDiscardComment = emptyList()
        removeView(p)
        return true
    }

    /** "Discard your comment?" while it shows (debug API and tests). */
    val discardCommentPrompt: DiscardCommentPrompt? get() = discardComment

    /** Whether "Discard your comment?" shows now (debug API). */
    val isDiscardAsking: Boolean get() = discardComment != null

    /** Whether pinHere's spread is growing now (debug API and tests). */
    val isSpreading: Boolean get() = screenshot?.isSpreading == true

    /**
     * pinHere(from): "Tap anywhere to leave feedback" points at the app's button: under it when its centre is
     * in the window's top half, above it in the bottom half, aligned to its side, inside the insets and clear of the
     * strip. Without a button it stays in its usual place.
     */
    private fun placePromptAtButton(v: View) {
        val from = session.spreadFrom ?: return
        if (width <= 0 || height <= 0) return
        // The button's place is known for the window at open only: after a size change, the prompt goes back to its
        // usual place, without a pointer.
        val size = width to height
        val first = promptSize
        if (first == null) {
            promptSize = size
        } else if (first != size) {
            session.spreadFrom = null
            promptPointer?.let { it.tag = false; it.visibility = GONE }
            v.translationX = 0f
            v.translationY = 0f
            (v.layoutParams as? LayoutParams)?.let {
                it.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                it.setMargins(safe.left + dp(24), (height * 0.68f).toInt() - dp(22), safe.right + dp(24), 0)
                v.layoutParams = it
            }
            return
        }
        v.measure(MeasureSpec.makeMeasureSpec(width - dp(48), MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
        val origin = IntArray(2).also { getLocationOnScreen(it) }
        val p = PromptPlacement.place(
            from.exactCenterX() - origin[0], (from.top - origin[1]).toFloat(), (from.bottom - origin[1]).toFloat(),
            v.measuredWidth.toFloat(), v.measuredHeight.toFloat(), width.toFloat(), height.toFloat(),
            safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), safe.bottom.toFloat(),
            stripBottom(), resources.displayMetrics.density,
        )
        (v.layoutParams as? LayoutParams)?.let {
            it.gravity = Gravity.TOP or Gravity.LEFT
            it.setMargins(0, 0, 0, 0)
            v.layoutParams = it
        }
        v.translationX = p.left
        v.translationY = p.top
        val pointer = promptPointer ?: PromptPointerView(context, screenTheme.inverseSurface).also {
            promptPointer = it
            addView(it, indexOfChild(v) + 1, LayoutParams(dp(14), dp(8), Gravity.TOP or Gravity.LEFT))
        }
        (pointer as? PromptPointerView)?.up = p.pointerUp
        pointer.tag = true
        pointer.elevation = v.elevation
        pointer.translationX = p.pointerX - dp(7)
        pointer.translationY = if (p.pointerUp) p.top - dp(8) else p.top + v.measuredHeight
        pointer.visibility = v.visibility
    }

    /**
     * pinHere's entry: pin mode's tint and border grow out of the app's button as a circle,
     * clipped to the window, until they frame the whole screen (about 300 ms, decelerating); the strip's × fades in as
     * it settles, with a tick. With animations off, pin mode fades in instead. The screenshot was taken before, and
     * never has the tint or the prompt.
     */
    private fun startSpread() {
        val shot = screenshot ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val origin = IntArray(2).also { getLocationOnScreen(it) }
        val from = session.spreadFrom
        val cx = from?.let { it.exactCenterX() - origin[0] } ?: (w / 2f)
        val cy = from?.let { it.exactCenterY() - origin[1] } ?: (h / 2f)
        val end = SpreadGeometry.endRadius(cx, cy, w, h)
        if (!animationsEnabled(context)) {
            shot.setSpread(cx, cy, null)
            borderView?.visibility = VISIBLE
            borderView?.reveal()
            cancel.alpha = 1f
            stripFilter?.alpha = 1f
            drawingLayer?.alpha = 1f
            Haptics.spreadSettled(this)
            return
        }
        val border = borderView
        // The strip's controls (× and the pins' filter button) fade in as it settles.
        cancel.alpha = 0f
        stripFilter?.alpha = 0f
        drawingLayer?.alpha = 0f
        shot.setSpread(cx, cy, 0f)
        border?.alpha = 1f
        border?.visibility = View.INVISIBLE
        val reveal = border?.let {
            try {
                android.view.ViewAnimationUtils.createCircularReveal(it, cx.toInt(), cy.toInt(), 0f, end)
            } catch (_: Throwable) {
                null
            }
        }
        border?.visibility = View.VISIBLE
        val anim = android.animation.ValueAnimator.ofFloat(0f, end).apply {
            duration = SpreadGeometry.SPREAD_MILLIS
            interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            addUpdateListener { va -> safely("open spread animation") { shot.setSpread(cx, cy, va.animatedValue as Float) } }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    safely("spread end") {
                        shot.setSpread(cx, cy, null)
                        cancel.animate().alpha(1f).setDuration(150).start()
                        stripFilter?.animate()?.alpha(1f)?.setDuration(150)?.start()
                        drawingLayer?.animate()?.alpha(1f)?.setDuration(150)?.start()
                        Haptics.spreadSettled(this@OverlayRootView)
                    }
                }
            })
        }
        reveal?.setDuration(SpreadGeometry.SPREAD_MILLIS)
        reveal?.interpolator = android.view.animation.DecelerateInterpolator(1.5f)
        reveal?.start()
        anim.start()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean =
        safelyOr("sheet overlay touch", false) {
            run {
                // A touch anywhere but the Updates popover and its chip closes the popover (the touch still goes where
                // it goes).
                if (ev?.actionMasked == android.view.MotionEvent.ACTION_DOWN && updatesPopover != null) {
                    safely("updates popover outside") {
                        if (!hits(updatesPopover, ev) && !hits(dock.updatesChip, ev)) callbacks.onUpdatesPopoverDismissed()
                    }
                }
                super.dispatchTouchEvent(ev)
            }
        }

    /**
     * Whether the keyboard is up now: the IME's inset (Android 11 and later), or a bottom inset taller than a navigation
     * bar could be (before, where the keyboard's height is part of the system window's inset).
     */
    private fun keyboardUp(): Boolean = if (android.os.Build.VERSION.SDK_INT >= 30) safe.ime > 0 else safe.bottom > dp(120)

    /** Whether [ev] (in this view) falls on [v], shown. */
    private fun hits(v: View?, ev: android.view.MotionEvent): Boolean {
        if (v == null || !v.isShown || v.width <= 0) return false
        val at = IntArray(2)
        val me = IntArray(2)
        v.getLocationInWindow(at)
        getLocationInWindow(me)
        val x = ev.x + me[0] - at[0]
        val y = ev.y + me[1] - at[1]
        return x >= 0 && y >= 0 && x < v.width && y < v.height
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent?): Boolean =
        safelyOr("sheet overlay key", false) { super.dispatchKeyEvent(event) }

    /**
     * Whether the status bar is hidden in feedback mode: only when the app hid it itself (a full-screen player, a game;
     * read on API 30+). Pin mode keeps whatever the app had, from the moment it opens until it closes, so the app behind
     * never lays out again (an app that pads for the bar would shift under the frozen screen, and when the app scrolls).
     */
    val wantsStatusBarHidden: Boolean get() = !hostShowsStatusBar

    /**
     * The status bar as the app has it: this window's own request matches the app's (its icons' light or dark look too,
     * from [HostBars]), so nothing changes when the overlay opens or closes, by any path.
     */
    private fun applyStatusBar() {
        // After the first frame (above), and on later mode changes.
        if (!isAttachedToWindow) return
        StatusBarControl.apply(this, hidden = wantsStatusBarHidden)
        updateBarIcons()
    }

    /**
     * The status bar's icons, readable over what's under them: over the frozen screenshot, dark icons on a light top
     * (its status bar rows, under the tint) and light ones on a dark top. Where the screenshot doesn't reach the bar,
     * or in text-only, they keep the app's own look ([HostBars]). This window's own setting: the app's comes back on close.
     */
    private fun updateBarIcons() {
        try {
            if (wantsStatusBarHidden || android.os.Build.VERSION.SDK_INT < 23) return
            val shot = screenshot ?: return
            val bmp = session.bitmap?.takeIf { !it.isRecycled } ?: return
            val insets = rootWindowInsets ?: return
            @Suppress("DEPRECATION")
            val bar = if (android.os.Build.VERSION.SDK_INT >= 30) {
                insets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
            } else {
                insets.systemWindowInsetTop
            }
            val c = session.canvasOnScreen ?: return
            val canvasH = c.bottom - c.top
            if (bar <= 0 || canvasH <= 0f || c.top > 0f) return
            // The bar's rows of the image (it maps onto the activity's window, from the top of the screen here).
            val rows = (bar * bmp.height / canvasH).toInt().coerceIn(1, bmp.height)
            val samples = IntArray(BarIcons.COLUMNS * BarIcons.ROWS)
            for (r in 0 until BarIcons.ROWS) {
                val y = ((r + 0.5f) * rows / BarIcons.ROWS).toInt().coerceIn(0, bmp.height - 1)
                for (k in 0 until BarIcons.COLUMNS) {
                    val x = ((k + 0.5f) * bmp.width / BarIcons.COLUMNS).toInt().coerceIn(0, bmp.width - 1)
                    samples[r * BarIcons.COLUMNS + k] = bmp.getPixel(x, y)
                }
            }
            StatusBarControl.setDarkIcons(this, BarIcons.darkIcons(samples, shot.tint))
        } catch (t: Throwable) {
            UiLog.d("status bar icons: ${t.javaClass.simpleName}")
        }
    }

    /** Shows the session's stage: which controls, which sheet page, which dim. */
    fun applyStage(animate: Boolean = true) {
        val stage = session.stage
        val shotMode = screenshot != null
        val draft = session.draft
        // The round Cancel stays top left over the screen in every state but review.
        cancel.visibility = if (FlowRules.cancelVisible(stage)) VISIBLE else GONE
        // After × or the grabber, the pill says the comment is kept (instead of the hint) until the pin drops. There's no
        // Done bar: × top left leaves pin mode, and a tap anywhere comments again.
        val redropOn = shotMode && stage == Stage.PLACING && session.redrop != null && session.pins?.hasPin != true && !session.toolboxOpen
        redropPill?.visibility = if (redropOn) VISIBLE else GONE
        if (redropOn) post { safely("redrop pill place") { placeRedropPill() } }
        // The toast belongs to pin mode between comments: the next pin (and the dock) hides it.
        if (stage != Stage.PLACING) toast?.visibility = GONE
        // An offline pill showing over the overlay follows the bottom controls (once laid out).
        post { safely("pill place") { PillPresenter.reposition() } }
        // "Upvoted instead." with its Undo stands alone at the bottom: no "Tap anywhere" hint meanwhile.
        val upvotedInsteadShown = session.upvoteInstead?.isHolding == true
        pill?.visibility = if (!redropOn && !upvotedInsteadShown && stage == Stage.PLACING && session.pins?.hasPin != true && !tapHintSuppressed && !session.toolboxOpen) VISIBLE else GONE
        // "Continue your comment?" takes the hint's place while it shows; a new pin (or the tools) takes it away.
        DraftOffers.sync(this, session)
        if (DraftOffers.isShowing(session)) pill?.visibility = GONE
        updateTapTip(stage)
        promptPointer?.visibility = if (pill?.visibility == VISIBLE && promptPointer?.tag == true) VISIBLE else GONE
        // With the dock up and nothing typed yet, a tap or a drag on the screen moves the pin; once
        // there's text, a tap above the dock closes the keyboard instead.
        // Never while drawing from the field's Draw: every touch on the frozen screen draws then.
        val composingWithText = stage == Stage.COMPOSING && (draft?.comment?.isNotBlank() == true || screenshot == null) && !session.drawingFromDock
        catcher?.visibility = if (composingWithText || stage == Stage.SIGN_IN || stage == Stage.SUCCESS) VISIBLE else GONE
        screenshot?.setOverlay(look.overlay(stage))

        // The sheet's page.
        val page: View? = when (stage) {
            Stage.PLACING -> null
            // No comment sheet: the dock shows the comment instead.
            Stage.PINNED, Stage.COMPOSING, Stage.REVIEW -> null
            Stage.SIGN_IN -> signInPage()
            Stage.SUCCESS -> success ?: (
                if (session.upvotedInstead) {
                    SuccessView(context, theme, R.string.pintiv_similar_upvoted, R.string.pintiv_similar_upvoted_body)
                } else {
                    SuccessView(context, theme)
                }
                ).also { success = it }
        }
        // Never with the old lowered bar, nor while drawing from the dock's Draw chip.
        val dockOn = draft != null && DockRules.dockVisible(stage) && !(session.lowered && stage == Stage.PINNED) && !session.drawingFromDock &&
            !session.discardPrompt
        if (draft != null && dockOn) {
            dock.setOffline(Connectivity.isOffline)
            dock.bind(draft, session.send?.state ?: SendState.IDLE, callbacks.updatesChip(), session.upvoting, callbacks.drawingOn())
            dock.setSimilar(session.similar?.items.orEmpty(), draft.comment)
        }
        dock.visibility = if (dockOn) VISIBLE else GONE
        dock.setGrabberActive(shotMode)
        // Once the sheet shows or goes: the strip's × steps aside only while the sheet reaches over it.
        updateCancelUnderSheet()
        sentMarkers?.markers = session.sent
        syncSentTargets()
        if (page != null) sheet.setPage(page, header = if (page === composer) composer.header else null)
        if (stage != Stage.SIGN_IN) signIn = null
        // Lowered, the bar replaces the sheet, the whole frozen screen and the pin show, and the pin can move.
        val lowered = session.lowered && stage == Stage.PINNED && shotMode
        if (lowered) {
            loweredBar.bind(draft?.comment.orEmpty())
            hideKeyboard()
        }
        loweredBar.visibility = if (lowered) VISIBLE else GONE
        loweredHint?.visibility = if (lowered) VISIBLE else GONE
        if (lowered) post { safely("lowered") { placeLoweredHint() } }
        sheet.translationYOffset = 0f
        setSheetUp(page != null && stage != Stage.REVIEW && !lowered, animate)

        // The comment-box tip shows above the dock now (there's no sheet to point at).
        updateAdjustTip(stage, sheetUp = (page != null && stage != Stage.REVIEW && !lowered) || dock.visibility == VISIBLE, lowered = lowered)
        updateUpdatesPopover()
        // Review covers everything.
        if (stage == Stage.REVIEW) showReview() else hideReview()
        if (stage != Stage.COMPOSING && stage != Stage.SIGN_IN) hideKeyboard()
        updatePinProxy()
        // Others' pins step aside while drawing.
        // While the pin waits to drop again the pins stay in sight but take no taps: the next tap is the comment's pin,
        // never another's thread. App Review's pins step aside then.
        // While a comment is written (the pin down, the sheet up), others' pins stay in sight but take no taps.
        val writing = (stage == Stage.PINNED || stage == Stage.COMPOSING) && shotMode
        // The filter button stays live while a comment is written: Filters opens over the waiting pin, which stays.
        pinsLayer?.setVisible(
            stage == Stage.PLACING && !session.toolboxOpen,
            markers = writing && !session.toolboxOpen && !session.drawingFromDock,
            filter = writing && !session.toolboxOpen && !session.drawingFromDock,
        )
        pinsLayer?.setMarkersTouchable(session.redrop == null && stage == Stage.PLACING)
        reviewLayer?.setVisible(stage == Stage.PLACING && !session.toolboxOpen && session.redrop == null)
        // Once laid out: the strip's filter button steps aside under the sheet as × does.
        updateCancelUnderSheet()
        // "Discard your comment?" follows the session (also after the overlay is built again).
        syncDiscardComment()
        // Sample feedback: only on a screen with nothing else of pin mode's, and only while placing.
        safely("samples") { updateSamples() }
        // The tools: only from the comment field's Draw (pin mode has no pencil of its own).
        drawingLayer?.setStageAllowsTools(session.drawingFromDock)
        importantForAccessibility = if (shotMode) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun signInPage(): SignInView {
        val existing = signIn
        if (existing != null) return existing
        val v = SignInView(context, theme, callbacks.signInMethods(), callbacks)
        v.show(session.signInStep, session.signInEmail)
        signIn = v
        return v
    }

    /** The sign-in page, while it shows. */
    val signInView: SignInView? get() = signIn

    val composerView: ComposerView get() = composer

    /** Scrolls the comment sheet to its end (debug API). */
    fun scrollSheetToEnd() = sheet.scrollToEnd()

    /** The comment sheet's pinned heading on screen, or null (debug API). */
    fun sheetHeadingOnScreen(): IntArray? = sheet.headerOnScreen()

    private fun showReview() {
        if (review != null) return
        val bmp = session.bitmap ?: return
        val d = session.draft ?: return
        val v = ReviewView(context, theme, bmp, d.appMasks + d.drawing.hides, session.review.masks ?: d.customerMasks, d.pin, callbacks)
        review = v
        v.setSafe(safe)
        addView(v, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        v.post { safely("review a11y") { v.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) } }
    }

    private fun hideReview() {
        val v = review ?: return
        review = null
        v.image.release()
        removeView(v)
    }

    fun release() {
        endScrolling()
        reviewLayer?.release()
        reviewLayer = null
        samplesLayer.also { samplesLayer = null }?.release()
        pinsLayer?.release()
        pinsLayer = null
        screenshot?.release()
        review?.image?.release()
        composer.thumbnail.set(null, emptyList(), null)
        hideKeyboard()
    }

    /** The navigation bar's height (px), without the keyboard (debug API). */
    val safeBottomForDebug: Int get() = FilterSheetInsets.of(safe, stableBottomInset()).sheetBottom

    /**
     * The window's bottom inset without a keyboard, before API 30 (where the keyboard is part of the system window
     * inset): the stable inset (the navigation bar), or the display cutout's when taller. Null from API 30 on (the
     * keyboard has its own inset there) or when unknown.
     */
    fun stableBottomInset(): Int? = try {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            null
        } else {
            rootWindowInsets?.let { i ->
                @Suppress("DEPRECATION")
                val stable = i.stableInsetBottom
                val cutout = if (android.os.Build.VERSION.SDK_INT >= 28) i.displayCutout?.safeInsetBottom ?: 0 else 0
                maxOf(stable, cutout)
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** Whether the comment field has the keyboard up now (the field focused and the keyboard showing, while the dock shows). */
    fun isCommentKeyboardUp(): Boolean =
        dock.visibility == VISIBLE && dock.comment.isFocused && keyboardShowing() &&
            (session.stage == Stage.COMPOSING || session.stage == Stage.PINNED)

    /**
     * Whether a keyboard is up over this window: its inset (API 30+), or before that, the window's bottom inset taller than
     * its stable one (the navigation bar) by more than 80 dp.
     */
    private fun keyboardShowing(): Boolean = try {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            safe.ime > 0
        } else {
            @Suppress("DEPRECATION")
            rootWindowInsets?.let { it.systemWindowInsetBottom - it.stableInsetBottom > dp(80) } == true
        }
    } catch (_: Throwable) {
        false
    }

    /** The comment field takes the keyboard again (after Filters closed), while its sheet still shows. */
    fun restoreCommentKeyboard() {
        if (session.closed || !isAttachedToWindow || dock.visibility != VISIBLE || session.discardPrompt) return
        if (session.stage != Stage.COMPOSING && session.stage != Stage.PINNED) return
        dock.focusField()
    }

    fun hideKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(windowToken, 0)
            composer.comment.clearFocus()
            dock.dropFocus()
        } catch (_: Throwable) {
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { safely("sheet") { applyInsets(); setSheetUp(sheetShown, animate = false, force = true) } }
    }

    /** The keyboard's height in this frame while it slides (WindowInsetsAnimation, API 30+); null otherwise. */
    private var imeAnimating: Int? = null

    /** The sheet's padding over the keyboard ([ime], px) or the navigation bar; it stays at the screen's bottom edge. */
    private fun applyDockInsets(ime: Int) {
        (dock.layoutParams as? LayoutParams)?.let {
            if (it.bottomMargin != 0 || it.leftMargin != 0 || it.rightMargin != 0) {
                it.bottomMargin = 0
                it.leftMargin = 0
                it.rightMargin = 0
                dock.layoutParams = it
            }
        }
        val side = dp(CommentSheetLook.SIDE)
        val bottom = CommentSheetLook.bottomPaddingPx(safe.bottom, ime, resources.displayMetrics.density)
        if (dock.paddingBottom != bottom || dock.paddingLeft != safe.left + side || dock.paddingRight != safe.right + side) {
            dock.setPadding(safe.left + side, 0, safe.right + side, bottom)
        }
    }

    /**
     * API 30+: the sheet's content follows the keyboard frame by frame as it slides (its background is already behind
     * it), instead of jumping to where the keyboard will be.
     */
    private fun followKeyboardAnimation() {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        try {
            setWindowInsetsAnimationCallback(object : android.view.WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                private var imeRunning = 0

                override fun onPrepare(animation: android.view.WindowInsetsAnimation) = safely("keyboard animation") {
                    if (animation.typeMask and android.view.WindowInsets.Type.ime() == 0) return@safely
                    imeRunning++
                    // Where it starts: the insets about to arrive are already the end's.
                    imeAnimating = safe.ime
                }

                override fun onProgress(
                    insets: android.view.WindowInsets,
                    animations: MutableList<android.view.WindowInsetsAnimation>,
                ): android.view.WindowInsets = safelyOr("keyboard animation progress", insets) {
                    if (imeAnimating == null || animations.none { it.typeMask and android.view.WindowInsets.Type.ime() != 0 }) return@safelyOr insets
                    val ime = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                    imeAnimating = ime
                    applyDockInsets(ime)
                    insets
                }

                override fun onEnd(animation: android.view.WindowInsetsAnimation) = safely("keyboard animation end") {
                    if (animation.typeMask and android.view.WindowInsets.Type.ime() == 0) return@safely
                    imeRunning = (imeRunning - 1).coerceAtLeast(0)
                    if (imeRunning == 0) {
                        imeAnimating = null
                        applyDockInsets(safe.ime)
                        if (dock.visibility == VISIBLE) post { safely("dock insets") { updateSheetTop(animate = true); placeToast() } }
                    }
                }
            })
        } catch (_: Throwable) {
        }
    }

    /** The pins' stepper or "below" marker moved (or hid): "Your comment is kept" stays above them. */
    fun stepperPlaced() {
        if (redropPill?.visibility == VISIBLE) placeRedropPill()
    }

    /** The re-drop pill near the bottom, above the navigation bar (and the pins' bottom controls). */
    private fun placeRedropPill() {
        val v = redropPill ?: return
        val lp = v.layoutParams as? LayoutParams ?: return
        // Above the pins' stepper and "below" marker when they show at the bottom (they'd overlap).
        val controlsTop = pinsLayer?.bottomControlsTop()?.takeIf { height > 0 }
        val aboveStepper = if (controlsTop != null) (height - controlsTop).toInt() + dp(8) else 0
        val bottom = maxOf(safe.bottom + dp(CommentSheetLook.PILL_BOTTOM), aboveStepper)
        if (lp.bottomMargin == bottom && lp.leftMargin == safe.left + dp(24) && lp.rightMargin == safe.right + dp(24)) return
        lp.setMargins(safe.left + dp(24), 0, safe.right + dp(24), bottom)
        v.layoutParams = lp
    }

    /** After × or the grabber: TalkBack says the comment is kept and where to tap. */
    fun announceRedrop() {
        val v = redropPill ?: return
        v.post {
            safely("redrop announce") {
                @Suppress("DEPRECATION")
                v.announceForAccessibility(context.getString(R.string.pintiv_redrop_pill))
            }
        }
    }

    private fun applyInsets() {
        discardComment?.setSafe(safe.top, safe.bottom, safe.left, safe.right)
        // The top strip: × at the start (and the pins' filter button at the end, from PinsLayer), one row below the
        // status bar (or, when the app hid the bar, in its strip beside the camera cutout). Each is a 48 dp target around
        // its 36 dp shape (6 dp around it).
        val density = resources.displayMetrics.density
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        // Beside the cutout only when the app hid the bar itself: else the strip sits below the bar, the same at rest, while the app
        // scrolls, after it and with a pin waiting.
        val stripFree = screenshot != null && wantsStatusBarHidden
        val visualTop = if (stripFree) {
            Math.round(StripLayout.TOP_DP * density)
        } else {
            // The bar shows (the app's): below it.
            safe.top + dp(8)
        }
        val strip = StripLayout.place(
            density, w, safe.left, safe.right, visualTop, withFilter = stripFilter != null, rtl = rtl,
            cutouts = if (stripFree) cutouts.map { Box(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) } else emptyList(),
            pins = stripObstacles,
        )
        lastStrip = strip
        val touchInset = dp(6)
        placeAbsolute(cancel, strip.cancel, touchInset)
        stripFilter?.let { f -> strip.filter?.let { placeAbsolute(f, it, touchInset) } }
        pill?.let { v ->
            (v.layoutParams as? LayoutParams)?.let {
                // Centered about two-thirds down the screen.
                val h = if (height > 0) height else resources.displayMetrics.heightPixels
                it.setMargins(safe.left + dp(24), (h * 0.68f).toInt() - dp(22), safe.right + dp(24), 0)
                v.layoutParams = it
            }
            placePromptAtButton(v)
        }
        placeTapTip()
        placeAdjustTip()
        placeUpdatesPopover()
        sheet.setInsets(safe.sheetBottom, safe.left, safe.right)
        // The comment sheet runs to the screen's edges, behind the keyboard and the navigation bar, and pads its content
        // above them (16 above the keyboard, or the navigation bar while it's down): the app never shows between them.
        applyDockInsets(imeAnimating ?: safe.ime)
        // Never past the screen's top: with little room (landscape, large text, the keyboard up) the sheet leaves out
        // what it can do without, so the field and its buttons stay above the keyboard.
        val roomH = if (height > 0) height else resources.displayMetrics.heightPixels
        dock.setRoom(roomH - safe.top, CommentSheetLook.bottomPaddingPx(safe.bottom, safe.ime, resources.displayMetrics.density))
        // The keyboard moved the dock: the frozen screen follows once the dock is laid out again (the pin stays above it).
        if (dock.visibility == VISIBLE) post { safely("dock insets") { updateSheetTop(animate = true); placeToast() } }
        placeToast()
        loweredBar.setPadding(safe.left + dp(24), dp(16), safe.right + dp(16), safe.bottom + dp(16))
        placeRedropPill()
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        // The sheet stops below the round Cancel (8 dp, 48 dp, 16 dp), so Cancel always stays reachable.
        sheet.maxHeightPx = (h - safe.top - dp(72)).coerceAtLeast(dp(200))
        screenshot?.safe = safe
        borderView?.cornerRadii = cornerRadii
        review?.setSafe(safe)
        drawingLayer?.setSafe(safe)
        // The stepper and an open thread follow the new size (after this layout pass).
        if (pinsLayer != null) post { safely("pins") { pinsLayer?.reposition() } }
        if (reviewLayer != null) post { safely("review pins") { reviewLayer?.reposition() } }
        if (samplesLayer != null) post { safely("samples") { samplesLayer?.reposition() } }
    }

    // A function, not a property: render() runs from init, before the class body's later properties are set.
    private fun drawingListener() = object : DrawingLayer.Listener {
        override fun emit(event: dev.pintiv.feedback.PintivEvent, properties: dev.pintiv.feedback.PintivEventProperties) =
            callbacks.emit(event, properties)

        override fun onToolboxChanged(open: Boolean) {
            if (!open) callbacks.onToolboxClosed()
            applyStage(animate = false)
        }

        override fun onDrawingNext() = callbacks.onDrawingNext()

        override fun onDrawingFinger(down: Boolean) = if (down) onFingerDown() else onFingerUp()
    }

    // ---- Scrolling the app in pin mode ----

    private var pinScroll: PinModeScroll? = null

    /** The screen is freezing again after a scroll (its new capture is on its way). */
    private var refreezing = false

    /** The app has been live since the screen was last frozen (the scroll's start was handled). */
    private var liveSinceFreeze = false

    /** What runs once the screen froze again (the stepper's thread opening). */
    private var afterFreeze: (() -> Unit)? = null

    /** The sent pins followed while the app scrolls: each with the view under it and where it was. */
    private var sentTrack: List<Triple<SentComment, ViewPoint, NormalizedPoint>> = emptyList()

    /** The app scrolls under pin mode, or the screen is freezing again: taps drop no pin meanwhile. */
    val isScrolling: Boolean get() = pinScroll?.isLive == true || refreezing

    /** Debug API and tests: whether the "Tap anywhere" hint shows now (shown and not faded out). */
    val isTapHintShowing: Boolean get() = pill?.let { it.visibility == VISIBLE && it.alpha > 0.5f } == true

    /** Debug API and tests: whether the frozen screenshot gave way to the live app (a scroll under way). */
    val isLiveShowing: Boolean get() = screenshot?.isLive == true

    /** Debug API and tests: how many times the screen froze again after a scroll. */
    var refreezeCount: Int = 0
        private set

    /**
     * Whether pin mode lets the app scroll now: while placing, before a pin drops (a waiting pin's sheet is open:
     * no), with the drawing tools closed, nothing drawn or hidden, and no thread, filters or sample card open; nor while
     * the pin waits to drop again after the sheet's × or grabber (a scroll would leave the kept comment's screenshot).
     */
    private fun scrollAllowed(): Boolean = !refreezing && session.redrop == null && session.mode == OverlayMode.SCREENSHOT && PinScrollRules.canScroll(
        session.stage, session.pins?.hasPin == true, session.toolboxOpen, session.drawing.hasMarks,
        hasMasks = session.draft?.customerMasks?.isNotEmpty() == true,
        panelOpen = pinsLayer?.isThreadOpen == true || reviewLayer?.isThreadOpen == true || samplesLayer?.isCardOpen == true ||
            tapHintSuppressed,
    )

    private fun scroller(): PinModeScroll? {
        pinScroll?.let { return it }
        val activity = session.activity ?: return null
        return PinModeScroll(activity, scrollHost, FeedbackFlow.mainScheduler, Clock { android.os.SystemClock.uptimeMillis() })
            .also { pinScroll = it }
    }

    /** A drag past the slop: it goes on to the app, which scrolls under pin mode (pin mode stays on). */
    private fun scrollDrag(shot: ScreenshotView, down: android.view.MotionEvent, move: android.view.MotionEvent): Boolean {
        if (!scrollAllowed() && pinScroll?.isLive != true) return false
        return scroller()?.beginDrag(shot, down, move) == true
    }

    /** TalkBack's scroll forward or back: the app scrolls most of a screen, as a drag would. */
    private fun accessibilityScroll(forward: Boolean): Boolean {
        if (!scrollAllowed()) return false
        val (top, bottom) = scrollBand()
        val band = bottom - top
        return scroller()?.scrollBy(
            width / 2f - appOffsetX(), top - appOffsetY(), bottom - appOffsetY(),
            if (forward) -band * PinScrollRules.STROKE_SHARE else band * PinScrollRules.STROKE_SHARE,
            touchSlop(), animationsEnabled(context), user = true,
        ) {} == true
    }

    /** The part of the screen pins are brought to the middle of: inside the safe area, under the strip. */
    fun scrollBand(): Pair<Float, Float> {
        val top = maxOf(stripBottom(), safeInsets.top.toFloat())
        val bottom = (height - safeInsets.bottom).toFloat()
        return if (bottom > top) top to bottom else 0f to height.toFloat()
    }

    private fun touchSlop(): Float = android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    /** This overlay's left and top on screen minus the app window's: overlay pixels to the app's window pixels. */
    private fun appOffsetX(): Float = appOffset()[0]
    private fun appOffsetY(): Float = appOffset()[1]
    private fun appOffset(): FloatArray = try {
        val mine = IntArray(2).also { getLocationOnScreen(it) }
        val app = IntArray(2).also { session.activity?.window?.peekDecorView()?.getLocationOnScreen(it) }
        floatArrayOf((app[0] - mine[0]).toFloat(), (app[1] - mine[1]).toFloat())
    } catch (_: Throwable) {
        floatArrayOf(0f, 0f)
    }

    /**
     * pintiv's own scroll: the content moves [distance] pixels down (negative: up) by drags at [x] (overlay pixels);
     * [then] runs once the screen froze again. False when nothing scrolls (too short, or a scroll is under way).
     */
    fun scrollAppBy(x: Float, distance: Float, then: () -> Unit): Boolean {
        if (!scrollAllowedForPins()) return false
        val (top, bottom) = scrollBand()
        val ox = appOffsetX()
        val oy = appOffsetY()
        val margin = dpF(24f)
        val fx = x.coerceIn(margin, (width - margin).coerceAtLeast(margin))
        // Nothing there scrolls (a screen that doesn't): no scroll, the pin's thread opens at once.
        val decor = session.activity?.window?.peekDecorView() ?: return false
        if (!ViewPoint.scrollsAt(decor, fx - ox, (top + bottom) / 2f - oy)) return false
        return scroller()?.scrollBy(fx - ox, top - oy, bottom - oy, distance, touchSlop(), animationsEnabled(context), user = false) {
            afterFreeze = then
        } == true
    }

    /** pintiv's own scroll stops after its stroke under way. */
    fun stopOwnScroll() {
        pinScroll?.stopAfterStroke()
    }

    /** The pins' own scroll may run with their thread open (the stepper closes it first): the rest of the rule holds. */
    private fun scrollAllowedForPins(): Boolean = !refreezing && session.redrop == null && session.mode == OverlayMode.SCREENSHOT && PinScrollRules.canScroll(
        session.stage, session.pins?.hasPin == true, session.toolboxOpen, session.drawing.hasMarks,
        hasMasks = session.draft?.customerMasks?.isNotEmpty() == true,
        panelOpen = reviewLayer?.isThreadOpen == true || samplesLayer?.isCardOpen == true,
    )

    private val scrollHost = object : PinModeScroll.Host {
        override fun onLiveStarted() = safely("pin scroll start") {
            // Once per frozen screen: pintiv's own scroll starts again for each of its strokes.
            if (liveSinceFreeze) return@safely
            liveSinceFreeze = true
            callbacks.onScrollStarted()
            fadeControls(0f)
            goLive()
            val decor = session.activity?.window?.peekDecorView()
            pinsLayer?.beginLive(decor, appOffsetX(), appOffsetY())
            sentTrack = if (decor == null || decor.width <= 0 || decor.height <= 0) emptyList() else session.sent.mapNotNull { s ->
                val p = s.pin ?: return@mapNotNull null
                val x = (p.x * decor.width).toFloat()
                val y = (p.y * decor.height).toFloat()
                // On screen: the view under it; scrolled away: the scrolling views at the middle of the screen.
                val vp = if (p.y in 0.0..1.0) ViewPoint.at(decor, x, y) else ViewPoint.scrollersAt(decor, decor.width / 2f, decor.height / 2f)
                vp?.let { Triple(s, it, p) }
            }
        }

        override fun onLiveFrame(): Long = safelyOr("pin scroll frame", 0L) {
            var sig = 17L
            val decor = session.activity?.window?.peekDecorView()
            sig = sig * 31 + (pinsLayer?.liveFrame(session.activity, decor) ?: 0L)
            if (decor != null && decor.width > 0 && decor.height > 0 && sentTrack.isNotEmpty()) {
                for ((s, vp, start) in sentTrack) {
                    if (!vp.update()) continue
                    s.pin = NormalizedPoint(start.x + vp.dx.toDouble() / decor.width, start.y + vp.dy.toDouble() / decor.height)
                    sig = sig * 31 + vp.dy * 7 + vp.dx
                }
                sentMarkers?.invalidate()
                placeSentTargets()
            }
            sig
        }

        override fun onCounted(axis: String) = safely("pin scroll counted") { callbacks.onScrollCounted(axis) }

        override fun onSettled() = safely("pin scroll settled") {
            refreezing = true
            callbacks.onScrollSettled()
        }
    }

    /** Pin mode closes, or its screen is built again: a scroll under way is let go (the app's drag cancelled). */
    private fun endScrolling() {
        // render() runs from init, before this class body's properties are set.
        @Suppress("SENSELESS_COMPARISON")
        if (sentTrack == null) return
        pinScroll?.release()
        pinScroll = null
        refreezing = false
        liveSinceFreeze = false
        afterFreeze = null
        sentTrack = emptyList()
    }

    private fun goLive() {
        screenshot?.isLive = true
        setBackgroundColor(Color.TRANSPARENT)
    }

    /**
     * The screen froze again after a scroll: with the new capture ([ok]; the session holds its bitmap, pin state and
     * view tree), or, when it couldn't be taken, with the last one again. The pins are placed for it.
     */
    fun frozenAgain(ok: Boolean) {
        refreezing = false
        liveSinceFreeze = false
        // No new screenshot: the sent pins go back where they were on the last one (it shows again).
        if (!ok) for ((s, _, start) in sentTrack) s.pin = start
        sentTrack = emptyList()
        val shot = screenshot ?: return
        val bmp = session.bitmap
        if (ok && bmp != null) {
            refreezeCount++
            shot.setFrame(bmp, session.pins)
        } else {
            shot.isLive = false
        }
        setBackgroundColor(Color.BLACK)
        updateBarIcons()
        pinsLayer?.endLive(ok && bmp != null)
        onPinMoved()
        refreshSentMarkers()
        applyStage(animate = false)
        // The hint comes back now (it hid for the scroll), unless a finger is down again.
        if (pinScroll?.isFingerDown != true) fadeControls(1f)
        val then = afterFreeze
        afterFreeze = null
        then?.let { safely("after freeze") { it() } }
    }

    private fun startPins(shot: ScreenshotView) {
        try {
            val setup = callbacks.pinsSetup()
            val screen = callbacks.pinsScreen()?.takeIf { it.isNotEmpty() }
            if (setup != null && screen != null) {
                pinsLayer = PinsLayer(
                    this, shot, theme, screenTheme, setup, screen, { callbacks.runningVersion() }, callbacks::emit,
                    sharedScreen = callbacks.pinsSharedScreen()?.takeIf { it.isNotEmpty() && it != screen },
                    anchorsUnderSheet = { callbacks.anchorsUnderSheet() },
                )
                pinsLayer?.onContentChanged = { safely("samples") { updateSamples() } }
            }
        } catch (t: Throwable) {
            failed("pins setup", t)
            pinsLayer?.release()
            pinsLayer = null
        }
        // App Review's review pins and tip: whatever the pins setting (its own gates), after the numbered pins.
        try {
            val review = callbacks.reviewSetup() ?: return
            reviewLayer = ReviewPinsLayer(this, shot, theme, screenTheme, review, callbacks::emit)
        } catch (t: Throwable) {
            failed("review pins setup", t)
            reviewLayer?.release()
            reviewLayer = null
        }
    }

    /** While a pin's thread or the filters show, the "Tap anywhere" hint stays hidden (it would cover them). */
    private var tapHintSuppressed = false

    fun setTapHintSuppressed(suppressed: Boolean) {
        if (tapHintSuppressed == suppressed) return
        tapHintSuppressed = suppressed
        applyStage(animate = false)
    }

    /** `403 feature_off`: pins go quietly, and pin mode is pins-off pin mode. */
    fun onPinsOff() {
        pinsLayer = null
        syncSentTargets()
        applyInsets()
        safely("samples") { updateSamples() }
    }

    // ---- Sample feedback ----

    /**
     * Shows or hides Sample feedback for what pin mode has on this screen now: pins take the screen at once (the samples
     * go, their card too); the samples show only once this screen's pins are known to be none, and not beside a comment
     * already sent in this pin mode. Shown, they hide (and their card closes) outside placing and while drawing.
     */
    fun updateSamples() {
        val setup = session.samples
        val shot = screenshot
        val pins = pinsLayer
        val shows = SandboxSamples.shows(
            on = setup != null,
            screenshotMode = shot != null && session.mode == OverlayMode.SCREENSHOT,
            pinsLoading = pins?.isLoading == true,
            // App Review's team pins and its tip count as pin mode's own too (they'd share the screen and its bottom).
            pinsShown = (pins?.pinCount ?: 0) + (reviewLayer?.pinCount ?: 0) + (if (reviewLayer?.isAskShowing == true) 1 else 0),
            ownSent = session.sent.count { !it.undone },
            alreadyShown = samplesLayer != null || session.samplesShowing,
        )
        if (!shows || setup == null || shot == null) {
            session.samplesShowing = false
            val layer = samplesLayer ?: return
            samplesLayer = null
            val cardWasOpen = layer.isCardOpen
            layer.release()
            if (cardWasOpen) sampleCardToggled(false)
            return
        }
        val layer = samplesLayer ?: SandboxSamplesLayer(
            this, shot, screenTheme, theme, setup, FeedbackFlow.mainScheduler, callbacks::emit,
            navBarTop = navBarTopHere(), countsShown = !session.samplesShownCounted,
        ).also {
            session.samplesShownCounted = true
            session.samplesShowing = true
            samplesLayer = it
            if (controlsFaded) it.fadeViews().forEach { v -> v.alpha = 0f }
        }
        // As designed: the sample pins stay while the person's own comment is written (display only, behind the dock); they
        // step aside while drawing and outside pin mode's stages.
        val stage = session.stage
        val pinMode = stage == Stage.PLACING || stage == Stage.PINNED || stage == Stage.COMPOSING
        layer.setHidden(!pinMode || session.toolboxOpen || session.drawingFromDock)
        layer.setComposing(stage != Stage.PLACING)
    }

    /** Where the app's tab bar's top (read when pin mode opened, on the screen) is in this view, or null. */
    private fun navBarTopHere(): Float? {
        val onScreen = session.navBarTopOnScreen ?: return null
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return onScreen - loc[1]
    }

    /** Where Sample feedback's views go: over the screenshot and the person's sent pins, under the controls. */
    fun samplesInsertIndex(): Int {
        val after = sentMarkers ?: screenshot
        return if (after != null) indexOfChild(after) + 1 else 0
    }

    /** A sample card opened or closed: the hint (and the tour's tap tip) hide while one is open. */
    fun sampleCardToggled(open: Boolean) {
        setTapHintSuppressed(open || pinsLayer?.isFiltersOpen == true)
    }

    /** The person's comment went: Sample feedback's 🔥 and sample reply land on it (on screen only). */
    fun samplesCommentSent(pin: NormalizedPoint?, comment: String) {
        safely("samples") { samplesLayer?.commentSent(pin, comment) }
        syncSentTargets()
    }

    /**
     * A tap on [sent]'s pin while Sample feedback's "Your feedback" box is that pin's: the box opens again (true), as
     * it did at Send; false when the box isn't this pin's (its thread opens instead).
     */
    fun samplesOpenOwn(sent: SentComment): Boolean = safelyOr("samples own pin open", false) { samplesLayer?.openOwn(sent.pin) == true }

    /** [sent] landed: Sample feedback's "Your feedback" box was its pin's only until now, and closes. */
    fun samplesOwnLanded(sent: SentComment) {
        safely("samples") { samplesLayer?.ownLanded(sent.pin) }
        syncSentTargets()
    }

    /** [sent] was deleted before it landed: its "Your feedback" box goes, as after Undo. */
    fun samplesSentGone(sent: SentComment) {
        safely("samples") { if (samplesLayer?.isOwnPin(sent.pin) == true) samplesCommentUndone() else updateSamples() }
    }

    /** The comment came back (Undo, or a failure put it back): its sample card and timed reply go. */
    fun samplesCommentUndone() {
        safely("samples") {
            samplesLayer?.commentUndone()
            updateSamples()
        }
    }

    /** Places a 48 dp target so its 36 dp shape covers [visual] (view pixels), from the top left whatever the direction. */
    private fun placeAbsolute(v: View, visual: Box, touchInset: Int) {
        val lp = v.layoutParams as? LayoutParams ?: return
        // Absolute (left and top) in both directions: the strip's layout already mirrored the sides.
        val next = LayoutParams(lp.width, lp.height, Gravity.TOP or Gravity.LEFT)
        next.leftMargin = Math.round(visual.left) - touchInset
        next.topMargin = Math.round(visual.top) - touchInset
        v.layoutParams = next
    }

    /** The cutout's rectangles in view pixels (the device tests' check that no strip control sits below it). */
    val cutoutBoxes: List<Box> get() = cutouts.map { Box(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) }

    private fun setSheetUp(up: Boolean, animate: Boolean, force: Boolean = false) {
        if (!force && up == sheetShown) {
            updateSheetTop(animate)
            return
        }
        sheetShown = up
        session.sheetUp = up
        val h = (sheet.height.takeIf { it > 0 } ?: (height / 2)).toFloat() + dpF(16f)
        sheet.animate().cancel()
        if (up) {
            sheet.visibility = View.VISIBLE
            if (animate && animationsEnabled(context) && isLaidOut) {
                if (sheet.translationY == 0f) sheet.translationY = h
                sheet.animate().translationY(0f).setDuration(280).setInterpolator(DecelerateInterpolator()).start()
            } else {
                sheet.translationY = 0f
            }
        } else {
            sheet.translationY = h
            sheet.visibility = View.INVISIBLE
        }
        updateSheetTop(animate)
    }

    private fun updateSheetTop(animate: Boolean) {
        val top = when {
            height <= 0 -> null
            sheetShown -> sheet.top.toFloat().coerceAtMost(height.toFloat())
            // The frozen screen moves up just enough to keep the pin above the dock.
            dock.visibility == VISIBLE && dock.height > 0 -> dock.top.toFloat().coerceAtMost(height.toFloat())
            else -> null
        }
        screenshot?.setSheetTop(top, animate)
        placeAdjustTip()
    }

    // ---- The toast, the sent pins, the screenshot confirm ----

    /** Shows the Sent toast with [textRes], with Undo while [withUndo]; it hides with [hideToast]. */
    fun showToast(textRes: Int, withUndo: Boolean, withDismiss: Boolean = true, undoDescription: Int = R.string.pintiv_toast_undo_description) {
        val t = toast ?: return
        t.show(textRes, withUndo, withDismiss, undoDescription)
        t.visibility = VISIBLE
        placeToast()
        // Placed again once the dock and the Done bar have their final heights (the keyboard may still be moving).
        post { safely("toast") { placeToast() } }
    }

    fun hideToast() {
        toast?.visibility = GONE
        safely("pill place") { PillPresenter.reposition() }
    }

    /**
     * The tops (px, in this view) of the controls showing at the bottom now: the Sent toast (with its Undo) when it
     * sits at the bottom, the Done bar and the dock. The offline pills go above them ([PillPlacement]).
     */
    fun bottomControlTops(): List<Int> {
        val out = ArrayList<Int>(3)
        fun add(v: View?) {
            if (v == null || v.visibility != VISIBLE || v.height <= 0) return
            // Its laid-out place, never a frame of an animation (a slide in or out): where it ends up.
            out.add(v.top)
        }
        toast?.let { t -> if (((t.layoutParams as? LayoutParams)?.gravity ?: 0) and Gravity.BOTTOM == Gravity.BOTTOM) add(t) }
        add(redropPill)
        add(dock)
        return out
    }

    val isToastShown: Boolean get() = toast?.visibility == VISIBLE

    /** The toast's words now (debug API). */
    fun toastMessage(): String? = toast?.message?.text?.toString()

    /**
     * The toast sits above the navigation bar. While the dock shows (after
     * Undo, the comment is back in it), it sits at the top under the strip instead, clear of the pin above the dock.
     */
    private fun placeToast() {
        val t = toast ?: return
        val lp = t.layoutParams as? LayoutParams ?: return
        val dockUp = dock.visibility == VISIBLE
        val gravity = Gravity.CENTER_HORIZONTAL or (if (dockUp) Gravity.TOP else Gravity.BOTTOM)
        val top = if (dockUp) Math.round(stripBottom()).coerceAtLeast(safe.top) + dp(12) else 0
        val bottom = if (dockUp) 0 else safe.bottom + dp(16)
        if (lp.gravity != gravity || lp.topMargin != top || lp.bottomMargin != bottom) {
            lp.gravity = gravity
            lp.topMargin = top
            lp.bottomMargin = bottom
            t.layoutParams = lp
        }
        // An offline pill showing over the overlay moves above the toast (once it's laid out).
        safely("pill place") { PillPresenter.reposition() }
        post { safely("pill place") { PillPresenter.reposition() } }
    }

    /** The sent pins that can be tapped now (debug API). */
    val sentPinTargets: Int get() = sentTargets.size

    /** The sent pins changed (a send, an Undo, a delete or an archive). */
    fun refreshSentMarkers() {
        sentMarkers?.markers = session.sent
        syncSentTargets()
    }

    /**
     * One tap target per sent pin that opens ([InstantPins.opens]), while placing and not drawing (as the pins): a tap
     * opens its thread (or Sample feedback's "Your feedback" box), and TalkBack reaches it as a pin.
     */
    private fun syncSentTargets() {
        val markers = sentMarkers
        // Not while the pin waits to drop again: the next tap is the kept comment's pin.
        val want = if (markers != null && screenshot != null && session.stage == Stage.PLACING && !session.toolboxOpen && session.redrop == null) {
            // Only where a tap does something: with pins on (its thread), or its Sample feedback box.
            session.sent.filter { InstantPins.opens(it) && (pinsLayer != null || samplesLayer?.isOwnPin(it.pin) == true) }
        } else {
            emptyList()
        }
        if (sentTargets.map { it.sent } != want) {
            sentTargets.forEach { removeView(it) }
            sentTargets.clear()
            if (markers == null) return
            val at = indexOfChild(markers) + 1
            for ((i, sent) in want.withIndex()) {
                val t = SentPinTarget(context, sent) { safely("sent pin") { FeedbackFlow.sentPinTapped(session, sent) } }
                addView(t, at + i, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.LEFT))
                sentTargets.add(t)
            }
        }
        placeSentTargets()
    }

    /** The targets follow their markers (zoom, pan, the shift above the dock). */
    private fun placeSentTargets() {
        val shot = screenshot ?: return
        for (t in sentTargets) {
            val p = t.sent.pin
            val at = if (p != null) shot.normalizedToView(p.x, p.y) else null
            if (at == null) {
                t.visibility = GONE
                continue
            }
            t.visibility = VISIBLE
            t.translationX = at.first - dp(24)
            // The marker's circle sits above its tip (see SentMarkersView).
            t.translationY = at.second - dpF(14f) - dp(24)
        }
    }

    /** Puts the pin back at [p] (Undo brings the comment back where it was). */
    fun restorePin(p: NormalizedPoint) {
        val pins = session.pins ?: return
        pins.place(ImagePoint((p.x * pins.width).toFloat(), (p.y * pins.height).toFloat()))
        session.draft?.pin = pins.normalized()
        screenshot?.invalidate()
        updatePinProxy()
        // The frozen screen moves up again if the dock would cover the pin.
        post { safely("restore pin") { updateSheetTop(animate = true) } }
    }

    /** Forgets the pin for the next comment (after a send), without the "pin removed" announcement. */
    fun clearPinForNext() {
        session.pins?.remove()
        session.draft?.pin = null
        screenshot?.invalidate()
        updatePinProxy()
        post { safely("clear pin") { updateSheetTop(animate = true) } }
    }

    /** "Send without the screenshot?": Keep it is the default; back and a tap outside keep it too. */
    fun askScreenshot(hidePart: Boolean) {
        if (shotConfirm != null) return
        hideKeyboard()
        val v = ScreenshotConfirmView(context, theme, hidePart) { choice ->
            closeScreenshotConfirm()
            callbacks.onScreenshotChoice(choice)
        }
        v.translationZ = dpF(32f)
        shotConfirm = v
        addView(v, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        v.post { safely("confirm dialog a11y") { v.card.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) } }
    }

    /** Closes the confirm (back: the default, Keep it). True when it was open. */
    fun closeScreenshotConfirm(): Boolean {
        val v = shotConfirm ?: return false
        shotConfirm = null
        removeView(v)
        return true
    }

    val isScreenshotConfirmShown: Boolean get() = shotConfirm != null

    /** A control of the dock's UI on screen (debug API and device tests): its centre, or null when it isn't shown. */
    fun dockControlCenterOnScreen(name: String): IntArray? {
        val v: View = when {
            // The thumbnails: "dockRemoveImage1" is the first image's remove ×.
            name.startsWith("dockRemoveImage") -> name.removePrefix("dockRemoveImage").toIntOrNull()?.let { dock.removeImageButton(it) }
            name == "dockThumbnail1" -> (dock.removeImageButton(1)?.parent as? ViewGroup)?.getChildAt(0)
            else -> null
        } ?: when (name) {
            "dockField" -> dock.comment
            "dockSend" -> dock.send
            "dockScreenshot" -> dock.screenshotChip
            "dockUpdates" -> dock.updatesChip
            "dockUpdatesPopover" -> updatesPopover
            "dockImages" -> dock.imagesChip
            "dockDraw" -> dock.drawChip
            "dockClose" -> dock.closeButton
            "dockGrabber" -> dock.grabber
            "redropPill" -> redropPill
            "discardPromptKeep" -> discardComment?.keep
            "discardPromptDiscard" -> discardComment?.discard
            "discardPromptCard" -> discardComment?.card
            "dockSimilarUpvote" -> dock.similarUpvote
            "dockPoweredBy" -> dock.poweredBy
            "toastUndo" -> toast?.undo
            "toastDismiss" -> toast?.dismiss
            "confirmRemove" -> shotConfirm?.remove
            "confirmHide" -> shotConfirm?.hide
            "confirmKeep" -> shotConfirm?.keep
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    // ---- ScreenshotView.Listener ----

    override fun onPinChanged(isNew: Boolean, viaAccessibility: Boolean) {
        // The tour: a dropped pin is the pin-mode tip's step (and the comment-box tip comes with the sheet); moving it
        // is the comment-box tip's.
        if (isNew) tapTipStepDone() else adjustTipStepDone()
        val before = session.draft?.pin
        val placed = session.pins?.normalized()
        session.draft?.pin = placed
        // What the pin points at, read from the app's view tree behind the frozen screen: once per drop or move.
        session.draft?.anchorJson = placed?.let { p -> session.anchors?.anchorAt(p.x, p.y)?.toJson() }
        if (isNew) callbacks.onPinPlaced()
        // A pin drops (a tap in pin mode, or a tap moving it with the sheet lowered); a drag's end isn't a drop (its
        // start had its own haptic).
        val byDrag = screenshot?.lastChangeByDrag == true
        if (isNew || (session.lowered && !viaAccessibility && !byDrag)) Haptics.pinDropped(screenshot)
        if (!isNew && session.lowered) callbacks.onPinMovedWhileLowered()
        nudge?.onPinChanged(isNew, viaAccessibility, before, placed)
        updatePinProxy()
        val n = session.pins?.normalized()
        if (viaAccessibility && n != null) {
            val text = context.getString(R.string.pintiv_pin_placed, percent(n.x), percent(n.y))
            pinProxy?.let { proxy ->
                proxy.post {
                    safely("pin a11y") {
                        @Suppress("DEPRECATION")
                        proxy.announceForAccessibility(text)
                        if (isNew) proxy.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
                    }
                }
            }
        }
    }

    override fun onPinRemoved(viaAccessibility: Boolean) {
        session.draft?.pin = null
        callbacks.onPinRemoved()
        updatePinProxy()
        if (viaAccessibility) {
            @Suppress("DEPRECATION")
            screenshot?.announceForAccessibility(context.getString(R.string.pintiv_pin_removed))
        }
    }

    override fun onPinMoved() {
        nudge?.onPinMoved()
        drawingLayer?.onScreenshotMoved()
        // The sent pins move with the frozen screen (zoom, pan, the shift above the dock).
        sentMarkers?.invalidate()
        placeSentTargets()
        updatePinProxy()
        pinsLayer?.reposition()
        reviewLayer?.reposition()
        samplesLayer?.reposition()
    }

    /** A finger is down to drop or drag the pin: ×, the pins' controls and the hint fade, so any spot can be pinned. */
    override fun onFingerDown() {
        // Also with the dock up (the pin can be dragged while the comment is written).
        if (session.stage != Stage.PLACING && session.stage != Stage.PINNED && session.stage != Stage.COMPOSING) return
        // Nudging the pin with the comment on the keyboard: × and the filter button stay, as its frames draw them.
        if (session.stage == Stage.COMPOSING && !session.lowered && keyboardUp()) return
        fadeControls(0f)
    }

    override fun onFingerUp() = fadeControls(1f)

    private fun fadeControls(to: Float) {
        // Sample feedback's label fades too (it takes no touches either way).
        samplesLayer?.fadeViews()?.forEach { v ->
            v.animate().cancel()
            if (!animationsEnabled(context)) v.alpha = to else v.animate().alpha(to).setDuration(if (to == 0f) 120 else 200).start()
        }
        val scrolling = isScrolling
        for (v in listOfNotNull(cancel, pill, tapTip) + extraFadeViews()) {
            val hint = v === pill || v === tapTip
            // While the app scrolls, only the hint hides (until the screen froze again); ×, the filters, the stepper and
            // the edge markers stay, as the pins do.
            val target = when {
                scrolling && hint -> 0f
                scrolling -> 1f
                else -> to
            }
            // Faded, they take no touches: a second finger near a corner reaches the screenshot (a pinch), not them.
            if (!hint) v.isClickable = target > 0f
            v.animate().cancel()
            if (!animationsEnabled(context)) {
                v.alpha = target
            } else {
                v.animate().alpha(target).setDuration(if (target == 0f) 120 else 200).start()
            }
        }
    }

    /** Whether the top controls are faded out (debug API). */
    val controlsFaded: Boolean get() = cancel.alpha < 0.5f

    val isMagnifierShowing: Boolean get() = screenshot?.isMagnifierShowing == true

    fun magnifierCenterOnScreen(): IntArray? = screenshot?.magnifierCenterOnScreen()

    private fun cutoutRects(insets: android.view.WindowInsets): List<PxRect> = try {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            insets.displayCutout?.boundingRects?.map { PxRect(it.left, it.top, it.right, it.bottom) } ?: emptyList()
        } else {
            emptyList()
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** The display's own corners, per corner (API 31+); square where none is reported (the display clips them). */
    private fun cornerRadiiOf(insets: android.view.WindowInsets): FloatArray = try {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            fun r(pos: Int) = insets.getRoundedCorner(pos)?.radius
            BorderCorners.radii(
                r(android.view.RoundedCorner.POSITION_TOP_LEFT),
                r(android.view.RoundedCorner.POSITION_TOP_RIGHT),
                r(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT),
                r(android.view.RoundedCorner.POSITION_BOTTOM_LEFT),
                android.os.Build.VERSION.SDK_INT,
            )
        } else {
            FloatArray(4)
        }
    } catch (_: Throwable) {
        FloatArray(4)
    }

    /** The border's corner radii now (debug API). */
    val borderCornerRadii: FloatArray get() = cornerRadii.copyOf()

    private fun updatePinProxy() {
        val proxy = pinProxy ?: return
        val shot = screenshot ?: return
        val tip = shot.pinTip()
        val n = session.pins?.normalized()
        if (tip == null || n == null || (session.stage != Stage.PINNED && session.stage != Stage.PLACING)) {
            proxy.visibility = View.GONE
            return
        }
        proxy.visibility = View.VISIBLE
        val size = dp(48)
        proxy.translationX = tip.first - size / 2f
        proxy.translationY = tip.second - shot.pin.height / 2f - size / 2f
        proxy.contentDescription = context.getString(R.string.pintiv_pin_description, percent(n.x), percent(n.y))
    }

    /** Where the pin's tip is on screen (debug API), or null. */
    fun pinTipOnScreen(): IntArray? {
        val tip = screenshot?.pinTip() ?: return null
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return intArrayOf(loc[0] + Math.round(tip.first), loc[1] + Math.round(tip.second))
    }

    /** The on-screen center of a named control when it's shown (debug API, for the samples' device tests). */
    fun controlCenterOnScreen(name: String): IntArray? {
        // The dock, the toast, the Done bar and the screenshot confirm.
        if (name.startsWith("dock") || name.startsWith("toast") || name.startsWith("confirm") || name.startsWith("discardPrompt")) {
            return dockControlCenterOnScreen(name)
        }
        // The old comment sheet's names, for the dock's controls while it shows (the device tests from before it).
        if (dock.visibility == VISIBLE) {
            val alias = when (name) {
                "comment" -> "dockField"
                "send", "tryAgain" -> "dockSend"
                "updates" -> "dockUpdates"
                "thumbnail" -> "dockScreenshot"
                // The old failure's Close: × keeps the failed comment, as Close did.
                "close" -> return if (session.send?.state == SendState.FAILED) controlCenterOnScreen("cancel") else null
                "draw" -> "dockDraw"
                "poweredBy" -> "dockPoweredBy"
                "similarUpvote0" -> "dockSimilarUpvote"
                else -> null
            }
            if (alias != null) return dockControlCenterOnScreen(alias)
        }
        if (name.startsWith("pins.")) return pinsLayer?.controlCenterOnScreen(name.removePrefix("pins."))
        // A comment sent in this pin mode, by its order (from 0): its pin's tap target.
        if (name.startsWith("sentPin.")) {
            val t = name.removePrefix("sentPin.").toIntOrNull()?.let { sentTargets.getOrNull(it) } ?: return null
            if (!t.isShown || t.width == 0) return null
            val loc = IntArray(2)
            t.getLocationOnScreen(loc)
            return intArrayOf(loc[0] + t.width / 2, loc[1] + t.height / 2)
        }
        if (name.startsWith("review.")) return reviewLayer?.controlCenterOnScreen(name.removePrefix("review."))
        if (name.startsWith("samples.")) return samplesLayer?.controlCenterOnScreen(name.removePrefix("samples."))
        if (name.startsWith("draw") || name.startsWith("color.")) return drawingLayer?.controlCenterOnScreen(name)
        if (name == "poweredBy") return composer.poweredBy.takeIf { it.isShown && it.width > 0 }?.let { v ->
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
        }
        if (name.startsWith("similarUpvote")) return composer.similar.upvoteCenterOnScreen(name.removePrefix("similarUpvote").toIntOrNull() ?: 0)
        if (name == "loweredContinue" || name == "loweredBar" || name == "sheetHandle") return loweredControlCenterOnScreen(name)
        if (name == "tour.tap.button" || name == "tour.adjust.button" || name == "tour.tap" || name == "tour.adjust") {
            val tip = if (name.startsWith("tour.tap")) tapTip else adjustTip
            val v: View = (if (name.endsWith(".button")) tip?.button else tip) ?: return null
            if (!v.isShown || v.width == 0) return null
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
        }
        val v: View = when (name) {
            "prompt" -> pill
            "cancel" -> cancel
            "removeShot" -> composer.removeShot
            "comment" -> composer.comment
            "thumbnail" -> composer.thumbnail
            "send" -> composer.send
            "tryAgain" -> composer.tryAgain
            "close" -> composer.close
            "chipIdea" -> composer.ideaChip
            "chipProblem" -> composer.problemChip
            "updates" -> composer.updatesRow
            "reviewImage" -> review?.image
            "reviewDone" -> review?.findButton(R.string.pintiv_done)
            "hideArea" -> review?.findButton(R.string.pintiv_hide_area)
            "removeScreenshot" -> review?.findButton(R.string.pintiv_remove_screenshot)
            "signInField" -> signIn?.field
            "google" -> signIn?.googleButton
            "signInPrimary" -> signIn?.primary
            "notNow" -> signIn?.notNow
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    private fun percent(v: Double): Int = Math.round(v * 100).toInt()

    // ---- The intro tour's pin-mode tip and comment-box tip ----

    /**
     * The pin-mode tip ("Tap the spot your feedback is about…"), in place of "Tap anywhere to leave feedback"; null
     * when not on show.
     */
    var tapTip: TourBubbleView? = null
        private set

    /** The comment-box tip ("Drag the pin to move it."), above the dock; null when not on show. */
    var adjustTip: TourBubbleView? = null
        private set

    /** Each tip is offered once per overlay (the tour decides whether it shows at all). */
    /** The pin-mode tip was offered (a rebuilt overlay carries it over, so it's offered once a pin mode). */
    var tapTipOffered = false
    private var adjustTipOffered = false

    /** The tour's bubble colors: the hint's (the app's inverse surface; dark mode's light one). */
    private fun tipColors(): Pair<Int, Int> {
        val palette = ChooserPalette.of(screenTheme, ChooserPalette.isNight(context))
        return palette.hint to palette.onHint
    }

    /**
     * The pin-mode tip shows where the hint pill would (pin mode, before a pin, nothing over it), the first time the
     * tour allows it.
     */
    private fun updateTapTip(stage: Stage) {
        val shot = screenshot
        val wanted = shot != null && stage == Stage.PLACING && session.pins?.hasPin != true && !tapHintSuppressed && !session.toolboxOpen &&
            session.upvoteInstead?.isHolding != true &&
            session.redrop == null
        if (tapTip == null && !tapTipOffered && wanted && Tour.shouldShow(TourTip.TAP)) {
            tapTipOffered = true
            val (bubble, onBubble) = tipColors()
            val tip = TourBubbleView.pinModeTip(context, TourTip.TAP, bubble, onBubble) { skipTips(TourTip.TAP) }
            tip.elevation = dpF(3f)
            tapTip = tip
            // Under the sheet and the strip's ×, over the screenshot and the pins.
            addView(tip, indexOfChild(sheet).coerceAtLeast(0), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
            Tour.markShown(TourTip.TAP)
            placeTapTip()
            tip.post { safely("tour tap") { tip.announce() } }
        }
        val tip = tapTip ?: return
        tip.visibility = if (wanted) VISIBLE else GONE
        // The pin-mode tip replaces the hint (and pinHere's pointer).
        pill?.visibility = GONE
    }

    /**
     * The pin-mode tip's place: pointing at pinHere's button when there is one, else centered where the hint pill sits.
     */
    private fun placeTapTip() {
        val tip = tapTip ?: return
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val maxW = TourLayout.maxWidth(width.toFloat(), safe.left.toFloat(), safe.right.toFloat(), density)
        val w = TourBubbleSpec.widthPx(TourTip.TAP, Math.round(maxW), density)
        val from = session.spreadFrom
        if (from != null) {
            tip.pointer = TourPointer.UP
            val bh = tip.bubbleHeightFor(w).toFloat() + TourBubbleSpec.POINTER_HEIGHT_DP * density
            val origin = IntArray(2).also { getLocationOnScreen(it) }
            val p = PromptPlacement.place(
                from.exactCenterX() - origin[0], (from.top - origin[1]).toFloat(), (from.bottom - origin[1]).toFloat(),
                w.toFloat(), bh, width.toFloat(), height.toFloat(),
                safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), safe.bottom.toFloat(), stripBottom(), density,
            )
            tip.pointer = if (p.pointerUp) TourPointer.UP else TourPointer.DOWN
            // The placement leaves room for a separate pointer: the bubble's own pointer sits in that room.
            val pointerH = TourBubbleSpec.POINTER_HEIGHT_DP * density
            val top = if (p.pointerUp) p.top - pointerH else p.top + pointerH
            setTip(tip, p.left, top.coerceAtLeast(safe.top.toFloat()), w, p.pointerX - p.left)
        } else {
            tip.pointer = TourPointer.NONE
            val bh = tip.bubbleHeightFor(w).toFloat()
            val cy = height * 0.68f
            val p = TourLayout.centered(
                width / 2f, cy, w.toFloat(), bh, width.toFloat(), height.toFloat(),
                safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), safe.bottom.toFloat(),
                stripBottom() + dpF(16f), density,
            )
            setTip(tip, p.left, p.top, Math.round(p.width), p.pointerX)
        }
    }

    private fun setTip(tip: TourBubbleView, left: Float, top: Float, width: Int, pointerX: Float) {
        (tip.layoutParams as? LayoutParams)?.let {
            if (it.width != width || it.gravity != (Gravity.TOP or Gravity.LEFT)) {
                it.width = width
                it.gravity = Gravity.TOP or Gravity.LEFT
                it.setMargins(0, 0, 0, 0)
                tip.layoutParams = it
            }
        }
        tip.translationX = left
        tip.translationY = top
        tip.pointerX = pointerX
    }

    /** A pin dropped: the pin-mode tip's step is done, and it goes. */
    private fun tapTipStepDone() {
        val tip = tapTip ?: return
        removeTip(tip)
        tapTip = null
        Tour.done(TourTip.TAP)
    }

    /**
     * The comment-box tip shows when the comment sheet first rises with a pin placed, the first time the tour allows
     * it.
     */
    private fun updateAdjustTip(stage: Stage, sheetUp: Boolean, lowered: Boolean) {
        if (lowered) {
            // Lowering the sheet is the comment-box tip's step.
            adjustTipStepDone()
            return
        }
        val wanted = screenshot != null && session.pins?.hasPin == true && sheetUp && (stage == Stage.PINNED || stage == Stage.COMPOSING)
        if (adjustTip == null && !adjustTipOffered && wanted && Tour.shouldShow(TourTip.ADJUST)) {
            adjustTipOffered = true
            val (bubble, onBubble) = tipColors()
            val tip = TourBubbleView.pinModeTip(context, TourTip.ADJUST, bubble, onBubble) { skipTips(TourTip.ADJUST) }
            tip.elevation = dpF(3f)
            tip.pointer = TourPointer.DOWN
            adjustTip = tip
            addView(tip, indexOfChild(sheet).coerceAtLeast(0), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
            Tour.markShown(TourTip.ADJUST)
            post { safely("tour adjust") { placeAdjustTip() } }
            // After the sheet's rise (280 ms).
            postDelayed({ safely("tour adjust") { placeAdjustTip() } }, 320)
            tip.post { safely("tour adjust") { tip.announce() } }
        }
        adjustTip?.visibility = if (wanted) VISIBLE else GONE
    }

    /** The comment-box tip's place: right above the comment sheet, its pointer at the sheet's handle. */
    private fun placeAdjustTip() {
        val tip = adjustTip ?: return
        if (dock.visibility == VISIBLE) return placeAdjustTipAboveDock(tip)
        if (width <= 0 || height <= 0 || sheet.height <= 0) return
        val density = resources.displayMetrics.density
        val maxW = TourLayout.maxWidth(width.toFloat(), safe.left.toFloat(), safe.right.toFloat(), density)
        val w = TourBubbleSpec.widthPx(TourTip.ADJUST, Math.round(maxW), density)
        val bh = tip.bubbleHeightFor(w).toFloat()
        val handle = sheet.handleView
        val handleX = sheet.left + handle.left + handle.width / 2f
        val topLimit = (lastStrip?.cancel?.bottom ?: 0f) + dpF(8f)
        val p = TourLayout.aboveSheet(
            sheet.top + sheet.translationY, handleX, w.toFloat(), bh, width.toFloat(),
            safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), topLimit, density,
        )
        setTip(tip, p.left, p.top, Math.round(p.width), p.pointerX)
    }

    /** The Updates popover ("Updates go to …"), above the dock and pointing at the Updates chip; null when not on show. */
    var updatesPopover: UpdatesPopoverView? = null
        private set

    /**
     * Shows the Updates popover while the session asks for it and its chip shows in the dock; removes it otherwise.
     * Excluded from capture: the email never reaches a screenshot.
     */
    private fun updateUpdatesPopover() {
        val text = if (session.updatesPopover) callbacks.updatesPopoverText() else null
        val wanted = text != null && dock.visibility == VISIBLE && dock.updatesChip.visibility == VISIBLE
        val existing = updatesPopover
        if (!wanted || text == null) {
            if (existing != null) {
                removeTip(existing)
                updatesPopover = null
            }
            return
        }
        val v = existing ?: run {
            val (bubble, onBubble) = tipColors()
            UpdatesPopoverView(context, bubble, onBubble) { callbacks.onUpdatesPopoverTapped() }.also {
                it.elevation = dpF(4f)
                it.visibility = INVISIBLE
                addView(it, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
                updatesPopover = it
            }
        }
        v.bind(text.first, text.second)
        // Placed once the dock (and its chips) are laid out.
        post { safely("updates popover") { placeUpdatesPopover() } }
    }

    /** Puts the Updates popover above the dock, its pointer on the Updates chip, inside the screen's margins. */
    private fun placeUpdatesPopover() {
        val v = updatesPopover ?: return
        val chip = dock.updatesChip
        if (width <= 0 || height <= 0 || dock.height <= 0 || chip.width <= 0) return
        val density = resources.displayMetrics.density
        val maxW = TourLayout.maxWidth(width.toFloat(), safe.left.toFloat(), safe.right.toFloat(), density)
        val w = minOf(Math.round(UpdatesRules.POPOVER_WIDTH_DP * density), Math.round(maxW)).coerceAtLeast(dp(120))
        val bh = v.bubbleHeightFor(w).toFloat()
        val me = IntArray(2)
        val at = IntArray(2)
        getLocationInWindow(me)
        chip.getLocationInWindow(at)
        val chipX = at[0] - me[0] + chip.width / 2f
        dock.getLocationInWindow(at)
        val dockTop = (at[1] - me[1]).toFloat()
        val topLimit = (lastStrip?.cancel?.bottom ?: 0f) + dpF(8f)
        val p = TourLayout.aboveSheet(
            dockTop, chipX, w.toFloat(), bh, width.toFloat(),
            safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), topLimit, density,
        )
        (v.layoutParams as? LayoutParams)?.let {
            val pw = Math.round(p.width)
            if (it.width != pw) {
                it.width = pw
                v.layoutParams = it
            }
        }
        v.translationX = p.left
        v.translationY = p.top
        v.pointerX = p.pointerX
        if (v.visibility != VISIBLE) v.visibility = VISIBLE
    }

    /** The comment-box tip above the dock, its pointer at the comment field. */
    private fun placeAdjustTipAboveDock(tip: TourBubbleView) {
        if (width <= 0 || height <= 0 || dock.height <= 0) return
        val density = resources.displayMetrics.density
        val maxW = TourLayout.maxWidth(width.toFloat(), safe.left.toFloat(), safe.right.toFloat(), density)
        val w = TourBubbleSpec.widthPx(TourTip.ADJUST, Math.round(maxW), density)
        val bh = tip.bubbleHeightFor(w).toFloat()
        val field = dock.comment
        val fieldX = dock.left + field.left + (field.parent as? View)?.left.let { it ?: 0 } + field.width / 2f
        val topLimit = (lastStrip?.cancel?.bottom ?: 0f) + dpF(8f)
        val p = TourLayout.aboveSheet(
            dock.top.toFloat(), fieldX, w.toFloat(), bh, width.toFloat(),
            safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), topLimit, density,
        )
        setTip(tip, p.left, p.top, Math.round(p.width), p.pointerX)
    }

    /** The person did what the comment-box tip asks (typed, moved the pin, lowered the sheet): it goes, done. */
    fun adjustTipStepDone() {
        val tip = adjustTip ?: return
        removeTip(tip)
        adjustTip = null
        Tour.done(TourTip.ADJUST)
    }

    /** Something was typed in the comment box: the comment-box tip's step. */
    fun onCommentTyped(text: String) {
        if (text.isNotEmpty()) adjustTipStepDone()
    }

    /** "Skip tips": the three step tips end for good; the plain hint comes back in pin mode. */
    private fun skipTips(from: TourTip) {
        tapTip?.let { removeTip(it) }
        adjustTip?.let { removeTip(it) }
        tapTip = null
        adjustTip = null
        Tour.skip(from)
        applyStage(animate = false)
    }

    private fun removeTip(tip: View) {
        try {
            tip.animate().cancel()
            removeView(tip)
        } catch (_: Throwable) {
        }
    }
}

/** Feedback mode's ×: a 36 dp white circle with a close icon, in a 48 dp touch target. */
@SuppressLint("ViewConstructor")
internal class CancelButton(context: Context, theme: PintivTheme, onClick: () -> Unit) : ImageView(context) {
    init {
        setImageDrawable(IconDrawable(context, Icon.CLOSE, 12f, theme.onSurface))
        scaleType = ScaleType.CENTER
        val inset = dp(6)
        background = ripple(android.graphics.drawable.InsetDrawable(android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.OvalShape()).apply {
            paint.color = theme.surface
        }, inset), android.graphics.drawable.InsetDrawable(android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.OvalShape()), inset))
        elevation = dpF(2f)
        // The shadow follows the 36 dp circle, not the 48 dp touch target.
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) =
                safely("cancel outline") { outline.setOval(inset, inset, view.width - inset, view.height - inset) }
        }
        contentDescription = context.getString(R.string.pintiv_cancel_description)
        isClickable = true
        isFocusable = true
        setOnClickListener(safeClick("cancel tap") { onClick() })
    }
}

/**
 * The pin as TalkBack sees it: a transparent box over the pin, with actions to move it in steps and remove it. It
 * takes no touches, so drags reach the screenshot below.
 */
@SuppressLint("ViewConstructor")
internal class PinAccessibilityView(context: Context, private val shot: ScreenshotView) : View(context) {
    init {
        isFocusable = true
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        visibility = GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("pin proxy accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            for ((id, label) in ACTIONS) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, context.getString(label)))
            }
            if (shot.movePin != null) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.pintiv_action_nudge_pin, context.getString(R.string.pintiv_action_nudge_pin)))
            }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = safelyOr("pin proxy accessibility action", false) {
        val step = PinState.STEP
        when (action) {
            R.id.pintiv_action_move_up -> shot.stepPin(0f, -step)
            R.id.pintiv_action_move_down -> shot.stepPin(0f, step)
            R.id.pintiv_action_move_left -> shot.stepPin(-step, 0f)
            R.id.pintiv_action_move_right -> shot.stepPin(step, 0f)
            R.id.pintiv_action_remove_pin -> shot.removePinByAccessibility()
            R.id.pintiv_action_nudge_pin -> return@safelyOr shot.movePin?.invoke() == true
            else -> return@safelyOr super.performAccessibilityAction(action, arguments)
        }
        true
    }

    private companion object {
        val ACTIONS = listOf(
            R.id.pintiv_action_move_up to R.string.pintiv_action_move_up,
            R.id.pintiv_action_move_down to R.string.pintiv_action_move_down,
            R.id.pintiv_action_move_left to R.string.pintiv_action_move_left,
            R.id.pintiv_action_move_right to R.string.pintiv_action_move_right,
            R.id.pintiv_action_remove_pin to R.string.pintiv_action_remove_pin,
        )
    }
}

/**
 * A Material 3 bottom sheet: rounded top corners, a drag handle, and one page in a scroll view, as tall as its page
 * up to [maxHeightPx]. It keeps clear of the navigation bar and the keyboard, so the comment stays in view.
 */
@SuppressLint("ViewConstructor")
internal class SheetView(context: Context, theme: PintivTheme) : LinearLayout(context) {
    private val scroll = ScrollView(context)
    private val holder = FrameLayout(context)

    /** The page's heading, pinned above the scrolling page (it stays on screen while the page scrolls under it). */
    private val headerHolder = FrameLayout(context)
    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    /** The drag handle (debug API and TalkBack). */
    lateinit var handleView: View
        private set

    /** A drag down from the handle's area: ([dy] in pixels, done on release). Null: the sheet doesn't drag. */
    var onDragDown: ((Float, Boolean) -> Unit)? = null

    /** TalkBack's "Lower" on the handle. */
    var onLowerAction: (() -> Unit)? = null

    /** Kept for symmetry with the bar's drag (the sheet's drag offset is its translation). */
    var translationYOffset: Float = 0f

    private var dragDownY = 0f
    private var draggingDown = false
    private var dragFromTop = false
    private val dragSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    /** A drag that starts on the handle or the heading (above the scrolling page) moves the sheet down. */
    override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean = safelyOr("sheet intercept touch", false) {
        if (onDragDown == null) return@safelyOr super.onInterceptTouchEvent(ev)
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                dragDownY = ev.rawY
                draggingDown = false
                dragFromTop = ev.y < scroll.top || (scroll.scrollY == 0 && ev.y < scroll.top + dp(24))
            }
            android.view.MotionEvent.ACTION_MOVE -> if (dragFromTop && !draggingDown && ev.rawY - dragDownY > dragSlop) {
                draggingDown = true
                return@safelyOr true
            }
        }
        super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: android.view.MotionEvent): Boolean = safelyOr("sheet touch", true) {
        val cb = onDragDown
        if (cb != null) {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    dragDownY = ev.rawY
                    dragFromTop = ev.y < scroll.top
                    draggingDown = false
                }
                android.view.MotionEvent.ACTION_MOVE -> if (dragFromTop) {
                    if (!draggingDown && ev.rawY - dragDownY > dragSlop) draggingDown = true
                    if (draggingDown) {
                        cb(ev.rawY - dragDownY, false)
                        return@safelyOr true
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> if (draggingDown) {
                    draggingDown = false
                    cb(if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) ev.rawY - dragDownY else 0f, true)
                    return@safelyOr true
                }
            }
        }
        super.onTouchEvent(ev)
    }

    init {
        orientation = VERTICAL
        isClickable = true // the sheet takes its own touches: none reach the screenshot under it
        elevation = dpF(1f)
        val r = dpF(28f)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(theme.surface)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val handle = View(context).apply {
            background = rounded(withAlpha(theme.onSurfaceVariant, 0.4f), dpF(2f))
            // TalkBack: the handle has "Lower" (the sheet lowers to its bar so the pin can move).
            contentDescription = context.getString(R.string.pintiv_sheet_handle)
            accessibilityDelegate = object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    safely("sheet handle accessibility") {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        if (onLowerAction != null) {
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.pintiv_action_lower, context.getString(R.string.pintiv_action_lower)))
                        }
                    }
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean =
                    safelyOr("sheet handle accessibility action", false) {
                        if (action == R.id.pintiv_action_lower) {
                            onLowerAction?.invoke()
                            return@safelyOr true
                        }
                        super.performAccessibilityAction(host, action, args)
                    }
            }
        }
        handleView = handle
        addView(handle, LayoutParams(dp(32), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(16)
            bottomMargin = dp(24)
        })
        scroll.isFillViewport = false
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        scroll.addView(holder, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(headerHolder, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        // The page takes what's left under the heading (weight), so the heading is never pushed off the sheet.
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun setPage(page: View, header: View? = null) {
        val headerSame = (header == null && headerHolder.childCount == 0) || (headerHolder.childCount == 1 && headerHolder.getChildAt(0) === header)
        if (!headerSame) {
            headerHolder.removeAllViews()
            if (header != null) {
                (header.parent as? ViewGroup)?.removeView(header)
                headerHolder.addView(header, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            }
        }
        if (holder.childCount == 1 && holder.getChildAt(0) === page) return
        holder.removeAllViews()
        (page.parent as? ViewGroup)?.removeView(page)
        holder.addView(page, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        scroll.scrollTo(0, 0)
    }

    /** Scrolls the page to its end (debug API: the evidence of the comment sheet with Send and the footer). */
    fun scrollToEnd() {
        scroll.post { safely("sheet scroll") { scroll.scrollTo(0, holder.height) } }
    }

    /** The pinned heading's bounds on screen ([left, top, right, bottom]), or null when none shows (debug API). */
    fun headerOnScreen(): IntArray? {
        val h = headerHolder.getChildAt(0) ?: return null
        if (!h.isShown || h.height == 0) return null
        val loc = IntArray(2)
        h.getLocationOnScreen(loc)
        return intArrayOf(loc[0], loc[1], loc[0] + h.width, loc[1] + h.height)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            val avail = MeasureSpec.getSize(heightMeasureSpec)
            val cap = if (avail > 0) minOf(avail, maxHeightPx) else maxHeightPx
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        } catch (t: Throwable) {
            setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
            failed("sheet measure", t)
        }
    }

    fun setInsets(bottom: Int, left: Int, right: Int) {
        setPadding(left, 0, right, bottom + dp(16))
    }
}

internal fun ViewGroup.findButton(textRes: Int): View? {
    val label = context.getString(textRes)
    for (i in 0 until childCount) {
        val c = getChildAt(i)
        if (c is TextView && c.text?.toString() == label && c.isClickable) return c
        if (c is ViewGroup) c.findButton(textRes)?.let { return it }
    }
    return null
}

/** Hides or shows the status bar from the overlay's own window (transient on swipe while hidden). Never throws. */
internal object StatusBarControl {
    /** Dark icons ([dark]) or light ones on this window's status bar (API 23+; its own setting, not the app's). */
    @Suppress("DEPRECATION")
    fun setDarkIcons(view: View, dark: Boolean) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val c = view.windowInsetsController ?: return
                val flag = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                c.setSystemBarsAppearance(if (dark) flag else 0, flag)
            } else if (android.os.Build.VERSION.SDK_INT >= 23) {
                val decor = view.rootView ?: return
                val flag = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                decor.systemUiVisibility = if (dark) decor.systemUiVisibility or flag else decor.systemUiVisibility and flag.inv()
            }
        } catch (t: Throwable) {
            UiLog.w("status bar icons: ${t.javaClass.simpleName}")
        }
    }

    @Suppress("DEPRECATION")
    fun apply(view: View, hidden: Boolean) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val c = view.windowInsetsController ?: return
                if (hidden) {
                    c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    c.hide(android.view.WindowInsets.Type.statusBars())
                } else {
                    c.show(android.view.WindowInsets.Type.statusBars())
                }
            } else {
                val decor = view.rootView ?: return
                val flags = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                decor.systemUiVisibility = if (hidden) decor.systemUiVisibility or flags else decor.systemUiVisibility and flags.inv()
            }
        } catch (t: Throwable) {
            UiLog.w("status bar: ${t.javaClass.simpleName}")
        }
    }
}

/** The lowered sheet's rules. Pure, for the JVM tests. */
internal object LoweredRules {
    /** How far the handle must be dragged down to lower the sheet: a quarter of its height, at least 64 dp. */
    fun lowerThresholdPx(sheetHeight: Int, density: Float): Float = maxOf(sheetHeight / 4f, 64f * density)

    /** The bar's line of what's typed: the comment on one line (ellipsized by the view), nothing when it's blank. */
    fun preview(comment: String): String? = comment.trim().replace(Regex("\\s+"), " ").takeIf { it.isNotEmpty() }?.take(200)
}

/**
 * The lowered sheet's bar: "Your feedback", one line of what's typed (ellipsized; nothing when it's
 * empty) and a pintiv-blue "Continue". A tap on the bar or Continue, or a drag up, brings the full sheet back. TalkBack
 * reads it as one button, with "Expand".
 */
@SuppressLint("ViewConstructor")
internal class LoweredBar(
    context: Context,
    theme: PintivTheme,
    private val onContinue: () -> Unit,
    private val onDragUp: () -> Unit,
) : LinearLayout(context) {
    private val title = TextView(context).apply {
        setText(R.string.pintiv_lowered_title)
        style(Type.LABEL_LARGE, theme.onSurface)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val preview = TextView(context).apply {
        style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
        maxLines = 1
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val continueButton = PintivButton(context, theme, ButtonKind.FILLED, R.string.pintiv_lowered_continue, 40, Type.LABEL_LARGE).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener(safeClick("sheet continue tap") { onContinue() })
    }
    private var downY = 0f
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        elevation = dpF(3f)
        val r = dpF(28f)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(theme.surface)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val texts = LinearLayout(context).apply {
            orientation = VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        texts.addView(title)
        texts.addView(preview)
        addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(16) })
        addView(continueButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        setOnClickListener(safeClick("sheet lowered bar tap") { onContinue() })
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                safely("sheet lowered bar accessibility") {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.pintiv_action_expand, context.getString(R.string.pintiv_action_expand)))
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean =
                safelyOr("sheet lowered bar accessibility action", false) {
                    if (action == R.id.pintiv_action_expand) {
                        onContinue()
                        return@safelyOr true
                    }
                    super.performAccessibilityAction(host, action, args)
                }
        }
    }

    fun bind(comment: String) {
        val line = LoweredRules.preview(comment)
        preview.text = line ?: ""
        preview.visibility = if (line == null) GONE else VISIBLE
        contentDescription = if (line == null) {
            context.getString(R.string.pintiv_lowered_description_empty)
        } else {
            context.getString(R.string.pintiv_lowered_description, line)
        }
    }

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean = safelyOr("sheet lowered bar intercept touch", false) {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) downY = ev.rawY
        if (ev.actionMasked == android.view.MotionEvent.ACTION_MOVE && downY - ev.rawY > slop) return@safelyOr true
        super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: android.view.MotionEvent): Boolean = safelyOr("sheet lowered bar touch", true) {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> downY = ev.rawY
            android.view.MotionEvent.ACTION_MOVE -> if (downY - ev.rawY > slop * 3) {
                downY = -Float.MAX_VALUE / 2
                onDragUp()
                return@safelyOr true
            }
        }
        super.onTouchEvent(ev)
    }
}
