package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The comment sheet's background: [CommentSheetLook.CORNER] top corners, square at the bottom, and the soft shadow above
 * it (drawn past its top edge: the overlay doesn't clip its children). API 28+ draws the frame's blurred shadow; older
 * versions, whose hardware rendering has no shadow layer, a gradient of the same height and strength.
 */
internal class CommentSheetBackground(context: Context, private val colors: CommentSheetColors) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val r = CommentSheetLook.CORNER * density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.sheet }
    private val shadowColor = withAlpha(Color.BLACK, colors.shadowAlpha)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors.sheet
        if (Build.VERSION.SDK_INT >= 28) {
            setShadowLayer(CommentSheetLook.SHADOW_BLUR / 2f * density, 0f, CommentSheetLook.SHADOW_DY * density, shadowColor)
        }
    }
    private val fade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val radii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    private val rect = RectF()

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        safely("sheet background bounds") {
            rect.set(bounds)
            path.reset()
            path.addRoundRect(rect, radii, Path.Direction.CW)
            val h = CommentSheetLook.SHADOW_BLUR / 2f * density
            fade.shader = LinearGradient(0f, bounds.top - h, 0f, bounds.top + r, Color.TRANSPARENT, shadowColor, Shader.TileMode.CLAMP)
        }
    }

    override fun draw(canvas: Canvas) = safely("sheet background") {
        if (Build.VERSION.SDK_INT >= 28) {
            canvas.drawPath(path, shadow)
        } else {
            val h = CommentSheetLook.SHADOW_BLUR / 2f * density
            canvas.drawRect(rect.left + r / 2f, rect.top - h, rect.right - r / 2f, rect.top + r, fade)
        }
        canvas.drawPath(path, fill)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** A stroked icon from the frames ([SheetGlyph]), centred in its bounds. */
internal class GlyphDrawable(context: Context, glyph: SheetGlyph, color: Int) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val box = glyph.box * density
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = glyph.stroke * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        safely("sheet glyph") {
            val raw = Path()
            SvgPath.append(raw, glyph.d)
            raw.transform(Matrix().apply { setScale(density, density) }, path)
        }
    }

    var color: Int
        get() = paint.color
        set(value) {
            if (paint.color == value) return
            paint.color = value
            invalidateSelf()
        }

    override fun getIntrinsicWidth(): Int = Math.round(box)
    override fun getIntrinsicHeight(): Int = Math.round(box)

    override fun draw(canvas: Canvas) = safely("sheet glyph draw") {
        val b = bounds
        canvas.save()
        canvas.translate(b.exactCenterX() - box / 2f, b.exactCenterY() - box / 2f)
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * One of the sheet's round buttons: a [CommentSheetLook.BUTTON] circle in a [CommentSheetLook.TARGET] touch target. A
 * switch ([toggle]: Screenshot, Images, Draw, Updates) is filled in the on or off colors; × is ringed; Send is filled in
 * the accent with a white arrow, at 40% while disabled. Images' count shows in a badge at the circle's top right.
 */
@SuppressLint("ViewConstructor")
internal class SheetRoundButton(
    context: Context,
    private val colors: CommentSheetColors,
    val glyph: SheetGlyph,
    private val style: Style,
) : View(context) {
    enum class Style { TOGGLE, RING, FILLED }

    private val density = context.resources.displayMetrics.density
    private val icon = GlyphDrawable(context, glyph, iconColor(false))
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = CommentSheetLook.RING * density
        color = colors.ring
    }
    /** Send's edge: when the accent barely shows on the sheet (a white accent on the white sheet, a very dark one on the dark). */
    private val sendEdge: Paint? = BrandColors.fillEdge(colors.send, colors.sheet)?.let { c ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = BrandColors.FILL_EDGE_DP * density
            color = c
        }
    }
    private val badgeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.badge }
    private val badgeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = CommentSheetLook.BADGE_RING * density
        color = colors.sheet
    }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors.badgeText
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        // The frame's size at every font scale: the badge is drawn in the 40 dp circle's corner and never grows.
        textSize = CommentSheetLook.BADGE_TEXT_SP * density
    }
    private val oval = RectF()
    private val badgeRect = RectF()
    private val badgeMetrics = Paint.FontMetrics()

    /** On (a switch's state). */
    var isOn: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            icon.color = iconColor(value)
            refreshAlpha()
            invalidate()
        }

    /** Images' count in the badge, or null for none. */
    var badge: String? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** TalkBack's state ("On", "1 of 3"), read after the name; null: none. */
    var state: CharSequence? = null
        set(value) {
            field = value
            if (Build.VERSION.SDK_INT >= 30) stateDescription = value
        }

    /** Whether TalkBack reads it as a switch (checkable, with its state); else as a button. */
    var checkable: Boolean = style == Style.TOGGLE

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        val inset = CommentSheetLook.INSET * density
        // The touch feedback: a ripple bounded by the circle.
        background = ripple(
            null,
            android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Color.BLACK) },
                Math.round(inset),
            ),
            if (style == Style.FILLED) 0x33FFFFFF else withAlpha(colors.text, 0.12f),
        )
        icon.callback = this
    }

    private fun iconColor(on: Boolean): Int = when (style) {
        Style.TOGGLE -> if (on) colors.onIcon else colors.offIcon
        Style.RING -> colors.closeIcon
        Style.FILLED -> colors.sendIcon
    }

    override fun verifyDrawable(who: Drawable): Boolean = who === icon || super.verifyDrawable(who)

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        refreshAlpha()
    }

    /** Disabled: Send at 40%, the others at 60% unless on (a switch that's on and can't change, as Updates once signed in). */
    private fun refreshAlpha() {
        alpha = when {
            isEnabled -> 1f
            style == Style.FILLED -> CommentSheetLook.SEND_DISABLED_ALPHA
            isOn -> 1f
            else -> 0.6f
        }
    }

    /** Whether the icon is drawn (Send hides its arrow under the spinner while sending). */
    var iconShown: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val t = Math.round(CommentSheetLook.TARGET * density)
        setMeasuredDimension(resolveSize(t, widthMeasureSpec), resolveSize(t, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) = safely("sheet button") {
        val d = CommentSheetLook.BUTTON * density
        val cx = width / 2f
        val cy = height / 2f
        oval.set(cx - d / 2f, cy - d / 2f, cx + d / 2f, cy + d / 2f)
        when (style) {
            Style.TOGGLE -> {
                circle.color = if (isOn) colors.onFill else colors.offFill
                canvas.drawOval(oval, circle)
            }
            Style.RING -> {
                val half = ring.strokeWidth / 2f
                canvas.drawOval(oval.left + half, oval.top + half, oval.right - half, oval.bottom - half, ring)
            }
            Style.FILLED -> {
                circle.color = colors.send
                canvas.drawOval(oval, circle)
                sendEdge?.let { e ->
                    val half = e.strokeWidth / 2f
                    canvas.drawOval(oval.left + half, oval.top + half, oval.right - half, oval.bottom - half, e)
                }
            }
        }
        if (iconShown) {
            icon.setBounds(oval.left.toInt(), oval.top.toInt(), oval.right.toInt(), oval.bottom.toInt())
            icon.draw(canvas)
        }
        badge?.let { drawBadge(canvas, it) }
    }

    /** The badge: its top right corner [CommentSheetLook.BADGE_RISE] above the circle's (13 × 16 for one digit, at the corner). */
    private fun drawBadge(canvas: Canvas, text: String) {
        val h = CommentSheetLook.BADGE_H * density
        // The frame's width: the digit and 4 on each side (13 for one digit), never narrower than its corners.
        val w = CommentSheetLook.badgeWidth(badgeText.measureText(text), density)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val right = if (rtl) oval.left + w else oval.right
        val top = oval.top - CommentSheetLook.BADGE_RISE * density
        val r = badgeRect
        r.set(right - w, top, right, top + h)
        canvas.drawRoundRect(r, h / 2f, h / 2f, badgeFill)
        canvas.drawRoundRect(r, h / 2f, h / 2f, badgeRing)
        val fm = badgeMetrics
        badgeText.getFontMetrics(fm)
        canvas.drawText(text, r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2f, badgeText)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("sheet button accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = if (checkable) "android.widget.Switch" else "android.widget.Button"
            if (checkable) {
                info.isCheckable = true
                info.isChecked = isOn
            }
            // Before API 30 (no state description), the state is read with the name: "Images, 1 of 3".
            val s = state
            if (Build.VERSION.SDK_INT < 30 && !s.isNullOrEmpty() && !checkable) {
                info.contentDescription = CommentSheetA11y.nameWithState(contentDescription, s)
            }
        }
    }
}

/** TalkBack's words for the sheet's buttons. Pure, for the JVM tests. */
internal object CommentSheetA11y {
    /** "Images, 1 of 3": the name, then the state, when there's one. */
    fun nameWithState(name: CharSequence?, state: CharSequence?): String =
        if (state.isNullOrEmpty()) name?.toString().orEmpty() else "${name ?: ""}, $state"

    /** "Close the comment, keep the text. Tap where to pin it again.": the name, then the hint (before API 26). */
    fun nameWithHint(name: CharSequence?, hint: CharSequence?): String =
        if (hint.isNullOrEmpty()) name?.toString().orEmpty() else "${name ?: ""}. $hint"
}

/**
 * The grabber on top of the sheet: a [CommentSheetLook.GRABBER_W] × [CommentSheetLook.GRABBER_H] bar in a strip that
 * reaches the field. Dragging it down moves the sheet with the finger ([onDrag]: dy in pixels, done on release); a tap
 * (and TalkBack's double-tap) is [onTap]. Both close the sheet and lift the pin to drop again.
 */
@SuppressLint("ViewConstructor")
internal class SheetGrabber(context: Context, colors: CommentSheetColors) : View(context) {
    var onDrag: ((Float, Boolean) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.grabber }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downY = 0f
    private var dragging = false

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener { safely("sheet grabber tap") { onTap?.invoke() } }
    }

    override fun onDraw(canvas: Canvas) = safely("sheet grabber") {
        val w = CommentSheetLook.GRABBER_W * density
        val h = CommentSheetLook.GRABBER_H * density
        val top = CommentSheetLook.GRABBER_TOP * density
        val left = (width - w) / 2f
        canvas.drawRoundRect(left, top, left + w, top + h, h / 2f, h / 2f, bar)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = safelyOr("sheet grabber touch", true) {
        // Inactive (text only): the touch stays on the sheet, nothing moves.
        if (!isEnabled) return@safelyOr true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.rawY - downY
                if (!dragging && dy > slop) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    isPressed = false
                }
                if (dragging) {
                    onDrag?.invoke(dy, false)
                    return@safelyOr true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                onDrag?.invoke(if (event.actionMasked == MotionEvent.ACTION_UP) event.rawY - downY else 0f, true)
                return@safelyOr true
            }
        }
        super.onTouchEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("sheet grabber accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Button"
            val hint = context.getString(R.string.pintiv_dock_grabber_hint)
            if (Build.VERSION.SDK_INT >= 26) {
                info.hintText = hint
            } else {
                // Before Android 8 there's no hint text: TalkBack reads it after the name.
                info.contentDescription = CommentSheetA11y.nameWithHint(contentDescription, hint)
            }
        }
    }
}

/**
 * An added image in the sheet: its thumbnail, [CommentSheetLook.THUMB] square, corner 12, a 1 border in the
 * sheet's ring color, and a remove × on its top right corner: a 22 dark circle with a white × and a 2 white ring, in a
 * 44 target ("Remove image 1").
 */
@SuppressLint("ViewConstructor")
internal class SheetThumbnail(
    context: Context,
    colors: CommentSheetColors,
    image: PickedImage,
    index: Int,
    onRemove: () -> Unit,
) : android.widget.FrameLayout(context) {
    val removeButton = RemoveBadge(context)

    init {
        clipChildren = false
        clipToPadding = false
        val density = context.resources.displayMetrics.density
        val r = CommentSheetLook.THUMB_CORNER * density
        val pic = android.widget.ImageView(context).apply {
            setImageBitmap(image.thumbnail)
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) =
                    safely("sheet thumbnail outline") { outline.setRoundRect(0, 0, view.width, view.height, r) }
            }
            background = rounded(colors.field, r)
            // The border over the picture, inside its rounded edge.
            foreground = rounded(Color.TRANSPARENT, r, colors.ring, Math.max(1, Math.round(CommentSheetLook.THUMB_BORDER * density)))
        }
        // The cell holds the picture and the whole 44 target (above and right of the picture's corner).
        val (_, _, picTop) = CommentSheetLook.thumbnailCell()
        val thumb = Math.round(CommentSheetLook.THUMB * density)
        addView(pic, LayoutParams(thumb, thumb, android.view.Gravity.TOP or android.view.Gravity.START).apply { topMargin = Math.round(picTop * density) })
        removeButton.contentDescription = context.getString(R.string.pintiv_image_remove_description, index + 1)
        removeButton.setOnClickListener { safely("sheet thumbnail remove") { onRemove() } }
        val (left, top) = CommentSheetLook.removeTargetOffset()
        val target = Math.round(CommentSheetLook.TARGET * density)
        addView(removeButton, LayoutParams(target, target, android.view.Gravity.TOP or android.view.Gravity.START).apply {
            leftMargin = Math.round(left * density)
            topMargin = Math.round((top + picTop) * density)
        })
    }
}

/** A thumbnail's remove ×: a [CommentSheetLook.REMOVE_BADGE] dark circle, ringed in white, with a white ×, centred in its target. */
internal class RemoveBadge(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CommentSheetLook.REMOVE_FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = CommentSheetLook.REMOVE_RING * density
    }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.6f
    }

    override fun onDraw(canvas: Canvas) = safely("sheet thumbnail remove draw") {
        val cx = width / 2f
        val cy = height / 2f
        val radius = CommentSheetLook.REMOVE_BADGE / 2f * density
        canvas.drawCircle(cx, cy, radius, fill)
        canvas.drawCircle(cx, cy, radius - ring.strokeWidth / 2f, ring)
        val arm = 3.5f * density
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, cross)
        canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, cross)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("sheet thumbnail remove accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Button"
        }
    }
}
