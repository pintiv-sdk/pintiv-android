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
 * The overlay's content. Screenshot mode: the frozen screenshot with Cancel, "No screenshot" and the hint pill
 * (state 2), the pin and the compact comment sheet (state 3), then the composer (4), review (5), sign-in (4b),
 * sending (6), success (7) and failure (8) in the bottom sheet. Text-only mode: a scrim over the app with the same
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
    interface Callbacks : ComposerView.Callbacks, ReviewView.Callbacks, SignInView.Callbacks {
        fun onCancel()

        /** The round Cancel button (states 2 to 8). */
        fun onCancelButton()
        fun onNoScreenshot()
        fun onPinPlaced()
        fun onPinRemoved()
        fun onCollapse()
        fun onFirstDraw()
        fun signInMethods(): List<SignInMethod>
        fun showUpdatesRow(): Boolean
    }

    private var screenshot: ScreenshotView? = null
    private var pinProxy: PinAccessibilityView? = null
    private var catcher: View? = null
    private var borderView: BorderView? = null
    private val cancel = CancelButton(context, screenTheme) { safely("cancel") { callbacks.onCancelButton() } }
    private var noScreenshot: PintivButton? = null
    private var pill: TextView? = null
    private val sheet = SheetView(context, theme)
    private val composer = ComposerView(context, theme, callbacks)
    private var signIn: SignInView? = null
    private var success: SuccessView? = null
    private var review: ReviewView? = null
    private var safe = SafeInsets.ZERO
    /** The display cutout's bounding rectangles (window pixels), for where the top controls go. */
    private var cutouts: List<PxRect> = emptyList()
    private var cornerRadius = 0f
    /** How the frozen screen looks (the tint and the border, from the config): display only. */
    private val look = DisplayLook.of(EntryFlow.display(), screenTheme)
    private var reportedFirstDraw = false
    private var sheetShown = false

    init {
        pintivExcludedFromCapture = true
        clipChildren = false
        setOnApplyWindowInsetsListener { _, insets ->
            safe = SafeInsets.of(insets)
            cutouts = cutoutRects(insets)
            cornerRadius = cornerRadiusOf(insets)
            applyInsets()
            insets
        }
        viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                try {
                    viewTreeObserver.removeOnPreDrawListener(this)
                } catch (_: Throwable) {
                }
                if (!reportedFirstDraw) {
                    reportedFirstDraw = true
                    post {
                        callbacks.onFirstDraw()
                        borderView?.reveal()
                        // The status bar hides once feedback mode shows: hiding it relays out the app's window behind
                        // too, which shouldn't delay the frozen screen's first frame.
                        safely("status bar") { applyStatusBar() }
                    }
                }
                return true
            }
        })
        sheet.addOnLayoutChangeListener { _, _, top, _, _, _, oldTop, _, _ ->
            if (top != oldTop) post { safely("sheet top") { updateSheetTop(animate = true) } }
        }
        render()
    }

    /** Builds the children for the session's mode, then shows its stage. */
    fun render() {
        removeAllViews()
        screenshot = null
        pinProxy = null
        catcher = null
        borderView = null
        noScreenshot = null
        pill = null
        review = null
        sheetShown = false
        if (session.mode == OverlayMode.SCREENSHOT && session.bitmap != null) {
            setBackgroundColor(Color.BLACK)
            setOnClickListener(null)
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
            val shot = ScreenshotView(context, session, screenTheme, this, look)
            screenshot = shot
            addView(shot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            // The faded pintiv-blue border (frame 6b), when the config keeps it on: display only.
            if (look.border) {
                val b = BorderView(context, screenTheme.primary)
                borderView = b
                addView(b, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                if (reportedFirstDraw) b.reveal()
            }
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
            // 36 dp tall in the status bar's strip (frame 6b), in a 48 dp touch target.
            noScreenshot = PintivButton(context, screenTheme, ButtonKind.TONAL, R.string.pintiv_no_screenshot, visualHeightDp = 36).apply {
                contentDescription = context.getString(R.string.pintiv_no_screenshot_description)
                setOnClickListener { safely("no screenshot") { callbacks.onNoScreenshot() } }
                addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) post { safely("controls") { applyInsets() } } }
            }
            addView(noScreenshot, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        } else {
            setBackgroundColor(Color.argb((theme.scrimDim.coerceIn(0f, 1f) * 255).toInt(), 0, 0, 0))
            // Tapping the scrim above the sheet cancels, as on a Material modal sheet.
            setOnClickListener { safely("scrim") { callbacks.onCancel() } }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        addView(cancel, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START))
        applyInsets()
        applyStage(animate = session.mode != OverlayMode.SCREENSHOT)
        applyStatusBar()
        requestApplyInsets()
    }

    /** A closed flow's overlay, waiting for the app to settle, takes no input: nothing can act on the ended flow. */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean = if (exiting) true else super.dispatchTouchEvent(ev)

    override fun dispatchKeyEvent(event: android.view.KeyEvent?): Boolean = if (exiting) true else super.dispatchKeyEvent(event)

    /**
     * Whether the status bar should hide now: over the frozen screen (not text-only), on API 30+ only, where the window
     * insets controller hides it from pintiv's window alone (round 3: below 30 it stays, and the controls sit below it).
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
        // The round Cancel stays top left over the screen in every state but review (the owner's decision, Dec 5).
        cancel.visibility = if (FlowRules.cancelVisible(stage)) VISIBLE else GONE
        noScreenshot?.visibility = if (stage == Stage.PLACING) VISIBLE else GONE
        pill?.visibility = if (stage == Stage.PLACING && session.pins?.hasPin != true) VISIBLE else GONE
        catcher?.visibility = if (stage == Stage.COMPOSING || stage == Stage.SIGN_IN || stage == Stage.SUCCESS) VISIBLE else GONE
        screenshot?.setOverlay(look.overlay(stage))

        // The sheet's page.
        val page: View? = when (stage) {
            Stage.PLACING -> null
            Stage.PINNED, Stage.COMPOSING, Stage.REVIEW -> composer
            Stage.SIGN_IN -> signInPage()
            Stage.SUCCESS -> success ?: SuccessView(context, theme).also { success = it }
        }
        if (draft != null && page === composer) {
            val expanded = stage != Stage.PINNED || !shotMode
            composer.bind(draft, session.bitmap, expanded, session.send?.state ?: SendState.IDLE, callbacks.showUpdatesRow(), session.signedIn)
        }
        if (page != null) sheet.setPage(page)
        if (stage != Stage.SIGN_IN) signIn = null
        setSheetUp(page != null && stage != Stage.REVIEW, animate)

        // Review covers everything.
        if (stage == Stage.REVIEW) showReview() else hideReview()
        if (stage != Stage.COMPOSING && stage != Stage.SIGN_IN) hideKeyboard()
        updatePinProxy()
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

    private fun showReview() {
        if (review != null) return
        val bmp = session.bitmap ?: return
        val d = session.draft ?: return
        val v = ReviewView(context, theme, bmp, d.appMasks, session.review.masks ?: d.customerMasks, d.pin, callbacks)
        review = v
        v.setSafe(safe)
        addView(v, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        v.post { v.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) }
    }

    private fun hideReview() {
        val v = review ?: return
        review = null
        v.image.release()
        removeView(v)
    }

    fun release() {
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
        } catch (_: Throwable) {
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { safely("sheet") { applyInsets(); setSheetUp(sheetShown, animate = false, force = true) } }
    }

    private fun applyInsets() {
        // × and "No screenshot" (frame 6b): 8 dp down and 16 dp in, in the hidden status bar's strip, or both just
        // below the cutout when it's in the way. Each is a 48 dp target around its 36 dp shape (6 dp around it).
        val density = resources.displayMetrics.density
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val noShotWidth = noScreenshot?.width?.takeIf { it > 0 } ?: dp(140)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val (cancelRect, noShotRect) = ControlsLayout.atTopMargin(density, w, safe.left, safe.right, noShotWidth, rtl)
        val visualTop = if (wantsStatusBarHidden) {
            ControlsLayout.top(density, cancelRect, noShotRect, cutouts)
        } else {
            // Text-only, or below API 30 (the bar stays): below the status bar, as before.
            safe.top + dp(8)
        }
        val touchInset = dp(6)
        // × at the start and "No screenshot" at the end, 16 dp in from the safe area on their own side (mirrored in RTL).
        val startInset = if (rtl) safe.right else safe.left
        val endInset = if (rtl) safe.left else safe.right
        (cancel.layoutParams as? LayoutParams)?.let {
            it.setMargins(0, visualTop - touchInset, 0, 0)
            it.marginStart = startInset + dp(16) - touchInset
            it.marginEnd = 0
            cancel.layoutParams = it
        }
        noScreenshot?.let { v ->
            (v.layoutParams as? LayoutParams)?.let {
                it.setMargins(0, visualTop - touchInset, 0, 0)
                it.marginStart = 0
                it.marginEnd = endInset + dp(16)
                v.layoutParams = it
            }
        }
        pill?.let { v ->
            (v.layoutParams as? LayoutParams)?.let {
                // Centered about two-thirds down the screen (frame 3:3425).
                val h = if (height > 0) height else resources.displayMetrics.heightPixels
                it.setMargins(safe.left + dp(24), (h * 0.68f).toInt() - dp(22), safe.right + dp(24), 0)
                v.layoutParams = it
            }
        }
        sheet.setInsets(safe.sheetBottom, safe.left, safe.right)
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        // The sheet stops below the round Cancel (8 dp, 48 dp, 16 dp), so Cancel always stays reachable.
        sheet.maxHeightPx = (h - safe.top - dp(72)).coerceAtLeast(dp(200))
        screenshot?.safe = safe
        borderView?.cornerRadius = cornerRadius
        review?.setSafe(safe)
    }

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
        val top = if (sheetShown && height > 0) sheet.top.toFloat().coerceAtMost(height.toFloat()) else null
        screenshot?.setSheetTop(top, animate)
    }

    // ---- ScreenshotView.Listener ----

    override fun onPinChanged(isNew: Boolean, viaAccessibility: Boolean) {
        session.draft?.pin = session.pins?.normalized()
        if (isNew) callbacks.onPinPlaced()
        updatePinProxy()
        val n = session.pins?.normalized()
        if (viaAccessibility && n != null) {
            val text = context.getString(R.string.pintiv_pin_placed, percent(n.x), percent(n.y))
            pinProxy?.let { proxy ->
                proxy.post {
                    @Suppress("DEPRECATION")
                    proxy.announceForAccessibility(text)
                    if (isNew) proxy.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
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

    override fun onPinMoved() = updatePinProxy()

    /** A finger is down to drop or drag the pin: ×, "No screenshot" and the hint fade, so any spot can be pinned. */
    override fun onFingerDown() {
        if (session.stage != Stage.PLACING && session.stage != Stage.PINNED) return
        fadeControls(0f)
    }

    override fun onFingerUp() = fadeControls(1f)

    private fun fadeControls(to: Float) {
        for (v in listOfNotNull(cancel, noScreenshot, pill)) {
            // Faded, they take no touches: a second finger near a corner reaches the screenshot (a pinch), not them.
            if (v !== pill) v.isClickable = to > 0f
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

    private fun cornerRadiusOf(insets: android.view.WindowInsets): Float = try {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            (insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0).toFloat()
        } else {
            0f
        }
    } catch (_: Throwable) {
        0f
    }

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
        val v: View = when (name) {
            "cancel" -> cancel
            "noScreenshot" -> noScreenshot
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
}

/** Feedback mode's ×: a 36 dp white circle with a close icon (frame 6b), in a 48 dp touch target. */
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
                outline.setOval(inset, inset, view.width - inset, view.height - inset)
        }
        contentDescription = context.getString(R.string.pintiv_cancel_description)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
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
        super.onInitializeAccessibilityNodeInfo(info)
        for ((id, label) in ACTIONS) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, context.getString(label)))
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val step = PinState.STEP
        when (action) {
            R.id.pintiv_action_move_up -> shot.stepPin(0f, -step)
            R.id.pintiv_action_move_down -> shot.stepPin(0f, step)
            R.id.pintiv_action_move_left -> shot.stepPin(-step, 0f)
            R.id.pintiv_action_move_right -> shot.stepPin(step, 0f)
            R.id.pintiv_action_remove_pin -> shot.removePinByAccessibility()
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return true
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
    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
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
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(handle, LayoutParams(dp(32), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(16)
            bottomMargin = dp(24)
        })
        scroll.isFillViewport = false
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        scroll.addView(holder, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun setPage(page: View) {
        if (holder.childCount == 1 && holder.getChildAt(0) === page) return
        holder.removeAllViews()
        (page.parent as? ViewGroup)?.removeView(page)
        holder.addView(page, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        scroll.scrollTo(0, 0)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(heightMeasureSpec)
        val cap = if (avail > 0) minOf(avail, maxHeightPx) else maxHeightPx
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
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
