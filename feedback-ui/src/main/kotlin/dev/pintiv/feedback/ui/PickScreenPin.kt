package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import java.lang.ref.WeakReference

/**
 * "Go to the screen": the floating button's pin with its own
 * round × beside it, and a hint bubble above the pin until the first send, at the bottom end of the resumed activity,
 * in small panel windows excluded from capture. The window is only as big as the pin and the hint, and doesn't take focus or outside touches, so the app
 * underneath keeps working (its own dialogs and sheets can be closed, and the person can navigate). It follows the
 * resumed activity: [EntryFlow] detaches it when the activity pauses and attaches it to the next. Main thread only.
 */
internal object PickScreenPin {
    /** How the pin appears when the state opens. */
    sealed class Arrival {
        /** At its spot at once (after a send, an activity change). */
        object None : Arrival()

        /** Fades in at its spot (`pointOut()` without a view, or with animations off). */
        object Fade : Arrival()

        /** Flies from [from] (screen pixels: the chooser row's pin icon, or the app's button) to its spot. */
        class Fly(val from: android.graphics.RectF, val silentLanding: Boolean = false) : Arrival()
    }

    /** Two small windows (the hint, and the pin), so the app takes every touch around them. */
    private class Attached(
        val activity: WeakReference<Activity>,
        val wm: WindowManager,
        val hintRoot: View,
        val pinRoot: View,
        val pin: View,
        val close: View,
        val pinParams: WindowManager.LayoutParams,
        val spot: PickPinSpot,
    ) {
        /** The flight's window while the pin flies in; null once it landed. */
        var flight: View? = null
        var flightAnimator: android.animation.Animator? = null
        var hintWanted: Boolean = true

        /** This flight's landing gives no haptic (drag to scroll ticked at its switch). */
        var silentLanding: Boolean = false
    }

    private var attached: Attached? = null

    val isShowing: Boolean get() = attached != null

    /** The activity it's attached to, or null. */
    val activity: Activity? get() = attached?.activity?.get()

    /** Whether the pin is flying in now (taps on it are ignored; the × and the hint wait). */
    val isFlying: Boolean get() = attached?.flight != null

    /** The spot the pin is at now (debug API and tests). */
    val currentSpot: PickPinSpot? get() = attached?.spot

    /**
     * Attaches the pin to [activity] (once its window has a token; else [recheck] runs after its first layout).
     * [onTap], [onClose] and [onMoved] run on the main thread.
     */
    fun show(
        activity: Activity,
        theme: PintivTheme,
        palette: ChooserPalette,
        hintVisible: Boolean,
        recheck: () -> Unit,
        onTap: () -> Unit,
        onClose: () -> Unit,
        onMoved: (PickPinSide) -> Unit = {},
        arrival: Arrival = Arrival.None,
        /** Drag to scroll: the hint says to scroll first. */
        scrollHint: Boolean = false,
        /**
         * The intro tour's after-send tip in the hint's place ("Sent! You're still giving feedback…", with "Got it").
         */
        afterSendTip: Boolean = false,
        /** The after-send tip's "Got it" was tapped (the tip is gone by then). */
        onTourTipDone: () -> Unit = {},
    ) {
        val current = attached
        if (current != null) {
            if (current.activity.get() === activity && !afterSendTip) {
                setHintVisible(hintVisible)
                return
            }
            detach()
        }
        if (activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.peekDecorView() ?: return
        if (decor.windowToken == null) {
            decor.post { safely("pick pin") { if (attached == null) recheck() } }
            return
        }
        // The saved side and height are read off the main thread, once per process.
        if (!PickPinSpots.isLoaded) {
            PickPinSpots.load(activity.applicationContext) { safely("pick pin") { if (attached == null) recheck() } }
            return
        }
        liveColor = null
        try {
            attach(activity, decor, theme, palette, hintVisible, onTap, onClose, onMoved, arrival, scrollHint, afterSendTip, onTourTipDone)
        } catch (t: Throwable) {
            UiLog.w("pick pin failed: ${t.javaClass.simpleName}")
            detach()
        }
    }

    /**
     * Restyles the pin in [color] (and its edge color) when it changed: a config that arrives while it shows. Main
     * thread; never throws.
     */
    fun restyle(color: Int) {
        if (attached != null) liveColor = color
        safely("pick pin restyle") { (attached?.pin as? FloatingButton.ButtonView)?.restyle(color, animated = true) }
    }

    /**
     * The pin's color from a config that came while it showed: the pin put back after a move (or a flight) keeps it,
     * never the color of the show's theme. A new show starts from its own theme.
     */
    private var liveColor: Int? = null

    fun detach() {
        lastArgs = null
        lastOnMoved = null
        val a = attached ?: return
        attached = null
        // Removing the window cancels a drag in progress: that cancel must not put the pin back.
        try {
            a.pin.setOnTouchListener(null)
        } catch (_: Throwable) {
        }
        try {
            a.flightAnimator?.cancel()
        } catch (_: Throwable) {
        }
        for (v in listOfNotNull(a.pinRoot, a.hintRoot, a.flight)) {
            try {
                if (v.isAttachedToWindow || v.parent != null) a.wm.removeViewImmediate(v)
            } catch (_: Throwable) {
            }
        }
        a.flight = null
    }

    /** Shows or hides the hint (it hides after the first send, until "Go to the screen" opens again). */
    fun setHintVisible(visible: Boolean) {
        try {
            val a = attached ?: return
            a.hintWanted = visible
            // While the pin flies in, the hint waits for the landing.
            if (a.flight == null) a.hintRoot.visibility = if (visible) View.VISIBLE else View.GONE
        } catch (_: Throwable) {
        }
    }

    /** The hint's text while it shows (debug API): the after-send tip's words while it shows instead. */
    fun hintText(): String? {
        val root = attached?.hintRoot as? android.view.ViewGroup ?: return null
        if (root.visibility != View.VISIBLE) return null
        val first = root.getChildAt(0)
        (first as? TourBubbleView)?.let { return it.fullText }
        return (first as? TextView)?.text?.toString()
    }

    /** The after-send tip's bubble while it shows (debug API and tests), else null. */
    val tourTip: TourBubbleView?
        get() = (attached?.hintRoot as? android.view.ViewGroup)?.getChildAt(0) as? TourBubbleView

    /** The pin's window's alpha while it shows (0 while it flies or fades in, 1 once there), else null (tests). */
    val pinAlpha: Float? get() = attached?.pinRoot?.alpha

    /** Whether the hint shows now (debug API and tests). */
    val isHintShowing: Boolean get() = attached?.hintRoot?.let { it.visibility == View.VISIBLE && it.isAttachedToWindow } == true

    /** Whether the × shows now (debug API and tests). */
    val isCloseShowing: Boolean get() = attached?.close?.let { it.visibility == View.VISIBLE && it.isAttachedToWindow } == true

    /** Reads [text] to TalkBack from the pin's window, when it's attached. */
    fun announce(text: String) {
        try {
            attached?.pinRoot?.announceForAccessibility(text)
        } catch (_: Throwable) {
        }
    }

    /** The on-screen center of "pickPin" or "pickClose", for the debug API; null when not shown. */
    fun controlCenterOnScreen(name: String): IntArray? {
        val a = attached ?: return null
        val v = when (name) {
            "pickPin" -> a.pin
            "pickClose" -> a.close
            "pickHint" -> a.hintRoot
            "pickTourGotIt" -> tourTip?.button ?: return null
            else -> return null
        }
        if (!v.isAttachedToWindow || v.width == 0 || v.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /** Debug API and TalkBack: moves the pin to [side] at its height, as a drag would. */
    fun moveTo(side: PickPinSide): Boolean {
        val a = attached ?: return false
        if (a.flight != null) return false
        val act = a.activity.get() ?: return false
        val spot = PickPinSpot(side, a.spot.bottomDp)
        settle(a, act, spot, moved = true)
        return true
    }

    // Kept for re-attaching after a move: the last show()'s arguments.
    private var lastArgs: (() -> Unit)? = null
    private var lastOnMoved: ((PickPinSide) -> Unit)? = null

    /**
     * A drop (or TalkBack's move): the spot is saved and the windows come back at it. Only for the pin that's still
     * attached to a live activity; [moved] counts `launcherMoved` when the side or height changed.
     */
    private fun settle(a: Attached, activity: Activity, spot: PickPinSpot, moved: Boolean) {
        if (attached !== a || activity.isFinishing || activity.isDestroyed) return
        val changed = a.spot != spot
        PickPinSpots.save(activity.applicationContext, spot)
        val again = lastArgs
        val onMoved = lastOnMoved
        detach()
        try {
            again?.invoke()
        } catch (t: Throwable) {
            UiLog.w("pick pin failed: ${t.javaClass.simpleName}")
            detach()
        }
        Haptics.snapped(attached?.pin)
        if (moved && changed) onMoved?.invoke(spot.side)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attach(
        activity: Activity,
        decor: View,
        theme: PintivTheme,
        palette: ChooserPalette,
        hintVisible: Boolean,
        onTap: () -> Unit,
        onClose: () -> Unit,
        onMoved: (PickPinSide) -> Unit,
        arrival: Arrival,
        scrollHint: Boolean = false,
        afterSendTip: Boolean = false,
        onTourTipDone: () -> Unit = {},
    ) {
        // Kept only while the windows are up (detach clears them): weakly, so the activity is never held.
        val activityRef = WeakReference(activity)
        val againArgs: () -> Unit = {
            val act = activityRef.get()
            val d = act?.window?.peekDecorView()
            if (act != null && d != null && d.windowToken != null && !act.isFinishing && !act.isDestroyed) {
                // The after-send tip still up (no "Got it" yet) comes back with the pin; once it's gone, no hint.
                val tipStill = afterSendTip && PickScreenPin.hintWanted
                attach(act, d, theme, palette, PickScreenPin.hintWanted, onTap, onClose, onMoved, Arrival.None, scrollHint, tipStill, onTourTipDone)
            }
        }
        val ctx: Context = activity
        val density = ctx.resources.displayMetrics.density
        val rtl = ctx.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val safe = SafeInsets.of(decor.rootWindowInsets)
        val spot = PickPinSpots.current ?: PickPinSpot.default(rtl)
        val layout = PickPinLayout(density, spot, safe.left, safe.right, safe.top, safe.bottom, decor.height)
        val onLeft = spot.side == PickPinSide.LEFT

        // The pin's window: the round × (32 dp, white, a dark ✕ and a light shadow, in a 48 dp target)
        // 10 dp from the 52 × 56 dp pin, on the side that faces the screen (its left on the right edge, its right on the
        // left edge), and room for their shadows, nothing more. The × is the only control that ends "Go to the screen".
        val pinRoot = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            pintivExcludedFromCapture = true
            clipChildren = false
            clipToPadding = false
            setPadding(layout.pinPad, layout.pinPad, layout.pinPad, layout.pinPad)
        }
        val close = GoToCloseButton(ctx).apply {
            contentDescription = ctx.getString(R.string.pintiv_pick_close_description)
            setOnClickListener { safely("pick pin close") { onClose() } }
        }
        val pin = FloatingButton.ButtonView(ctx, liveColor ?: theme.primary, R.string.pintiv_pick_pin_description)
        pin.setOnClickListener { safely("pick pin") { if (attached?.flight == null) onTap() } }
        // TalkBack: move it to either side, as a drag would.
        pin.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) = safely("pick pin a11y") {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val other = if (onLeft) R.id.pintiv_action_move_right else R.id.pintiv_action_move_left
                val label = if (onLeft) R.string.pintiv_pick_move_right else R.string.pintiv_pick_move_left
                info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(other, ctx.getString(label)))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean = safelyOr("pick pin a11y action", false) {
                when (action) {
                    R.id.pintiv_action_move_left -> moveTo(PickPinSide.LEFT)
                    R.id.pintiv_action_move_right -> moveTo(PickPinSide.RIGHT)
                    else -> super.performAccessibilityAction(host, action, args)
                }
            }
        }
        val closeLp = LinearLayout.LayoutParams(ctx.dp(PickPinLayout.CLOSE_TARGET_DP), ctx.dp(PickPinLayout.CLOSE_TARGET_DP))
        val gap = ctx.dp(PickPinLayout.CLOSE_GAP_DP) - (ctx.dp(PickPinLayout.CLOSE_TARGET_DP) - ctx.dp(PickPinLayout.CLOSE_DP)) / 2
        if (onLeft) {
            pinRoot.addView(pin, LinearLayout.LayoutParams(ctx.dp(52), ctx.dp(56)))
            pinRoot.addView(close, closeLp.apply { leftMargin = gap })
        } else {
            pinRoot.addView(close, closeLp.apply { rightMargin = gap })
            pinRoot.addView(pin, LinearLayout.LayoutParams(ctx.dp(52), ctx.dp(56)))
        }

        // The hint's window: inverse surface, 12 dp corners, 17 sp text on 24 sp lines,
        // as wide as it needs up to the screen's width less 32 dp, aligned to the pin's side, its pointer over the pin.
        val hintRoot = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = if (onLeft) Gravity.LEFT else Gravity.RIGHT
            pintivExcludedFromCapture = true
            clipChildren = false
            clipToPadding = false
        }
        // The after-send tip: the tour's bubble in the hint's place, 280 dp wide, its pointer over the pin.
        if (afterSendTip) {
            val tip = TourBubbleView.pinModeTip(ctx, TourTip.AFTER_SEND, palette.hint, palette.onHint) {
                safely("tour after send") {
                    attached?.let { a -> a.hintWanted = false; a.hintRoot.visibility = View.GONE }
                    hintWanted = false
                    onTourTipDone()
                }
            }
            val maxW = layout.hintMaxWidth(ctx.resources.displayMetrics.widthPixels)
            val w = TourBubbleSpec.widthPx(TourTip.AFTER_SEND, maxW, density)
            tip.pointer = TourPointer.DOWN
            tip.pointerX = if (onLeft) ctx.dp(52) / 2f else w - ctx.dp(52) / 2f
            hintRoot.addView(tip, LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val hint = TextView(ctx).apply {
            setText(if (scrollHint) R.string.pintiv_scroll_hint else R.string.pintiv_pick_hint)
            style(Type.LABEL_LARGE, palette.onHint)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, PickPinLayout.HINT_TEXT_SP)
            val lineHeightPx = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, PickPinLayout.HINT_LINE_SP, ctx.resources.displayMetrics)
            val fm = paint.getFontMetricsInt(null)
            setLineSpacing((lineHeightPx - fm).coerceAtLeast(0f), 1f)
            maxWidth = layout.hintMaxWidth(ctx.resources.displayMetrics.widthPixels)
            // Neither line wraps: on a narrow window the text steps down (to 13 sp at the least) until its widest line
            // fits; only past that, or at the largest font sizes, does a step wrap (and hang, below).
            val widest = (text?.toString() ?: "").split('\n').maxOfOrNull { paint.measureText(it) } ?: 0f
            val fitted = PickPinLayout.fittedTextSp(widest, (maxWidth - ctx.dp(32)).toFloat())
            if (fitted < PickPinLayout.HINT_TEXT_SP) {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, fitted)
                setLineSpacing((lineHeightPx * fitted / PickPinLayout.HINT_TEXT_SP - paint.getFontMetricsInt(null)).coerceAtLeast(0f), 1f)
            }
            // Numbered steps hang: a step that wraps (larger text) lines up after its "1. ".
            text = HintSteps.hanging(text, paint)
            textDirection = View.TEXT_DIRECTION_LOCALE
            background = rounded(palette.hint, ctx.dpF(12f))
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(12))
        }
        if (!afterSendTip) {
            hintRoot.addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            hintRoot.addView(PointerView(ctx, palette.hint), LinearLayout.LayoutParams(ctx.dp(14), ctx.dp(8)).apply {
                marginEnd = (ctx.dp(52) - ctx.dp(14)) / 2
                marginStart = (ctx.dp(52) - ctx.dp(14)) / 2
            })
        }

        val wm = activity.windowManager
        fun params(x: Int, y: Int, title: String) = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            token = decor.windowToken
            // WindowManager doesn't resolve START/END: the side is absolute.
            gravity = layout.gravity
            this.x = x
            this.y = y
            this.title = title
            windowAnimations = 0
        }
        val pinParams = params(layout.pinX, layout.pinY, "pintiv pick")
        val a = Attached(WeakReference(activity), wm, hintRoot, pinRoot, pin, close, pinParams, spot)
        a.hintWanted = hintVisible
        hintWanted = hintVisible
        pin.setOnTouchListener(PinDrag(activity, decor, a, layout))
        // Attached only once both windows are up: a failure removes what was added and leaves nothing behind.
        try {
            wm.addView(pinRoot, pinParams)
            // The hint takes no touches: a scroll that starts on it reaches the app (drag to scroll's second drag).
            // The after-send tip's bubble takes its own (its "Got it").
            wm.addView(hintRoot, params(layout.hintX, layout.hintY, "pintiv pick hint").apply {
                if (!afterSendTip) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            })
        } catch (t: Throwable) {
            for (v in listOf(pinRoot, hintRoot)) {
                try {
                    if (v.isAttachedToWindow || v.parent != null) wm.removeViewImmediate(v)
                } catch (_: Throwable) {
                }
            }
            throw t
        }
        attached = a
        lastArgs = againArgs
        lastOnMoved = onMoved
        hintRoot.visibility = if (hintVisible) View.VISIBLE else View.GONE

        // The pin flies to its spot (or fades in); the × and the hint wait until it lands.
        val fly = arrival as? Arrival.Fly
        when {
            fly != null && animationsEnabled(ctx) -> {
                a.silentLanding = fly.silentLanding
                try {
                    flyIn(activity, decor, a, layout, fly.from, theme)
                } catch (t: Throwable) {
                    // The flight couldn't start: the pin lands at once, and stays.
                    UiLog.w("pick pin flight failed: ${t.javaClass.simpleName}")
                    land(a)
                }
            }
            arrival !is Arrival.None -> {
                // Reduced motion, or no view to fly from: it fades in at its spot.
                pinRoot.alpha = 0f
                if (animationsEnabled(ctx)) {
                    pinRoot.animate().alpha(1f).setDuration(FADE_MILLIS).start()
                } else {
                    pinRoot.alpha = 1f
                }
            }
        }
    }

    /** The last hint visibility asked for (a re-attach after a move keeps it). */
    private var hintWanted: Boolean = true

    /**
     * The flight: a pin drawn in a window that takes no touches starts
     * at [from] at its size and travels on a slight arc to its spot, growing to its own size, in about 350 ms
     * (emphasized decelerate). Meanwhile the real pin, the × and the hint are hidden and taps do nothing. On landing:
     * a tick, then the hint grows out of the pin's corner (200 ms).
     */
    private fun flyIn(activity: Activity, decor: View, a: Attached, layout: PickPinLayout, from: android.graphics.RectF, theme: PintivTheme) {
        val ctx: Context = activity
        a.pinRoot.alpha = 0f
        // The × waits for the landing (and can't be tapped meanwhile), as does the hint.
        a.close.visibility = View.INVISIBLE
        a.hintRoot.visibility = View.GONE
        val target = layout.pinRectOnWindow(decor.width, decor.height)
        val origin = IntArray(2).also { decor.getLocationOnScreen(it) }
        val start = android.graphics.RectF(from.left - origin[0], from.top - origin[1], from.right - origin[0], from.bottom - origin[1])
        val flyer = FloatingButton.ButtonView(ctx, liveColor ?: theme.primary, R.string.pintiv_pick_pin_description).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
        }
        val frame = android.widget.FrameLayout(ctx).apply {
            pintivExcludedFromCapture = true
            clipChildren = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val pw = target.width().toInt()
        val ph = target.height().toInt()
        frame.addView(flyer, android.widget.FrameLayout.LayoutParams(pw, ph))
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            token = decor.windowToken
            gravity = Gravity.TOP or Gravity.LEFT
            title = "pintiv pick flight"
            windowAnimations = 0
        }
        a.flight = frame
        a.wm.addView(frame, lp)
        flyer.pivotX = 0f
        flyer.pivotY = 0f
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = FLIGHT_MILLIS
            interpolator = android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
            addUpdateListener { va ->
                safely("pick flight frame") {
                    val f = va.animatedValue as Float
                    val p = PickPinFlight.at(start, target, f)
                    flyer.translationX = p[0]
                    flyer.translationY = p[1]
                    flyer.scaleX = p[2] / pw
                    flyer.scaleY = p[3] / ph
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    safely("pick flight") { cancelled = true }
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    safely("pick flight") { if (!cancelled && attached === a) land(a) }
                }
            })
        }
        a.flightAnimator = anim
        anim.start()
    }

    private fun land(a: Attached) {
        val f = a.flight
        a.flight = null
        a.flightAnimator = null
        a.pinRoot.alpha = 1f
        a.close.visibility = View.VISIBLE
        try {
            if (f != null) a.wm.removeViewImmediate(f)
        } catch (_: Throwable) {
        }
        // Drag to scroll already gave its one tick at the switch: no second one on landing.
        if (!a.silentLanding) Haptics.landed(a.pin)
        a.silentLanding = false
        if (a.hintWanted) {
            // The hint grows out of the pin's corner.
            val h = a.hintRoot
            h.visibility = View.VISIBLE
            h.scaleX = 0.2f
            h.scaleY = 0.2f
            h.alpha = 0f
            h.post {
                safely("pick hint") {
                    h.pivotX = if ((h as? LinearLayout)?.gravity == Gravity.LEFT) 0f else h.width.toFloat()
                    h.pivotY = h.height.toFloat()
                    h.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(HINT_GROW_MILLIS).start()
                }
            }
        }
    }

    /**
     * A drag past the touch slop moves the pin (the × and the hint hide); a tap still opens feedback mode. On
     * release it snaps to the nearer side, 16 dp in, at the height it was dropped, clear of the system bars and the
     * cutout; the spot is saved for the install.
     */
    private class PinDrag(private val activity: Activity, private val decor: View, private val a: Attached, private val layout: PickPinLayout) : View.OnTouchListener {
        private val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false

        /** A gesture that started after the landing: one that began during the flight is ignored to its end. */
        private var downSeen = false

        override fun onTouch(v: View, e: android.view.MotionEvent): Boolean = safelyOr("pick pin drag", true) {
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) downSeen = a.flight == null
            if (a.flight != null || !downSeen) return@safelyOr true
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    dragging = false
                    val loc = IntArray(2)
                    a.pinRoot.getLocationOnScreen(loc)
                    val origin = IntArray(2).also { decor.getLocationOnScreen(it) }
                    startX = loc[0] - origin[0]
                    startY = loc[1] - origin[1]
                    v.isPressed = true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && Math.hypot(dx.toDouble(), dy.toDouble()) > slop) {
                        dragging = true
                        v.isPressed = false
                        a.close.visibility = View.INVISIBLE
                        a.hintRoot.visibility = View.GONE
                        a.pinParams.gravity = Gravity.TOP or Gravity.LEFT
                        Haptics.dragStarted(v)
                    }
                    if (dragging) {
                        a.pinParams.x = (startX + dx).toInt()
                        a.pinParams.y = (startY + dy).toInt()
                        try {
                            a.wm.updateViewLayout(a.pinRoot, a.pinParams)
                        } catch (t: Throwable) {
                            // The window went away meanwhile ("not attached to window manager") stays quiet.
                            if (t !is IllegalArgumentException) failed("pick pin drag", t)
                        }
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    if (dragging) {
                        dragging = false
                        val pinLoc = IntArray(2).also { a.pin.getLocationOnScreen(it) }
                        val origin = IntArray(2).also { decor.getLocationOnScreen(it) }
                        val cx = pinLoc[0] - origin[0] + a.pin.width / 2f
                        val bottom = pinLoc[1] - origin[1] + a.pin.height.toFloat()
                        val safe = SafeInsets.of(decor.rootWindowInsets)
                        val spot = PickPinSnap.snap(cx, bottom, decor.width, decor.height, safe.top, safe.bottom, activity.resources.displayMetrics.density)
                        safely("pick pin snap") { settle(a, activity, spot, moved = true) }
                    } else {
                        safely("pick pin") { v.performClick() }
                    }
                    downSeen = false
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    downSeen = false
                    if (dragging) {
                        dragging = false
                        // Put back where it was (no event): only while this pin is still the one showing.
                        safely("pick pin snap") { settle(a, activity, a.spot, moved = false) }
                    }
                }
            }
            true
        }
    }

    const val FLIGHT_MILLIS: Long = 350
    const val HINT_GROW_MILLIS: Long = 200
    const val FADE_MILLIS: Long = 150

    /** The × beside the pin: a 32 dp white circle with a dark 12 dp ✕ and a light shadow, in a 48 dp touch target. */
    @SuppressLint("ViewConstructor")
    private class GoToCloseButton(context: Context) : ImageView(context) {
        init {
            // A 12 sp ✕: it follows the font size, up to what the 32 dp circle holds.
            val m = context.resources.displayMetrics
            val sp = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 12f, m) / m.density
            setImageDrawable(IconDrawable(context, Icon.CLOSE, sp.coerceIn(10f, 20f), CLOSE_INK))
            scaleType = ScaleType.CENTER
            val inset = (context.dp(PickPinLayout.CLOSE_TARGET_DP) - context.dp(PickPinLayout.CLOSE_DP)) / 2
            val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
            background = ripple(InsetDrawable(circle, inset), InsetDrawable(mask, inset), withAlpha(CLOSE_INK, 0.16f))
            elevation = context.dpF(2f)
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) =
                    safely("pick pin close outline") { outline.setOval(inset, inset, view.width - inset, view.height - inset) }
            }
            isClickable = true
            isFocusable = true
        }

        private companion object {
            /** The ✕'s dark ink (the design's on-surface), on the white circle in light and dark mode alike. */
            const val CLOSE_INK: Int = 0xFF1B1B1F.toInt()
        }
    }

    /** The hint's pointer: a small triangle pointing down at the pin. */
    @SuppressLint("ViewConstructor")
    private class PointerView(context: Context, color: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
        private val path = Path()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = safely("pick pin hint layout") {
            path.reset()
            path.moveTo(0f, 0f); path.lineTo(w.toFloat(), 0f); path.lineTo(w / 2f, h.toFloat()); path.close()
        }

        override fun onDraw(canvas: Canvas) {
            safely("pick pin hint draw") { canvas.drawPath(path, paint) }
        }
    }
}

/** The side the pintiv pin sits on ("Go to the screen"), absolute (not start or end). */
internal enum class PickPinSide(val wire: String) { LEFT("left"), RIGHT("right") }

/** Where the pintiv pin sits: its side, and its bottom edge's height above the window's bottom, in dp. */
internal data class PickPinSpot(val side: PickPinSide, val bottomDp: Float) {
    companion object {
        /** Bottom right (bottom left in right-to-left layouts), 96 dp up: the design's spot. */
        fun default(rtl: Boolean): PickPinSpot =
            PickPinSpot(if (rtl) PickPinSide.LEFT else PickPinSide.RIGHT, PickPinLayout.PIN_BOTTOM_DP.toFloat())
    }
}

/** The pin's snap: the nearer side edge, at the height the pin was dropped. Pure, for the JVM tests. */
internal object PickPinSnap {
    /**
     * The spot for a pin released with its center at [centerX] and its bottom edge at [bottomY] (window pixels) in a
     * [width] × [height] window. The height is kept clear of the status bar ([safeTop]), the navigation bar
     * ([safeBottom]) and a 16 dp margin.
     */
    fun snap(centerX: Float, bottomY: Float, width: Int, height: Int, safeTop: Int, safeBottom: Int, density: Float): PickPinSpot {
        val side = if (centerX < width / 2f) PickPinSide.LEFT else PickPinSide.RIGHT
        val d = if (density > 0f) density else 1f
        val fromBottomDp = (height - bottomY) / d
        return PickPinSpot(side, clampBottomDp(fromBottomDp, height, safeTop, safeBottom, d))
    }

    /** A bottom height (dp) kept inside the window: at least 16 dp above the navigation bar, the pin below the status bar. */
    fun clampBottomDp(bottomDp: Float, height: Int, safeTop: Int, safeBottom: Int, density: Float): Float {
        val d = if (density > 0f) density else 1f
        val min = safeBottom / d + PickPinLayout.EDGE_DP
        val max = (height - safeTop) / d - PickPinLayout.PIN_HEIGHT_DP - PickPinLayout.EDGE_DP
        if (!bottomDp.isFinite()) return PickPinLayout.PIN_BOTTOM_DP.toFloat()
        return if (max < min) min else bottomDp.coerceIn(min, max)
    }
}

/**
 * The flight's path: a slight arc from the start rectangle to the pin's, growing to its size. Pure, for the JVM tests.
 */
internal object PickPinFlight {
    /** At [f] (0 to 1, already eased): [left, top, width, height] of the flying pin. */
    fun at(start: android.graphics.RectF, end: android.graphics.RectF, f: Float): FloatArray =
        at(start.left, start.top, start.right, start.bottom, end.left, end.top, end.right, end.bottom, f)

    fun at(sl: Float, st: Float, sr: Float, sb: Float, el: Float, et: Float, er: Float, eb: Float, f: Float): FloatArray {
        val t = f.coerceIn(0f, 1f)
        val ew = er - el
        val eh = eb - et
        // The pin keeps its shape: it starts at the view's size along its shorter side, centred on it.
        val k = minOf((sr - sl).coerceAtLeast(1f) / ew.coerceAtLeast(1f), (sb - st).coerceAtLeast(1f) / eh.coerceAtLeast(1f))
        val sw = ew * k
        val sh = eh * k
        val sl0 = sl
        val st0 = st
        val w = sw + (ew - sw) * t
        val h = sh + (eh - sh) * t
        val scx = (sl0 + sr) / 2f
        val scy = (st0 + sb) / 2f
        val ecx = el + ew / 2f
        val ecy = et + eh / 2f
        // A quadratic curve whose control point sits off the straight line by an eighth of its length: a slight arc.
        val mx = (scx + ecx) / 2f
        val my = (scy + ecy) / 2f
        val dx = ecx - scx
        val dy = ecy - scy
        val cx = mx + dy / 8f
        val cy = my - dx / 8f
        val u = 1f - t
        val x = u * u * scx + 2 * u * t * cx + t * t * ecx
        val y = u * u * scy + 2 * u * t * cy + t * t * ecy
        return floatArrayOf(x - w / 2f, y - h / 2f, w, h)
    }
}

/**
 * The pintiv pin's spot for the install: read off the main thread once, kept in memory, saved off the main
 * thread, in the SDK's one file (`pintiv_sdk.xml`, through feedback-net): the side and the height only.
 */
internal object PickPinSpots {
    @Volatile
    var current: PickPinSpot? = null
        private set

    @Volatile
    var isLoaded: Boolean = false
        private set

    private var loading = false
    /** In the SDK's one file (feedback-net's `PintivUiSettings`): "left:312.5" (the side, and the height in dp). */
    private const val KEY = "pick_spot"

    fun format(spot: PickPinSpot): String = spot.side.wire + ":" + (Math.round(spot.bottomDp * 10) / 10f)

    fun parse(raw: String?): PickPinSpot? {
        val parts = raw?.split(':') ?: return null
        if (parts.size != 2) return null
        val side = PickPinSide.entries.firstOrNull { it.wire == parts[0] } ?: return null
        val bottom = parts[1].toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f && it <= 10_000f } ?: return null
        return PickPinSpot(side, bottom)
    }

    /** Tests: a spot as if read from the file. */
    fun setForTest(spot: PickPinSpot?) {
        current = spot
        isLoaded = true
    }

    fun load(app: Context, done: () -> Unit) {
        if (isLoaded) return done()
        if (loading) return
        loading = true
        FeedbackFlow.offMain(Runnable {
            val spot = try {
                @OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
                val raw = dev.pintiv.feedback.net.PintivUiSettings.read(app, KEY)
                PickPinSpots.parse(raw)
            } catch (_: Throwable) {
                null
            }
            FeedbackFlow.onMain(Runnable {
                current = current ?: spot
                isLoaded = true
                loading = false
                done()
            })
        })
    }

    fun save(app: Context, spot: PickPinSpot) {
        current = spot
        isLoaded = true
        FeedbackFlow.offMain(Runnable {
            @OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
            dev.pintiv.feedback.net.PintivUiSettings.write(app, KEY, format(spot))
        })
    }
}

/**
 * Where the pick-a-screen pin's two windows go, in pixels from the bottom and the pin's side (absolute gravity),
 * inside the safe area: the pin 16 dp from the side at the spot's height (96 dp up by default, clear of an 80 dp
 * bottom navigation bar), and the hint 6 dp above the pin, its edge on the pin's. Pure, for the
 * JVM tests.
 */
internal class PickPinLayout(
    private val density: Float,
    spot: PickPinSpot,
    safeLeft: Int,
    safeRight: Int,
    safeTop: Int,
    safeBottom: Int,
    windowHeight: Int,
) {
    private fun dp(v: Int): Int = Math.round(v * density)
    private fun dp(v: Float): Int = Math.round(v * density)

    /** Room for the pin's shadow inside its window. */
    val pinPad: Int = dp(12)

    val onLeft: Boolean = spot.side == PickPinSide.LEFT

    val gravity: Int = android.view.Gravity.BOTTOM or if (onLeft) android.view.Gravity.LEFT else android.view.Gravity.RIGHT

    private val sideInset = if (onLeft) safeLeft else safeRight

    /** The pin's bottom edge above the window's bottom, kept clear of the bars (a saved spot from a taller window). */
    private val bottomPx: Int = if (windowHeight > 0) {
        dp(PickPinSnap.clampBottomDp(spot.bottomDp, windowHeight, safeTop, safeBottom, density))
    } else {
        safeBottom + dp(PIN_BOTTOM_DP)
    }

    val pinX: Int = sideInset + dp(SIDE_DP) - pinPad
    val pinY: Int = bottomPx - pinPad

    val hintX: Int = sideInset + dp(SIDE_DP)
    val hintY: Int = bottomPx + dp(PIN_HEIGHT_DP) + dp(HINT_GAP_DP)

    /** The hint is as wide as it needs, up to the window's width less 32 dp. */
    fun hintMaxWidth(windowWidth: Int): Int = (windowWidth - dp(32)).coerceAtLeast(dp(160))

    /** The pin's own rectangle (52 × 56 dp) in the window, for the flight's landing. */
    fun pinRectOnWindow(width: Int, height: Int): android.graphics.RectF {
        val w = dp(52).toFloat()
        val h = dp(PIN_HEIGHT_DP).toFloat()
        val left = if (onLeft) (sideInset + dp(SIDE_DP)).toFloat() else width - sideInset - dp(SIDE_DP) - w
        val bottom = (height - bottomPx).toFloat()
        return android.graphics.RectF(left, bottom - h, left + w, bottom)
    }

    companion object {
        const val SIDE_DP: Int = 16
        const val PIN_BOTTOM_DP: Int = 96
        const val PIN_HEIGHT_DP: Int = 56
        const val HINT_GAP_DP: Int = 6
        const val EDGE_DP: Float = 16f

        /** The bigger hint: 17 sp on 24 sp lines (was 14 on 20). */
        const val HINT_TEXT_SP: Float = 17f
        const val HINT_LINE_SP: Float = 24f

        /** The smallest the hint's text steps down to so that neither line wraps. */
        const val HINT_MIN_TEXT_SP: Float = 13f

        /**
         * The hint's text size: [HINT_TEXT_SP], or smaller (down to [HINT_MIN_TEXT_SP]) so that its widest line, [widestPx]
         * wide at [HINT_TEXT_SP], fits in [roomPx] (the bubble's width less its padding).
         */
        fun fittedTextSp(widestPx: Float, roomPx: Float): Float {
            if (widestPx <= 0f || roomPx <= 0f || widestPx <= roomPx) return HINT_TEXT_SP
            // A hair under the exact ratio, so rounding never tips the line over.
            return (HINT_TEXT_SP * roomPx / widestPx * 0.98f).coerceIn(HINT_MIN_TEXT_SP, HINT_TEXT_SP)
        }

        /** The × beside the pin: 32 dp across, 10 dp from the pin, in a 48 dp touch target. */
        const val CLOSE_DP: Int = 32
        const val CLOSE_GAP_DP: Int = 10
        const val CLOSE_TARGET_DP: Int = 48
    }
}

/** The hint's numbered steps with a hanging indent: each line of a step after its first starts under the step's text. */
internal object HintSteps {
    /** Where each step's text starts: after its number and ". " (e.g. "1. "), or 0 for a line with none. */
    fun indents(text: String): List<Pair<Int, String>> = text.split('\n').map { line ->
        val m = Regex("^(\\d+\\.\\s+)").find(line)
        (m?.value?.length ?: 0) to line
    }

    fun hanging(text: CharSequence?, paint: android.text.TextPaint): CharSequence {
        val t = text?.toString() ?: return ""
        return try {
            val out = android.text.SpannableStringBuilder(t)
            var start = 0
            for ((n, line) in indents(t)) {
                val end = start + line.length
                if (n > 0) {
                    val rest = Math.round(paint.measureText(line, 0, n))
                    out.setSpan(android.text.style.LeadingMarginSpan.Standard(0, rest), start, end, android.text.Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
                }
                start = end + 1
            }
            out
        } catch (_: Throwable) {
            t
        }
    }
}
