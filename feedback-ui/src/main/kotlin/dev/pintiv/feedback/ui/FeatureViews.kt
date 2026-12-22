@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.net.PintivNetwork

/** The drawing tools' stroked icons, from the approved design: SVG paths drawn with round caps. */
internal enum class StrokeIcon(val w: Float, val h: Float, val stroke: Float, val d: String) {
    PENCIL(45f, 45f, 5.29f, "M26.47 7.94L37.06 18.53M2.65 42.35V31.76L31.76 2.65L42.35 13.23L13.24 42.35H2.65Z"),
    ARROW(36f, 36f, 4f, "M2 34L34 2M34 20V2H16"),
    BOX(36f, 28f, 4f, "M2 2H34V26H2Z"),
    PEN(40f, 25f, 4f, "M2 22C10 2 16 2 20 14C24 26 32 24 38 2"),
    UNDO(36f, 32f, 4f, "M10 18L2 10L10 2M2 10H22C30 10 34 16 34 20C34 26 30 30 22 30"),
    SLASH(28f, 20f, 4f, "M2 18L26 2"),
}

/** Draws a [StrokeIcon] [widthDp] wide, in [color]. */
internal class StrokeIconDrawable(context: Context, icon: StrokeIcon, widthDp: Float, color: Int) : Drawable() {
    private val w = context.dp(Math.round(widthDp))
    private val h = Math.round(w * icon.h / icon.w)
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = icon.stroke * w / icon.w
    }

    init {
        val raw = Path()
        SvgPath.append(raw, icon.d)
        val m = Matrix()
        m.setScale(w / icon.w, h / icon.h)
        raw.transform(m, path)
    }

    override fun getIntrinsicWidth(): Int = w
    override fun getIntrinsicHeight(): Int = h

    override fun draw(canvas: Canvas) {
        safely("draw tool icon draw") {
            val b = bounds
            canvas.save()
            canvas.translate(b.left + (b.width() - w) / 2f, b.top + (b.height() - h) / 2f)
            canvas.drawPath(path, paint)
            canvas.restore()
        }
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

/** pintiv's logo (the pin mark and the wordmark, from the approved footer), [heightDp] tall. */
internal class PintivLogoDrawable(context: Context, heightDp: Float, private val markColor: Int, private val wordColor: Int) : Drawable() {
    private val h = context.dpF(heightDp)
    private val scale = h / 28f
    private val mark = Path()
    private val word = Path()
    private val dots = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init {
        fun load(into: Path, d: String, dx: Float, dy: Float) {
            val raw = Path().apply { fillType = Path.FillType.EVEN_ODD }
            SvgPath.append(raw, d)
            val m = Matrix()
            m.setScale(scale, scale)
            m.preTranslate(dx, dy)
            raw.transform(m, into)
            into.fillType = Path.FillType.EVEN_ODD
        }
        load(mark, MARK, 0f, 0f)
        load(word, WORD, 28f, 4f)
        load(dots, DOTS, 44.5f, 1f)
    }

    override fun getIntrinsicWidth(): Int = Math.round(102f * scale)
    override fun getIntrinsicHeight(): Int = Math.round(h)

    override fun draw(canvas: Canvas) {
        safely("branding logo draw") {
            val b = bounds
            canvas.save()
            canvas.translate(b.left + (b.width() - intrinsicWidth) / 2f, b.top + (b.height() - intrinsicHeight) / 2f)
            paint.color = markColor
            canvas.drawPath(mark, paint)
            canvas.drawPath(dots, paint)
            paint.color = wordColor
            canvas.drawPath(word, paint)
            canvas.restore()
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        // From the approved design's icons, rounded to two decimals.
        const val MARK = "M3.68 20.59C1.95 18.94 0.77 16.81 0.27 14.48C-0.23 12.14 -0.03 9.71 0.87 7.5C1.76 5.28 3.29 3.39 5.27 2.05" +
            "C7.25 0.71 9.58 0 11.97 0C14.35 0 16.68 0.71 18.66 2.05C20.64 3.39 22.17 5.28 23.06 7.5C23.96 9.71 24.16 12.14 23.66 14.48" +
            "C23.16 16.81 21.98 18.94 20.25 20.59L12.96 27.6C12.69 27.86 12.34 28 11.97 28C11.59 28 11.24 27.86 10.97 27.6L3.68 20.59Z" +
            "M5.5 11.29C5.5 9.99 5.9 8.72 6.63 7.65C7.37 6.58 8.42 5.76 9.63 5.29C10.84 4.83 12.17 4.74 13.43 5.04C14.7 5.35 15.84 6.03 16.71 6.99" +
            "C17.58 7.96 18.14 9.17 18.31 10.45C18.48 11.74 18.25 13.05 17.66 14.21C17.07 15.37 16.14 16.32 15 16.94C13.86 17.56 12.55 17.82 11.26 17.69" +
            "C9.2 17.47 7.94 18.74 6.63 19.65C6.53 19.73 6.4 19.77 6.27 19.78C6.14 19.79 6.01 19.76 5.89 19.7C5.77 19.64 5.68 19.55 5.61 19.44" +
            "C5.54 19.32 5.5 19.19 5.5 19.06V11.29Z"
        const val WORD = "M0 10.9C0 9.35 0.46 7.83 1.32 6.54C2.18 5.25 3.41 4.25 4.84 3.66C6.27 3.06 7.85 2.91 9.37 3.21C10.89 3.51 12.29 4.26 13.39 5.36" +
            "C14.49 6.45 15.23 7.85 15.54 9.37C15.84 10.89 15.68 12.47 15.09 13.9C14.5 15.34 13.49 16.56 12.2 17.42C10.91 18.29 9.39 18.75 7.84 18.75" +
            "C6.59 18.75 5.35 18.44 4.24 17.87V23.37C4.24 23.79 4.03 24 3.61 24H0.63C0.21 24 0 23.79 0 23.37V10.9Z" +
            "M4.24 10.9C4.24 11.86 4.62 12.78 5.29 13.45C5.97 14.13 6.89 14.51 7.84 14.51C8.8 14.51 9.72 14.13 10.39 13.45C11.07 12.78 11.45 11.86 11.45 10.9" +
            "C11.45 9.95 11.07 9.03 10.39 8.35C9.72 7.67 8.8 7.29 7.84 7.29C6.89 7.29 5.97 7.67 5.29 8.35C4.62 9.03 4.24 9.95 4.24 10.9Z" +
            "M17.65 3.45H20.86C21.28 3.45 21.49 3.66 21.49 4.08V18.04C21.49 18.46 21.28 18.67 20.86 18.67H17.65C17.23 18.67 17.02 18.46 17.02 18.04V4.08" +
            "C17.02 3.66 17.23 3.45 17.65 3.45Z" +
            "M23.92 18.67C23.5 18.67 23.29 18.46 23.29 18.04V10.27C23.29 8.38 24.05 6.57 25.38 5.23C26.72 3.89 28.54 3.14 30.43 3.14" +
            "C32.32 3.14 34.14 3.89 35.48 5.23C36.82 6.57 37.57 8.38 37.57 10.27V18.04C37.57 18.46 37.36 18.67 36.94 18.67H33.73" +
            "C33.31 18.67 33.1 18.46 33.1 18.04V10.27C33.1 9.57 32.82 8.89 32.32 8.39C31.82 7.89 31.14 7.61 30.43 7.61C29.72 7.61 29.05 7.89 28.55 8.39" +
            "C28.05 8.89 27.76 9.57 27.76 10.27V18.04C27.76 18.46 27.56 18.67 27.14 18.67H23.92Z" +
            "M41.18 0H44.39C44.81 0 45.02 0.21 45.02 0.63V3.45H48.39C48.81 3.45 49.02 3.66 49.02 4.08V6.67C49.02 7.09 48.81 7.29 48.39 7.29H45.02V13.02" +
            "C45.02 13.86 45.44 14.27 46.27 14.27H48.39C48.81 14.27 49.02 14.48 49.02 14.9V18.04C49.02 18.46 48.81 18.67 48.39 18.67H44.94" +
            "C43.78 18.67 42.66 18.2 41.84 17.38C41.01 16.56 40.55 15.44 40.55 14.27V7.29H38.98C38.56 7.29 38.35 7.09 38.35 6.67V4.08" +
            "C38.35 3.66 38.56 3.45 38.98 3.45H40.55V0.63C40.55 0.21 40.76 0 41.18 0Z" +
            "M51.22 3.45H54.43C54.85 3.45 55.06 3.66 55.06 4.08V18.04C55.06 18.46 54.85 18.67 54.43 18.67H51.22C50.8 18.67 50.59 18.46 50.59 18.04V4.08" +
            "C50.59 3.66 50.8 3.45 51.22 3.45Z" +
            "M57.18 3.45H60.39C60.49 3.45 60.58 3.48 60.65 3.53C60.73 3.58 60.79 3.65 60.83 3.74L64.15 11.67C64.19 11.76 64.25 11.83 64.33 11.88" +
            "C64.4 11.93 64.5 11.96 64.59 11.96C64.68 11.96 64.77 11.93 64.85 11.88C64.93 11.83 64.99 11.76 65.02 11.67L68.35 3.74" +
            "C68.39 3.65 68.45 3.58 68.52 3.53C68.6 3.48 68.69 3.45 68.78 3.45H72C72.1 3.45 72.2 3.48 72.29 3.53C72.39 3.57 72.46 3.64 72.52 3.73" +
            "C72.58 3.82 72.61 3.92 72.62 4.02C72.63 4.12 72.62 4.23 72.58 4.32L67.34 16.81C67.11 17.35 66.73 17.81 66.24 18.14" +
            "C65.75 18.46 65.18 18.64 64.59 18.64C64 18.64 63.43 18.46 62.94 18.14C62.45 17.81 62.07 17.35 61.84 16.81L56.6 4.32" +
            "C56.56 4.23 56.55 4.12 56.56 4.02C56.56 3.92 56.6 3.82 56.66 3.73C56.71 3.64 56.79 3.57 56.88 3.53C56.97 3.48 57.08 3.45 57.18 3.45Z"
        const val DOTS = "M0 2.74C0 4.25 1.23 5.48 2.74 5.48C4.25 5.48 5.48 4.25 5.48 2.74C5.48 1.23 4.25 0 2.74 0C1.23 0 0 1.23 0 2.74Z" +
            "M33.52 2.74C33.52 4.25 34.75 5.48 36.26 5.48C37.77 5.48 39 4.25 39 2.74C39 1.23 37.77 0 36.26 0C34.75 0 33.52 1.23 33.52 2.74Z"
    }
}

/** "Powered by pintiv": a small centered line at the bottom of the chooser, the comment sheet and My feedback. */
internal object PoweredBy {
    /** The page it opens: nothing about the app or the person is added. */
    const val URL: String = "https://pintiv.com/?utm_source=powered_by&utm_medium=sdk"

    /** Whether the footer shows: `branding.poweredBy` true or absent. */
    fun isShown(setup: FeaturesSetup = FeaturesEnvironment.setup()): Boolean = setup.poweredBy

    /** A tap: pintiv.com in a Custom Tab (or the browser), and `poweredByTapped`. */
    fun open(view: View, emit: (PintivEvent) -> Unit) {
        val activity = view.context.findActivity() ?: return
        emit(PintivEvent.POWERED_BY_TAPPED)
        try {
            PintivNetwork.openLink(activity, URL)
        } catch (t: Throwable) {
            UiLog.d("powered by: ${t.javaClass.simpleName}")
        }
    }
}

internal fun Context.findActivity(): Activity? {
    var c: Context? = this
    var depth = 0
    while (c != null && depth < 10) {
        if (c is Activity) return c
        c = (c as? ContextWrapper)?.baseContext
        depth++
    }
    return null
}

/** The footer's view: "Powered by" and the logo, a 48 dp touch target. */
@SuppressLint("ViewConstructor")
internal class PoweredByFooter(
    context: Context,
    labelColor: Int,
    wordColor: Int,
    night: Boolean,
    rippleColor: Int,
    onTap: () -> Unit,
) : LinearLayout(context) {
    constructor(context: Context, theme: PintivTheme, onTap: () -> Unit) : this(
        context, theme.onSurfaceVariant, theme.onSurface, android.graphics.Color.luminance(theme.surface) < 0.5f, SheetTheme.ripple(theme), onTap,
    )

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.pintiv_powered_by_description)
        setPadding(dp(12), 0, dp(12), 0)
        background = ripple(null, rounded(0xFF000000.toInt(), dpF(24f)), rippleColor)
        val label = TextView(context).apply {
            setText(R.string.pintiv_powered_by)
            style(Type.BODY_SMALL, labelColor)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        val logo = ImageView(context).apply {
            val blue = if (night) 0xFFC3C0FF.toInt() else PintivTheme.DEFAULT_PRIMARY
            setImageDrawable(PintivLogoDrawable(context, 14f, blue, wordColor))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(logo, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        setOnClickListener { safely("powered by") { onTap() } }
    }
}

/**
 * Similar feedback's timing: from [MIN_CHARS] characters and after a [DEBOUNCE_MILLIS] pause, one request for
 * the text as it is then; a later answer for older text is dropped. Failures stay quiet (no list). The text is never
 * logged or kept beyond the request. Main thread.
 */
internal class SimilarController(
    private val scheduler: Scheduler,
    private val client: () -> FeaturesClient?,
    private val screen: () -> String?,
    private val listener: (List<SimilarEntry>) -> Unit,
) {
    private var generation = 0
    private var pending: Runnable? = null
    private var closed = false

    /** What shows now (at most 3). */
    var items: List<SimilarEntry> = emptyList()
        private set

    fun onTextChanged(text: String) {
        if (closed) return
        generation++
        pending?.let { scheduler.cancel(it) }
        pending = null
        val trimmed = text.trim()
        if (trimmed.codePointCount(0, trimmed.length) < MIN_CHARS) {
            show(emptyList())
            return
        }
        val gen = generation
        val r = Runnable { request(gen, trimmed) }
        pending = r
        scheduler.postDelayed(r, DEBOUNCE_MILLIS)
    }

    private fun request(gen: Int, text: String) {
        pending = null
        if (closed || gen != generation) return
        val c = client() ?: return
        val s = screen()?.takeIf { it.isNotEmpty() } ?: return
        try {
            c.similar(s, text) { answer ->
                if (closed || gen != generation) return@similar
                show(if (answer is PinsAnswer.Ok) answer.value.take(MAX_ITEMS) else emptyList())
            }
        } catch (_: Throwable) {
            show(emptyList())
        }
    }

    private fun show(list: List<SimilarEntry>) {
        if (list == items) return
        items = list
        listener(list)
    }

    /** The sheet went: nothing more is asked or shown. */
    fun close() {
        closed = true
        generation++
        pending?.let { scheduler.cancel(it) }
        pending = null
    }

    companion object {
        const val MIN_CHARS: Int = 12
        const val DEBOUNCE_MILLIS: Long = 400
        const val MAX_ITEMS: Int = 3
    }
}

/** The comment sheet's "Similar on this screen": up to 3 items, each with its upvote button. */
@SuppressLint("ViewConstructor")
internal class SimilarSection(context: Context, private val theme: PintivTheme, private val onUpvote: (SimilarEntry) -> Unit) : LinearLayout(context) {
    private val list = LinearLayout(context).apply { orientation = VERTICAL }
    private var busy = false

    init {
        orientation = VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(8))
        background = rounded(theme.surfaceContainer, dpF(16f))
        addView(TextView(context).apply {
            setText(R.string.pintiv_similar_title)
            style(Type.LABEL_LARGE, theme.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        addView(TextView(context).apply {
            setText(R.string.pintiv_similar_subtitle)
            style(Type.BODY_SMALL, theme.onSurfaceVariant)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(8) })
        addView(list)
        visibility = GONE
    }

    fun bind(items: List<SimilarEntry>, statuses: List<PinStatus>) {
        list.removeAllViews()
        visibility = if (items.isEmpty()) GONE else VISIBLE
        for (item in items) list.addView(row(item, statuses), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
    }

    private fun row(item: SimilarEntry, statuses: List<PinStatus>): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(12), dp(12))
            background = rounded(theme.surface, dpF(12f))
        }
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        texts.addView(TextView(context).apply {
            text = item.preview
            style(Type.BODY_MEDIUM, theme.onSurface)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        statuses.firstOrNull { it.id == item.statusId }?.name?.let { name ->
            texts.addView(TextView(context).apply {
                text = name
                style(Type.BODY_SMALL, theme.onSurfaceVariant)
            })
        }
        row.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })
        val count = item.upvotes
        val button = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(52)
            val stroke = if (item.upvoted) theme.primary else theme.outlineVariant
            background = ripple(rounded(if (item.upvoted) theme.primaryContainer else theme.surface, dpF(12f), stroke, dp(1)), rounded(0xFF000000.toInt(), dpF(12f)), SheetTheme.ripple(theme))
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.pintiv_similar_upvote, count)
            setOnClickListener {
                safely("similar upvote") {
                    if (busy || item.upvoted) return@safely
                    busy = true
                    Haptics.similarUpvoted(this)
                    onUpvote(item)
                }
            }
        }
        val centered = { LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL } }
        button.addView(ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.TRIANGLE_UP, 10f, theme.primary))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, centered())
        button.addView(TextView(context).apply {
            text = count.toString()
            style(Type.LABEL_LARGE, theme.onSurface)
            gravity = Gravity.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, centered())
        row.addView(button, LayoutParams(dp(52), dp(56)))
        return row
    }

    /** The [index]th item's upvote button's center on screen (debug API), or null. */
    fun upvoteCenterOnScreen(index: Int): IntArray? {
        val row = list.getChildAt(index) as? LinearLayout ?: return null
        val b = row.getChildAt(row.childCount - 1) ?: return null
        if (!b.isShown || b.width == 0) return null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + b.width / 2, loc[1] + b.height / 2)
    }

    /** An upvote failed: the buttons work again (quietly). */
    fun unlock() {
        busy = false
    }
}

/** The rules of drag to scroll and of upvoting a similar item. Pure, for the JVM tests. */
internal object GestureRules {
    /**
     * Drag to scroll: only in pin mode before a pin drops, with the drawing tools closed and nothing drawn (leaving
     * would drop the drawings), and no thread or filters open.
     */
    fun dragLeavesToScroll(stage: Stage, hasPin: Boolean, toolboxOpen: Boolean, hasMarks: Boolean, panelOpen: Boolean): Boolean =
        stage == Stage.PLACING && !hasPin && !toolboxOpen && !hasMarks && !panelOpen

    /** A similar item may be upvoted from the comment sheet only, with no send or other upvote under way. */
    fun canUpvote(stage: Stage, send: SendState, upvoting: Boolean): Boolean =
        stage == Stage.COMPOSING && !upvoting && send != SendState.SENDING && send != SendState.STILL_SENDING && send != SendState.SENT

    /** An upvote's answer closes the flow only if it's still on the comment sheet with no send under way or done. */
    fun upvoteAnswerCloses(ok: Boolean, stage: Stage, send: SendState): Boolean =
        ok && stage == Stage.COMPOSING && send != SendState.SENDING && send != SendState.STILL_SENDING && send != SendState.SENT
}
