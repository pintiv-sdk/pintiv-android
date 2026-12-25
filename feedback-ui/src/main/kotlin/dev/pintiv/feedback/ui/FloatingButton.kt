@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The optional floating "Send feedback" button (off by default): 48 dp, in a small panel window over the resumed
 * activity, excluded from capture. Drag it anywhere; it snaps to the nearest side when let go. Hidden on excluded
 * screens and while feedback is open. Main thread only.
 */
internal object FloatingButton {
    /** Where the button rests: which side, and its top as a fraction of the space it can move in. */
    data class Position(val onRight: Boolean, val fraction: Float)

    private var position = Position(onRight = true, fraction = 0.7f)
    private var attached: Attached? = null

    val isShowing: Boolean get() = attached != null

    /** The button's fill color (the one a crossfade is going to), or null when it isn't showing. Debug API. */
    val fillColorForDebug: Int? get() = (attached?.root?.getChildAt(0) as? ButtonView)?.fillColor

    /** The debug API: a tap on the button, as the person's would be. False when it isn't showing. */
    fun performClickForDebug(): Boolean = attached?.root?.let { root ->
        val child = if (root.childCount > 0) root.getChildAt(0) else root
        child.performClick()
    } ?: false

    private class Attached(val activity: WeakReference<Activity>, val wm: WindowManager, val root: FrameLayout, val lp: WindowManager.LayoutParams) {
        var animator: ValueAnimator? = null
    }

    /**
     * Shows or hides the button on [activity] (the resumed one, or null when none is). When the window isn't ready yet,
     * [recheck] runs after its first layout, so the decision is taken again with the settings of that moment.
     */
    fun update(activity: Activity?, visible: Boolean, recheck: () -> Unit, onClick: () -> Unit) {
        val current = attached
        if (current != null && (!visible || current.activity.get() !== activity)) detach()
        // Already showing here: a new config (or the app's theme) may have changed its color, so it restyles at once.
        // In a 0.2 s crossfade (none with the phone's animations off).
        restyleNow()
        if (!visible || activity == null || attached != null) return
        if (activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.peekDecorView() ?: return
        if (decor.windowToken == null) {
            // Not attached yet (right after onResume): try once more after the first layout.
            decor.post { safely("floating button") { if (attached == null) recheck() } }
            return
        }
        try {
            attach(activity, decor, onClick)
            shown()
        } catch (t: Throwable) {
            UiLog.w("floating button failed: ${t.javaClass.simpleName}")
            // A window added before the error goes too (detach removes it), so nothing of the button is left behind.
            detach()
            // The activity's window going away under it is the platform's refusal, not pintiv's error.
            if (t !is WindowManager.BadTokenException) failed("floating button setup", t)
        }
    }

    /** The button on show takes the newest config's color (or the theme kept from the last launch), crossfaded. */
    fun restyleNow() {
        attached?.let { a -> (a.root.getChildAt(0) as? ButtonView)?.restyle(fillColor(a.root.context), animated = true) }
    }

    /**
     * The button showed: the first time in a process, the theme kept from the last launch is read (off the main
     * thread; it restyles the button when it comes) and the config is asked for, so a change made in the dashboard
     * since shows at once.
     */
    private fun shown() {
        if (LiveConfig.launchRefreshed) return
        safely("floating button kept theme") {
            dev.pintiv.feedback.net.PintivNetwork.loadKeptBranding { kept -> if (kept != null) safely("floating button kept theme") { restyleNow() } }
        }
        LiveConfig.floatingButtonShown()
    }

    fun detach() {
        val a = attached ?: return
        attached = null
        a.animator?.cancel()
        try {
            a.wm.removeViewImmediate(a.root)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attach(activity: Activity, decor: View, onClick: () -> Unit) {
        val ctx: Context = activity
        // 52 × 56 dp with 16 dp corners.
        val size = ctx.dp(56)
        val buttonWidth = ctx.dp(52)
        val pad = ctx.dp(12) // room for the shadow inside the window (it falls below the button)
        val root = FrameLayout(ctx).apply {
            pintivExcludedFromCapture = true
            clipChildren = false
            clipToPadding = false
            setPadding(pad, pad, pad, pad)
        }
        // Its mark and ring follow the pin visibility rule (ButtonView), so it shows on any screen.
        val button = ButtonView(ctx, fillColor(ctx))
        root.addView(button, FrameLayout.LayoutParams(buttonWidth, size))
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            token = decor.windowToken
            gravity = Gravity.TOP or Gravity.START
            title = "pintiv"
            windowAnimations = 0
        }
        val wm = activity.windowManager
        val a = Attached(WeakReference(activity), wm, root, lp)
        val outer = size + 2 * pad
        val bounds = { boundsOf(decor, outer, pad) }
        place(lp, bounds(), position)
        wm.addView(root, lp)
        attached = a

        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        button.setOnClickListener { safely("floating button") { onClick() } }
        button.setOnTouchListener { v, e ->
            try {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        a.animator?.cancel()
                        downRawX = e.rawX; downRawY = e.rawY; startX = lp.x; startY = lp.y; dragging = false
                        v.isPressed = true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downRawX
                        val dy = e.rawY - downRawY
                        if (!dragging && hypot(dx, dy) > slop) {
                            dragging = true
                            v.isPressed = false
                        }
                        if (dragging) {
                            val b = bounds()
                            lp.x = (startX + dx).toInt().coerceIn(b.left.toInt(), b.right.toInt())
                            lp.y = (startY + dy).toInt().coerceIn(b.top.toInt(), b.bottom.toInt())
                            wm.updateViewLayout(root, lp)
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        v.isPressed = false
                        if (dragging) snap(a, bounds()) else v.performClick()
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        if (dragging) snap(a, bounds())
                    }
                }
            } catch (t: Throwable) {
                failed("floating button touch", t)
            }
            true
        }
    }

    /**
     * The button's color: Branding's accent of the mode pintiv's UI is in (its forced theme, else the app's), from the
     * newest config; without one, the app's primary (pintiv's blue by default), as before.
     */
    private fun fillColor(ctx: Context): Int {
        val b = BrandingEnvironment.latest()
        return b.accent(b.night(BrandingEnvironment.systemNight(ctx)))
            ?: FeedbackFlow.host?.theme?.primary ?: dev.pintiv.feedback.PintivTheme.DEFAULT_PRIMARY
    }

    /** Where the window's top-left corner may go: inside the safe area, 16 dp from the sides (pixels). */
    private fun boundsOf(decor: View, outer: Int, pad: Int): RectF {
        val safe = SafeInsets.of(decor.rootWindowInsets)
        val margin = decor.context.dp(16) - pad
        val left = (safe.left + margin).toFloat()
        val right = (decor.width - safe.right - margin - outer).toFloat().coerceAtLeast(left)
        val top = (safe.top + margin).toFloat()
        val bottom = (decor.height - safe.bottom - margin - outer).toFloat().coerceAtLeast(top)
        return RectF(left, top, right, bottom)
    }

    private fun place(lp: WindowManager.LayoutParams, b: RectF, p: Position) {
        lp.x = (if (p.onRight) b.right else b.left).toInt()
        lp.y = (b.top + p.fraction.coerceIn(0f, 1f) * (b.bottom - b.top)).toInt()
    }

    private fun snap(a: Attached, b: RectF) {
        val target = FloatingSnap.snap(a.lp.x.toFloat(), a.lp.y.toFloat(), b.left, b.top, b.right, b.bottom)
        position = Position(target.onRight, target.fraction)
        val endX = (if (target.onRight) b.right else b.left).toInt()
        val endY = a.lp.y.coerceIn(b.top.toInt(), b.bottom.toInt())
        val ctx = a.root.context
        if (!animationsEnabled(ctx)) {
            a.lp.x = endX; a.lp.y = endY
            safely("floating button") { a.wm.updateViewLayout(a.root, a.lp) }
            return
        }
        val startX = a.lp.x
        val startY = a.lp.y
        a.animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                safely("floating button snap") {
                    val f = it.animatedValue as Float
                    a.lp.x = (startX + (endX - startX) * f).toInt()
                    a.lp.y = (startY + (endY - startY) * f).toInt()
                    if (attached === a) safely("floating button") { a.wm.updateViewLayout(a.root, a.lp) } else cancel()
                }
            }
            start()
        }
    }

    /**
     * The button: a rounded square in [fillColor] with the pin glyph and a 2 dp ring inside its edge, both in the pin's
     * edge color ([BrandColors.pinEdge]): white on a dark or strong color, dark ink on a light one. So it shows on any
     * screen, in every color: never white on white, and a near-black button keeps a white ring on a dark screen.
     */
    @SuppressLint("ViewConstructor")
    internal class ButtonView(context: Context, fillColor: Int, description: Int = R.string.pintiv_floating_button_description) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.dpF(2f)
        }
        private val ringBox = RectF()

        /** The color it's drawn in now (debug and tests). */
        var fillColor: Int = fillColor
            private set

        /** The mark's and the ring's color: [BrandColors.pinEdge] of [fillColor]. */
        val edgeColor: Int get() = icon.color

        init {
            paintWith(fillColor)
        }

        private var fade: ValueAnimator? = null

        /**
         * Takes [color] (and its edge color) and redraws, when it changed; [animated]: crossfaded in 0.2 s (none with
         * the phone's animations off). Main thread.
         */
        fun restyle(color: Int, animated: Boolean = false) {
            if (color == fillColor && fade == null) return
            fade?.cancel()
            fade = null
            if (!animated) {
                paintWith(color)
                invalidate()
                return
            }
            val from = fill.color
            fillColor = color
            fade = LiveConfig.crossfadeColor(context, from, color) { c ->
                paintWith(c)
                fillColor = color
                invalidate()
            }
        }

        private fun paintWith(color: Int) {
            fillColor = color
            fill.color = color
            val edge = BrandColors.pinEdge(color)
            icon.color = edge
            ring.color = edge
        }
        private val glyph = Path()
        private val box = RectF()
        private val radius = context.dpF(16f)

        init {
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(description)
            elevation = context.dpF(6f)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = safely("floating button outline") {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = safely("floating button size") {
            // The glyph 24 dp high, centered (its tip at the bottom).
            val gh = context.dpF(24f)
            val s = gh / PinGlyph.HEIGHT
            val m = android.graphics.Matrix()
            m.setScale(s, s)
            m.postTranslate((w - PinGlyph.WIDTH * s) / 2f, (h - gh) / 2f)
            glyph.reset()
            PinGlyph.path().transform(m, glyph)
            glyph.fillType = Path.FillType.EVEN_ODD
        }

        override fun onDraw(canvas: Canvas) = safely("floating button paint") {
            fill.alpha = if (isPressed) 220 else 255
            box.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawRoundRect(box, radius, radius, fill)
            ring.alpha = fill.alpha
            val half = ring.strokeWidth / 2f
            ringBox.set(half, half, width - half, height - half)
            canvas.drawRoundRect(ringBox, radius - half, radius - half, ring)
            canvas.drawPath(glyph, icon)
        }

        override fun setPressed(pressed: Boolean) = safely("floating button press") {
            super.setPressed(pressed)
            invalidate()
        }
    }
}

/** The floating button's snap rule. Pure, so it runs in plain JVM unit tests. */
internal object FloatingSnap {
    data class Target(val onRight: Boolean, val fraction: Float)

    /** Snaps a window at ([x], [y]) to the nearer side of the allowed box, keeping its height. */
    fun snap(x: Float, y: Float, left: Float, top: Float, right: Float, bottom: Float): Target {
        val onRight = abs(x - right) < abs(x - left)
        val cy = y.coerceIn(top, bottom)
        val fraction = if (bottom > top) (cy - top) / (bottom - top) else 0f
        return Target(onRight, fraction)
    }
}
