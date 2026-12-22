package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.PintivTheme
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pin mode's drawing tools on screen: the pencil bottom left (closed), then the
 * tool bar (×, arrow, box, pen, highlight, hide, undo) with the selected tool's colors above it and Next on the right
 * once something is drawn. The marks are drawn over the frozen screen, display only (the overlay is excluded from
 * capture); the hidden areas are painted into the JPEG before upload, the other marks are sent as annotations. Main
 * thread.
 */
@SuppressLint("ViewConstructor")
internal class DrawingLayer(
    context: Context,
    private val session: Session,
    private val shot: ScreenshotView,
    private val listener: Listener,
) : FrameLayout(context) {
    interface Listener {
        fun emit(event: PintivEvent, properties: PintivEventProperties = PintivEventProperties.NONE)

        /** The tools opened or folded back. */
        fun onToolboxChanged(open: Boolean)

        /** Next: the comment sheet opens with the marks. */
        fun onDrawingNext()

        /** A finger went down on the canvas (or came up): the controls fade meanwhile. */
        fun onDrawingFinger(down: Boolean)
    }

    private val model = session.drawing
    private val canvasView = MarksView(context)
    val pencil = ImageView(context)
    val toolbar = LinearLayout(context)
    val colors = LinearLayout(context)
    val next = TextView(context)
    private val toolButtons = HashMap<DrawTool, ImageView>()
    private val colorButtons = HashMap<DrawColor, View>()
    private var undo: ImageView? = null
    private var safe = SafeInsets.ZERO
    private var stageAllowsTools = true
    private var sheetUp = false

    init {
        clipChildren = false
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        buildPencil()
        buildToolbar()
        buildColors()
        buildNext()
        refresh()
    }

    val isOpen: Boolean get() = session.toolboxOpen

    private fun buildPencil() {
        pencil.apply {
            setImageDrawable(StrokeIconDrawable(context, StrokeIcon.PENCIL, 22f, 0xFFFFFFFF.toInt()))
            scaleType = ImageView.ScaleType.CENTER
            background = ripple(oval(INK), oval(0xFF000000.toInt()), 0x33FFFFFF)
            elevation = dpF(4f)
            contentDescription = context.getString(R.string.pintiv_draw_open)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("toolbox open") { setOpen(true) } }
        }
        addView(pencil, LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.START))
    }

    private fun buildToolbar() {
        toolbar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(INK, dpF(32f))
            elevation = dpF(4f)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            // The tool bar takes its own touches: none reach the canvas under it.
            isClickable = true
        }
        toolbar.addView(iconButton(IconDrawable(context, Icon.CLOSE, 14f, LIGHT), R.string.pintiv_draw_close) { setOpen(false) })
        addTool(DrawTool.ARROW, StrokeIconDrawable(context, StrokeIcon.ARROW, 18f, LIGHT), R.string.pintiv_draw_arrow)
        addTool(DrawTool.BOX, StrokeIconDrawable(context, StrokeIcon.BOX, 20f, LIGHT), R.string.pintiv_draw_box)
        addTool(DrawTool.PEN, StrokeIconDrawable(context, StrokeIcon.PEN, 20f, LIGHT), R.string.pintiv_draw_pen)
        addTool(DrawTool.HIGHLIGHT, HighlightIcon(context), R.string.pintiv_draw_highlight)
        addTool(DrawTool.HIDE, HideIcon(context), R.string.pintiv_draw_hide)
        toolbar.addView(View(context).apply {
            setBackgroundColor(withAlpha(LIGHT, 0.3f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(1), dp(24)).apply { marginStart = dp(2); marginEnd = dp(2) })
        val u = iconButton(StrokeIconDrawable(context, StrokeIcon.UNDO, 18f, LIGHT), R.string.pintiv_draw_undo) { undo() }
        undo = u
        toolbar.addView(u)
        addView(toolbar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
    }

    private fun addTool(tool: DrawTool, icon: android.graphics.drawable.Drawable, label: Int) {
        val b = iconButton(icon, label) { choose(tool) }
        toolButtons[tool] = b
        toolbar.addView(b)
    }

    private fun iconButton(icon: android.graphics.drawable.Drawable, label: Int, onClick: () -> Unit): ImageView = ImageView(context).apply {
        setImageDrawable(icon)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(label)
        isClickable = true
        isFocusable = true
        background = ripple(null, oval(0xFF000000.toInt()), 0x33FFFFFF)
        // 40 dp wide, 48 dp tall: the bar fits beside Next on a 360 dp phone.
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(48))
        setOnClickListener { safely("drawing tool") { onClick() } }
    }

    private fun buildColors() {
        colors.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(INK, dpF(24f))
            elevation = dpF(4f)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            isClickable = true
        }
        for (c in DrawColor.entries) {
            val label = when (c) {
                DrawColor.RED -> R.string.pintiv_draw_red
                DrawColor.YELLOW -> R.string.pintiv_draw_yellow
                DrawColor.BLUE -> R.string.pintiv_draw_blue
                DrawColor.WHITE -> R.string.pintiv_draw_white
            }
            val v = View(context).apply {
                contentDescription = context.getString(label)
                isClickable = true
                isFocusable = true
                setOnClickListener { safely("drawing color") { chooseColor(c) } }
            }
            colorButtons[c] = v
            colors.addView(v, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        addView(colors, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
    }

    private fun buildNext() {
        next.apply {
            setText(R.string.pintiv_draw_next)
            // Branding's accent of the mode (pintiv's blue without), with white or near-black text on it.
            val fill = BrandingEnvironment.pinFill(BrandingEnvironment.isNight(context), PintivTheme.DEFAULT_PRIMARY)
            style(Type.LABEL_BUTTON, BrandColors.onAccent(fill))
            gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            minHeight = dp(56)
            background = ripple(rounded(fill, dpF(28f)), rounded(0xFF000000.toInt(), dpF(28f)), 0x33FFFFFF)
            elevation = dpF(4f)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("drawing next") { listener.onDrawingNext() } }
        }
        addView(next, LayoutParams(LayoutParams.WRAP_CONTENT, dp(56), Gravity.BOTTOM or Gravity.END))
    }

    // ---- State ----

    fun setOpen(open: Boolean) {
        if (session.toolboxOpen == open) return
        session.toolboxOpen = open
        listener.emit(if (open) PintivEvent.TOOLBOX_OPENED else PintivEvent.TOOLBOX_CLOSED)
        listener.onToolboxChanged(open)
        refresh()
        @Suppress("DEPRECATION")
        announceForAccessibility(context.getString(if (open) R.string.pintiv_draw_open else R.string.pintiv_draw_close))
    }

    private fun choose(tool: DrawTool) {
        if (model.tool != tool) Haptics.toolChosen(this)
        model.tool = tool
        refresh()
    }

    private fun chooseColor(c: DrawColor) {
        // No haptic for a color: only choosing a tool, undo, upvoting and leaving to scroll give one.
        model.color = c
        refresh()
    }

    private fun undo() {
        if (!model.undo()) return
        Haptics.undone(this)
        listener.emit(PintivEvent.DRAW_UNDONE)
        publish()
        @Suppress("DEPRECATION")
        announceForAccessibility(context.getString(R.string.pintiv_draw_undone))
    }

    private fun publish() {
        session.draft?.drawing = model.output()
        canvasView.invalidate()
        refresh()
    }

    /** Which controls show: the stage (pin mode, before the sheet), and whether the tools are open. */
    fun setStageAllowsTools(allowed: Boolean, sheetIsUp: Boolean) {
        stageAllowsTools = allowed
        sheetUp = sheetIsUp
        refresh()
    }

    fun refresh() {
        val open = session.toolboxOpen && stageAllowsTools
        pencil.visibility = if (!open && stageAllowsTools) VISIBLE else GONE
        toolbar.visibility = if (open) VISIBLE else GONE
        colors.visibility = if (open && model.tool.hasColors) VISIBLE else GONE
        // Once something is drawn, Next shows (also after × folds the tools back: the drawings stay).
        next.visibility = if (stageAllowsTools && model.hasMarks && !sheetUp) VISIBLE else GONE
        // The selected tool: Branding's accent of the mode (pintiv's blue without); its icon near-black on a light accent.
        val accent = BrandingEnvironment.pinFill(BrandingEnvironment.isNight(context), PintivTheme.DEFAULT_PRIMARY)
        val onAccent = BrandColors.onAccent(accent)
        for ((t, b) in toolButtons) {
            val selected = t == model.tool
            b.background = ripple(if (selected) oval(accent) else null, oval(0xFF000000.toInt()), 0x33FFFFFF)
            val tint = selectedIconTint(t, selected, onAccent)
            if (tint != null) b.setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN) else b.clearColorFilter()
            b.isSelected = selected
        }
        for ((c, v) in colorButtons) v.background = ColorDot(c.argb, c == model.color, dpF(1f))
        undo?.isEnabled = model.hasMarks
        undo?.alpha = if (model.hasMarks) 1f else 0.4f
        canvasView.invalidate()
        layoutControls()
    }

    fun setSafe(s: SafeInsets) {
        safe = s
        layoutControls()
    }

    private fun layoutControls() {
        val bottom = safe.bottom + dp(16)
        (pencil.layoutParams as? LayoutParams)?.let { it.setMargins(safe.left + dp(16), 0, 0, bottom); pencil.layoutParams = it }
        (toolbar.layoutParams as? LayoutParams)?.let { it.setMargins(safe.left + dp(12), 0, 0, bottom); toolbar.layoutParams = it }
        (colors.layoutParams as? LayoutParams)?.let { it.setMargins(safe.left + dp(76), 0, 0, bottom + dp(64)); colors.layoutParams = it }
        (next.layoutParams as? LayoutParams)?.let { it.setMargins(0, 0, safe.right + dp(12), bottom + dp(2)); next.layoutParams = it }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        safely("drawing controls layout") {
            super.onLayout(changed, left, top, right, bottom)
            // A narrow screen: Next goes above the bar's end rather than over it.
            if (next.visibility == VISIBLE && toolbar.visibility == VISIBLE && next.left < toolbar.right + dp(8)) {
                val lp = next.layoutParams as? LayoutParams ?: return@safely
                val raised = safe.bottom + dp(16) + dp(64)
                if (lp.bottomMargin != raised) {
                    lp.bottomMargin = raised
                    post { safely("next layout") { next.layoutParams = lp } }
                }
            }
        }
    }

    /** The marks moved with the screenshot (zoom, pan, the sheet's shift). */
    fun onScreenshotMoved() = canvasView.invalidate()

    /** The controls fade while a finger is down. */
    private fun fade(to: Float) {
        for (v in listOf(toolbar, colors, next)) {
            v.animate().cancel()
            if (animationsEnabled(context)) v.animate().alpha(to).setDuration(if (to == 0f) 120 else 200).start() else v.alpha = to
        }
    }

    // ---- The canvas ----

    private inner class MarksView(context: Context) : View(context) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val path = Path()
        private var drawing = false

        /** The controls faded for this gesture: they come back on up or cancel, whatever happened in between. */
        private var faded = false
        private val p0 = FloatArray(2)
        private val p1 = FloatArray(2)

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean = safelyOr("drawing touch", false) {
            if (!session.toolboxOpen || !stageAllowsTools) return@safelyOr false
            try {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val p = shot.viewToNormalized(e.x, e.y)
                        drawing = p != null && model.begin(p.first, p.second)
                        if (drawing) {
                            faded = true
                            fade(0f)
                            listener.onDrawingFinger(true)
                        }
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        // A second finger: the mark is dropped (no pinch while drawing).
                        if (drawing) model.cancel()
                        drawing = false
                    }
                    MotionEvent.ACTION_MOVE -> if (drawing && e.pointerCount == 1) {
                        for (i in 0 until e.historySize) {
                            shot.viewToNormalized(e.getHistoricalX(i), e.getHistoricalY(i))?.let { model.move(it.first, it.second, publish = false) }
                        }
                        shot.viewToNormalized(e.x, e.y)?.let { model.move(it.first, it.second, publish = false) }
                        model.flush()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (drawing) {
                            val done = if (e.actionMasked == MotionEvent.ACTION_UP) model.end() else model.cancel().let { null }
                            if (done != null) {
                                listener.emit(PintivEvent.DRAW_TOOL_USED, PintivEventProperties(tool = done.tool.wire))
                                publish()
                            }
                        }
                        if (faded) {
                            faded = false
                            fade(1f)
                            listener.onDrawingFinger(false)
                        }
                        drawing = false
                    }
                }
            } catch (t: Throwable) {
                failed("drawing touch", t)
            }
            invalidate()
            true
        }

        override fun onDraw(canvas: Canvas) {
            safely("drawing draw") {
                for (m in model.marks) draw(canvas, m)
                model.current?.let { draw(canvas, it) }
            }
        }

        private fun draw(canvas: Canvas, m: DrawnMark) {
            if (m.size == 0) return
            if (!shot.normalizedToViewInto(m.xs[0], m.ys[0], p0)) return
            if (!shot.normalizedToViewInto(m.xs[m.size - 1], m.ys[m.size - 1], p1)) return
            val a = p0
            val b = p1
            when (m.tool) {
                DrawTool.HIDE -> {
                    fill.color = 0xFF000000.toInt()
                    canvas.drawRect(minOf(a[0], b[0]), minOf(a[1], b[1]), maxOf(a[0], b[0]), maxOf(a[1], b[1]), fill)
                }
                DrawTool.BOX -> {
                    stroke.color = m.color.argb
                    stroke.strokeWidth = dpF(3f)
                    canvas.drawRoundRect(minOf(a[0], b[0]), minOf(a[1], b[1]), maxOf(a[0], b[0]), maxOf(a[1], b[1]), dpF(4f), dpF(4f), stroke)
                }
                DrawTool.ARROW -> {
                    stroke.color = m.color.argb
                    stroke.strokeWidth = dpF(3f)
                    canvas.drawLine(a[0], a[1], b[0], b[1], stroke)
                    val angle = atan2((b[1] - a[1]).toDouble(), (b[0] - a[0]).toDouble())
                    val head = dpF(16f)
                    for (side in listOf(-0.5, 0.5)) {
                        val t = angle + Math.PI + side
                        canvas.drawLine(b[0], b[1], (b[0] + head * cos(t)).toFloat(), (b[1] + head * sin(t)).toFloat(), stroke)
                    }
                }
                DrawTool.PEN, DrawTool.HIGHLIGHT -> {
                    path.reset()
                    path.moveTo(a[0], a[1])
                    val q = p1
                    for (i in 1 until m.size) {
                        if (shot.normalizedToViewInto(m.xs[i], m.ys[i], q)) path.lineTo(q[0], q[1])
                    }
                    if (m.size == 1) path.lineTo(a[0] + 0.1f, a[1])
                    if (m.tool == DrawTool.HIGHLIGHT) {
                        stroke.color = withAlpha(m.color.argb, 0.4f)
                        stroke.strokeWidth = dpF(18f)
                    } else {
                        stroke.color = m.color.argb
                        stroke.strokeWidth = dpF(4f)
                    }
                    canvas.drawPath(path, stroke)
                }
            }
        }
    }

    /** The debug API's control names: "pencil", "drawClose", "drawNext", "drawUndo", "draw.<tool>", "color.<color>". */
    fun controlCenterOnScreen(name: String): IntArray? {
        val v: View = when {
            name == "pencil" -> pencil
            name == "drawNext" -> next
            name == "drawUndo" -> undo
            name == "drawClose" -> toolbar.getChildAt(0)
            name.startsWith("draw.") -> DrawTool.entries.firstOrNull { it.wire == name.removePrefix("draw.") }?.let { toolButtons[it] }
            name.startsWith("color.") -> DrawColor.entries.firstOrNull { it.name.lowercase() == name.removePrefix("color.") }?.let { colorButtons[it] }
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    private companion object {
        /** The bar's ink. */
        const val INK: Int = 0xFF070A2B.toInt()
        const val LIGHT: Int = 0xFFF6F7FB.toInt()

        fun oval(color: Int) = android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.OvalShape()).apply { paint.color = color }
    }

    /** The highlight tool's icon: a short wide yellow bar. */
    private class HighlightIcon(context: Context) : android.graphics.drawable.Drawable() {
        private val w = context.dp(22)
        private val h = context.dp(8)
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE7C14A.toInt() }
        override fun getIntrinsicWidth() = w
        override fun getIntrinsicHeight() = h
        override fun draw(canvas: Canvas) = safely("drawing highlight icon draw") {
            val b = bounds
            val l = b.left + (b.width() - w) / 2f
            val t = b.top + (b.height() - h) / 2f
            canvas.drawRoundRect(l, t, l + w, t + h, h / 2f, h / 2f, p)
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Drawable API")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** The hide tool's icon: a light rounded square with a dark slash. */
    private class HideIcon(private val context: Context) : android.graphics.drawable.Drawable() {
        private val s = context.dp(22)
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LIGHT }
        private val slash = StrokeIconDrawable(context, StrokeIcon.SLASH, 14f, INK)
        override fun getIntrinsicWidth() = s
        override fun getIntrinsicHeight() = s
        override fun draw(canvas: Canvas) = safely("drawing hide icon draw") {
            val b = bounds
            val l = b.left + (b.width() - s) / 2f
            val t = b.top + (b.height() - s) / 2f
            canvas.drawRoundRect(l, t + s * 0.15f, l + s, t + s * 0.85f, context.dpF(4f), context.dpF(4f), p)
            slash.bounds = b
            slash.draw(canvas)
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Drawable API")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** A color choice: a filled dot, with a white ring when selected. */
    private class ColorDot(private val color: Int, private val selected: Boolean, private val px: Float) : android.graphics.drawable.Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) = safely("drawing color dot draw") {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = 14f * px
            if (selected) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2.5f * px
                p.color = 0xFFFFFFFF.toInt()
                canvas.drawCircle(cx, cy, r + 2f * px, p)
            }
            p.style = Paint.Style.FILL
            p.color = color
            canvas.drawCircle(cx, cy, r - if (selected) 1.5f * px else 0f, p)
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Drawable API")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }
}

/**
 * The selected drawing tool's icon tint on the accent: near-black on a light accent ([onAccent] not white), for the
 * one-color stroke icons (arrow, box, pen); null keeps the icon's own colors (white on pintiv's blue or a dark accent,
 * and Highlight's and Hide's two-tone drawings, which a single tint would flatten).
 */
internal fun selectedIconTint(tool: DrawTool, selected: Boolean, onAccent: Int): Int? =
    if (selected && onAccent != BrandColors.WHITE && tool != DrawTool.HIGHLIGHT && tool != DrawTool.HIDE) onAccent else null
