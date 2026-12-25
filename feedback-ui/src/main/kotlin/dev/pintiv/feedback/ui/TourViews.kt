package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import java.lang.ref.WeakReference

// The intro tour's bubbles, as on iOS: the dark tour tip (12 dp corners, 12/14/10/14 dp padding, 14 sp medium text on a
// 20 sp line) and under the text one footer row: the step dots (the pin-mode tips, 1 to 3 of 3) at its start and the
// action ("Got it" or "Skip tips") at its end. A 14 × 8 dp pointer aims at what the tip is about. The anchored tip also
// dims the app (black, 45 %) around the anchored view, which stays lit inside a 2 dp pintiv-blue outline.

/** The bubble's sizes and colors, in dp and sp. */
internal object TourBubbleSpec {
    const val POINTER_HEIGHT_DP: Float = 8f
    const val POINTER_HALF_WIDTH_DP: Float = 7f
    const val CORNER_DP: Float = 12f
    const val PAD_TOP_DP: Int = 12
    const val PAD_START_DP: Int = 14
    const val PAD_BOTTOM_DP: Int = 10
    const val PAD_END_DP: Int = 14
    const val FOOTER_GAP_DP: Int = 10
    const val FOOTER_HEIGHT_DP: Int = 20
    const val TEXT_SP: Float = 14f
    const val LINE_SP: Float = 20f
    const val DOT_DP: Int = 6
    const val DOT_GAP_DP: Int = 6

    /** The current dot is opaque, the others at 35 %. */
    const val DOT_DIM_ALPHA: Float = 0.35f

    /** The action's color: #BCBFFF on the dark bubble; pintiv blue on dark mode's light bubble. */
    const val BUTTON_ON_DARK: Int = 0xFFBCBFFF.toInt()
    const val BUTTON_ON_LIGHT: Int = 0xFF2504FD.toInt()

    /**
     * The design's widths: 300 dp (anchored, pin-mode and comment-box tips), 280 dp (after-send tip); the unanchored
     * tip spans the screen less 16 dp a side (null).
     */
    fun preferredWidthDp(tip: TourTip): Int? = when (tip) {
        TourTip.WHERE_TO_FIND_TEXT -> null
        TourTip.AFTER_SEND -> 280
        else -> 300
    }

    /**
     * The action's color on a bubble of [bubble]'s color: pintiv's; with a Branding accent for the mode ([accent]), the
     * accent, moved toward white or black as little as needed to read on the bubble (4.5:1).
     */
    fun buttonColor(bubble: Int, accent: Int? = null): Int {
        if (accent != null) return BrandColors.readable(accent, listOf(bubble or (0xFF shl 24)), 4.5)
        val l = (0.2126 * Color.red(bubble) + 0.7152 * Color.green(bubble) + 0.0722 * Color.blue(bubble)) / 255.0
        return if (l < 0.5) BUTTON_ON_DARK else BUTTON_ON_LIGHT
    }

    /** The bubble's width for [tip]: its design width, at most [maxWidth] (the unanchored tip takes it all). Pixels. */
    fun widthPx(tip: TourTip, maxWidth: Int, density: Float): Int {
        val preferred = preferredWidthDp(tip)?.let { Math.round(it * density) } ?: maxWidth
        return minOf(preferred, maxWidth).coerceAtLeast(0)
    }
}

/** Where the pointer points: up (the bubble under its target), down (above it), or none. */
internal enum class TourPointer { UP, DOWN, NONE }

/** Where a tip's bubble goes: pure, so the rules are tested without windows. Pixels; the height includes the pointer. */
internal object TourLayout {
    class Placement(val left: Float, val top: Float, val width: Float, val height: Float, val pointerX: Float, val pointer: TourPointer) {
        override fun toString(): String = "Placement($left, $top, $width × $height, pointer $pointer at $pointerX)"
    }

    /** The area tips stay inside: the safe area less 16 dp a side. */
    class Area(val left: Float, val top: Float, val right: Float, val bottom: Float)

    const val MARGIN_DP: Float = 16f

    /** The anchored tip: the pointer 39 dp in from the bubble's start, its tip 4 dp under the anchor. */
    const val SPOTLIGHT_GAP_DP: Float = 4f
    const val SPOTLIGHT_POINTER_INSET_DP: Float = 39f

    /** The comment-box tip: the pointer's tip 4 dp above the comment sheet's top. */
    const val SHEET_GAP_DP: Float = 4f

    /** The unanchored tip: 8 dp above a bottom navigation bar, else 16 dp above the system bars. */
    const val NAV_BAR_GAP_DP: Float = 8f

    /** The widest a bubble gets: the screen less 16 dp a side, inside the safe area. */
    fun maxWidth(width: Float, safeLeft: Float, safeRight: Float, density: Float): Float =
        (width - safeLeft - safeRight - 2 * MARGIN_DP * density).coerceAtLeast(0f)

    /**
     * The anchored tip: under the spotlit view, its start on the view's, the pointer 39 dp in; above the view when
     * there's no room under it and it's in the bottom half. Inside the safe area less the margins.
     */
    fun spotlight(
        anchor: Box, bubbleW: Float, bubbleH: Float,
        width: Float, height: Float, safeLeft: Float, safeTop: Float, safeRight: Float, safeBottom: Float, density: Float,
    ): Placement {
        val pointerH = TourBubbleSpec.POINTER_HEIGHT_DP * density
        val minX = safeLeft + MARGIN_DP * density
        val maxRight = width - safeRight - MARGIN_DP * density
        val w = minOf(bubbleW, (maxRight - minX).coerceAtLeast(0f))
        val h = bubbleH + pointerH
        val x = anchor.left.coerceIn(minX, (maxRight - w).coerceAtLeast(minX))
        val pointerX = (anchor.left + SPOTLIGHT_POINTER_INSET_DP * density)
            .coerceAtMost(anchor.right - 8f * density).coerceAtLeast(anchor.left + 8f * density) - x
        val below = anchor.bottom + SPOTLIGHT_GAP_DP * density
        val maxY = height - safeBottom
        return if (below + h <= maxY || (anchor.top + anchor.bottom) / 2f < height / 2f) {
            Placement(x, minOf(below, maxOf(safeTop, maxY - h)), w, h, pointerX, TourPointer.UP)
        } else {
            val above = maxOf(safeTop, anchor.top - SPOTLIGHT_GAP_DP * density - h)
            Placement(x, above, w, h, pointerX, TourPointer.DOWN)
        }
    }

    /**
     * The unanchored tip: the screen's width less 16 dp a side (inside the safe area), at the bottom: 8 dp above a
     * bottom navigation bar ([navBarTop], its top), else 16 dp above the system bars.
     */
    fun bottom(
        bubbleH: Float, width: Float, height: Float, safeLeft: Float, safeTop: Float, safeRight: Float, safeBottom: Float,
        navBarTop: Float?, density: Float,
    ): Placement {
        val left = safeLeft + MARGIN_DP * density
        val w = maxWidth(width, safeLeft, safeRight, density)
        val floor = navBarTop?.let { minOf(it - NAV_BAR_GAP_DP * density, height - safeBottom) } ?: (height - safeBottom - MARGIN_DP * density)
        val top = maxOf(safeTop, floor - bubbleH)
        return Placement(left, top, w, bubbleH, w / 2f, TourPointer.NONE)
    }

    /**
     * The pin-mode tip in the hint pill's place: centered on ([cx], [cy]), inside the safe area less the margins and
     * below [topLimit].
     */
    fun centered(
        cx: Float, cy: Float, bubbleW: Float, bubbleH: Float,
        width: Float, height: Float, safeLeft: Float, safeTop: Float, safeRight: Float, safeBottom: Float, topLimit: Float, density: Float,
    ): Placement {
        val minX = safeLeft + MARGIN_DP * density
        val maxRight = width - safeRight - MARGIN_DP * density
        val w = minOf(bubbleW, (maxRight - minX).coerceAtLeast(0f))
        val minY = maxOf(safeTop, topLimit)
        val maxY = maxOf(minY, height - safeBottom - MARGIN_DP * density - bubbleH)
        val y = Math.round(cy - bubbleH / 2f).toFloat().coerceIn(minY, maxY)
        val x = Math.round(cx - w / 2f).toFloat().coerceIn(minX, (maxRight - w).coerceAtLeast(minX))
        return Placement(x, y, w, bubbleH, w / 2f, TourPointer.NONE)
    }

    /**
     * The comment-box tip: centered over the comment sheet's handle ([handleX]), right above the sheet ([sheetTop]),
     * pointing down at the handle, kept under [topLimit].
     */
    fun aboveSheet(
        sheetTop: Float, handleX: Float, bubbleW: Float, bubbleH: Float,
        width: Float, safeLeft: Float, safeTop: Float, safeRight: Float, topLimit: Float, density: Float,
    ): Placement {
        val minX = safeLeft + MARGIN_DP * density
        val maxRight = width - safeRight - MARGIN_DP * density
        val w = minOf(bubbleW, (maxRight - minX).coerceAtLeast(0f))
        val h = bubbleH + TourBubbleSpec.POINTER_HEIGHT_DP * density
        val x = Math.round(handleX - w / 2f).toFloat().coerceIn(minX, (maxRight - w).coerceAtLeast(minX))
        val y = maxOf(maxOf(safeTop, topLimit), sheetTop - SHEET_GAP_DP * density - h)
        return Placement(x, y, w, h, handleX - x, TourPointer.DOWN)
    }

    /** The outline's rectangle: the cut-out, kept 2 dp in from the screen's edges (a full-width anchor). */
    fun outlineRect(cutout: Box, width: Float, height: Float, strokePx: Float): Box {
        val half = strokePx / 2f
        val minEdge = strokePx + half
        return Box(
            maxOf(cutout.left, minEdge), maxOf(cutout.top, minEdge),
            minOf(cutout.right, width - minEdge), minOf(cutout.bottom, height - minEdge),
        )
    }
}

/**
 * One tour tip's bubble: the text, then one footer row (the dots, for the pin-mode tips, and the action). The bubble
 * and its pointer are drawn here; [pointer] and [pointerX] (from the view's left) place the pointer. TalkBack reads the
 * text with "Tip N of 3" (the dots are hidden from it), then the action.
 */
@SuppressLint("ViewConstructor")
internal class TourBubbleView(
    context: Context,
    val tip: TourTip,
    message: String,
    secondLine: String?,
    buttonText: String,
    buttonHint: String,
    private var bubbleColor: Int,
    private var onBubbleColor: Int,
    private val onButton: () -> Unit,
) : LinearLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bubbleColor }
    private val path = Path()
    private val box = RectF()
    private val pointerH = TourBubbleSpec.POINTER_HEIGHT_DP * density

    /** A fresh config's colors, crossfaded (none with the phone's animations off). Main thread. */
    fun restyle(bubble: Int, onBubble: Int) {
        val fromBubble = bubbleColor
        val fromText = onBubbleColor
        val fromButton = button.currentTextColor
        val toButton = TourBubbleSpec.buttonColor(bubble, BrandingEnvironment.accent(BrandingEnvironment.isNight(context)))
        bubbleColor = bubble
        onBubbleColor = onBubble
        LiveConfig.crossfadeColor(context, fromBubble, bubble) { c ->
            paint.color = c
            invalidate()
        }
        LiveConfig.crossfadeColor(context, fromText, onBubble) { c -> textView.setTextColor(c) }
        LiveConfig.crossfadeColor(context, fromButton, toButton) { c -> button.setTextColor(c) }
    }

    var pointer: TourPointer = TourPointer.NONE
        set(value) {
            if (field == value) return
            field = value
            applyPadding()
            invalidate()
        }

    /** The pointer's center, from the view's left. */
    var pointerX: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    /** The words as one (TalkBack, the debug API). */
    val fullText: String = listOfNotNull(message, secondLine).joinToString(" ")

    val textView: TextView = TextView(context).apply {
        text = listOfNotNull(message, secondLine).joinToString("\n")
        setTextSize(TypedValue.COMPLEX_UNIT_SP, TourBubbleSpec.TEXT_SP)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(onBubbleColor)
        includeFontPadding = false
        val line = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TourBubbleSpec.LINE_SP, resources.displayMetrics)
        if (Build.VERSION.SDK_INT >= 28) {
            lineHeight = Math.round(line)
        } else {
            setLineSpacing((line - paint.getFontMetricsInt(null)).coerceAtLeast(0f), 1f)
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    val button: TextView = TextView(context).apply {
        text = buttonText
        setTextSize(TypedValue.COMPLEX_UNIT_SP, TourBubbleSpec.TEXT_SP)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(TourBubbleSpec.buttonColor(bubbleColor, BrandingEnvironment.accent(BrandingEnvironment.isNight(context))))
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        isClickable = true
        isFocusable = true
        contentDescription = buttonText
        setOnClickListener { safely("tour button") { onButton() } }
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) = safely("tour tip accessibility") {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
                if (Build.VERSION.SDK_INT >= 26) info.hintText = buttonHint
            }
        }
    }

    /** What TalkBack reads for the text: the words and, for the pin-mode tips, "Tip N of 3". */
    val textBlockDescription: CharSequence get() = textBlock.contentDescription

    /** The text and the step, read as one by TalkBack. */
    private val textBlock = LinearLayout(context).apply {
        orientation = VERTICAL
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        val step = tip.step?.let { context.getString(R.string.pintiv_tour_step, it, TourTip.STEPS) }
        contentDescription = listOfNotNull(fullText, step).joinToString(". ")
    }

    /** The dots (the pin-mode tips), hidden from TalkBack. */
    val dots: List<View>

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        clipToPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        pintivExcludedFromCapture = true
        if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = fullText
        textBlock.addView(textView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(textBlock, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val made = ArrayList<View>()
        val current = tip.step?.let { it - 1 }
        if (current != null) {
            for (i in 0 until TourTip.STEPS) {
                val dot = View(context).apply {
                    background = rounded(withAlpha(onBubbleColor, if (i == current) 1f else TourBubbleSpec.DOT_DIM_ALPHA), dpF(3f))
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(dot, LayoutParams(dp(TourBubbleSpec.DOT_DP), dp(TourBubbleSpec.DOT_DP)).apply {
                    if (i > 0) marginStart = dp(TourBubbleSpec.DOT_GAP_DP)
                })
                made.add(dot)
            }
        }
        dots = made
        row.addView(View(context), LayoutParams(0, 1, 1f))
        row.addView(button, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(TourBubbleSpec.FOOTER_HEIGHT_DP)).apply {
            topMargin = dp(TourBubbleSpec.FOOTER_GAP_DP)
        })
        applyPadding()
    }

    private fun applyPadding() {
        val p = Math.round(pointerH)
        setPadding(
            dp(TourBubbleSpec.PAD_START_DP),
            dp(TourBubbleSpec.PAD_TOP_DP) + if (pointer == TourPointer.UP) p else 0,
            dp(TourBubbleSpec.PAD_END_DP),
            dp(TourBubbleSpec.PAD_BOTTOM_DP) + if (pointer == TourPointer.DOWN) p else 0,
        )
    }

    /** The bubble's height without its pointer, for [width] pixels wide. */
    fun bubbleHeightFor(width: Int): Int {
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return measuredHeight - if (pointer == TourPointer.NONE) 0 else Math.round(pointerH)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        safely("tour bubble layout") {
            super.onLayout(changed, l, t, r, b)
            // The action's touch area: 48 dp tall and 8 dp wider, inside the bubble.
            try {
                val hit = Rect()
                button.getHitRect(hit)
                val row = button.parent as? View ?: return
                hit.offset(row.left, row.top)
                val extraV = ((dp(48) - hit.height()) / 2).coerceAtLeast(0)
                hit.inset(-dp(8), -extraV)
                touchDelegate = TouchDelegate(hit, button)
            } catch (t: Throwable) {
                failed("tour bubble touch area", t)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        safely("tour bubble paint") {
            val w = width.toFloat()
            val h = height.toFloat()
            val top = if (pointer == TourPointer.UP) pointerH else 0f
            val bottom = if (pointer == TourPointer.DOWN) h - pointerH else h
            box.set(0f, top, w, bottom)
            val r = TourBubbleSpec.CORNER_DP * density
            canvas.drawRoundRect(box, r, r, paint)
            if (pointer == TourPointer.NONE) return
            val half = TourBubbleSpec.POINTER_HALF_WIDTH_DP * density
            val inset = r + half
            val x = if (w > 2 * inset) pointerX.coerceIn(inset, w - inset) else w / 2f
            path.reset()
            if (pointer == TourPointer.UP) {
                path.moveTo(x - half, pointerH + 0.5f)
                path.lineTo(x + half, pointerH + 0.5f)
                path.lineTo(x, 0f)
            } else {
                path.moveTo(x - half, h - pointerH - 0.5f)
                path.lineTo(x + half, h - pointerH - 0.5f)
                path.lineTo(x, h)
            }
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    /** Tells TalkBack the tip is here (and moves its focus to the text). */
    fun announce() {
        try {
            @Suppress("DEPRECATION")
            announceForAccessibility(textBlock.contentDescription)
            textBlock.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
        } catch (_: Throwable) {
        }
    }

    companion object {
        /** A pin mode tip (tap, comment box or after send) with the library's words, in [palette]'s bubble colors. */
        fun pinModeTip(context: Context, tip: TourTip, bubble: Int, onBubble: Int, onButton: () -> Unit): TourBubbleView {
            val (message, button, hint) = when (tip) {
                TourTip.TAP -> Triple(R.string.pintiv_tour_tap, R.string.pintiv_tour_skip_tips, R.string.pintiv_tour_skip_tips_hint)
                TourTip.ADJUST -> Triple(R.string.pintiv_tour_adjust, R.string.pintiv_tour_skip_tips, R.string.pintiv_tour_skip_tips_hint)
                else -> Triple(R.string.pintiv_tour_after_send, R.string.pintiv_tour_got_it, R.string.pintiv_tour_got_it_hint)
            }
            return TourBubbleView(
                context, tip, context.getString(message), null, context.getString(button), context.getString(hint),
                bubble, onBubble, onButton,
            )
        }
    }
}

/**
 * The anchored tip's scrim: black at 45 % over the app, with a cut-out (the anchored view, lit) and its 2 dp
 * pintiv-blue (or accent) outline, with a 1 dp line in the accent's edge color inside it. In a window that takes no touches: every touch reaches the app.
 */
@SuppressLint("ViewConstructor")
internal class TourScrimView(context: Context) : View(context) {
    private val dim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(Math.round(OPACITY * 255), 0, 0, 0) }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = BrandingEnvironment.pinFill(BrandingEnvironment.isNight(context), PintivTheme.DEFAULT_PRIMARY)
        strokeWidth = context.resources.displayMetrics.density * OUTLINE_DP
    }
    /**
     * The pin visibility rule's line along the outline's inner side, in the accent's edge color (white, or dark ink on a
     * light accent): the accent and its opposite side by side, so the outline shows on any element.
     */
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = BrandColors.pinEdge(outline.color)
        strokeWidth = context.resources.displayMetrics.density * EDGE_DP
    }
    private val path = Path()
    private val origin = IntArray(2)

    /** The cut-out on screen (pixels) and its corner radius. */
    var spotlight: TourSpotlight? = null
        set(value) {
            field = value
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        pintivExcludedFromCapture = true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        safely("tour scrim paint") {
            val s = spotlight
            val w = width.toFloat()
            val h = height.toFloat()
            if (s == null) {
                canvas.drawRect(0f, 0f, w, h, dim)
                return
            }
            getLocationOnScreen(origin)
            val cut = RectF(s.left - origin[0], s.top - origin[1], s.right - origin[0], s.bottom - origin[1])
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            path.addRect(0f, 0f, w, h, Path.Direction.CW)
            path.addRoundRect(cut, s.cornerRadius, s.cornerRadius, Path.Direction.CW)
            canvas.drawPath(path, dim)
            val o = TourLayout.outlineRect(Box(cut.left, cut.top, cut.right, cut.bottom), w, h, outline.strokeWidth)
            val r = (s.cornerRadius).coerceAtLeast(0f)
            canvas.drawRoundRect(o.left, o.top, o.right, o.bottom, r, r, outline)
            val i = (outline.strokeWidth + edge.strokeWidth) / 2f
            if (o.right - o.left > 2 * i && o.bottom - o.top > 2 * i) {
                val ri = (r - i).coerceAtLeast(0f)
                canvas.drawRoundRect(o.left + i, o.top + i, o.right - i, o.bottom - i, ri, ri, edge)
            }
        }
    }

    companion object {
        const val OPACITY: Float = 0.45f
        const val OUTLINE_DP: Float = 2f
        const val EDGE_DP: Float = 1f
    }
}

/** `Pintiv.tour.anchor(view)`: the app's View, held weakly. */
internal class ViewTourAnchor(view: View) : TourAnchor {
    private val ref = WeakReference(view)

    override val isAlive: Boolean get() = ref.get() != null

    override fun holds(thing: Any): Boolean = ref.get() === thing

    override fun spotlightIfVisible(): TourSpotlight? = try {
        val v = ref.get()
        if (v == null || !v.isAttachedToWindow || !v.isShown || v.width <= 0 || v.height <= 0 || !v.hasWindowFocus()) {
            null
        } else if (!opaqueChain(v)) {
            null
        } else {
            val visible = Rect()
            val shown = v.getGlobalVisibleRect(visible)
            val fraction = if (shown) (visible.width().toFloat() * visible.height()) / (v.width.toFloat() * v.height) else 0f
            if (fraction < TourRules.MIN_VISIBLE_FRACTION) {
                null
            } else {
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                val radius = TourAnchors.cornerRadius(v.background, v.context.resources.displayMetrics.density, v.width, v.height, null)
                TourSpotlight(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + v.width).toFloat(), (loc[1] + v.height).toFloat(), radius)
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun opaqueChain(v: View): Boolean {
        var cur: View? = v
        var depth = 0
        while (cur != null && depth < 256) {
            if (cur.alpha < 0.01f) return false
            cur = cur.parent as? View
            depth++
        }
        return true
    }
}

/** `Modifier.pintivTourAnchor()`: feedback-compose's node now, read from feedback-core's registry (held weakly there). */
@OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)
internal object ComposeTourAnchorAdapter : TourAnchor {
    override val isAlive: Boolean get() = dev.pintiv.feedback.core.PintivTourAnchors.current?.hostView != null

    override fun holds(thing: Any): Boolean = thing === this

    override fun spotlightIfVisible(): TourSpotlight? = try {
        val t = dev.pintiv.feedback.core.PintivTourAnchors.current
        val host = t?.hostView
        val b = t?.boundsInWindow()
        if (t == null || host == null || b == null || !host.isAttachedToWindow || !host.isShown || !host.hasWindowFocus()) {
            null
        } else {
            // The window's origin on screen: the host's root view's.
            val root = host.rootView
            val rootLoc = IntArray(2)
            root.getLocationOnScreen(rootLoc)
            // What of the host view shows (clipped by its parents and the window).
            val hostVisible = Rect()
            val shown = host.getGlobalVisibleRect(hostVisible)
            val fraction = if (shown) {
                TourRules.visibleFraction(
                    b.left, b.top, b.right, b.bottom,
                    hostVisible.left.toFloat(), hostVisible.top.toFloat(), hostVisible.right.toFloat(), hostVisible.bottom.toFloat(),
                )
            } else {
                0f
            }
            if (fraction < TourRules.MIN_VISIBLE_FRACTION) {
                null
            } else {
                val density = host.context.resources.displayMetrics.density
                val w = b.width()
                val h = b.height()
                val radius = TourAnchors.cornerRadius(null, density, Math.round(w), Math.round(h), t.cornerRadiusPx)
                TourSpotlight(b.left + rootLoc[0], b.top + rootLoc[1], b.right + rootLoc[0], b.bottom + rootLoc[1], radius)
            }
        }
    } catch (_: Throwable) {
        null
    }
}

internal object TourAnchors {
    /** The design's corners when the view has none of its own. */
    const val DEFAULT_CORNER_DP: Float = 12f

    /**
     * The radius the app gave ([explicit], 0 included), else the view's own (a rounded background's), else 12 dp; never
     * more than half its shorter side.
     */
    fun cornerRadius(background: android.graphics.drawable.Drawable?, density: Float, width: Int, height: Int, explicit: Float?): Float {
        val own = try {
            (background as? android.graphics.drawable.GradientDrawable)?.cornerRadius?.takeIf { it > 0.5f }
        } catch (_: Throwable) {
            null
        }
        val r = explicit ?: own ?: DEFAULT_CORNER_DP * density
        return r.coerceIn(0f, minOf(width, height) / 2f)
    }

    /**
     * The top of a bottom navigation bar on show in [root] (screen pixels), for the unanchored tip to sit above: a
     * visible View named like one (Material's BottomNavigationView or NavigationBarView, or a BottomAppBar) in the
     * window's bottom half. Looks through at most [MAX_VIEWS] views, on the main thread, only as the unanchored tip
     * shows.
     */
    fun navBarTop(root: View?): Float? {
        if (root == null) return null
        val queue = ArrayDeque<View>()
        queue.addLast(root)
        var seen = 0
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        val loc = IntArray(2)
        while (queue.isNotEmpty() && seen < MAX_VIEWS) {
            val v = queue.removeFirst()
            seen++
            if (v.visibility != View.VISIBLE) continue
            if (isNavBar(v) && v.isShown && v.width > 0 && v.height > 0) {
                v.getLocationOnScreen(loc)
                val top = loc[1].toFloat()
                if (top > rootLoc[1] + root.height / 2f && top < rootLoc[1] + root.height) return top
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) queue.addLast(v.getChildAt(i))
        }
        return null
    }

    private fun isNavBar(v: View): Boolean {
        var c: Class<*>? = v.javaClass
        var depth = 0
        while (c != null && c != View::class.java && depth < 8) {
            val n = c.simpleName
            if (n == "BottomNavigationView" || n == "NavigationBarView" || n == "BottomAppBar") return true
            c = c.superclass
            depth++
        }
        return false
    }

    const val MAX_VIEWS: Int = 2_000
}

/**
 * The where-to-find tips' windows over the resumed activity, excluded from capture: panel windows that never take
 * focus. The anchored tip: a scrim window that takes no touches (the app dimmed around the anchor, every touch
 * reaching the app), and the bubble's window, which takes only its own touches and watches the others (a touch on the
 * anchor counts it done if feedback opens; a touch elsewhere closes it). The unanchored tip: the bubble's window only.
 */
internal class TourWindowPresenter(
    private val activityProvider: () -> Activity?,
    private val themeProvider: () -> PintivTheme,
) : TourPresenter {
    private var wm: WindowManager? = null
    private var scrim: TourScrimView? = null
    private var bubbleRoot: View? = null
    private var bubble: TourBubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var spotlight: TourSpotlight? = null
    private var decorRef: WeakReference<View>? = null

    override fun show(
        tip: TourTip,
        message: String,
        secondLine: String?,
        spotlight: TourSpotlight?,
        onGotIt: () -> Unit,
        onAnchorTouched: () -> Unit,
        onTouchedOutside: () -> Unit,
    ): Boolean {
        hide()
        val activity = activityProvider() ?: return false
        if (activity.isFinishing || activity.isDestroyed) return false
        val decor = activity.window?.peekDecorView() ?: return false
        if (decor.windowToken == null || decor.width <= 0 || decor.height <= 0) return false
        val ctx: Context = activity
        val palette = ChooserPalette.of(themeProvider(), ChooserPalette.isNight(activity))
        val manager = activity.windowManager
        val b = TourBubbleView(
            ctx, tip, message, secondLine, ctx.getString(R.string.pintiv_tour_got_it), ctx.getString(R.string.pintiv_tour_got_it_hint),
            palette.hint, palette.onHint, onGotIt,
        )
        val root = FrameLayout(ctx).apply {
            pintivExcludedFromCapture = true
            clipChildren = false
            clipToPadding = false
        }
        // The action's own window: the only touches the tip takes. It watches the others (they go on to the app): for
        // the anchored tip, one on the anchor or anywhere else.
        val action = TourActionRoot(ctx, b.button.text.toString(), b.fullText, onClick = { b.button.performClick() }, onOutside = { x, y ->
            val s = this.spotlight
            if (tip == TourTip.WHERE_TO_FIND && s != null) {
                if (x >= s.left && x <= s.right && y >= s.top && y <= s.bottom) onAnchorTouched() else onTouchedOutside()
            }
        })
        root.addView(b, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        val added = ArrayList<View>()
        try {
            if (tip == TourTip.WHERE_TO_FIND && spotlight != null) {
                val sv = TourScrimView(ctx)
                sv.spotlight = spotlight
                // The whole screen, the system bars' strips included (the design dims the whole phone).
                val real = android.graphics.Point()
                try {
                    @Suppress("DEPRECATION")
                    decor.display?.getRealSize(real)
                } catch (_: Throwable) {
                }
                val sw = if (real.x > 0) real.x else WindowManager.LayoutParams.MATCH_PARENT
                val sh = if (real.y > 0) real.y else WindowManager.LayoutParams.MATCH_PARENT
                manager.addView(sv, params(decor, sw, sh, "pintiv tour scrim").apply {
                    // Over the system bars too (API 30+ fits windows to them by default).
                    if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                })
                added.add(sv)
                scrim = sv
            }
            this.spotlight = spotlight
            this.wm = manager
            this.bubble = b
            this.bubbleRoot = root
            this.decorRef = WeakReference(decor)
            val p = params(decor, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, "pintiv tour").apply {
                // The bubble takes no touches: a tap on its words reaches the app under it, as on iOS.
                flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            place(decor, b, p)
            bubbleParams = p
            manager.addView(root, p)
            added.add(root)
            val ap = params(decor, 1, 1, "pintiv tour action").apply {
                flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            }
            actionParams = ap
            manager.addView(action, ap)
            added.add(action)
            actionRoot = action
            // Over the action once the bubble is laid out (and again when it moves).
            b.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> safely("tour action") { placeAction() } }
        } catch (t: Throwable) {
            UiLog.w("tour window failed: ${t.javaClass.simpleName}")
            for (v in added) {
                try {
                    manager.removeViewImmediate(v)
                } catch (_: Throwable) {
                }
            }
            scrim = null
            bubble = null
            bubbleRoot = null
            actionRoot = null
            this.wm = null
            // The activity's window went away meanwhile (a token race) stays quiet; anything else is pintiv's own.
            if (t !is WindowManager.BadTokenException) failed("tour show", t)
            return false
        }
        // TalkBack hears the tip from the action's window (the bubble's takes no touches, so it isn't reported).
        action.postDelayed({
            safely("tour announce") {
                @Suppress("DEPRECATION")
                action.announceForAccessibility(b.textBlockDescription)
            }
        }, 150)
        return true
    }

    private var actionRoot: View? = null
    private var actionParams: WindowManager.LayoutParams? = null

    /** The action's window over the bubble's action: its touch area (48 dp tall), in screen pixels. */
    private fun placeAction() {
        val b = bubble ?: return
        val a = actionRoot ?: return
        val p = actionParams ?: return
        val button = b.button
        if (!button.isAttachedToWindow || button.width == 0) return
        val loc = IntArray(2)
        button.getLocationOnScreen(loc)
        val density = b.resources.displayMetrics.density
        val h = maxOf(button.height, Math.round(48 * density))
        val w = button.width + Math.round(16 * density)
        val x = loc[0] - Math.round(8 * density)
        val y = loc[1] + button.height / 2 - h / 2
        if (p.x == x && p.y == y && p.width == w && p.height == h) return
        p.x = x
        p.y = y
        p.width = w
        p.height = h
        try {
            wm?.updateViewLayout(a, p)
        } catch (_: Throwable) {
        }
    }

    private fun params(decor: View, w: Int, h: Int, title: String) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        token = decor.windowToken
        gravity = Gravity.TOP or Gravity.LEFT
        this.title = title
        windowAnimations = 0
        if (Build.VERSION.SDK_INT >= 28) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    /** Places the bubble's window (screen pixels) for its tip. */
    private fun place(decor: View, b: TourBubbleView, p: WindowManager.LayoutParams) {
        val density = decor.resources.displayMetrics.density
        val safe = SafeInsets.of(decor.rootWindowInsets)
        val origin = IntArray(2)
        decor.getLocationOnScreen(origin)
        val w = decor.width.toFloat()
        val h = decor.height.toFloat()
        val maxW = TourLayout.maxWidth(w, safe.left.toFloat(), safe.right.toFloat(), density)
        val bubbleW = TourBubbleSpec.widthPx(b.tip, Math.round(maxW), density)
        val s = spotlight
        val placement = if (b.tip == TourTip.WHERE_TO_FIND && s != null) {
            b.pointer = TourPointer.UP
            val bh = b.bubbleHeightFor(bubbleW).toFloat()
            val local = Box(s.left - origin[0], s.top - origin[1], s.right - origin[0], s.bottom - origin[1])
            TourLayout.spotlight(local, bubbleW.toFloat(), bh, w, h, safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), safe.bottom.toFloat(), density)
        } else {
            b.pointer = TourPointer.NONE
            val bh = b.bubbleHeightFor(bubbleW).toFloat()
            val navTop = TourAnchors.navBarTop(decor)?.let { it - origin[1] }
            TourLayout.bottom(bh, w, h, safe.left.toFloat(), safe.top.toFloat(), safe.right.toFloat(), safe.bottom.toFloat(), navTop, density)
        }
        b.pointer = placement.pointer
        b.pointerX = placement.pointerX
        (b.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.width = Math.round(placement.width)
            b.layoutParams = it
        } ?: run { b.layoutParams = FrameLayout.LayoutParams(Math.round(placement.width), FrameLayout.LayoutParams.WRAP_CONTENT) }
        p.x = origin[0] + Math.round(placement.left)
        p.y = origin[1] + Math.round(placement.top)
        lastPlacement = placement
    }

    /** The last placement (debug API and tests). */
    var lastPlacement: TourLayout.Placement? = null
        private set

    override fun retarget(spotlight: TourSpotlight) {
        if (spotlight == this.spotlight) return
        this.spotlight = spotlight
        scrim?.spotlight = spotlight
        val decor = decorRef?.get() ?: return
        val b = bubble ?: return
        val p = bubbleParams ?: return
        try {
            place(decor, b, p)
            wm?.updateViewLayout(bubbleRoot, p)
            bubbleRoot?.post { safely("tour action") { placeAction() } }
        } catch (t: Throwable) {
            // The window went away meanwhile ("not attached to window manager") stays quiet.
            if (t !is IllegalArgumentException) failed("tour retarget", t)
        }
    }

    override fun restyle() {
        val b = bubble ?: return
        val palette = ChooserPalette.of(themeProvider(), ChooserPalette.isNight(b.context))
        b.restyle(palette.hint, palette.onHint)
    }

    override fun hide() {
        val manager = wm
        for (v in listOfNotNull(actionRoot, bubbleRoot, scrim)) {
            try {
                if (v.isAttachedToWindow || v.parent != null) manager?.removeViewImmediate(v)
            } catch (t: Throwable) {
                // The window went away meanwhile ("not attached to window manager") stays quiet.
                if (t !is IllegalArgumentException) failed("tour hide", t)
            }
        }
        wm = null
        scrim = null
        actionRoot = null
        actionParams = null
        bubbleRoot = null
        bubble = null
        bubbleParams = null
        spotlight = null
        decorRef = null
    }

    /** The bubble on show (debug API and tests). */
    val bubbleView: TourBubbleView? get() = bubble

    /** Whether the anchored tip's scrim shows (debug API and tests). */
    val isScrimShowing: Boolean get() = scrim?.isAttachedToWindow == true

    /**
     * The action's window: transparent, over the bubble's action, a tap on it is the action's. An outside touch
     * (`ACTION_OUTSIDE`, which then goes on to the app) is reported in screen pixels. It is the tip's button for
     * TalkBack too (the bubble's window takes no touches, so TalkBack doesn't reach it): "Got it", with the tip's
     * words as its hint.
     */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    private class TourActionRoot(
        context: Context,
        label: String,
        private val tipText: String,
        private val onClick: () -> Unit,
        private val onOutside: (Float, Float) -> Unit,
    ) : View(context) {
        private val loc = IntArray(2)
        private var downInside = false

        init {
            pintivExcludedFromCapture = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            isClickable = true
            contentDescription = label
            setOnClickListener { safely("tour action") { onClick() } }
            accessibilityDelegate = object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) = safely("tour action accessibility") {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                    if (Build.VERSION.SDK_INT >= 26) info.hintText = tipText
                }
            }
            if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = tipText
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean = safelyOr("tour action touch", true) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> safely("tour outside") {
                    getLocationOnScreen(loc)
                    onOutside(loc[0] + ev.x, loc[1] + ev.y)
                }
                MotionEvent.ACTION_DOWN -> downInside = true
                MotionEvent.ACTION_CANCEL -> downInside = false
                MotionEvent.ACTION_UP -> {
                    if (downInside && ev.x >= 0 && ev.y >= 0 && ev.x <= width && ev.y <= height) performClick()
                    downInside = false
                }
            }
            true
        }
    }
}
