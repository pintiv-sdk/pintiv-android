package dev.pintiv.feedback.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView


/** The look of "Discard your comment?", as the approved design draws it (dp and sp; colors light and dark). */
internal object DiscardPromptLook {
    const val CARD_WIDTH = 300
    const val CARD_CORNER = 20f
    const val PAD_TOP = 24
    const val PAD_SIDE = 20
    const val PAD_BOTTOM = 16
    const val TITLE_SP = 17f
    const val QUOTE_SP = 14f
    const val BUTTON_SP = 16f
    const val QUOTE_GAP = 6
    const val BUTTONS_GAP = 20
    const val BUTTON_GAP = 8
    const val BUTTON_HEIGHT = 48
    const val BUTTON_CORNER = 14f
    const val QUOTE_LINES = 2

    /** How far below the screen's middle the card's middle sits. */
    const val CENTER_OFFSET = 40

    /** The least room kept around the card: 24 at each side, 8 above and below. */
    const val SIDE_ROOM = 24
    const val EDGE_ROOM = 8

    const val DIM_LIGHT: Int = 0x52040838
    const val DIM_DARK: Int = 0x7A000000
    const val CARD_LIGHT: Int = 0xFFFFFFFF.toInt()
    const val CARD_DARK: Int = 0xFF1C1C1E.toInt()
    const val TITLE_LIGHT: Int = 0xFF040838.toInt()
    const val TITLE_DARK: Int = 0xFFFFFFFF.toInt()
    const val QUOTE_LIGHT: Int = 0xFF5B5F73.toInt()
    const val QUOTE_DARK: Int = 0xFF9EA1AD.toInt()
    const val DISCARD_FILL_LIGHT: Int = 0xFFF4F5F9.toInt()
    const val DISCARD_FILL_DARK: Int = 0xFF2C2C2E.toInt()
    const val DISCARD_TEXT: Int = 0xFFE5353D.toInt()

    /** The card's width (px) in a window [windowWidth] px wide: [CARD_WIDTH], less when the window is narrower. */
    fun cardWidth(windowWidth: Int, density: Float): Int =
        minOf(Math.round(CARD_WIDTH * density), windowWidth - 2 * Math.round(SIDE_ROOM * density)).coerceAtLeast(0)

    /**
     * The card's top (px): its middle [CENTER_OFFSET] below the middle of the safe area (between [safeTop] and
     * [safeBottom], px from the window's edges), kept [EDGE_ROOM] inside it. [cardHeight] is capped at the area (the
     * card's content scrolls past that).
     */
    fun cardTop(windowHeight: Int, safeTop: Int, safeBottom: Int, cardHeight: Int, density: Float): Int {
        val room = Math.round(EDGE_ROOM * density)
        val middle = safeTop + (windowHeight - safeTop - safeBottom) / 2
        val wanted = middle + Math.round(CENTER_OFFSET * density) - cardHeight / 2
        val min = safeTop + room
        val max = windowHeight - safeBottom - room - cardHeight
        return if (max < min) min else wanted.coerceIn(min, max)
    }

    /** The card's height cap (px): the safe area's height less [EDGE_ROOM] above and below. */
    fun maxCardHeight(windowHeight: Int, safeTop: Int, safeBottom: Int, density: Float): Int =
        (windowHeight - safeTop - safeBottom - 2 * Math.round(EDGE_ROOM * density)).coerceAtLeast(0)

    /** The comment as quoted: trimmed, or null when there's no text (only images or a drawing). */
    fun quoted(comment: String): String? = comment.trim().takeIf { it.isNotEmpty() }
}

/**
 * "Discard your comment?" after the comment sheet is swiped down (or Back) with something in the comment: the screen
 * dimmed, a card with the title, the comment quoted on 2 lines at most, Keep it (filled) and Discard (red on a tonal
 * button), both 48 dp tall. Nothing else on the screen takes a touch until it's answered (a tap on the dim does
 * nothing); Back keeps the comment. TalkBack reads it as a pane with its title and quote, and focus starts on Keep it.
 * Taller than the window (the largest font sizes), the card's content scrolls.
 */
internal class DiscardCommentPrompt(
    context: Context,
    dark: Boolean,
    keepFill: Int,
    keepText: Int,
    comment: String,
    private val onKeep: () -> Unit,
    private val onDiscard: () -> Unit,
) : FrameLayout(context) {
    /** The card: it takes the touches on it (none falls to the dim) without being a button for TalkBack. */
    val card = object : FrameLayout(context) {
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = true
    }
    private val scroll = ScrollView(context)
    val title = TextView(context)
    val quote = TextView(context)
    val keep = TextView(context)
    val discard = TextView(context)
    private var safeTop = 0
    private var safeBottom = 0
    private var safeLeft = 0
    private var safeRight = 0
    private var answered = false

    init {
        val look = DiscardPromptLook
        setBackgroundColor(if (dark) look.DIM_DARK else look.DIM_LIGHT)
        // The dim takes every touch: nothing under it responds until the question is answered.
        isClickable = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        translationZ = dpF(32f)

        card.background = rounded(if (dark) look.CARD_DARK else look.CARD_LIGHT, dpF(look.CARD_CORNER))
        card.elevation = dpF(8f)
        val titleText = context.getString(R.string.pintiv_discard_comment_title)
        val quoted = look.quoted(comment)?.let { context.getString(R.string.pintiv_discard_comment_quote, it) }
        if (android.os.Build.VERSION.SDK_INT >= 28) card.accessibilityPaneTitle = titleText

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(look.PAD_SIDE), dp(look.PAD_TOP), dp(look.PAD_SIDE), dp(look.PAD_BOTTOM))
        }
        title.apply {
            text = titleText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, look.TITLE_SP)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (dark) look.TITLE_DARK else look.TITLE_LIGHT)
            gravity = Gravity.CENTER_HORIZONTAL
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
        column.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        quote.apply {
            text = quoted
            setTextSize(TypedValue.COMPLEX_UNIT_SP, look.QUOTE_SP)
            setTextColor(if (dark) look.QUOTE_DARK else look.QUOTE_LIGHT)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = look.QUOTE_LINES
            ellipsize = TextUtils.TruncateAt.END
            visibility = if (quoted == null) GONE else VISIBLE
        }
        column.addView(quote, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(look.QUOTE_GAP) })
        button(keep, R.string.pintiv_discard_comment_keep, keepFill, keepText, R.string.pintiv_discard_comment_keep_hint) { answer(true) }
        button(discard, R.string.pintiv_discard, if (dark) look.DISCARD_FILL_DARK else look.DISCARD_FILL_LIGHT, look.DISCARD_TEXT,
            R.string.pintiv_discard_comment_discard_hint) { answer(false) }
        column.addView(keep, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(look.BUTTONS_GAP) })
        column.addView(discard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(look.BUTTON_GAP) })
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(card, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        // Back is handled by the overlay (it keeps the comment); the prompt only needs focus for TalkBack.
        isFocusableInTouchMode = false
    }

    private fun button(v: TextView, label: Int, fill: Int, textColor: Int, hint: Int, onClick: () -> Unit) {
        val look = DiscardPromptLook
        v.setText(label)
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, look.BUTTON_SP)
        v.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        v.setTextColor(textColor)
        v.gravity = Gravity.CENTER
        v.minHeight = dp(look.BUTTON_HEIGHT)
        v.setPadding(dp(12), dp(10), dp(12), dp(10))
        val shape = rounded(fill, dpF(look.BUTTON_CORNER))
        v.background = RippleDrawable(ColorStateList.valueOf(Color.argb(40, Color.red(textColor), Color.green(textColor), Color.blue(textColor))), shape, null)
        v.isClickable = true
        v.isFocusable = true
        v.setOnClickListener { safely("discard prompt answer") { onClick() } }
        val actionLabel = context.getString(hint)
        v.accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, actionLabel))
            }
        }
    }

    /** Answers once: Keep it (or Back) keeps the comment, Discard drops it. */
    fun answer(keepIt: Boolean) {
        if (answered) return
        answered = true
        if (keepIt) onKeep() else onDiscard()
    }

    /** The window's safe insets (px), which the card stays inside. */
    fun setSafe(top: Int, bottom: Int, left: Int = 0, right: Int = 0) {
        if (safeTop == top && safeBottom == bottom && safeLeft == left && safeRight == right) return
        safeTop = top
        safeBottom = bottom
        safeLeft = left
        safeRight = right
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val density = resources.displayMetrics.density
        val cardW = DiscardPromptLook.cardWidth(w - safeLeft - safeRight, density)
        val maxH = DiscardPromptLook.maxCardHeight(h, safeTop, safeBottom, density)
        card.measure(MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        val cw = card.measuredWidth
        val ch = card.measuredHeight
        val x = safeLeft + (w - safeLeft - safeRight - cw) / 2
        val y = DiscardPromptLook.cardTop(h, safeTop, safeBottom, ch, resources.displayMetrics.density)
        card.layout(x, y, x + cw, y + ch)
    }

    /** TalkBack: the question is announced, and focus starts on Keep it. */
    fun announce() {
        try {
            card.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            keep.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            keep.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
        } catch (_: Throwable) {
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean = safelyOr("discard prompt key", false) { super.dispatchKeyEvent(event) }
}
