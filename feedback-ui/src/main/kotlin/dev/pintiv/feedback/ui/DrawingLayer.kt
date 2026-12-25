package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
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
 * Pin mode's drawing tools on screen, opened from the comment field's Draw: the tool bar (the color button first, then
 * arrow, box, pen, highlight, hide and undo), Done beside it (back to the comment), and the color menu and pintiv's own
 * color picker above the bar. The marks are drawn over the frozen screen, display only (the overlay is excluded from
 * capture); the hidden areas are painted into the JPEG before upload, the other marks are sent as annotations (in the
 * nearest of the server's mark colors, see [DrawColor.annotationColor]). Main thread.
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

        /** Done: the tools close and the comment field comes back with the keyboard; the marks stay. */
        fun onDrawingNext()

        /** A finger went down on the canvas (or came up): the controls fade meanwhile. */
        fun onDrawingFinger(down: Boolean)
    }

    private val model = session.drawing
    private val canvasView = MarksView(context)
    val toolbar = LinearLayout(context)
    val done = TextView(context)
    private val colorButton = ImageView(context)
    private val colorMenu = LinearLayout(context)
    private val customRow = LinearLayout(context)
    private val picker = ColorPickerCard(context)
    private val toolButtons = HashMap<DrawTool, ImageView>()
    private val swatches = LinkedHashMap<DrawColor, View>()
    private var undo: ImageView? = null
    private var safe = SafeInsets.ZERO
    private var stageAllowsTools = false
    private var menuOpen = false
    private var pickerOpen = false

    /** The color in use when the picker opened: Cancel puts it back. */
    private var beforePicker: DrawColor? = null

    private val night = BrandingEnvironment.isNight(context)
    private val surface = if (night) SURFACE_NIGHT else SURFACE_DAY
    private val onSurface = if (night) LIGHT else INK

    init {
        clipChildren = false
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        buildToolbar()
        buildDone()
        buildColorMenu()
        buildPicker()
        refresh()
    }

    val isOpen: Boolean get() = session.toolboxOpen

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
        for (item in DrawBarItem.entries) {
            when (item) {
                DrawBarItem.COLOR -> {
                    colorButton.apply {
                        scaleType = ImageView.ScaleType.CENTER
                        isClickable = true
                        isFocusable = true
                        background = ripple(null, oval(0xFF000000.toInt()), 0x33FFFFFF)
                        layoutParams = LinearLayout.LayoutParams(dp(40), dp(48))
                        setOnClickListener { safely("drawing color button") { setMenuOpen(!menuOpen && !pickerOpen) } }
                        withHint(R.string.pintiv_draw_color_hint)
                    }
                    toolbar.addView(colorButton)
                }
                DrawBarItem.ARROW -> addTool(DrawTool.ARROW, StrokeIconDrawable(context, StrokeIcon.ARROW, 18f, LIGHT), R.string.pintiv_draw_arrow)
                DrawBarItem.BOX -> addTool(DrawTool.BOX, StrokeIconDrawable(context, StrokeIcon.BOX, 20f, LIGHT), R.string.pintiv_draw_box)
                DrawBarItem.PEN -> addTool(DrawTool.PEN, StrokeIconDrawable(context, StrokeIcon.PEN, 20f, LIGHT), R.string.pintiv_draw_pen)
                DrawBarItem.HIGHLIGHT -> addTool(DrawTool.HIGHLIGHT, HighlightIcon(context), R.string.pintiv_draw_highlight)
                DrawBarItem.HIDE -> addTool(DrawTool.HIDE, HideIcon(context), R.string.pintiv_draw_hide)
                DrawBarItem.UNDO -> {
                    toolbar.addView(View(context).apply {
                        setBackgroundColor(withAlpha(LIGHT, 0.3f))
                        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(1), dp(24)).apply { marginStart = dp(2); marginEnd = dp(2) })
                    val u = iconButton(StrokeIconDrawable(context, StrokeIcon.UNDO, 18f, LIGHT), R.string.pintiv_draw_undo) { undo() }
                    undo = u
                    toolbar.addView(u)
                }
            }
        }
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
        // 40 dp wide, 48 dp tall: the bar fits beside Done on most phones.
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(48))
        setOnClickListener { safely("drawing tool") { onClick() } }
    }

    private fun buildDone() {
        done.apply {
            setText(R.string.pintiv_draw_done)
            // Branding's accent of the mode (pintiv's blue without), with white or near-black text on it.
            val fill = BrandingEnvironment.pinFill(night, PintivTheme.DEFAULT_PRIMARY)
            style(Type.LABEL_BUTTON, BrandColors.onAccent(fill))
            gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            minHeight = dp(56)
            background = ripple(rounded(fill, dpF(28f)), rounded(0xFF000000.toInt(), dpF(28f)), 0x33FFFFFF)
            elevation = dpF(4f)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("drawing done") { listener.onDrawingNext() } }
            withHint(R.string.pintiv_draw_done_hint)
        }
        addView(done, LayoutParams(LayoutParams.WRAP_CONTENT, dp(56), Gravity.BOTTOM or Gravity.END))
    }

    /** The color menu: "Color", the seven defaults in a row, and "Custom color…" under them. */
    private fun buildColorMenu() {
        colorMenu.apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, dpF(16f))
            elevation = dpF(6f)
            setPadding(dp(12), dp(10), dp(12), dp(4))
            // The menu takes its own touches: none reach the canvas under it.
            isClickable = true
        }
        colorMenu.addView(TextView(context).apply {
            setText(R.string.pintiv_draw_color_title)
            style(Type.BODY_SMALL, withAlpha(onSurface, 0.7f))
        }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in DrawColor.DEFAULTS) {
            val v = View(context).apply {
                contentDescription = context.getString(colorLabel(c))
                isClickable = true
                isFocusable = true
                setOnClickListener { safely("drawing color") { pickFromMenu(c) } }
            }
            swatches[c] = v
            row.addView(v, LinearLayout.LayoutParams(dp(SWATCH_DP), dp(44)))
        }
        // Wrap-content, so the seven swatches set the card's width (a match-parent row in a wrap-content card counts none).
        colorMenu.addView(row, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        colorMenu.addView(View(context).apply {
            setBackgroundColor(withAlpha(onSurface, 0.12f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(4) })
        customRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(0xFF000000.toInt(), dpF(8f)), withAlpha(onSurface, 0.12f))
            contentDescription = context.getString(R.string.pintiv_draw_custom)
            setOnClickListener { safely("drawing custom color") { openPicker() } }
            withHint(R.string.pintiv_draw_custom_hint)
        }
        customRow.addView(View(context).apply {
            background = RainbowDot()
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(6); marginEnd = dp(10) })
        customRow.addView(TextView(context).apply {
            setText(R.string.pintiv_draw_custom)
            style(Type.BODY_MEDIUM, onSurface)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        colorMenu.addView(customRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))
        addView(colorMenu, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
    }

    private fun buildPicker() {
        picker.build(surface, onSurface, BrandingEnvironment.pinFill(night, PintivTheme.DEFAULT_PRIMARY))
        picker.onChange = { c ->
            model.pickColor(c)
            refresh()
        }
        picker.onCancel = { closePicker(revert = true) }
        picker.onUse = { closePicker(revert = false) }
        addView(picker, LayoutParams(dp(MENU_DP), LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
    }

    // ---- State ----

    fun setOpen(open: Boolean) {
        if (session.toolboxOpen == open) return
        session.toolboxOpen = open
        if (!open) {
            menuOpen = false
            pickerOpen = false
            beforePicker = null
        }
        listener.emit(if (open) PintivEvent.TOOLBOX_OPENED else PintivEvent.TOOLBOX_CLOSED)
        listener.onToolboxChanged(open)
        refresh()
        if (open) {
            @Suppress("DEPRECATION")
            announceForAccessibility(context.getString(R.string.pintiv_draw_open))
        }
    }

    private fun choose(tool: DrawTool) {
        if (model.tool != tool) Haptics.toolChosen(this)
        model.tool = tool
        // Hide is always black: the colors close with it (refresh closes them).
        refresh()
    }

    private fun setMenuOpen(open: Boolean) {
        if (pickerOpen) closePicker(revert = false)
        val want = DrawingRules.colorMenuVisible(open, session.toolboxOpen && stageAllowsTools, model.tool)
        if (want == menuOpen) return
        menuOpen = want
        refresh()
        val focus: View = if (want) swatches[model.color] ?: customRow else colorButton
        focus.post {
            safely("drawing color focus") { focus.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) }
        }
    }

    /** A swatch in the color menu: the color (it stays picked), and the menu closes. No haptic for a color. */
    private fun pickFromMenu(c: DrawColor) {
        model.pickColor(c)
        menuOpen = false
        refresh()
    }

    /** "Custom color…": the menu gives way to pintiv's color picker, starting at the color in use. */
    private fun openPicker() {
        if (!model.tool.hasColors) return
        menuOpen = false
        pickerOpen = true
        beforePicker = model.color
        picker.setColor(model.color)
        refresh()
    }

    /** The picker closes: Cancel puts back the color from before it; Use color (or a touch on the canvas) keeps the pick. */
    private fun closePicker(revert: Boolean) {
        if (!pickerOpen) return
        val before = beforePicker
        if (revert && before != null) model.pickColor(before)
        pickerOpen = false
        beforePicker = null
        refresh()
    }

    /** Back while the colors show: the picker (as Cancel) or the menu closes. False when neither shows. */
    fun onBack(): Boolean {
        if (pickerOpen) {
            closePicker(revert = true)
            return true
        }
        if (menuOpen) {
            setMenuOpen(false)
            return true
        }
        return false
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

    /** The marks drawn for a discarded comment go: only the first [count] (from before it) stay. */
    fun keepFirstMarks(count: Int) {
        model.keepFirst(count)
        publish()
    }

    /** Whether the stage lets the tools show: only while they're open from the comment field's Draw. */
    /** The model's marks were put back from a kept comment: they show again. */
    fun marksRestored() {
        canvasView.invalidate()
        refresh()
    }

    fun setStageAllowsTools(allowed: Boolean) {
        stageAllowsTools = allowed
        refresh()
    }

    fun refresh() {
        val open = session.toolboxOpen && stageAllowsTools
        toolbar.visibility = if (open) VISIBLE else GONE
        done.visibility = if (DrawingRules.doneVisible(open)) VISIBLE else GONE
        if (!DrawingRules.colorMenuVisible(true, open, model.tool)) {
            menuOpen = false
            pickerOpen = false
            beforePicker = null
        }
        colorMenu.visibility = if (menuOpen) VISIBLE else GONE
        picker.visibility = if (pickerOpen) VISIBLE else GONE
        // The selected tool: Branding's accent of the mode (pintiv's blue without); its icon near-black on a light accent.
        val accent = BrandingEnvironment.pinFill(night, PintivTheme.DEFAULT_PRIMARY)
        val onAccent = BrandColors.onAccent(accent)
        for ((t, b) in toolButtons) {
            val selected = t == model.tool
            // A dark accent on the bar's ink: the selected tool keeps a 1.5 dp light ring, so it still shows (3:1).
            val mark = if (!selected) null else if (BrandColors.contrast(accent, INK) < 3.0) ringedOval(accent, LIGHT, dpF(1.5f)) else oval(accent)
            b.background = ripple(mark, oval(0xFF000000.toInt()), 0x33FFFFFF)
            val tint = selectedIconTint(t, selected, onAccent)
            if (tint != null) b.setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN) else b.clearColorFilter()
            b.isSelected = selected
        }
        // The color button: the color in use, ringed while its menu shows; dimmed with hide (always black).
        val colorOn = DrawingRules.colorEnabled(model.tool)
        colorButton.setImageDrawable(ColorDot(model.color.argb, menuOpen || pickerOpen, dpF(1f)))
        colorButton.isEnabled = colorOn
        colorButton.alpha = if (colorOn) 1f else 0.4f
        colorButton.contentDescription = context.getString(R.string.pintiv_draw_color_button, context.getString(colorLabel(model.color)))
        for ((c, v) in swatches) {
            val outlined = c == DrawColor.WHITE || (night && c == DrawColor.BLACK)
            // The selected swatch's ring: the accent, moved as little as needed to show on the menu's surface (3:1).
            v.background = SwatchDot(c.argb, c == model.color, BrandColors.readable(accent, listOf(surface), 3.0), outlined, withAlpha(onSurface, 0.3f), dpF(1f))
            v.isSelected = c == model.color
        }
        undo?.isEnabled = model.hasMarks
        undo?.alpha = if (model.hasMarks) 1f else 0.4f
        canvasView.invalidate()
        layoutControls()
    }

    fun setSafe(s: SafeInsets) {
        safe = s
        layoutControls()
    }

    private val barBottom: Int get() = safe.bottom + dp(16)

    private fun layoutControls() {
        val bottom = barBottom
        (toolbar.layoutParams as? LayoutParams)?.let { it.setMargins(safe.left + dp(12), 0, 0, bottom); toolbar.layoutParams = it }
        (done.layoutParams as? LayoutParams)?.let { it.setMargins(0, 0, safe.right + dp(12), maxOf(it.bottomMargin, bottom)); done.layoutParams = it }
        val menuBottom = bottom + dp(BAR_DP + GAP_DP)
        (colorMenu.layoutParams as? LayoutParams)?.let { it.setMargins(safe.left + dp(12), 0, 0, maxOf(it.bottomMargin, menuBottom)); colorMenu.layoutParams = it }
        (picker.layoutParams as? LayoutParams)?.let {
            val screen = if (width > 0) width else resources.displayMetrics.widthPixels
            it.width = minOf(dp(MENU_DP), maxOf(dp(160), screen - safe.left - safe.right - dp(24)))
            it.setMargins(safe.left + dp(12), 0, 0, maxOf(it.bottomMargin, menuBottom))
            picker.layoutParams = it
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        safely("drawing controls layout") {
            super.onLayout(changed, left, top, right, bottom)
            if (toolbar.visibility != VISIBLE) return@safely
            // A narrow screen: Done goes above the bar's end rather than over it, and the colors above Done.
            val raised = done.visibility == VISIBLE && done.left < toolbar.right + dp(8)
            val doneBottom = barBottom + if (raised) dp(BAR_DP + 8) else 0
            val menuWidth = maxOf(colorMenu.width, picker.width, dp(MENU_DP))
            val overDone = raised && done.left < toolbar.left + menuWidth + dp(8)
            val menuBottom = if (overDone) doneBottom + dp(56 + GAP_DP) else barBottom + dp(BAR_DP + GAP_DP)
            if (bottomOf(done) != doneBottom || bottomOf(colorMenu) != menuBottom || bottomOf(picker) != menuBottom) {
                post {
                    safely("drawing controls relayout") {
                        setBottom(done, doneBottom)
                        setBottom(colorMenu, menuBottom)
                        setBottom(picker, menuBottom)
                    }
                }
            }
        }
    }

    private fun bottomOf(v: View): Int = (v.layoutParams as? LayoutParams)?.bottomMargin ?: -1

    private fun setBottom(v: View, px: Int) {
        val lp = v.layoutParams as? LayoutParams ?: return
        if (lp.bottomMargin == px) return
        lp.bottomMargin = px
        v.layoutParams = lp
    }

    /** The marks moved with the screenshot (zoom, pan, the sheet's shift). */
    fun onScreenshotMoved() = canvasView.invalidate()

    /** The controls fade while a finger is down. */
    private fun fade(to: Float) {
        for (v in listOf(toolbar, done, colorMenu, picker)) {
            v.animate().cancel()
            if (animationsEnabled(context)) v.animate().alpha(to).setDuration(if (to == 0f) 120 else 200).start() else v.alpha = to
        }
    }

    /** TalkBack reads [hint] after the control's name (on Android 7, as part of it). */
    private fun View.withHint(hint: Int) {
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                safely("drawing control accessibility") {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Button"
                    val text = host.context.getString(hint)
                    if (Build.VERSION.SDK_INT >= 26) {
                        info.hintText = text
                    } else {
                        info.contentDescription = CommentSheetA11y.nameWithHint(host.contentDescription, text)
                    }
                }
            }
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

        /** This gesture only closed the colors: it draws nothing. */
        private var closing = false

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
                        closing = menuOpen || pickerOpen
                        if (closing) {
                            // A touch beside the colors closes them (the picker keeps its pick); it draws nothing.
                            menuOpen = false
                            closePicker(revert = false)
                            refresh()
                            drawing = false
                        } else {
                            val p = shot.viewToNormalized(e.x, e.y)
                            drawing = p != null && model.begin(p.first, p.second)
                            if (drawing) {
                                faded = true
                                fade(0f)
                                listener.onDrawingFinger(true)
                            }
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
                        closing = false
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

    /**
     * The debug API's control names: "drawColor" (the color button), "drawColorMenu", "color.<name>" (a default in the
     * menu), "drawCustomColor", "drawPicker", "drawPickerShade", "drawPickerHue", "drawPickerUse", "drawPickerCancel",
     * "drawDone", "drawUndo", "draw.<tool>".
     */
    fun controlCenterOnScreen(name: String): IntArray? {
        val v: View = when {
            name == "drawColor" -> colorButton
            name == "drawColorMenu" -> colorMenu
            name == "drawCustomColor" -> customRow
            name == "drawDone" -> done
            name == "drawUndo" -> undo
            name == "drawPicker" -> picker
            name.startsWith("drawPicker") -> picker.control(name.removePrefix("drawPicker"))
            name.startsWith("draw.") -> DrawTool.entries.firstOrNull { it.wire == name.removePrefix("draw.") }?.let { toolButtons[it] }
            name.startsWith("color.") -> DrawColor.named(name.removePrefix("color."))?.let { swatches[it] }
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

        /** The color menu's and the picker's card. */
        const val SURFACE_DAY: Int = 0xFFFFFFFF.toInt()
        const val SURFACE_NIGHT: Int = 0xFF23253A.toInt()

        /** The bar's height (48 dp buttons and 4 dp padding), the gap above it, a swatch's width, the menu's width. */
        const val BAR_DP: Int = 56
        const val GAP_DP: Int = 10
        const val SWATCH_DP: Int = 36
        const val MENU_DP: Int = SWATCH_DP * 7 + 24

        fun oval(color: Int) = android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.OvalShape()).apply { paint.color = color }

        /** A [fill] disc with a [ring] line of [width] pixels inside its edge. */
        fun ringedOval(fill: Int, ring: Int, width: Float) = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(fill)
            setStroke(Math.round(width).coerceAtLeast(1), ring)
        }

        /** TalkBack's word for [c]: its name, or "Custom color". */
        fun colorLabel(c: DrawColor): Int = when (c.defaultName) {
            "red" -> R.string.pintiv_draw_red
            "orange" -> R.string.pintiv_draw_orange
            "yellow" -> R.string.pintiv_draw_yellow
            "green" -> R.string.pintiv_draw_green
            "blue" -> R.string.pintiv_draw_blue
            "black" -> R.string.pintiv_draw_black
            "white" -> R.string.pintiv_draw_white
            else -> R.string.pintiv_draw_custom_name
        }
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

    /** The color button's face: the color in use as a filled dot with a faint light edge, a white ring while its menu shows. */
    private class ColorDot(private val color: Int, private val ringed: Boolean, private val px: Float) : android.graphics.drawable.Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun getIntrinsicWidth() = Math.round(32 * px)
        override fun getIntrinsicHeight() = Math.round(32 * px)
        override fun draw(canvas: Canvas) = safely("drawing color dot draw") {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = 11f * px
            if (ringed) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * px
                p.color = 0xFFFFFFFF.toInt()
                canvas.drawCircle(cx, cy, r + 3.5f * px, p)
            }
            p.style = Paint.Style.FILL
            p.color = color
            canvas.drawCircle(cx, cy, r, p)
            // A faint edge, so black reads on the dark bar.
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1f * px
            p.color = 0x66FFFFFF
            canvas.drawCircle(cx, cy, r, p)
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Drawable API")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** A default in the color menu: a filled dot, ringed in the accent when it's the color in use. */
    private class SwatchDot(
        private val color: Int,
        private val selected: Boolean,
        private val accent: Int,
        private val outlined: Boolean,
        private val outline: Int,
        private val px: Float,
    ) : android.graphics.drawable.Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) = safely("drawing swatch draw") {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = 12f * px
            if (selected) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * px
                p.color = accent
                canvas.drawCircle(cx, cy, r + 3f * px, p)
            }
            p.style = Paint.Style.FILL
            p.color = color
            canvas.drawCircle(cx, cy, r, p)
            if (outlined) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 1f * px
                p.color = outline
                canvas.drawCircle(cx, cy, r, p)
            }
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Drawable API")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** "Custom color…"'s icon: a dot with every hue around it. */
    private class RainbowDot : android.graphics.drawable.Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var shaderFor: android.graphics.Rect? = null
        override fun draw(canvas: Canvas) = safely("drawing rainbow dot draw") {
            val b = bounds
            if (b.isEmpty) return@safely
            if (shaderFor != b) {
                p.shader = android.graphics.SweepGradient(b.exactCenterX(), b.exactCenterY(), hueStops(), null)
                shaderFor = android.graphics.Rect(b)
            }
            canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), minOf(b.width(), b.height()) / 2f, p)
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Drawable API")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }
}

/** Every hue from red round to red, opaque, for the picker's hue bar and the custom row's dot. */
private fun hueStops(): IntArray = IntArray(7) { ColorPickerMath.hsvToRgb(it * 60f, 1f, 1f) or -0x1000000 }

/**
 * pintiv's own color picker: a shade square (saturation across, brightness down) over a hue bar, the color shown
 * beside Cancel and Use color. Each move picks the color at once ([onChange]); Cancel ([onCancel]) puts the old one
 * back. Built from Views and a Canvas; every touch and draw is guarded. Main thread.
 */
@SuppressLint("ViewConstructor")
internal class ColorPickerCard(context: Context) : LinearLayout(context) {
    var onChange: (DrawColor) -> Unit = {}
    var onCancel: () -> Unit = {}
    var onUse: () -> Unit = {}

    private var hue = 0f
    private var sat = 1f
    private var bright = 1f
    private val shade = ShadeView(context)
    private val hueBar = HueView(context)
    private val preview = View(context)
    private val cancel = TextView(context)
    private val use = TextView(context)
    private var previewRing = 0

    fun build(surface: Int, onSurface: Int, accent: Int) {
        orientation = VERTICAL
        background = rounded(surface, dpF(16f))
        elevation = dpF(6f)
        setPadding(dp(12), dp(10), dp(12), dp(8))
        // The card takes its own touches: none reach the canvas under it.
        isClickable = true
        previewRing = withAlpha(onSurface, 0.3f)
        addView(TextView(context).apply {
            setText(R.string.pintiv_draw_custom_name)
            style(Type.BODY_SMALL, withAlpha(onSurface, 0.7f))
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        shade.contentDescription = context.getString(R.string.pintiv_draw_picker_shade)
        addView(shade, LayoutParams(LayoutParams.MATCH_PARENT, dp(132)))
        hueBar.contentDescription = context.getString(R.string.pintiv_draw_picker_hue)
        addView(hueBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(36)).apply { topMargin = dp(8) })
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        preview.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        row.addView(preview, LayoutParams(dp(28), dp(28)).apply { marginStart = dp(2) })
        row.addView(View(context), LayoutParams(0, 1, 1f))
        cancel.apply {
            setText(R.string.pintiv_draw_picker_cancel)
            // The accent as text on the card, moved toward black or white as little as needed to stay readable (4.5:1):
            // a white or light accent never leaves Cancel unseen.
            style(Type.LABEL_LARGE, if (BrandColors.onAccent(surface) != BrandColors.WHITE) BrandColors.readable(accent, listOf(surface), 4.5) else onSurface)
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(0xFF000000.toInt(), dpF(20f)), withAlpha(onSurface, 0.12f))
            setOnClickListener { safely("color picker cancel") { onCancel() } }
        }
        row.addView(cancel, LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)))
        use.apply {
            setText(R.string.pintiv_draw_picker_use)
            style(Type.LABEL_LARGE, BrandColors.onAccent(accent))
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            background = ripple(rounded(accent, dpF(20f)), rounded(0xFF000000.toInt(), dpF(20f)), 0x33FFFFFF)
            setOnClickListener { safely("color picker use") { onUse() } }
        }
        row.addView(use, LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)).apply { marginStart = dp(4) })
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        updatePreview()
    }

    /** Starts at [c]: its hue, saturation and brightness. */
    fun setColor(c: DrawColor) {
        val hsv = ColorPickerMath.rgbToHsv(c.rgb)
        hue = hsv[0]
        sat = hsv[1]
        bright = hsv[2]
        shade.invalidate()
        hueBar.invalidate()
        updatePreview()
    }

    /** The picker's parts by debug name: "Shade", "Hue", "Use", "Cancel". */
    fun control(name: String): View? = when (name) {
        "Shade" -> shade
        "Hue" -> hueBar
        "Use" -> use
        "Cancel" -> cancel
        else -> null
    }

    private val current: DrawColor get() = DrawColor(ColorPickerMath.hsvToRgb(hue, sat, bright))

    private fun changed() {
        shade.invalidate()
        hueBar.invalidate()
        updatePreview()
        safely("color picker change") { onChange(current) }
    }

    private fun updatePreview() {
        preview.background = rounded(current.argb, dpF(14f), previewRing, dp(1))
    }

    /** Saturation across, brightness down, in the current hue; the pick is a ring. */
    private inner class ShadeView(context: Context) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rect = android.graphics.RectF()
        private var dark: android.graphics.Shader? = null
        private var darkHeight = -1
        private var light: android.graphics.Shader? = null
        private var lightFor = -1
        private var lightWidth = -1

        override fun onDraw(canvas: Canvas) = safely("color picker shade draw") {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return@safely
            rect.set(0f, 0f, w, h)
            val radius = dpF(8f)
            val full = ColorPickerMath.hsvToRgb(hue, 1f, 1f)
            if (light == null || lightFor != full || lightWidth != width) {
                light = android.graphics.LinearGradient(0f, 0f, w, 0f, -0x1, full or -0x1000000, android.graphics.Shader.TileMode.CLAMP)
                lightFor = full
                lightWidth = width
            }
            p.shader = light
            canvas.drawRoundRect(rect, radius, radius, p)
            if (dark == null || darkHeight != height) {
                dark = android.graphics.LinearGradient(0f, 0f, 0f, h, 0, -0x1000000, android.graphics.Shader.TileMode.CLAMP)
                darkHeight = height
            }
            p.shader = dark
            canvas.drawRoundRect(rect, radius, radius, p)
            val x = sat * w
            val y = (1f - bright) * h
            ring.strokeWidth = dpF(3f)
            ring.color = -0x1
            canvas.drawCircle(x, y, dpF(9f), ring)
            ring.strokeWidth = dpF(1f)
            ring.color = 0x66000000
            canvas.drawCircle(x, y, dpF(10.5f), ring)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean = safelyOr("color picker shade touch", false) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (width > 0 && height > 0 && e.x.isFinite() && e.y.isFinite()) {
                        sat = (e.x / width).coerceIn(0f, 1f)
                        bright = 1f - (e.y / height).coerceIn(0f, 1f)
                        changed()
                    }
                }
            }
            true
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            safely("color picker shade accessibility") {
                super.onInitializeAccessibilityNodeInfo(info)
                info.className = "android.widget.SeekBar"
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }
        }

        /** TalkBack's swipes: forward is brighter, backward darker. */
        override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean =
            safelyOr("color picker shade action", false) {
                when (action) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { bright = (bright + 0.1f).coerceAtMost(1f); changed(); true }
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { bright = (bright - 0.1f).coerceAtLeast(0f); changed(); true }
                    else -> super.performAccessibilityAction(action, arguments)
                }
            }
    }

    /** Every hue left to right; the pick is a ring. */
    private inner class HueView(context: Context) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rect = android.graphics.RectF()
        private var shaderWidth = -1

        override fun onDraw(canvas: Canvas) = safely("color picker hue draw") {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return@safely
            val barH = minOf(h, dpF(16f))
            val top = (h - barH) / 2f
            if (shaderWidth != width) {
                p.shader = android.graphics.LinearGradient(0f, 0f, w, 0f, hueStops(), null, android.graphics.Shader.TileMode.CLAMP)
                shaderWidth = width
            }
            rect.set(0f, top, w, top + barH)
            canvas.drawRoundRect(rect, barH / 2f, barH / 2f, p)
            val x = (hue / 360f).coerceIn(0f, 1f) * w
            ring.strokeWidth = dpF(3f)
            ring.color = -0x1
            canvas.drawCircle(x.coerceIn(dpF(10f), maxOf(dpF(10f), w - dpF(10f))), h / 2f, dpF(9f), ring)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean = safelyOr("color picker hue touch", false) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (width > 0 && e.x.isFinite()) {
                        hue = (e.x / width).coerceIn(0f, 1f) * 359.9f
                        // A grey pick takes the hue in full, so moving the hue shows it.
                        if (sat < 0.05f) sat = 1f
                        if (bright < 0.05f) bright = 1f
                        changed()
                    }
                }
            }
            true
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            safely("color picker hue accessibility") {
                super.onInitializeAccessibilityNodeInfo(info)
                info.className = "android.widget.SeekBar"
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }
        }

        /** TalkBack's swipes: the hue steps by 15 degrees, round the wheel. */
        override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean =
            safelyOr("color picker hue action", false) {
                val step = when (action) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 15f
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -15f
                    else -> return@safelyOr super.performAccessibilityAction(action, arguments)
                }
                hue = ((hue + step) % 360f + 360f) % 360f
                if (sat < 0.05f) sat = 1f
                if (bright < 0.05f) bright = 1f
                changed()
                true
            }
    }
}

/**
 * The selected drawing tool's icon tint on the accent: near-black on a light accent ([onAccent] not white), for the
 * one-color stroke icons (arrow, box, pen); null keeps the icon's own colors (white on pintiv's blue or a dark accent,
 * and Highlight's and Hide's two-tone drawings, which a single tint would flatten).
 */
internal fun selectedIconTint(tool: DrawTool, selected: Boolean, onAccent: Int): Int? =
    if (selected && onAccent != BrandColors.WHITE && tool != DrawTool.HIGHLIGHT && tool != DrawTool.HIDE) onAccent else null
