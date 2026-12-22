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

        /** The Sent toast's Undo, its ✕, and the Done bar's Done. */
        fun onUndo() = Unit
        fun onToastDismissed() = Unit
        fun onDoneCommenting() = Unit

        /** The screenshot confirm's answer. */
        fun onScreenshotChoice(choice: ScreenshotChoice) = Unit

        /** The drawing tools folded (their ×, or Next). */
        fun onToolboxClosed() = Unit

        /** Your initial for your pins (identified), or null for a person icon. */
        fun yourInitial(): String? = null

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

        /** The app's version, when known. */
        fun runningVersion(): String?

        /** A pins event with its properties (counts only). */
        fun emit(event: dev.pintiv.feedback.PintivEvent, properties: dev.pintiv.feedback.PintivEventProperties)

        /** Whether pin mode shows the drawing tools (`features.drawing`). */
        fun drawingOn(): Boolean = false

        /** The drawing tools' Next: the comment sheet opens. */
        fun onDrawingNext() = Unit

        /** Drag to scroll: pin mode hands the screen back to the app. True when it did. */
        fun onDragToScroll(at: android.graphics.PointF?): Boolean = false
    }

    private var screenshot: ScreenshotView? = null

    /** The drawing tools, with `features.drawing` on; null otherwise. */
    var drawingLayer: DrawingLayer? = null
        private set
    private var pinProxy: PinAccessibilityView? = null
    private var catcher: View? = null
    private var borderView: BorderView? = null
    private val cancel = CancelButton(context, screenTheme) { safely("cancel") { callbacks.onCancelButton() } }
    private var pill: TextView? = null
    private val sheet = SheetView(context, theme)
    private val composer = ComposerView(context, theme, callbacks)

    /** The dock on the keyboard (no comment sheet), and the Sent toast, the Done bar, the sent pins, the confirm. */
    val dock = DockView(context, theme, callbacks, onPoweredBy = { callbacks.onPoweredBy() }, onSimilarUpvote = { callbacks.onSimilarUpvote(it) })
    private var toast: SentToastView? = null
    private var doneBar: DoneBarView? = null
    private var sentMarkers: SentMarkersView? = null

    /** The sent pins' tap targets: one per pin that opens, over its marker, while placing. */
    private val sentTargets = ArrayList<SentPinTarget>()
    private var shotConfirm: ScreenshotConfirmView? = null
    private var discardDialog: View? = null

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
                            // The status bar hides once feedback mode shows: hiding it relays out the app's window behind
                            // too, which shouldn't delay the frozen screen's first frame.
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
        dock.addOnLayoutChangeListener { _, _, top, _, _, _, oldTop, _, _ ->
            if (top != oldTop) post { safely("dock top") { updateSheetTop(animate = true); placeToast(); placeAdjustTip(); placeUpdatesPopover() } }
        }
        render()
    }

    /** Builds the children for the session's mode, then shows its stage. */
    fun render() {
        tapHintSuppressed = false
        reviewLayer?.release()
        reviewLayer = null
        samplesLayer.also { samplesLayer = null }?.release()
        pinsLayer?.release()
        pinsLayer = null
        removeAllViews()
        discardDialog = null
        loweredHint = null
        screenshot = null
        drawingLayer = null
        pinProxy = null
        catcher = null
        borderView = null
        pill = null
        promptPointer = null
        review = null
        toast = null
        doneBar = null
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
            shot.dragToScroll = { at -> dragToScroll(at) }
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
            val bar = DoneBarView(context, screenTheme) { safely("done") { callbacks.onDoneCommenting() } }
            bar.visibility = GONE
            doneBar = bar
            addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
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

    /**
     * The strip's × with something typed: "Discard this feedback?" with Discard and Keep editing, a Material
     * 3 dialog card over a scrim inside the overlay (light or dark as the sheet). Back or a tap on the scrim keeps
     * editing.
     */
    fun askDiscard(onDiscard: () -> Unit) {
        if (discardDialog != null) return
        val scrim = FrameLayout(context).apply {
            setBackgroundColor(Color.argb(82, 0, 0, 0))
            isClickable = true
            setOnClickListener { safely("keep editing") { closeDiscard() } }
            translationZ = dpF(32f)
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(theme.surface, dpF(28f))
            setPadding(dp(24), dp(24), dp(24), dp(16))
            elevation = dpF(6f)
            isClickable = true
            if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_discard_title)
        }
        card.addView(TextView(context).apply {
            setText(R.string.pintiv_discard_title)
            style(Type.HEADLINE_SMALL, theme.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(24) })
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val keep = PintivButton(context, theme, ButtonKind.TEXT, R.string.pintiv_keep_editing, 40, Type.LABEL_LARGE).apply {
            setOnClickListener { safely("keep editing") { closeDiscard() } }
        }
        val discard = PintivButton(context, theme, ButtonKind.TEXT, R.string.pintiv_discard, 40, Type.LABEL_LARGE).apply {
            setOnClickListener {
                safely("discard") {
                    closeDiscard()
                    onDiscard()
                }
            }
        }
        buttons.addView(keep)
        buttons.addView(discard, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        card.addView(buttons, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        scrim.addView(card, LayoutParams(minOf(dp(312), width - dp(48)).coerceAtLeast(dp(240)), LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        hideKeyboard()
        // Modal for TalkBack too: everything else is hidden from it while the question shows.
        hiddenForDiscard = (0 until childCount).map { getChildAt(it) }.filter { it.importantForAccessibility != IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
            .map { it to it.importantForAccessibility }
        for ((v, _) in hiddenForDiscard) v.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        discardDialog = scrim
        discardKeep = keep
        discardDiscard = discard
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        card.post { safely("discard a11y") { card.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) } }
    }

    private var hiddenForDiscard: List<Pair<View, Int>> = emptyList()
    private var discardKeep: View? = null
    private var discardDiscard: View? = null

    /** Closes "Discard this feedback?" (Keep editing, back, or after Discard). True when it was open. */
    fun closeDiscard(): Boolean {
        val d = discardDialog ?: return false
        discardDialog = null
        discardKeep = null
        discardDiscard = null
        for ((v, mode) in hiddenForDiscard) v.importantForAccessibility = mode
        hiddenForDiscard = emptyList()
        removeView(d)
        return true
    }

    /** Whether "Discard this feedback?" shows now (debug API). */
    val isDiscardAsking: Boolean get() = discardDialog != null

    /** Whether pinHere's spread is growing now (debug API and tests). */
    val isSpreading: Boolean get() = screenshot?.isSpreading == true

    /** Debug API: answers the open question (Discard, or Keep editing). */
    fun answerDiscard(discard: Boolean): Boolean {
        val b = (if (discard) discardDiscard else discardKeep) ?: return false
        return b.performClick()
    }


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

    /** A closed flow's overlay, waiting for the app to settle, takes no input: nothing can act on the ended flow. */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean =
        safelyOr("sheet overlay touch", false) {
            if (exiting) {
                true
            } else {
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
        safelyOr("sheet overlay key", false) { if (exiting) true else super.dispatchKeyEvent(event) }

    /**
     * Whether the status bar should hide now: over the frozen screen (not text-only), on API 30+ only, where the window
     * insets controller hides it from pintiv's window alone (below 30 it stays, and the controls sit below it).
     */
    val wantsStatusBarHidden: Boolean get() = screenshot != null && StatusBarControl.HIDES && hostShowsStatusBar

    /**
     * Over the frozen screen, the status bar hides (a swipe shows it for a moment), so the controls can sit in its
     * strip; text-only shows it again. It's this window's own request: when the overlay closes, by any path (×, back,
     * send, failure, the process ending), the app's window is in front again with its own bars.
     */
    private fun applyStatusBar() {
        // After the first frame (above), and on later mode changes (text-only shows it again).
        if (exiting || !isAttachedToWindow || !reportedFirstDraw) return
        val hide = wantsStatusBarHidden
        StatusBarControl.apply(this, hidden = hide)
        statusBarHiddenByUs = hide
    }

    /** Whether this overlay hid the status bar (and hasn't shown it again). */
    var statusBarHiddenByUs: Boolean = false
        private set

    private var exiting = false

    /** Feedback mode is closing: the status bar comes back now, before the overlay goes (see HostSettle). */
    fun showStatusBarForExit() {
        exiting = true
        hideKeyboard()
        // Inert from now on: TalkBack skips it, and touches and keys are dropped (dispatch below).
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        StatusBarControl.apply(this, hidden = false)
        statusBarHiddenByUs = false
    }

    /** Shows the session's stage: which controls, which sheet page, which dim. */
    fun applyStage(animate: Boolean = true) {
        val stage = session.stage
        val shotMode = screenshot != null
        val draft = session.draft
        // The round Cancel stays top left over the screen in every state but review.
        cancel.visibility = if (FlowRules.cancelVisible(stage)) VISIBLE else GONE
        // Once something was sent, the Done bar says "Tap anywhere to comment again" instead of the pill.
        val doneBarOn = DockRules.doneBarVisible(stage, shotMode, session.sent.size, session.toolboxOpen) && session.pins?.hasPin != true && !tapHintSuppressed
        doneBar?.visibility = if (doneBarOn) VISIBLE else GONE
        // The toast belongs to pin mode between comments: the next pin (and the dock) hides it.
        if (stage != Stage.PLACING) toast?.visibility = GONE
        // An offline pill showing over the overlay follows the bottom controls (once laid out).
        post { safely("pill place") { PillPresenter.reposition() } }
        pill?.visibility = if (!doneBarOn && stage == Stage.PLACING && session.pins?.hasPin != true && !tapHintSuppressed && !session.toolboxOpen) VISIBLE else GONE
        updateTapTip(stage)
        promptPointer?.visibility = if (pill?.visibility == VISIBLE && promptPointer?.tag == true) VISIBLE else GONE
        // With the dock up and nothing typed yet, a tap or a drag on the screen moves the pin; once
        // there's text, a tap above the dock closes the keyboard instead.
        val composingWithText = stage == Stage.COMPOSING && (draft?.comment?.isNotBlank() == true || screenshot == null)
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
        val dockOn = draft != null && DockRules.dockVisible(stage) && !(session.lowered && stage == Stage.PINNED) && !session.drawingFromDock
        if (draft != null && dockOn) {
            dock.setOffline(Connectivity.isOffline)
            dock.bind(draft, session.send?.state ?: SendState.IDLE, callbacks.updatesChip(), session.upvoting, callbacks.drawingOn())
            dock.setSimilar(session.similar?.items.orEmpty(), draft.comment)
        }
        dock.visibility = if (dockOn) VISIBLE else GONE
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
        pinsLayer?.setVisible(stage == Stage.PLACING && !session.toolboxOpen)
        reviewLayer?.setVisible(stage == Stage.PLACING && !session.toolboxOpen)
        // Sample feedback: only on a screen with nothing else of pin mode's, and only while placing.
        safely("samples") { updateSamples() }
        // The tools: in pin mode before a pin (the pencil), and from the dock's Draw chip with a pin down.
        drawingLayer?.setStageAllowsTools((stage == Stage.PLACING && session.pins?.hasPin != true) || session.drawingFromDock, page != null)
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

    private fun applyInsets() {
        // The top strip: × at the start (and the pins' filter button at the end, from PinsLayer), one
        // row in the hidden status bar's strip beside the camera cutout, never below it. Each is a 48 dp target around
        // its 36 dp shape (6 dp around it).
        val density = resources.displayMetrics.density
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        // Beside the cutout whenever the status bar's strip is free: pintiv hid the bar, or the app already had (API 30+).
        val stripFree = screenshot != null && StatusBarControl.HIDES
        val visualTop = if (stripFree) {
            Math.round(StripLayout.TOP_DP * density)
        } else {
            // Text-only, or below API 30 (the bar stays): below the status bar, as before.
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
        // The dock rides on the keyboard (imePadding): above it while it's up, above the navigation bar otherwise.
        (dock.layoutParams as? LayoutParams)?.let {
            if (it.bottomMargin != safe.ime || it.leftMargin != safe.left || it.rightMargin != safe.right) {
                it.bottomMargin = safe.ime
                it.leftMargin = safe.left
                it.rightMargin = safe.right
                dock.layoutParams = it
            }
        }
        val dockPad = if (safe.ime > 0) dp(12) else safe.bottom + dp(12)
        if (dock.paddingBottom != dockPad) dock.setPadding(dp(12), dp(12), dp(12), dockPad)
        // The keyboard moved the dock: the frozen screen follows once the dock is laid out again (the pin stays above it).
        if (dock.visibility == VISIBLE) post { safely("dock insets") { updateSheetTop(animate = true); placeToast() } }
        (doneBar?.layoutParams as? LayoutParams)?.let {
            it.bottomMargin = safe.bottom + dp(16)
            doneBar?.layoutParams = it
        }
        placeToast()
        loweredBar.setPadding(safe.left + dp(24), dp(16), safe.right + dp(16), safe.bottom + dp(16))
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

    /**
     * Drag to scroll: in pin mode, before a pin drops, with the drawing tools closed and no thread or filters open, a
     * drag hands the screen back (FeedbackFlow decides and leaves).
     */
    private fun dragToScroll(at: android.graphics.PointF?): Boolean {
        // Never with drawings on the frozen screen: leaving would drop them.
        val allowed = GestureRules.dragLeavesToScroll(
            session.stage, session.pins?.hasPin == true, session.toolboxOpen, session.drawing.hasMarks,
            panelOpen = pinsLayer?.isThreadOpen == true || reviewLayer?.isThreadOpen == true || samplesLayer?.isCardOpen == true ||
                tapHintSuppressed,
        )
        return allowed && callbacks.onDragToScroll(at)
    }

    private fun startPins(shot: ScreenshotView) {
        try {
            val setup = callbacks.pinsSetup()
            val screen = callbacks.pinsScreen()?.takeIf { it.isNotEmpty() }
            if (setup != null && screen != null) {
                pinsLayer = PinsLayer(this, shot, theme, screenTheme, setup, screen, { callbacks.runningVersion() }, callbacks::emit)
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
    fun showToast(textRes: Int, withUndo: Boolean) {
        val t = toast ?: return
        t.show(textRes, withUndo)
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
        add(doneBar)
        add(dock)
        return out
    }

    val isToastShown: Boolean get() = toast?.visibility == VISIBLE

    /** The toast's words now (debug API). */
    fun toastMessage(): String? = toast?.message?.text?.toString()

    /**
     * The toast sits above the Done bar (or the navigation bar when the bar is hidden). While the dock shows (after
     * Undo, the comment is back in it), it sits at the top under the strip instead, clear of the pin above the dock.
     */
    private fun placeToast() {
        val t = toast ?: return
        val lp = t.layoutParams as? LayoutParams ?: return
        val dockUp = dock.visibility == VISIBLE
        val barH = doneBar?.takeIf { it.visibility == VISIBLE }?.height?.takeIf { it > 0 }?.plus(dp(12)) ?: 0
        val gravity = Gravity.CENTER_HORIZONTAL or (if (dockUp) Gravity.TOP else Gravity.BOTTOM)
        val top = if (dockUp) Math.round(stripBottom()).coerceAtLeast(safe.top) + dp(12) else 0
        val bottom = if (dockUp) 0 else safe.bottom + dp(16) + barH
        if (lp.gravity != gravity || lp.topMargin != top || lp.bottomMargin != bottom) {
            lp.gravity = gravity
            lp.topMargin = top
            lp.bottomMargin = bottom
            t.layoutParams = lp
        }
        if (doneBar?.visibility == VISIBLE && (doneBar?.height ?: 0) == 0) post { safely("toast") { placeToast() } }
        // An offline pill showing over the overlay moves above the toast and the Done bar (once they're laid out).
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
        val want = if (markers != null && screenshot != null && session.stage == Stage.PLACING && !session.toolboxOpen) {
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
        val v: View = when (name) {
            "dockField" -> dock.comment
            "dockSend" -> dock.send
            "dockScreenshot" -> dock.screenshotChip
            "dockUpdates" -> dock.updatesChip
            "dockUpdatesPopover" -> updatesPopover
            "dockImages" -> dock.imagesChip
            "dockDraw" -> dock.drawChip
            "dockMore" -> dock.moreChip
            // The type's chips, under ⋯ (opened for the caller when it's closed).
            "dockIdea" -> dock.ideaChip.also { dock.openTypeRow() }
            "dockProblem" -> dock.problemChip.also { dock.openTypeRow() }
            "dockSimilarUpvote" -> dock.similarUpvote
            "dockPoweredBy" -> dock.poweredBy
            "toastUndo" -> toast?.undo
            "toastDismiss" -> toast?.dismiss
            "doneBar" -> doneBar?.done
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
        fadeControls(0f)
    }

    override fun onFingerUp() = fadeControls(1f)

    private fun fadeControls(to: Float) {
        // Sample feedback's label fades too (it takes no touches either way).
        samplesLayer?.fadeViews()?.forEach { v ->
            v.animate().cancel()
            if (!animationsEnabled(context)) v.alpha = to else v.animate().alpha(to).setDuration(if (to == 0f) 120 else 200).start()
        }
        for (v in listOfNotNull(cancel, pill, tapTip) + extraFadeViews()) {
            // Faded, they take no touches: a second finger near a corner reaches the screenshot (a pinch), not them.
            if (v !== pill && v !== tapTip) v.isClickable = to > 0f
            v.animate().cancel()
            if (!animationsEnabled(context)) {
                v.alpha = to
            } else {
                v.animate().alpha(to).setDuration(if (to == 0f) 120 else 200).start()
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
        if (name.startsWith("dock") || name.startsWith("toast") || name == "doneBar" || name.startsWith("confirm")) {
            return dockControlCenterOnScreen(name)
        }
        // The old comment sheet's names, for the dock's controls while it shows (the device tests from before it).
        if (dock.visibility == VISIBLE) {
            val alias = when (name) {
                "comment" -> "dockField"
                "send", "tryAgain" -> "dockSend"
                "updates" -> "dockUpdates"
                "thumbnail" -> "dockScreenshot"
                "chipIdea" -> "dockIdea"
                "chipProblem" -> "dockProblem"
                // The old failure's Close: × keeps the failed comment, as Close did.
                "close" -> return if (session.send?.state == SendState.FAILED) controlCenterOnScreen("cancel") else null
                "draw" -> "dockDraw"
                "poweredBy" -> "dockPoweredBy"
                "similarUpvote0" -> "dockSimilarUpvote"
                "more" -> "dockMore"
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
        if (name == "pencil" || name.startsWith("draw") || name.startsWith("color.")) return drawingLayer?.controlCenterOnScreen(name)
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
            "discardKeep" -> discardKeep
            "discardDiscard" -> discardDiscard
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
    private var tapTipOffered = false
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
        val wanted = shot != null && stage == Stage.PLACING && session.pins?.hasPin != true && !tapHintSuppressed && !session.toolboxOpen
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
        val wanted = text != null && dock.visibility == VISIBLE && dock.chipsShown && dock.updatesChip.visibility == VISIBLE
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
    /** Whether feedback mode hides the status bar on this device: API 30+ (WindowInsetsController). */
    val HIDES: Boolean = android.os.Build.VERSION.SDK_INT >= 30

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
