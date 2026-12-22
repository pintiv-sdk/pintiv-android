@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Bundle
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import dev.pintiv.feedback.PintivTheme
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The frozen screenshot, full screen with a light tint and the faded pintiv-blue border (display only), with the pin. Taps place or move the pin, a drag on the pin
 * moves it, a long-press on it removes it, and pinch zooms and pans (one finger pans too once zoomed).
 *
 * The content transform maps image pixels to view pixels; the sheet shift moves everything up so the pin stays above
 * the sheet. Every tap goes through the inverse of both, so pin coordinates are in the image's own pixels whatever
 * the zoom, pan, shift, system bars or cutouts.
 */
@SuppressLint("ViewConstructor")
internal class ScreenshotView(
    context: Context,
    private val session: Session,
    private val theme: PintivTheme,
    private val listener: Listener,
    private val look: DisplayLook = DisplayLook.of(null, theme),
) : View(context) {
    interface Listener {
        /** The pin was placed ([isNew]) or moved. */
        fun onPinChanged(isNew: Boolean, viaAccessibility: Boolean)
        fun onPinRemoved(viaAccessibility: Boolean)

        /** The pin's on-screen position changed (zoom, pan, shift, drag). */
        fun onPinMoved()

        /** A finger went down on the screenshot (to drop or drag the pin), or came up: the controls fade meanwhile. */
        fun onFingerDown() = Unit
        fun onFingerUp() = Unit
    }

    private var bitmap: Bitmap? = session.bitmap
    private val imageW: Int = bitmap?.width ?: 1
    private val imageH: Int = bitmap?.height ?: 1
    private val pins: PinState? = session.pins

    private var base: Transform? = null
    private var transform: Transform? = null
    private var shift = 0f
    private var shiftAnimator: ValueAnimator? = null

    /** The top of the sheet in view pixels when it's up, else null. */
    private var sheetTop: Float? = null
    var safe: SafeInsets = SafeInsets.ZERO
        set(value) {
            field = value
            recomputeShift(animate = false)
        }

    private val matrix = Matrix()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    /** The tint (or the app's dark dim) over the screenshot: display only. */
    private var dimColor = look.overlay(Stage.PLACING)
    private val magnifier = Magnifier(context, theme.primary)
    val pin = PinDrawing(context, theme.primary)
    private var pinScale = 1f
    private var pinAlpha = 1f
    private var pinAnimator: ValueAnimator? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val minTouch = dpF(48f)
    private val margin = dpF(16f)

    // Touch state.
    private var downOnPin = false
    private var draggingPin = false
    private var panning = false
    private var scaling = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragOffsetX = 0f
    private var dragOffsetY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (handedBack) return false
            if (draggingPin || panning || scaling || downOnPin || longPressed) return false
            // Pins on: a tap with a thread open only closes it (PinsLayer decides).
            if (intercepts(e.x, e.y)) return true
            val t = transform ?: return false
            val p = OverlayGeometry.viewToImage(e.x, e.y, t, shift, imageW, imageH) ?: return false
            placePin(p, viaAccessibility = false)
            return true
        }

    }).apply {
        // A second tap soon after the first must move the pin, not be swallowed as a double-tap.
        setOnDoubleTapListener(null)
        // Long-press is timed here, and only on the pin: a long hold anywhere else is still a tap that places the pin.
        setIsLongpressEnabled(false)
    }

    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val longPress = Runnable {
        safely("long press") {
            if (!downOnPin || draggingPin || scaling) return@safely
            downOnPin = false
            longPressed = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            removePin(viaAccessibility = false)
        }
    }

    /** The pin was removed by this gesture's long-press: its up event places nothing. */
    private var longPressed = false

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaling = true
            cancelPinDrag()
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val t = transform ?: return true
            val b = base ?: return true
            // The transform doesn't include the sheet shift: zoom about the focus point in unshifted coordinates.
            var next = OverlayGeometry.zoom(t, b, detector.scaleFactor, detector.focusX, detector.focusY - shift, imageW, imageH)
            next = OverlayGeometry.pan(next, b, detector.focusX - lastFocusX, detector.focusY - lastFocusY, imageW, imageH)
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            setTransform(next)
            return true
        }
    }).apply {
        // Quick scale (double-tap and drag) would fight the tap that places the pin.
        isQuickScaleEnabled = false
    }

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_screenshot_description)
        setBackgroundColor(Color.BLACK)
    }

    /** The color over the screenshot (the tint, or the app's dim), as [DisplayLook] gives it for the stage. */
    /** Whether the last pin change ended a drag (its haptic came when the drag started), not a tap. */
    var lastChangeByDrag: Boolean = false
        private set

    /** pinHere's spread: the tint shows only inside this circle (view pixels) while it grows; null when settled. */
    private var spreadRadius: Float? = null
    private var spreadX = 0f
    private var spreadY = 0f
    private val spreadPath = android.graphics.Path()

    /** Whether pinHere's spread is growing now (debug API and tests). */
    val isSpreading: Boolean get() = spreadRadius != null

    fun setSpread(x: Float, y: Float, radius: Float?) {
        spreadX = x
        spreadY = y
        spreadRadius = radius
        invalidate()
    }

    fun setOverlay(c: Int) {
        if (c != dimColor) {
            dimColor = c
            invalidate()
        }
    }

    /** Lets go of the bitmap before the session recycles it. */
    fun release() {
        removeCallbacks(longPress)
        shiftAnimator?.cancel()
        pinAnimator?.cancel()
        bitmap = null
        invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed || base == null) safely("overlay layout") { computeBase() }
    }

    private fun computeBase() {
        if (width <= 0 || height <= 0) return
        val view = Box(0f, 0f, width.toFloat(), height.toFloat())
        // The screenshot sits exactly where the activity's window was, unless the screen turned since the capture.
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val c = session.canvasOnScreen
        val canvas = if (c != null && session.captureOrientation == resources.configuration.orientation) {
            Box(c.left - loc[0], c.top - loc[1], c.right - loc[0], c.bottom - loc[1])
        } else {
            null
        }
        val b = OverlayGeometry.baseTransform(imageW, imageH, canvas, view)
        base = b
        transform = OverlayGeometry.fromRelative(session.relative, b, imageW, imageH)
        recomputeShift(animate = false)
        listener.onPinMoved()
        invalidate()
    }

    private fun setTransform(t: Transform) {
        transform = t
        base?.let { session.relative = OverlayGeometry.relative(t, it, imageW, imageH) }
        listener.onPinMoved()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        safely("overlay draw") { drawContent(canvas) }
    }

    private fun drawContent(canvas: Canvas) {
        val bmp = bitmap
        val t = transform
        if (bmp != null && !bmp.isRecycled && t != null) {
            matrix.setScale(t.scale, t.scale)
            matrix.postTranslate(t.tx, t.ty + shift)
            canvas.drawBitmap(bmp, matrix, bitmapPaint)
        }
        val r = spreadRadius
        if (r == null) {
            canvas.drawColor(dimColor)
        } else if (r > 0f) {
            // pinHere's spread: the tint grows out of the app's button as a circle.
            spreadPath.reset()
            spreadPath.addCircle(spreadX, spreadY, r, android.graphics.Path.Direction.CW)
            canvas.save()
            canvas.clipPath(spreadPath)
            canvas.drawColor(dimColor)
            canvas.restore()
        }
        val tip = pinTip()
        if (tip != null) pin.draw(canvas, tip.first, tip.second, pinScale, pinAlpha)
        // The magnifier while the pin is dragged.
        if (draggingPin && tip != null && bmp != null && !bmp.isRecycled && t != null) {
            val (cx, cy) = MagnifierGeometry.center(resources.displayMetrics.density, tip.first, tip.second, width.toFloat(), height.toFloat(), safe.top.toFloat())
            magnifier.draw(canvas, cx, cy, tip.first, tip.second) { c ->
                c.drawBitmap(bmp, matrix, bitmapPaint)
                c.drawColor(dimColor)
                pin.draw(c, tip.first, tip.second, 1f, 1f)
            }
        }
    }

    /** Whether the magnifier shows now (debug API and tests): while the pin is dragged. */
    val isMagnifierShowing: Boolean get() = draggingPin && magnifier.lastCenter != null

    /** Where the magnifier was last drawn on screen while it shows ([x, y], pixels), else null (debug API). */
    fun magnifierCenterOnScreen(): IntArray? {
        if (!draggingPin) return null
        val (cx, cy) = magnifier.lastCenter ?: return null
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return intArrayOf(loc[0] + Math.round(cx), loc[1] + Math.round(cy))
    }

    /**
     * Drag to scroll: asked once per gesture when one finger drags past the touch slop, off the pin
     * and not zoomed in; true when it took the gesture (pin mode handed the screen back), and the rest is ignored.
     */
    var dragToScroll: ((android.graphics.PointF?) -> Boolean)? = null
    private var handedBack = false

    /**
     * Writes where ([nx], [ny]) (0 to 1 of the screenshot) is now, in view pixels, into [out] (x, y): no allocation, for
     * drawing many points per frame. False when there's no transform yet.
     */
    fun normalizedToViewInto(nx: Float, ny: Float, out: FloatArray): Boolean {
        val t = transform ?: return false
        out[0] = nx.coerceIn(0f, 1f) * imageW * t.scale + t.tx
        out[1] = ny.coerceIn(0f, 1f) * imageH * t.scale + t.ty + shift
        return true
    }

    /** A view point (pixels) as 0 to 1 across and down the screenshot (zoom, pan and shift included), or null. */
    fun viewToNormalized(x: Float, y: Float): Pair<Float, Float>? {
        val t = transform ?: return null
        val s = t.shiftedY(shift)
        val ix = s.toImageX(x)
        val iy = s.toImageY(y)
        if (!ix.isFinite() || !iy.isFinite()) return null
        return (ix / imageW) to (iy / imageH)
    }

    /** Pins on: asked first on a tap that would place the pin; true when it took the tap. */
    var tapInterceptor: ((Float, Float) -> Boolean)? = null

    /** Sample feedback: asked before [tapInterceptor] (an open sample card closes, and the tap drops nothing). */
    var samplesTapInterceptor: (() -> Boolean)? = null

    private fun intercepts(x: Float, y: Float): Boolean =
        samplesTapInterceptor?.invoke() == true || tapInterceptor?.invoke(x, y) == true

    /** Where a point 0 to 1 across and down the screenshot is now, in view pixels (zoom, pan and shift included). */
    fun normalizedToView(nx: Double, ny: Double): Pair<Float, Float>? {
        val t = transform ?: return null
        if (!nx.isFinite() || !ny.isFinite()) return null
        val p = ImagePoint((nx.coerceIn(0.0, 1.0) * imageW).toFloat(), (ny.coerceIn(0.0, 1.0) * imageH).toFloat())
        return OverlayGeometry.imageToView(p, t, shift)
    }

    /** The pin's tip in view pixels, or null when there's no pin. */
    fun pinTip(): Pair<Float, Float>? {
        val p = pins?.pin ?: return null
        val t = transform ?: return null
        return OverlayGeometry.imageToView(p, t, shift)
    }

    // ---- Sheet ----

    /** The sheet rose to [top] (view pixels) or went down (null). */
    fun setSheetTop(top: Float?, animate: Boolean) {
        sheetTop = top
        recomputeShift(animate)
    }

    private fun recomputeShift(animate: Boolean) {
        val top = sheetTop
        val p = pins?.pin
        val t = transform
        val target = if (top == null || p == null || t == null) {
            0f
        } else {
            val tipY = t.toViewY(p.y)
            OverlayGeometry.sheetShift(tipY, pin.height, safe.top.toFloat(), top, margin)
        }
        animateShift(target, animate)
    }

    private fun animateShift(target: Float, animate: Boolean) {
        shiftAnimator?.cancel()
        if (!animate || !animationsEnabled(context) || abs(target - shift) < 0.5f) {
            shift = target
            listener.onPinMoved()
            invalidate()
            return
        }
        shiftAnimator = ValueAnimator.ofFloat(shift, target).apply {
            duration = 250
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                safely("pin shift animation") {
                    shift = it.animatedValue as Float
                    listener.onPinMoved()
                    invalidate()
                }
            }
            start()
        }
    }

    // ---- Pin ----

    private fun placePin(p: ImagePoint, viaAccessibility: Boolean) {
        val ps = pins ?: return
        val isNew = !ps.hasPin
        ps.place(p)
        animatePinDrop()
        listener.onPinChanged(isNew, viaAccessibility)
        if (!isNew) recomputeShift(animate = true)
        invalidate()
    }

    private fun removePin(viaAccessibility: Boolean) {
        val ps = pins ?: return
        if (!ps.remove()) return
        pinAnimator?.cancel()
        listener.onPinRemoved(viaAccessibility)
        invalidate()
    }

    /** A pin dropped by accessibility: in the middle of what's visible above the sheet. */
    fun placePinAtCenter() {
        val t = transform ?: return
        val bottom = sheetTop ?: (height - safe.bottom).toFloat()
        val cx = width / 2f
        val cy = (safe.top + bottom) / 2f
        val p = OverlayGeometry.viewToImage(cx, cy, t, shift, imageW, imageH) ?: ImagePoint(imageW / 2f, imageH / 2f)
        placePin(p, viaAccessibility = true)
    }

    /** Moves the pin by a fraction of the image (accessibility steps). */
    fun stepPin(fx: Float, fy: Float) {
        val ps = pins ?: return
        if (!ps.step(fx, fy)) return
        listener.onPinChanged(isNew = false, viaAccessibility = true)
        recomputeShift(animate = true)
        invalidate()
    }

    fun removePinByAccessibility() = removePin(viaAccessibility = true)

    private fun animatePinDrop() {
        pinAnimator?.cancel()
        if (!animationsEnabled(context)) {
            pinScale = 1f
            pinAlpha = 1f
            return
        }
        pinAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = OvershootInterpolator(2f)
            addUpdateListener {
                safely("pin drop animation") {
                    val f = it.animatedValue as Float
                    pinScale = 0.5f + 0.5f * f
                    pinAlpha = (f * 2f).coerceAtMost(1f)
                    invalidate()
                }
            }
            start()
        }
    }

    private fun cancelPinDrag() {
        if (draggingPin) {
            draggingPin = false
            magnifier.lastCenter = null
            invalidate()
            listener.onPinChanged(isNew = false, viaAccessibility = false)
            recomputeShift(animate = true)
        }
        downOnPin = false
    }

    // ---- Touch ----

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        try {
            scaler.onTouchEvent(event)
            gestures.onTouchEvent(event)
            handleTouch(event)
        } catch (t: Throwable) {
            failed("overlay touch", t)
        }
        return true
    }

    private fun handleTouch(e: MotionEvent) {
        if (handedBack && e.actionMasked != MotionEvent.ACTION_DOWN) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) listener.onFingerUp()
            return
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handedBack = false
                listener.onFingerDown()
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                draggingPin = false
                panning = false
                scaling = false
                val tip = pinTip()
                val t = transform
                longPressed = false
                downOnPin = tip != null && t != null &&
                    OverlayGeometry.hitsPin(e.x, e.y, tip.first, tip.second, pin.width, pin.height, minTouch)
                removeCallbacks(longPress)
                if (downOnPin) postDelayed(longPress, longPressTimeout)
                if (downOnPin && t != null) {
                    val p = pins?.pin
                    val s = t.shiftedY(shift)
                    if (p != null) {
                        dragOffsetX = p.x - s.toImageX(e.x)
                        dragOffsetY = p.y - s.toImageY(e.y)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPress)
                cancelPinDrag()
                panning = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaling || e.pointerCount > 1) return
                val moved = hypot(e.x - downX, e.y - downY) > touchSlop
                val t = transform ?: return
                if (moved) removeCallbacks(longPress)
                val zoomed = base?.let { t.scale > it.scale * 1.001f } == true
                if (moved && !downOnPin && !panning && !zoomed && dragToScroll?.invoke(android.graphics.PointF(e.rawX, e.rawY)) == true) {
                    handedBack = true
                    return
                }
                if (downOnPin && (draggingPin || moved)) {
                    // Once per drag, when it starts (never on its frames).
                    if (!draggingPin) Haptics.dragStarted(this)
                    draggingPin = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val s = t.shiftedY(shift)
                    pins?.place(ImagePoint(s.toImageX(e.x) + dragOffsetX, s.toImageY(e.y) + dragOffsetY))
                    listener.onPinMoved()
                    invalidate()
                } else if (!downOnPin) {
                    val b = base
                    if (b != null && t.scale > b.scale * 1.001f && (panning || moved)) {
                        panning = true
                        setTransform(OverlayGeometry.pan(t, b, e.x - lastX, e.y - lastY, imageW, imageH))
                    }
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                listener.onFingerUp()
                lastChangeByDrag = draggingPin
                if (draggingPin) {
                    draggingPin = false
                    listener.onPinChanged(isNew = false, viaAccessibility = false)
                    recomputeShift(animate = true)
                    magnifier.lastCenter = null
                    invalidate() // the magnifier goes
                }
                panning = false
                // Keep downOnPin until the gesture detector has seen the up event (it runs first), then clear it.
                downOnPin = false
                if (e.actionMasked == MotionEvent.ACTION_UP && e.pointerCount <= 1) scaling = false
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) scaling = false
            }
        }
    }

    // ---- Accessibility ----

    /** TalkBack's double-tap: place the pin in the middle (touches never call this; the gestures handle them). */
    override fun performClick(): Boolean = safelyOr("pin place click", true) {
        super.performClick()
        // Pins on: with a thread open, the first double-tap only closes it, as a touch does.
        if (intercepts(width / 2f, height / 2f)) return@safelyOr true
        placePinAtCenter()
        true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("pin accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            info.addAction(
                AccessibilityNodeInfo.AccessibilityAction(
                    dev.pintiv.feedback.ui.R.id.pintiv_action_place_pin,
                    context.getString(dev.pintiv.feedback.ui.R.string.pintiv_action_place_pin),
                ),
            )
            // Drag to scroll for TalkBack: "Scroll the app first" does the same switch as a drag.
            if (dragToScroll != null && pins?.hasPin != true) {
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        dev.pintiv.feedback.ui.R.id.pintiv_action_scroll_first,
                        context.getString(dev.pintiv.feedback.ui.R.string.pintiv_action_scroll_first),
                    ),
                )
            }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = safelyOr("pin accessibility action", false) {
        if (action == dev.pintiv.feedback.ui.R.id.pintiv_action_scroll_first) {
            return@safelyOr dragToScroll?.invoke(null) == true
        }
        if (action == dev.pintiv.feedback.ui.R.id.pintiv_action_place_pin) {
            if (intercepts(width / 2f, height / 2f)) return@safelyOr true
            placePinAtCenter()
            return@safelyOr true
        }
        super.performAccessibilityAction(action, arguments)
    }
}

/**
 * The screen border: a faded pintiv-blue line about 3 dp wide at 75% around the screen's edge (following its rounded
 * corners), with a soft glow inside it. Drawn on the overlay only.
 */
internal class ScreenBorder(context: Context, color: Int) {
    private val density = context.resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        this.color = withAlpha(color, 0.75f)
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
    }
    private val glowColor = color
    private val box = android.graphics.RectF()
    private val path = android.graphics.Path()

    /**
     * Draws the border inside a [w] × [h] view, following the display's corners: [radii] is top left, top right,
     * bottom right and bottom left, in pixels (0: square).
     */
    fun draw(canvas: Canvas, w: Float, h: Float, radii: FloatArray) {
        if (w <= 0f || h <= 0f) return
        val half = line.strokeWidth / 2f
        // The glow: three wide rings inside the line, fading out over about 12 dp (few paths: cheap to draw).
        for (i in 1..GLOW_RINGS) {
            val inset = line.strokeWidth + (i - 0.5f) * glow.strokeWidth
            glow.color = withAlpha(glowColor, 0.14f * (1f - i / (GLOW_RINGS + 1f)))
            ring(canvas, w, h, inset, radii, glow)
        }
        ring(canvas, w, h, half, radii, line)
    }

    private fun ring(canvas: Canvas, w: Float, h: Float, inset: Float, radii: FloatArray, paint: Paint) {
        box.set(inset, inset, w - inset, h - inset)
        path.reset()
        path.addRoundRect(box, BorderCorners.pathRadii(radii, inset), android.graphics.Path.Direction.CW)
        canvas.drawPath(path, paint)
    }

    private companion object {
        const val GLOW_RINGS = 3
    }
}

/**
 * The magnifier: a circle [MagnifierGeometry.DIAMETER_DP] across with a thin pintiv-blue ring and a soft shadow,
 * showing what [content] draws at [MagnifierGeometry.ZOOM]×, with the point (tipX, tipY) at its center.
 */
internal class Magnifier(context: Context, color: Int) {
    private val density = context.resources.displayMetrics.density
    private val radius = MagnifierGeometry.DIAMETER_DP * density / 2f
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        this.color = color
    }
    // The soft shadow: translucent rings just outside the circle, 3 dp down (shadow layers on shapes need API 28's
    // renderer; these draw the same on every version).
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val clip = android.graphics.Path()

    /** Where it was last drawn ([x, y], view pixels), or null when it isn't showing (debug API). */
    var lastCenter: Pair<Float, Float>? = null

    fun draw(canvas: Canvas, cx: Float, cy: Float, tipX: Float, tipY: Float, content: (Canvas) -> Unit) {
        lastCenter = cx to cy
        val dy = 3f * density
        for (i in SHADOW_RINGS downTo 1) {
            shadow.color = withAlpha(Color.BLACK, 0.05f)
            canvas.drawCircle(cx, cy + dy, radius + i * density * 1.5f, shadow)
        }
        canvas.save()
        clip.reset()
        clip.addCircle(cx, cy, radius, android.graphics.Path.Direction.CW)
        canvas.clipPath(clip)
        canvas.drawColor(Color.BLACK)
        canvas.translate(cx, cy)
        canvas.scale(MagnifierGeometry.ZOOM, MagnifierGeometry.ZOOM)
        canvas.translate(-tipX, -tipY)
        content(canvas)
        canvas.restore()
        canvas.drawCircle(cx, cy, radius - ring.strokeWidth / 2f, ring)
    }

    private companion object {
        const val SHADOW_RINGS = 5
    }
}

/**
 * The border's own view, over the frozen screen and under the controls: on a hardware layer, so it's drawn once (not on
 * every frame of a pin drag), and faded in after feedback mode's first frame. Takes no touches; TalkBack skips it.
 */
@SuppressLint("ViewConstructor")
internal class BorderView(context: Context, color: Int) : View(context) {
    private val border = ScreenBorder(context, color)

    /** The display's corner radii: top left, top right, bottom right, bottom left (pixels). */
    var cornerRadii: FloatArray = FloatArray(4)
        set(value) {
            if (!field.contentEquals(value)) {
                field = value.copyOf()
                invalidate()
            }
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
        setLayerType(LAYER_TYPE_HARDWARE, null)
        alpha = 0f
    }

    /** Fades in (after the first frame); at once when the system's animations are off. */
    fun reveal() {
        if (!animationsEnabled(context)) {
            alpha = 1f
            return
        }
        animate().alpha(1f).setDuration(180).start()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        safely("border draw") { border.draw(canvas, width.toFloat(), height.toFloat(), cornerRadii) }
    }
}
