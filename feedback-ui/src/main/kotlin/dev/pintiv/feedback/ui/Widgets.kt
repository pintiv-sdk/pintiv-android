package dev.pintiv.feedback.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

/** The design's icons (Material Symbols, from the design's SVGs), as path data in their own units. */
internal enum class Icon(val w: Float, val h: Float, val d: String) {
    /** Material's more_vert: three dots, one above the other (the thread's ⋮). */
    MORE_VERT(4f, 16f, "M2 4C3.1 4 4 3.1 4 2C4 0.9 3.1 0 2 0C0.9 0 0 0.9 0 2C0 3.1 0.9 4 2 4ZM2 6C0.9 6 0 6.9 0 8C0 9.1 0.9 10 2 10C3.1 10 " +
        "4 9.1 4 8C4 6.9 3.1 6 2 6ZM2 12C0.9 12 0 12.9 0 14C0 15.1 0.9 16 2 16C3.1 16 4 15.1 4 14C4 12.9 3.1 12 2 12Z"),
    /** An archive box with a down arrow (⋮ › Archive). */
    ARCHIVE(18f, 18f, "M1.5 0H16.5L18 3H0L1.5 0ZM0 4H18V16C18 17.1 17.1 18 16 18H2C0.9 18 0 17.1 0 16V4ZM2 6V16H16V6H2ZM9 15L13 11H10.5V8H7.5V11H5L9 15Z"),
    /** Material's delete (outlined): a trash can (⋮ › Delete). */
    TRASH(14f, 18f, "M1 16C1 17.1 1.9 18 3 18H11C12.1 18 13 17.1 13 16V4H1V16ZM3 6H11V16H3V6ZM10.5 1L9.5 0H4.5L3.5 1H0V3H14V1H10.5Z"),
    /** Material's arrow_back (My feedback › Archived's up arrow). */
    ARROW_BACK(16f, 16f, "M16 7H3.83L9.42 1.41L8 0L0 8L8 16L9.41 14.59L3.83 9H16V7Z"),
    /** Material's filter_list: three lines, each shorter than the last. */
    FILTER(18f, 12f, "M7 12H11V10H7V12ZM0 0V2H18V0H0ZM3 7H15V5H3V7Z"),
    /** Material's search: a magnifying glass (the emoji picker's search field). */
    SEARCH(17.49f, 17.49f, "M12.5 11H11.71L11.43 10.73C12.41 9.59 13 8.11 13 6.5C13 2.91 10.09 0 6.5 0C2.91 0 0 2.91 0 6.5C0 10.09 2.91 13 6.5 13C8.11 13 9.59 12.41 10.73 11.43L11 11.71V12.5L16 17.49L17.49 16L12.5 11ZM6.5 11C4.01 11 2 8.99 2 6.5C2 4.01 4.01 2 6.5 2C8.99 2 11 4.01 11 6.5C11 8.99 8.99 11 6.5 11Z"),
    /** The upvote's triangle. */
    TRIANGLE_UP(12f, 10f, "M6 0L12 10H0L6 0Z"),
    /** Send (an arrow up). */
    ARROW_UP(16f, 16f, "M7 16V3.8L1.4 9.4L0 8L8 0L16 8L14.6 9.4L9 3.8V16H7Z"),
    CLOSE(28f, 28f, "M2.8 28L0 25.2L11.2 14L0 2.8L2.8 0L14 11.2L25.2 0L28 2.8L16.8 14L28 25.2L25.2 28L14 16.8L2.8 28Z"),
    CHEVRON(15f, 24f, "M9.2 12L0 2.8L2.8 0L14.8 12L2.8 24L0 21.2L9.2 12Z"),
    /** A speech bubble's outline (My feedback). */
    CHAT(20f, 20f, "M18 0H2C0.9 0 0 0.9 0 2V20L4 16H18C19.1 16 20 15.1 20 14V2C20 0.9 19.1 0 18 0ZM18 14H3.2L2 15.2V2H18V14Z"),
    CHECK(24.45f, 18.04f, "M8.55 18.0375L0 9.4875L2.1375 7.35L8.55 13.7625L22.3125 0L24.45 2.1375L8.55 18.0375Z"),
    BELL(32f, 40f, "M0 34V30H4V16C4 13.2333 4.83333 10.7833 6.5 8.65C8.16667 6.48333 10.3333 5.06666 13 4.4V3C13 2.16667 " +
        "13.2833 1.46667 13.85 0.899998C14.45 0.299999 15.1667 0 16 0C16.8333 0 17.5333 0.299999 18.1 0.899998C18.7 1.46667 19 " +
        "2.16667 19 3V4.4C21.6667 5.06666 23.8333 6.48333 25.5 8.65C27.1667 10.7833 28 13.2333 28 16V30H32V34H0ZM16 40C14.9 40 " +
        "13.95 39.6167 13.15 38.85C12.3833 38.05 12 37.1 12 36H20C20 37.1 19.6 38.05 18.8 38.85C18.0333 39.6167 17.1 40 16 40ZM8 " +
        "30H24V16C24 13.8 23.2167 11.9167 21.65 10.35C20.0833 8.78333 18.2 8 16 8C13.8 8 11.9167 8.78333 10.35 10.35C8.78333 " +
        "11.9167 8 13.8 8 16V30Z"),
    /** Material's attach_file (the dock's Images chip). */
    ATTACH(24f, 24f, "M16.5 6V17.5C16.5 19.71 14.71 21.5 12.5 21.5C10.29 21.5 8.5 19.71 8.5 17.5V5C8.5 3.62 9.62 2.5 11 2.5C12.38 " +
        "2.5 13.5 3.62 13.5 5V15.5C13.5 16.05 13.05 16.5 12.5 16.5C11.95 16.5 11.5 16.05 11.5 15.5V6H10V15.5C10 16.88 11.12 18 12.5 " +
        "18C13.88 18 15 16.88 15 15.5V5C15 2.79 13.21 1 11 1C8.79 1 7 2.79 7 5V17.5C7 20.54 9.46 23 12.5 23C15.54 23 18 20.54 18 " +
        "17.5V6H16.5Z"),
    /** Material's edit (the dock's Draw chip). */
    EDIT(18f, 18f, "M0 14.25V18H3.75L14.81 6.94L11.06 3.19L0 14.25ZM17.71 4.04C18.1 3.65 18.1 3.02 17.71 2.63L15.37 0.29C14.98 -0.1 " +
        "14.35 -0.1 13.96 0.29L12.13 2.12L15.88 5.87L17.71 4.04Z"),
    /** A person (your pin when you're not identified). */
    PERSON(16f, 16f, "M8 8C10.21 8 12 6.21 12 4C12 1.79 10.21 0 8 0C5.79 0 4 1.79 4 4C4 6.21 5.79 8 8 8ZM8 10C5.33 10 0 11.34 0 14V16H16V14C16 " +
        "11.34 10.67 10 8 10Z"),
    /** A plus (add an image; a reaction's + for every emoji). */
    PLUS(14f, 14f, "M6 14V8H0V6H6V0H8V6H14V8H8V14H6Z"),
    /** Material's image (the dock's Screenshot chip). */
    IMAGE(18f, 18f, "M16 0H2C0.9 0 0 0.9 0 2V16C0 17.1 0.9 18 2 18H16C17.1 18 18 17.1 18 16V2C18 0.9 17.1 0 16 0ZM16 16H2V2H16V16ZM10.96 " +
        "9.29L8.21 12.83L6.25 10.47L3.5 14H14.5L10.96 9.29Z"),
    /** Material's cloud_off (offline). */
    CLOUD_OFF(24f, 24f, "M19.35 10.04C18.67 6.59 15.64 4 12 4C10.52 4 9.15 4.43 7.99 5.17L9.45 6.63C10.21 6.23 11.08 6 12 6C15.04 6 " +
        "17.5 8.46 17.5 11.5L17.5 12L19 12C20.66 12 22 13.34 22 15C22 16.13 21.36 17.11 20.44 17.62L21.89 19.07C23.16 18.16 24 16.68 " +
        "24 15C24 12.36 21.95 10.22 19.35 10.04ZM3 5.27L5.75 8.01C2.56 8.15 0 10.77 0 14C0 17.31 2.69 20 6 20L17.73 20L19.73 22L21 " +
        "20.73L4.27 4L3 5.27ZM7.73 10L15.73 18L6 18C3.79 18 2 16.21 2 14C2 11.79 3.79 10 6 10L7.73 10Z"),
    /** Material's check_circle, its check cut out (sent). */
    CHECK_CIRCLE(20f, 20f, "M10 0C4.48 0 0 4.48 0 10C0 15.52 4.48 20 10 20C15.52 20 20 15.52 20 10C20 4.48 15.52 0 10 0ZM8 15L3 10L4.41 " +
        "8.59L8 12.17L15.59 4.58L17 6L8 15Z"),
    ERROR(40f, 40f, "M20 30C20.5667 30 21.0417 29.8083 21.425 29.425C21.8083 29.0417 22 28.5667 22 28C22 27.4333 21.8083 26.9583 " +
        "21.425 26.575C21.0417 26.1917 20.5667 26 20 26C19.4333 26 18.9583 26.1917 18.575 26.575C18.1917 26.9583 18 27.4333 18 " +
        "28C18 28.5667 18.1917 29.0417 18.575 29.425C18.9583 29.8083 19.4333 30 20 30ZM18 22H22V10H18V22ZM20 40C17.2333 40 " +
        "14.6333 39.475 12.2 38.425C9.76667 37.375 7.65 35.95 5.85 34.15C4.05 32.35 2.625 30.2333 1.575 27.8C0.525 25.3667 0 " +
        "22.7667 0 20C0 17.2333 0.525 14.6333 1.575 12.2C2.625 9.76667 4.05 7.65 5.85 5.85C7.65 4.05 9.76667 2.625 12.2 " +
        "1.575C14.6333 0.525 17.2333 0 20 0C22.7667 0 25.3667 0.525 27.8 1.575C30.2333 2.625 32.35 4.05 34.15 5.85C35.95 7.65 " +
        "37.375 9.76667 38.425 12.2C39.475 14.6333 40 17.2333 40 20C40 22.7667 39.475 25.3667 38.425 27.8C37.375 30.2333 35.95 " +
        "32.35 34.15 34.15C32.35 35.95 30.2333 37.375 27.8 38.425C25.3667 39.475 22.7667 40 20 40Z"),
}

/** Draws an [Icon] at [sizeDp] × its aspect, in [color]. Even-odd, so the error icon's mark is cut out. */
internal class IconDrawable(context: Context, icon: Icon, widthDp: Float, color: Int) : Drawable() {
    private val w = context.dp(Math.round(widthDp))
    private val h = Math.round(w * icon.h / icon.w)
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

    init {
        val raw = Path().apply { fillType = Path.FillType.EVEN_ODD }
        SvgPath.append(raw, icon.d)
        val m = Matrix()
        m.setScale(w / icon.w, h / icon.h)
        raw.transform(m, path)
        path.fillType = Path.FillType.EVEN_ODD
    }

    private var mirrored = false

    override fun setAutoMirrored(mirrored: Boolean) {
        this.mirrored = mirrored
    }

    override fun isAutoMirrored(): Boolean = mirrored

    override fun getIntrinsicWidth(): Int = w
    override fun getIntrinsicHeight(): Int = h

    override fun draw(canvas: Canvas) = safely("sheet icon") {
        val b = bounds
        canvas.save()
        canvas.translate(b.left + (b.width() - w) / 2f, b.top + (b.height() - h) / 2f)
        // A chevron points the other way in right-to-left layouts.
        if (mirrored && layoutDirection == android.util.LayoutDirection.RTL) canvas.scale(-1f, 1f, w / 2f, h / 2f)
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Material 3 type roles used by the design, in sp so they follow the system font size. */
internal enum class Type(val sp: Float, val medium: Boolean) {
    TITLE_LARGE(22f, false),
    HEADLINE_SMALL(24f, false),
    BODY_LARGE(16f, false),
    BODY_MEDIUM(14f, false),
    BODY_SMALL(12f, false),
    LABEL_LARGE(14f, true),
    LABEL_MEDIUM(12f, true),
    LABEL_BUTTON(16f, true),
}

internal fun TextView.style(type: Type, color: Int) {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, type.sp)
    typeface = Typeface.create(if (type.medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    setTextColor(color)
    includeFontPadding = true
}

internal fun rounded(color: Int, radiusPx: Float, strokeColor: Int? = null, strokePx: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusPx
        if (strokeColor != null && strokePx > 0) setStroke(strokePx, strokeColor)
    }

/** A ripple over [content], so touches show on every control. */
internal fun ripple(content: Drawable?, mask: Drawable?, rippleColor: Int = 0x1F040838): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)

/**
 * A Material 3 button as a TextView: [kind] picks filled, tonal, outlined or text. At least 48 dp tall for touch;
 * [visualHeightDp] is the drawn height (the rest is transparent touch area).
 */
internal enum class ButtonKind { FILLED, TONAL, OUTLINED, TEXT }

@SuppressLint("ViewConstructor")
internal class PintivButton(
    context: Context,
    private val theme: PintivTheme,
    kind: ButtonKind,
    textRes: Int,
    visualHeightDp: Int = 40,
    type: Type = Type.LABEL_LARGE,
) : TextView(context) {
    var kind: ButtonKind = kind
        set(value) {
            field = value
            restyle()
        }
    private val visualHeight = visualHeightDp
    private val textType = type

    init {
        setText(textRes)
        gravity = Gravity.CENTER
        minHeight = dp(maxOf(48, visualHeightDp))
        minimumHeight = dp(maxOf(48, visualHeightDp))
        minWidth = dp(48)
        isClickable = true
        isFocusable = true
        restyle()
    }

    private fun restyle() {
        style(textType, when (kind) {
            ButtonKind.FILLED -> theme.onPrimary
            ButtonKind.TONAL -> theme.onPrimaryContainer
            ButtonKind.OUTLINED -> theme.onSurfaceVariant
            ButtonKind.TEXT -> BrandingEnvironment.accentText(theme)
        })
        val r = dpF(100f)
        val fill = when (kind) {
            ButtonKind.FILLED -> rounded(theme.primary, r)
            ButtonKind.TONAL -> rounded(theme.primaryContainer, r)
            ButtonKind.OUTLINED -> rounded(0, r, theme.outlineVariant, dp(1))
            ButtonKind.TEXT -> null
        }
        val inset = ((maxOf(48, visualHeight) - visualHeight) / 2f).let { dp(Math.round(it)) }
        val content = fill?.let { InsetDrawable(it, 0, inset, 0, inset) }
        val mask = InsetDrawable(rounded(0xFF000000.toInt(), r), 0, inset, 0, inset)
        background = ripple(content, mask, SheetTheme.ripple(theme))
        refreshEnabled()
    }

    /** Setting a background resets the padding to the drawable's: the button's own padding goes back on after. */
    private fun applyPadding() {
        val horizontal = if (kind == ButtonKind.TEXT) 12 else 24
        setPadding(dp(horizontal), 0, dp(horizontal), 0)
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        refreshEnabled()
    }

    /** Disabled filled buttons: on-surface at 8% with text at 38%, as Material 3 draws them. */
    private fun refreshEnabled() {
        if (kind != ButtonKind.FILLED) {
            alpha = if (isEnabled) 1f else 0.38f
            applyPadding()
            return
        }
        alpha = 1f
        val r = dpF(100f)
        val inset = dp(Math.round((maxOf(48, visualHeight) - visualHeight) / 2f))
        if (isEnabled) {
            setTextColor(theme.onPrimary)
            // On the filled color: on-primary at 16%, visible on the blue and on the dark sheet's light fill.
            background = ripple(InsetDrawable(rounded(theme.primary, r), 0, inset, 0, inset), InsetDrawable(rounded(0xFF000000.toInt(), r), 0, inset, 0, inset), withAlpha(theme.onPrimary, 0.16f))
        } else {
            setTextColor(withAlpha(theme.onSurface, 0.38f))
            background = InsetDrawable(rounded(withAlpha(theme.onSurface, 0.08f), r), 0, inset, 0, inset)
        }
        applyPadding()
    }
}

internal fun withAlpha(color: Int, a: Float): Int = (Math.round(a.coerceIn(0f, 1f) * 255) shl 24) or (color and 0x00FFFFFF)

/** The sending spinner: a ring that turns, or stands still when the system's animations are off. */
internal class SpinnerView(context: Context, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(2.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val oval = RectF()
    private var angle = 0f
    private var animator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * Turns only while it is really on screen (it and every parent visible, in a visible window): hidden inside the
     * composer until a send starts, it costs the main thread nothing.
     */
    override fun onVisibilityAggregated(isVisible: Boolean) = safely("send spinner visibility") {
        super.onVisibilityAggregated(isVisible)
        if (SpinnerPolicy.shouldRun(isVisible, isAttachedToWindow, animationsEnabled(context))) start() else stop()
    }

    override fun onDetachedFromWindow() {
        safely("send spinner detach") { stop() }
        super.onDetachedFromWindow()
    }

    private fun start() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { safely("send spinner") { angle = it.animatedValue as Float; invalidate() } }
            start()
        }
    }

    private fun stop() {
        animator?.cancel()
        animator = null
    }

    /** Whether the animation is running (for tests). */
    val isSpinning: Boolean get() = animator != null

    override fun onDraw(canvas: Canvas) = safely("send spinner draw") {
        val s = paint.strokeWidth
        oval.set(s, s, width - s, height - s)
        canvas.drawArc(oval, angle - 90f, 270f, false, paint)
    }
}

/** When the sending spinner turns. Pure, for JVM tests. */
internal object SpinnerPolicy {
    fun shouldRun(aggregatedVisible: Boolean, attached: Boolean, animations: Boolean): Boolean =
        aggregatedVisible && attached && animations
}
