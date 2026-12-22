package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import kotlin.math.abs

/**
 * Screenshot review, full screen: the screenshot with the app's own masks as solid boxes ("Hidden by
 * the app") and the person's ("Hidden by you · tap to undo"). Dragging across the image hides an area; tapping one of
 * the person's boxes shows it again. Done keeps the changes, the close button drops them, "Remove screenshot" drops
 * the screenshot from the draft.
 */
@SuppressLint("ViewConstructor")
internal class ReviewView(
    context: Context,
    private val theme: PintivTheme,
    bitmap: Bitmap,
    appMasks: List<NormalizedRect>,
    customerMasks: List<NormalizedRect>,
    pin: NormalizedPoint?,
    private val callbacks: Callbacks,
) : LinearLayout(context) {
    interface Callbacks {
        fun onDone(masks: List<NormalizedRect>)
        fun onDiscard()

        /** The boxes changed (kept on the session, so a recreation keeps them). */
        fun onMasksChanged(masks: List<NormalizedRect>)
        fun onAreaHidden()
        fun onRemoveScreenshot()
    }

    val image: ReviewImageView = ReviewImageView(context, theme, bitmap, appMasks, customerMasks, pin) { added ->
        callbacks.onMasksChanged(image.customerMasks())
        if (added) callbacks.onAreaHidden()
        announce(if (added) dev.pintiv.feedback.ui.R.string.pintiv_area_hidden else dev.pintiv.feedback.ui.R.string.pintiv_area_shown)
    }
    private val caption = TextView(context)
    private val topBar = LinearLayout(context)
    private var safe = SafeInsets.ZERO

    init {
        orientation = VERTICAL
        setBackgroundColor(theme.surface)
        isClickable = true
        buildTopBar()
        val imageFrame = FrameLayout(context).apply { setPadding(dp(24), dp(16), dp(24), dp(16)) }
        imageFrame.addView(image, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(imageFrame, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        caption.apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_review_caption)
            style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(caption, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(24); rightMargin = dp(24); bottomMargin = dp(8)
        })
        val actions = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
        val hide = PintivButton(context, theme, ButtonKind.TONAL, dev.pintiv.feedback.ui.R.string.pintiv_hide_area)
        hide.setOnClickListener { safely("hide area") { onHideArea() } }
        val remove = PintivButton(context, theme, ButtonKind.TEXT, dev.pintiv.feedback.ui.R.string.pintiv_remove_screenshot)
        remove.setOnClickListener { safely("remove screenshot") { callbacks.onRemoveScreenshot() } }
        actions.addView(hide, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(24) })
        actions.addView(remove, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16) })
    }

    private fun buildTopBar() {
        topBar.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(4), 0, dp(12), 0)
        }
        val close = ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.CLOSE, 14f, theme.onSurface))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_review_close_description)
            background = ripple(null, null, SheetTheme.ripple(theme))
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("review close") { callbacks.onDiscard() } }
        }
        topBar.addView(close, LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
        val title = TextView(context).apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_review_title)
            style(Type.TITLE_LARGE, theme.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
        topBar.addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val done = PintivButton(context, theme, ButtonKind.TEXT, dev.pintiv.feedback.ui.R.string.pintiv_done)
        done.setOnClickListener { safely("review done") { callbacks.onDone(image.customerMasks()) } }
        topBar.addView(done, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun setSafe(insets: SafeInsets) {
        safe = insets
        setPadding(insets.left, insets.top, insets.right, insets.bottom)
    }

    /**
     * "Hide an area": with TalkBack (no dragging), a box over the middle third of the image, which can be tapped to
     * undo; otherwise the caption explains the drag.
     */
    private fun onHideArea() {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        if (am?.isTouchExplorationEnabled == true) {
            image.addMask(NormalizedRect(0.1f, 0.4f, 0.9f, 0.6f))
        } else {
            caption.setText(dev.pintiv.feedback.ui.R.string.pintiv_review_drag_hint)
        }
    }

    private fun announce(res: Int) {
        @Suppress("DEPRECATION")
        announceForAccessibility(context.getString(res))
    }
}

/** The review's image: the screenshot fit in the view, the masks, the pin, and the drag that hides an area. */
@SuppressLint("ViewConstructor")
internal class ReviewImageView(
    context: Context,
    theme: PintivTheme,
    private var bitmap: Bitmap?,
    private val appMasks: List<NormalizedRect>,
    initial: List<NormalizedRect>,
    private val pin: NormalizedPoint?,
    private val onChanged: (added: Boolean) -> Unit,
) : View(context) {
    private val masks = ArrayList(initial)
    private val m = Matrix()
    private val imageBox = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val maskFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF121214.toInt() }
    private val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SheetTheme.pinColor(theme)
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(2f)
        pathEffect = DashPathEffect(floatArrayOf(context.dpF(6f), context.dpF(4f)), 0f)
    }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.outlineVariant; style = Paint.Style.STROKE; strokeWidth = context.dpF(1f)
    }
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.04f
    }
    private val pinDrawing = PinDrawing(context, SheetTheme.pinColor(theme), sizeDp = 26f)
    private val clip = Path()
    private val r = RectF()
    private val radius = dpF(12f)
    private val hiddenByApp = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_hidden_by_app)
    private val hiddenByYou = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_hidden_by_you)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var draft: NormalizedRect? = null

    init {
        // Not clickable for TalkBack (a double-tap would do nothing): its actions show hidden areas again.
        isClickable = false
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        updateDescription()
    }

    fun customerMasks(): List<NormalizedRect> = ArrayList(masks)

    fun release() {
        bitmap = null
        invalidate()
    }

    fun addMask(rect: NormalizedRect) {
        if (masks.size >= Draft.MAX_CUSTOMER_MASKS) return
        masks.add(rect)
        updateDescription()
        invalidate()
        onChanged(true)
    }

    private fun removeMask(rect: NormalizedRect) {
        if (!masks.remove(rect)) return
        updateDescription()
        invalidate()
        onChanged(false)
    }

    private fun updateDescription() {
        contentDescription = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_review_image_description, appMasks.size, masks.size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        safely("review layout") {
            super.onSizeChanged(w, h, oldw, oldh)
            layoutImage()
        }
    }

    private fun layoutImage() {
        val b = bitmap ?: return
        if (width <= 0 || height <= 0 || b.width <= 0 || b.height <= 0) return
        val s = minOf(width / b.width.toFloat(), height / b.height.toFloat())
        val dx = (width - b.width * s) / 2f
        val dy = (height - b.height * s) / 2f
        m.setScale(s, s)
        m.postTranslate(dx, dy)
        imageBox.set(dx, dy, dx + b.width * s, dy + b.height * s)
        clip.reset()
        clip.addRoundRect(imageBox, dpF(20f), dpF(20f), Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        safely("review draw") { drawContent(canvas) }
    }

    private fun drawContent(canvas: Canvas) {
        val b = bitmap
        if (b == null || b.isRecycled || imageBox.isEmpty) return
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawBitmap(b, m, paint)
        for (mk in appMasks) drawMask(canvas, mk, hiddenByApp, dashedBorder = false)
        pin?.let { pinDrawing.draw(canvas, imageBox.left + it.x.toFloat() * imageBox.width(), imageBox.top + it.y.toFloat() * imageBox.height(), 1f, 1f) }
        for (mk in masks) drawMask(canvas, mk, hiddenByYou, dashedBorder = true)
        draft?.let { drawMask(canvas, it, null, dashedBorder = true) }
        canvas.restore()
        val half = border.strokeWidth / 2f
        r.set(imageBox.left + half, imageBox.top + half, imageBox.right - half, imageBox.bottom - half)
        canvas.drawRoundRect(r, dpF(20f), dpF(20f), border)
    }

    private fun drawMask(canvas: Canvas, mk: NormalizedRect, text: String?, dashedBorder: Boolean) {
        toView(mk, r)
        val rad = minOf(radius, r.width() / 2f, r.height() / 2f)
        canvas.drawRoundRect(r, rad, rad, maskFill)
        if (dashedBorder) canvas.drawRoundRect(r, rad, rad, dashed)
        if (text != null && r.height() > label.textSize * 1.6f && label.measureText(text) < r.width() - dpF(8f)) {
            canvas.drawText(text, r.centerX(), r.centerY() - (label.descent() + label.ascent()) / 2f, label)
        }
    }

    private fun toView(mk: NormalizedRect, out: RectF) {
        out.set(
            imageBox.left + mk.left * imageBox.width(),
            imageBox.top + mk.top * imageBox.height(),
            imageBox.left + mk.right * imageBox.width(),
            imageBox.top + mk.bottom * imageBox.height(),
        )
    }

    private fun nx(x: Float): Float = (x - imageBox.left) / imageBox.width()
    private fun ny(y: Float): Float = (y - imageBox.top) / imageBox.height()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        try {
            handle(e)
        } catch (t: Throwable) {
            failed("review touch", t)
        }
        return true
    }

    private fun handle(e: MotionEvent) {
        if (imageBox.isEmpty) return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; dragging = false; draft = null
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) dragging = true
                if (dragging) {
                    draft = NormalizedRect.between(nx(downX), ny(downY), nx(e.x), ny(e.y))
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                val d = draft
                draft = null
                if (dragging) {
                    // A box at least 12 dp each way: a slip of the finger hides nothing.
                    if (d != null && d.width * imageBox.width() >= dpF(12f) && d.height * imageBox.height() >= dpF(12f)) addMask(d)
                    invalidate()
                } else {
                    val x = nx(e.x)
                    val y = ny(e.y)
                    masks.lastOrNull { it.contains(x, y) }?.let { removeMask(it) }
                }
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                draft = null
                dragging = false
                invalidate()
            }
        }
    }

    // ---- Accessibility: the person's boxes as actions, to undo without dragging ----

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("review accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            masks.forEachIndexed { i, _ ->
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        ACTION_BASE + i,
                        context.getString(dev.pintiv.feedback.ui.R.string.pintiv_show_hidden_area, i + 1),
                    ),
                )
            }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = safelyOr("review accessibility action", false) {
        // TalkBack's double-tap is consumed here: without it, the framework would simulate a tap at the center,
        // which would show a box hidden there again.
        if (action == AccessibilityNodeInfo.ACTION_CLICK) return@safelyOr true
        val i = action - ACTION_BASE
        if (i in masks.indices) {
            removeMask(masks[i])
            return@safelyOr true
        }
        super.performAccessibilityAction(action, arguments)
    }

    private companion object {
        /** Custom action IDs for "show again", one per box (framework IDs are far below). */
        const val ACTION_BASE = 0x7f0f0000
    }
}
