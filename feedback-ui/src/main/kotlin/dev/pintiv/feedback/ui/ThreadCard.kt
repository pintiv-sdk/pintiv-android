package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

/**
 * A round avatar with pintiv's mark (the design's rule): you, and your pins, white on brand blue (also when your initial is
 * known); testers in threads, #7A7F9C on #E8EAF2. Display only.
 */
internal class MarkAvatarDrawable(
    context: Context,
    private val fg: Int,
    private val bg: Int,
    sizeDp: Float,
    /** A ring inside the circle's edge in this color (a pin over the app's screen: its edge color), or none. */
    edge: Int? = null,
) : Drawable() {
    private val size = context.dp(Math.round(sizeDp))
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fg }
    private val ring: Paint? = edge?.let { c ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = c; style = Paint.Style.STROKE; strokeWidth = context.dpF(2f) }
    }
    private val glyph = PinGlyph.path()
    private val drawn = Path()
    private val m = Matrix()

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun draw(canvas: Canvas) {
        safely("pin avatar draw") {
            val b = bounds
            val d = minOf(b.width(), b.height()).toFloat()
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            canvas.drawCircle(cx, cy, d / 2f, circle)
            ring?.let { canvas.drawCircle(cx, cy, d / 2f - it.strokeWidth / 2f, it) }
            // The mark at 58% of the circle's height, centred.
            val h = d * 0.58f
            val s = h / PinGlyph.HEIGHT
            m.setScale(s, s)
            m.postTranslate(cx - PinGlyph.WIDTH * s / 2f, cy - h / 2f)
            glyph.transform(m, drawn)
            canvas.drawPath(drawn, mark)
        }
    }

    override fun setAlpha(alpha: Int) {
        circle.alpha = alpha
        mark.alpha = alpha
        ring?.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        mark.colorFilter = colorFilter
    }

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        const val TESTER_FG: Int = 0xFF7A7F9C.toInt()
        const val TESTER_BG: Int = 0xFFE8EAF2.toInt()

        fun you(context: Context, theme: PintivTheme, sizeDp: Float): MarkAvatarDrawable {
            val fill = SheetTheme.pinColor(theme)
            // White on pintiv's blue (the design's rule); on a Branding accent, white or near-black, whichever reads better.
            return MarkAvatarDrawable(context, BrandingEnvironment.onFill(fill, Color.WHITE), fill, sizeDp)
        }
        /**
         * Your pin over the app's screen, in [fill]: pintiv's mark and a ring in the pin's edge color (white, or dark
         * ink on a light [fill]), so it shows on any screen. [ring] false: the caller draws the ring around it.
         */
        fun onScreen(context: Context, fill: Int, sizeDp: Float, ring: Boolean = true): MarkAvatarDrawable {
            val edge = BrandColors.pinEdge(fill)
            return MarkAvatarDrawable(context, edge, fill, sizeDp, if (ring) edge else null)
        }
        fun tester(context: Context, sizeDp: Float) = MarkAvatarDrawable(context, TESTER_FG, TESTER_BG, sizeDp)
    }
}

/**
 * You, in a thread (its header and the avatar beside "You"): your initial ([PinMarkerView.YOUR_PIN_MARK]) as your pin
 * shows it, in the pin's edge color on the pin's color; ringed in [ring] when the pin's color barely shows on the card
 * (a white or very light accent on the white card, a very dark one on the dark card). Display only.
 */
internal class YouAvatarDrawable(
    context: Context,
    fill: Int,
    letter: Int,
    private val ring: Int?,
    sizeDp: Float,
) : Drawable() {
    private val size = context.dp(Math.round(sizeDp))
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(BrandColors.FILL_EDGE_DP)
        color = ring ?: fill
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = letter
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun draw(canvas: Canvas) {
        safely("your avatar draw") {
            val b = bounds
            val d = minOf(b.width(), b.height()).toFloat()
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            canvas.drawCircle(cx, cy, d / 2f, circle)
            if (ring != null) canvas.drawCircle(cx, cy, d / 2f - edge.strokeWidth / 2f, edge)
            // The letter at half the circle's height, as the pin's.
            text.textSize = d * 0.5f
            canvas.drawText(PinMarkerView.YOUR_PIN_MARK, cx, cy - (text.descent() + text.ascent()) / 2f, text)
        }
    }

    override fun setAlpha(alpha: Int) {
        circle.alpha = alpha
        edge.alpha = alpha
        text.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        text.colorFilter = colorFilter
    }

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** Yours on [theme]'s card: the pin's color (the dark mode's accent on the dark card), as your pin. */
        fun of(context: Context, theme: PintivTheme, sizeDp: Float): YouAvatarDrawable {
            val fill = SheetTheme.pinColor(theme)
            return YouAvatarDrawable(context, fill, BrandColors.pinEdge(fill), BrandColors.fillEdge(fill, theme.surface), sizeDp)
        }
    }
}

/**
 * A pin's thread (Material): the header (back, the pin's number or your initial, the type, the status,
 * close); the feedback and its replies, each with its avatar, author and age, and its text and reactions starting under
 * the author's name; each message's reactions as chips once given (yours outlined in brand, any emoji, 👍 too) and ☺
 * (or a long press on the message) with pintiv's five and + for every emoji (the full picker); the feedback's upvote box
 * at the right of the comment (the only way to upvote); Reply at the bottom, in the dock's style.
 * Never a screenshot, never a name.
 */
@SuppressLint("ViewConstructor")
internal class PinThreadCard(
    context: Context,
    private val theme: PintivTheme,
    private val pin: PinItem,
    private val statuses: List<PinStatus>,
    private val actions: Actions,
) : LinearLayout(context) {
    class Actions(
        val reply: (String, (PinReply?) -> Unit) -> Unit,
        val close: () -> Unit,
        /**
         * A reaction added or taken back (👍 too, never the upvote): the message ([MessageReactions.FEEDBACK] or
         * a reply's ID), the emoji, on, where it was picked, and done with the message's reactions now (null: refused,
         * put back).
         */
        val react: (String, String, Boolean, String?, (List<ReviewReactionUi>?) -> Unit) -> Unit = { _, _, _, _, done -> done(null) },
        /** A message's + : the full emoji picker opens for it. */
        val openPicker: (String) -> Unit = {},
        /** Back: the card closes, pin mode stays on the pins. */
        val back: () -> Unit = close,
        /** One of your images' bytes, from its link (null: it shows nothing). */
        val image: (String, (ByteArray?) -> Unit) -> Unit = { _, done -> done(null) },
        /**
         * The ⋮ on your own feedback (reply ID null) or on one of your replies was tapped: the menu opens under the
         * given view.
         */
        val more: (View, String?) -> Unit = { _, _ -> },
        /** The upvote box: on or off, then done with the upvotes now (null: refused, put back). */
        val upvote: (Boolean, (UpvoteState?) -> Unit) -> Unit = { _, done -> done(null) },
        /**
         * Save in the comment's editor, with the new text: the layer sends it, then answers with [editSaved] or
         * [editRefused].
         */
        val save: (String) -> Unit = {},
    )

    /** The card itself (the pointer toward the pin is drawn above or below it). */
    private val cardBox = LinearLayout(context)
    private val scroll = ScrollView(context)
    private val body = LinearLayout(context)
    private val typeTitle = TextView(context)
    private val chip = TextView(context)
    private val backButton = ImageView(context)
    private val closeButton = ImageView(context)
    private val moreButton = ImageView(context)

    /** "Couldn't archive. Try again." or "Couldn't delete. Try again.", under the comment. */
    private val actionFailure = TextView(context)

    /** Editing your comment: the field in its place, Cancel and Save under it, and its failure line. */
    private val editBox = LinearLayout(context)
    private val editField = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    private val editCancel = TextView(context)
    private val editSave = TextView(context)
    private val editFailure = TextView(context)
    private val edit = CommentEdit()

    /** What decides Edit, from the thread: the server's `editable`, the status, and who replied. */
    private var serverEditable: Boolean? = null
    private var statusNow: String? = pin.statusId
    private var threadMine = pin.mine
    private var replyAuthorsNow: List<ThreadAuthor> = emptyList()

    /** The reply field at the bottom (it goes while the comment is edited). */
    private var inputBar: View? = null

    /** Your replies' ⋮ and failure lines, by reply ID (the replies shown now). */
    private val replyMores = LinkedHashMap<String, View>()
    private val replyFailures = HashMap<String, TextView>()
    /** In the order shown (oldest first): the debug API's "the nth reply" reads it. */
    private val replyBoxes = LinkedHashMap<String, View>()
    private val badge = TextView(context)
    private val commentAuthor = TextView(context)

    /**
     * The comment's author, then each reply's: the name shown and, for someone the app identified, their initial (debug
     * API). Declared before `init`, which binds the comment's author.
     */
    // Who wrote the comment, and each reply shown by its ID, as (name, initial when identified): debug API and tests.
    private var commentAuthorShown: Pair<String, String?>? = null
    private val replyAuthorsShown = LinkedHashMap<String, Pair<String, String?>>()
    private val commentAge = TextView(context)
    private val commentAvatar = ImageView(context)
    private val comment = TextView(context)
    private val commentImages = LinearLayout(context)
    private val replies = LinearLayout(context)
    private val status = TextView(context)
    private val field = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    private val send = RoundSendButton(context, theme)
    private val failure = TextView(context)
    /** Every message's reactions: the feedback's ([MessageReactions.FEEDBACK]; 👍 among them) and each reply's. */
    private val reactions = MessageReactions { key, emoji, on, from, done -> actions.react(key, emoji, on, from, done) }

    /** The feedback's upvotes, apart from its 👍: the box at the right of the comment. */
    private val upvote = UpvoteBoxState(pin.upvotes, pin.upvoted) { on, done -> actions.upvote(on, done) }
    private val upvoteBox = LinearLayout(context)
    private val upvoteArrow = ImageView(context)
    private val upvoteCount = TextView(context)
    private var sending = false

    /** Each message's reactions row, its add-reaction buttons and its choices, by its key (the feedback's first). */
    private val messageViews = LinkedHashMap<String, MessageReactionViews>()

    /**
     * A message's reactions: [row] (the chips, then [rowAdd]) under the text once one is given; with none, [lineEnd] at
     * the right of the text's first line instead.
     */
    private class MessageReactionViews(val row: WrapRow, val lineEnd: View, val rowAdd: View, val choices: LinearLayout) {
        /** The chips shown, by the five's key or the emoji itself. */
        val chips = LinkedHashMap<String, TextView>()

        /** The add-reaction button that shows now. */
        val add: View get() = if (row.visibility == View.VISIBLE) rowAdd else lineEnd
    }

    /** The message whose choices are open, and how they opened (`picker` from ☺, `long_press`). */
    private val choices = MessageReactions.Choices()
    private val choicesFor: String? get() = choices.openFor

    var pointerX: Float = 0f
        set(value) {
            field = value
            invalidate()
        }
    var pointerUp: Boolean = true
        set(value) {
            field = value
            setPadding(0, if (value) dp(8) else 0, 0, if (value) 0 else dp(8))
            invalidate()
        }
    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }
    private val pointerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.surface }
    private val pointerPath = Path()

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        clipChildren = false
        isClickable = true // the card takes its own taps: none drop a pin under it
        if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_thread_description)
        setPadding(0, dp(8), 0, 0)
        val card = cardBox.apply {
            orientation = VERTICAL
            background = rounded(theme.surface, dpF(16f))
        }
        // The shadow is this view's own, in the card's rounded shape: drawn by the layer it sits on, it follows the
        // rounded card on every side (the card's own shadow was cut square at this view's edges).
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) = safely("thread card outline") {
                val c = cardBox
                if (c.width <= 0 || c.height <= 0) {
                    outline.setEmpty()
                } else {
                    outline.setRoundRect(c.left, c.top, c.right, c.bottom, dpF(16f))
                    outline.alpha = SHADOW_ALPHA
                }
            }
        }
        card.addView(buildHeader(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(View(context).apply { setBackgroundColor(theme.outlineVariant) }, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
        body.apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        body.addView(buildComment(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        replies.orientation = VERTICAL
        body.addView(replies, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        status.apply {
            style(Type.BODY_SMALL, theme.onSurfaceVariant)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            // Nothing shows while the thread loads (it opens from what the pin has); only a second failed load shows
            // its line. Screen readers still hear "Loading…" ([speakLoadingSoon]).
            visibility = GONE
        }
        body.addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(body)
        card.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        card.addView(buildInput().also { inputBar = it }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        // Complete from the first frame: its age and its reactions from the pins list, and its text, or a cut
        // preview ending on a whole word and an ellipsis until the full text takes its place.
        bindTop(if (pin.mine) ThreadAuthor.YOU else ThreadAuthor.TESTER, pin.byline, pin.createdAtMillis, pin.statusId)
        comment.text = ThreadOpening.firstText(pin.preview)
        if (pin.reactions.isNotEmpty()) reactions[MessageReactions.FEEDBACK] = pin.reactions
        reactions.onChange = { safely("reactions") { renderReactions() } }
        upvote.onChange = { safely("upvote") { renderUpvote() } }
        renderReactions()
        renderUpvote()
    }

    // ---- Building ----

    private fun iconButton(v: ImageView, d: Drawable, desc: Int, onClick: () -> Unit) {
        v.setImageDrawable(d)
        v.scaleType = ImageView.ScaleType.CENTER
        v.isClickable = true
        v.isFocusable = true
        v.contentDescription = context.getString(desc)
        v.background = ripple(null, android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(Color.BLACK)
        }, SheetTheme.ripple(theme))
        v.setOnClickListener { safely("thread header") { onClick() } }
    }

    private fun buildHeader(): View {
        val top = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            minimumHeight = dp(56)
        }
        iconButton(backButton, IconDrawable(context, Icon.CHEVRON, 7.4f, theme.onSurface).apply { isAutoMirrored = true }, R.string.pintiv_thread_back) { actions.back() }
        backButton.rotation = 180f
        top.addView(backButton, LayoutParams(dp(48), dp(48)))
        // The pin's number, or your initial for your own feedback (as your pin shows it).
        badge.apply {
            gravity = Gravity.CENTER
            style(Type.LABEL_MEDIUM, theme.primary)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        // Grows with the text (a scaled font, a long number) from a 24 dp circle.
        badge.minWidth = dp(24)
        badge.minHeight = dp(24)
        badge.setPadding(dp(4), 0, dp(4), 0)
        top.addView(badge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        typeTitle.apply {
            style(Type.LABEL_BUTTON, theme.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        chip.apply {
            style(Type.LABEL_MEDIUM, theme.onSurface)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            // One line always; it shortens (an ellipsis) only once the title is down to its first characters.
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = GONE
        }
        // The title and the status share the space between the badge and the buttons: the title shortens first, so
        // ⋮ and close always keep their 48 dp inside the card.
        top.addView(TitleChipRow(context, typeTitle, chip, dp(8)), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        // ⋮ on your own feedback only: Archive, then Delete.
        iconButton(moreButton, IconDrawable(context, Icon.MORE_VERT, 4f, theme.onSurfaceVariant), R.string.pintiv_thread_more) { actions.more(moreButton, null) }
        moreButton.visibility = if (OwnActions.items(pin.mine, reply = false).isEmpty()) GONE else VISIBLE
        top.addView(moreButton, LayoutParams(dp(48), dp(48)))
        iconButton(closeButton, IconDrawable(context, Icon.CLOSE, 12f, theme.onSurfaceVariant), R.string.pintiv_thread_close) { actions.close() }
        top.addView(closeButton, LayoutParams(dp(48), dp(48)))
        return top
    }

    /** The avatar, the author and the age on one row; [body] under it starts under the author's name. */
    private fun authorRow(avatar: ImageView, author: TextView, age: TextView, team: Boolean): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        avatar.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        row.addView(avatar, LayoutParams(dp(AVATAR_DP), dp(AVATAR_DP)).apply { marginEnd = dp(GAP_DP) })
        author.style(Type.LABEL_LARGE, theme.onSurface)
        // A name from the server (up to 40 characters) stays on one line, leaving room for the badge and the age.
        author.maxLines = 1
        author.ellipsize = android.text.TextUtils.TruncateAt.END
        author.maxWidth = dp(AUTHOR_MAX_DP)
        row.addView(author)
        if (team) {
            row.addView(TextView(context).apply {
                style(Type.LABEL_MEDIUM, theme.onPrimaryContainer)
                setText(R.string.pintiv_team_badge)
                maxLines = 1
                setPadding(dp(8), dp(1), dp(8), dp(1))
                background = rounded(theme.primaryContainer, dpF(10f))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        }
        age.style(Type.BODY_SMALL, theme.onSurfaceVariant)
        age.maxLines = 1
        row.addView(age, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        return row
    }

    private fun indented(): LayoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        marginStart = dp(ReactionRules.bodyIndentDp(AVATAR_DP, GAP_DP))
    }

    private fun buildComment(): View {
        // The comment's column, and the upvote box at its right (as on iOS and the web); the choices span both.
        val outer = LinearLayout(context).apply { orientation = VERTICAL }
        val top = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
        }
        val box = LinearLayout(context).apply { orientation = VERTICAL }
        top.addView(box, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        top.addView(buildUpvoteBox(), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        outer.addView(top, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        box.addView(authorRow(commentAvatar, commentAuthor, commentAge, team = false))
        comment.style(Type.BODY_LARGE, theme.onSurface)
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            // Lines broken one by one, without hyphens: a cut preview's lines are then the full text's first lines, so
            // the full text takes its place without re-wrapping what showed.
            // API 29 and later name the strategy with LineBreaker's constant (the same value as Layout's before it).
            comment.breakStrategy = if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
            } else {
                android.text.Layout.BREAK_STRATEGY_SIMPLE
            }
            comment.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
        }
        box.addView(comment, indented().apply { topMargin = dp(4) })
        box.addView(buildEditBox(), indented().apply { topMargin = dp(4) })
        commentImages.orientation = HORIZONTAL
        commentImages.visibility = GONE
        box.addView(commentImages, indented().apply { topMargin = dp(8) })
        actionFailure.apply {
            style(Type.BODY_SMALL, theme.onErrorContainer)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = GONE
        }
        // The reactions, under the text: chips once given, then the add-reaction button; with none, that button at the right
        // of the text's first line. Its choices under them.
        addReactionViews(box, MessageReactions.FEEDBACK, comment, afterRow = actionFailure, choicesIn = outer)
        // A long press on the comment opens its choices (as iOS's long press does).
        ReactionViews.longPress(comment, enabled = { loaded }) { openChoices(MessageReactions.FEEDBACK, MessageReactions.FROM_LONG_PRESS) }
        return outer
    }

    /**
     * The upvote: an up chevron over the count in a 44 × 48 dp box (the approved box of iOS, the web and the samples'
     * card). Yours is outlined in brand on its container; otherwise gray. Dimmed while its answer is on its way.
     */
    private fun buildUpvoteBox(): View {
        upvoteBox.apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = dp(44)
            minimumHeight = dp(48)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isClickable = true
            isFocusable = true
            tag = "pintiv.thread.upvote"
            setOnClickListener { safely("thread upvote") { toggleUpvote() } }
            // TalkBack says "button" (as iOS's box is one), then "Upvote, 12" or "Remove your upvote, 13".
            setAccessibilityDelegate(object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) = safely("thread upvote a11y") {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            })
        }
        upvoteArrow.apply {
            scaleType = ImageView.ScaleType.CENTER
            rotation = -90f
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        upvoteBox.addView(upvoteArrow, LayoutParams(dp(14), dp(14)))
        upvoteCount.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        upvoteBox.addView(upvoteCount, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        return upvoteBox
    }

    private fun renderUpvote() {
        val on = upvote.upvoted
        val count = upvote.upvotes.coerceAtLeast(0)
        upvoteCount.text = count.toString()
        // Readable in every state and theme (4.5:1 on its fill): on a dark card, yours is filled with the accent.
        val look = UpvoteLook(theme, on)
        upvoteCount.setTextColor(look.count)
        upvoteArrow.setImageDrawable(IconDrawable(context, Icon.CHEVRON, 6f, look.chevron))
        val shape = rounded(look.fill, dpF(10f), look.outline, Math.round(dpF(look.outlineDp)))
        upvoteBox.background = ripple(shape, rounded(Color.BLACK, dpF(10f)), SheetTheme.ripple(theme))
        upvoteBox.alpha = if (upvote.busy) 0.8f else 1f
        upvoteBox.isSelected = on
        upvoteBox.contentDescription = context.getString(if (on) R.string.pintiv_thread_upvote_remove else R.string.pintiv_thread_upvote, count)
    }

    /** The upvote box's tap: yours on or off at once; the answer sets it, a refusal puts it back. */
    private fun toggleUpvote() {
        acted()
        upvote.toggle()
    }



    /**
     * A message's reactions under its [text]: the chips row (ending with the add-reaction button), [afterRow] (the
     * feedback's failure line) and the choices (pintiv's five, then +), lined up with the text. With no reactions, the
     * add-reaction button sits at the right of the text's first line instead, and the row is gone.
     */
    private fun addReactionViews(box: LinearLayout, key: String, text: TextView, afterRow: View? = null, choicesIn: LinearLayout = box) {
        val row = WrapRow(context).apply {
            gapX = dp(8)
            gapY = dp(4)
            visibility = GONE
        }
        // The text and the line-end button side by side, where the text was.
        val at = box.indexOfChild(text)
        val textParams = text.layoutParams as? LayoutParams ?: indented()
        box.removeView(text)
        val line = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            clipChildren = false
        }
        line.addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val lineEnd = addReactionButton(key, "lineEnd")
        line.addView(lineEnd, LayoutParams(dp(ReactionRules.ADD_TARGET_DP), dp(ReactionRules.ADD_TARGET_DP)).apply {
            // Its pill centered on the text's first line.
            topMargin = Math.round((text.lineHeight - dp(ReactionRules.ADD_TARGET_DP)) / 2f)
            marginStart = dp(4)
        })
        box.addView(line, if (at >= 0) at else box.childCount, textParams)
        // In the chips' row: as tall as a chip (48 dp), so its pill lines up with theirs (the row measures its children
        // by their own minimum sizes).
        val add = addReactionButton(key, "row").apply { minimumHeight = dp(48) }
        box.addView(row, indented())
        if (afterRow != null) box.addView(afterRow, indented().apply { topMargin = dp(4) })
        val choices = ReactionViews.choices(
            context, theme,
            onPick = { emoji ->
                // Where they came from is read before they close (a long press's `long_press`).
                val from = choices.pick(key)
                renderChoices()
                toggle(key, emoji, from)
            },
            onMore = {
                closeChoices()
                if (loaded) actions.openPicker(key)
            },
        )
        // Not indented: the five and + need their 48 dp each, on a narrow card too.
        choicesIn.addView(choices, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        messageViews[key] = MessageReactionViews(row, lineEnd, add, choices)
    }

    /**
     * The add-reaction button: the outlined smiley in a small gray pill (as on iPhone and the web), never a colored
     * emoji, in a 40 dp touch target.
     */
    private fun addReactionButton(key: String, where: String): View = TouchBox(context).apply {
        minimumWidth = dp(ReactionRules.ADD_TARGET_DP)
        minimumHeight = dp(ReactionRules.ADD_TARGET_DP)
        addView(View(context).apply {
            background = rounded(theme.surfaceContainer, dpF(10f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isDuplicateParentStateEnabled = true
        }, android.widget.FrameLayout.LayoutParams(dp(ReactionRules.ADD_PILL_W_DP), dp(ReactionRules.ADD_PILL_H_DP), Gravity.CENTER))
        addView(ImageView(context).apply {
            setImageDrawable(SmileyDrawable(context, theme.onSurfaceVariant))
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, android.widget.FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.pintiv_reaction_add)
        background = ripple(null, rounded(Color.BLACK, dpF(10f)), SheetTheme.ripple(theme))
        tag = "pintiv.thread.addReaction.$where.$key"
        setOnClickListener { safely("reaction choices") { openChoices(key, MessageReactions.FROM_PICKER) } }
    }

    private fun buildInput(): View {
        val wrap = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(12))
        }
        // Reply, in the dock's style: a rounded field with the round Send inside.
        val pill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM
            background = rounded(theme.surfaceContainer, dpF(28f))
            setPadding(dp(16), dp(4), dp(4), dp(4))
        }
        field.apply {
            style(Type.BODY_LARGE, theme.onSurface)
            setHint(R.string.pintiv_thread_reply_hint)
            setHintTextColor(theme.onSurfaceVariant)
            background = null
            setPadding(0, dp(10), dp(8), dp(10))
            minHeight = dp(48)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            // The API takes at most 2,000 characters.
            filters = arrayOf(InputFilter.LengthFilter(MAX_REPLY))
            maxLines = 4
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = safely("reply text") { renderSend() }
            })
        }
        pill.addView(field, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        send.setOnClickListener { safely("reply") { sendReply() } }
        pill.addView(send, LayoutParams(dp(48), dp(48)))
        wrap.addView(pill, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        failure.apply {
            style(Type.BODY_SMALL, theme.onErrorContainer)
            setText(R.string.pintiv_reply_failed)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = GONE
        }
        wrap.addView(failure, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        renderSend()
        return wrap
    }

    fun cardWidth(rootWidth: Int): Int = minOf(dp(360), (rootWidth - dp(32)).coerceAtLeast(dp(200)))

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST))
        } catch (t: Throwable) {
            setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
            failed("thread card measure", t)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        try {
            super.onLayout(changed, l, t, r, b)
            // The card moves inside this view when the pointer changes sides: the shadow's shape follows it.
            invalidateOutline()
        } catch (e: Throwable) {
            failed("thread card layout", e)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        safely("thread card draw") {
            // The pointer toward the pin, above the card (or below it when the card sits above the pin).
            val px = pointerX.coerceIn(dpF(20f), (width - dpF(20f)).coerceAtLeast(dpF(20f)))
            pointerPath.reset()
            val h = dpF(8f)
            if (pointerUp) {
                pointerPath.moveTo(px - h, h + 1); pointerPath.lineTo(px, 0f); pointerPath.lineTo(px + h, h + 1)
            } else {
                val b = height.toFloat()
                pointerPath.moveTo(px - h, b - h - 1); pointerPath.lineTo(px, b); pointerPath.lineTo(px + h, b - h - 1)
            }
            pointerPath.close()
            canvas.drawPath(pointerPath, pointerPaint)
            super.dispatchDraw(canvas)
        }
    }

    // ---- Binding ----

    /** Someone the app identified: their initial, as the server gives it, on the warm disc; else [avatarFor]. */
    private fun avatarFor(author: ThreadAuthor, byline: Byline?): Drawable =
        if (byline != null && byline.identified) {
            InitialDrawable(byline.initial, SheetTheme.onIdentifiedAvatar(theme), SheetTheme.identifiedAvatar(theme), context.dpF(13f))
        } else {
            avatarFor(author)
        }

    private fun avatarFor(author: ThreadAuthor): Drawable = when (author) {
        // Your initial, as your pin shows it.
        ThreadAuthor.YOU -> YouAvatarDrawable.of(context, theme, AVATAR_DP.toFloat())
        ThreadAuthor.TESTER -> MarkAvatarDrawable.tester(context, AVATAR_DP.toFloat())
        // The team keeps its initial.
        ThreadAuthor.TEAM -> InitialDrawable(context.getString(R.string.pintiv_team_badge).take(1), theme.onPrimary, theme.primary, context.dpF(13f))
    }

    private fun ageOf(at: Long?): String = at?.let {
        try {
            android.text.format.DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS).toString()
        } catch (_: Throwable) {
            null
        }
    } ?: ""

    private fun bindTop(author: ThreadAuthor, byline: Byline?, createdAt: Long?, statusId: String?) {
        // The header: the pin's number, or your initial; "Feedback"; the status.
        if (pin.mine) {
            badge.text = ""
            badge.background = YouAvatarDrawable.of(context, theme, 24f)
        } else {
            badge.text = pin.number.toString()
            // The accent made readable on the card (a white accent on the white card, a very dark one on the dark).
            badge.setTextColor(BrandColors.readable(theme.primary, listOf(theme.surface or (0xFF shl 24)), 4.5))
            badge.background = rounded(0, dpF(12f), BrandColors.readable(theme.primary, listOf(theme.surface or (0xFF shl 24)), 3.0), dp(2))
        }
        // Always "Feedback", whatever its type (copy never says or assumes that something is wrong), the status beside it.
        typeTitle.setText(R.string.pintiv_thread_feedback)
        typeTitle.contentDescription = if (pin.mine) {
            context.getString(R.string.pintiv_thread_title_yours, typeTitle.text)
        } else {
            context.getString(R.string.pintiv_thread_title_pin, pin.number, typeTitle.text)
        }
        val st = statuses.firstOrNull { it.id == statusId }
        if (st != null) {
            val c = st.color ?: theme.onSurfaceVariant
            chip.text = st.name
            chip.setTextColor(c)
            chip.background = rounded(withAlpha(c, 0.14f), dpF(10f))
            chip.contentDescription = st.name
            chip.visibility = VISIBLE
        } else {
            chip.visibility = GONE
        }
        commentAvatar.setImageDrawable(avatarFor(author, byline))
        commentAuthor.text = AuthorLabels.commentName(author, byline) { context.getString(it) }
        commentAuthorShown = commentAuthor.text.toString() to byline?.takeIf { it.identified }?.initial
        commentAge.text = ageOf(createdAt)
    }

    fun bindThread(t: PinThread) {
        bindTop(t.author, t.byline ?: pin.byline, t.createdAtMillis ?: pin.createdAtMillis, t.statusId)
        // The thread says whose it is; ⋮ follows it.
        moreButton.visibility = if (OwnActions.items(pin.mine || t.author == ThreadAuthor.YOU, reply = false).isEmpty()) GONE else VISIBLE
        comment.text = t.comment
        serverEditable = t.editable
        statusNow = t.statusId
        threadMine = pin.mine || t.author == ThreadAuthor.YOU
        replyAuthorsNow = t.replies.map { it.author }
        bindImages(commentImages, t.imageUrls)
        // Every emoji given (a server without them: the five); a reaction waiting for its answer keeps its own state.
        val given = t.emojiReactions.ifEmpty { ReactionRules.emojiOf(t.reactions) }
        reactions[MessageReactions.FEEDBACK] = given
        upvote.set(t.upvotes, t.upvoted)
        renderUpvote()
        replies.removeAllViews()
        replyAuthorsShown.clear()
        replyMores.clear()
        replyFailures.clear()
        replyBoxes.clear()
        replyAuthors.clear()
        messageViews.keys.retainAll(setOf(MessageReactions.FEEDBACK))
        val shown = t.replies.takeLast(MAX_REPLIES_SHOWN)
        reactions.retain(setOf(MessageReactions.FEEDBACK) + shown.map { it.id })
        val deletable = OwnActions.repliesDeletable(shown)
        for ((i, r) in shown.withIndex()) addReply(r, deletable[i])
        status.visibility = GONE
        loaded = true
        renderReactions()
    }

    /** Who wrote the reply [id] (the reaction events' `target`), or null when it isn't shown. */
    fun replyAuthor(id: String): ThreadAuthor? = replyAuthors[id]

    private val replyAuthors = HashMap<String, ThreadAuthor>()

    /** [deletable]: your own reply with no team reply after it (the server's cut-off; the web SDK's rule too). */
    private fun addReply(r: PinReply, deletable: Boolean = r.author == ThreadAuthor.YOU) {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(12), 0, dp(4))
            isFocusable = true
        }
        val avatar = ImageView(context).apply { setImageDrawable(avatarFor(r.author, r.byline)) }
        val author = TextView(context).apply { text = AuthorLabels.replyName(r.author, r.byline) { context.getString(it) } }
        val age = TextView(context).apply { text = ageOf(r.createdAtMillis) }
        val row = authorRow(avatar, author, age, team = r.author == ThreadAuthor.TEAM)
        // Your own replies get ⋮ with Delete only.
        val own = deletable && OwnActions.items(r.author == ThreadAuthor.YOU, reply = true).isNotEmpty()
        if (own) {
            row.addView(View(context), LayoutParams(0, 1, 1f))
            val more = ImageView(context)
            iconButton(more, IconDrawable(context, Icon.MORE_VERT, 4f, theme.onSurfaceVariant), R.string.pintiv_reply_more) { actions.more(more, r.id) }
            row.addView(more, LayoutParams(dp(48), dp(48)))
            replyMores[r.id] = more
        }
        box.addView(row)
        val replyText = TextView(context).apply { style(Type.BODY_LARGE, theme.onSurface); text = r.text }
        box.addView(replyText, indented().apply { topMargin = dp(4) })
        if (r.imageUrls.isNotEmpty()) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            box.addView(row, indented().apply { topMargin = dp(8) })
            bindImages(row, r.imageUrls)
        }
        // Its reactions (any emoji; 👍 is ordinary on a reply), with ☺, the five and +; a long press opens them too.
        replyAuthors[r.id] = r.author
        if (r.id !in messageViews) {
            reactions[r.id] = r.reactions
            addReactionViews(box, r.id, replyText)
            ReactionViews.longPress(box, enabled = { loaded }) { openChoices(r.id, MessageReactions.FROM_LONG_PRESS) }
        }
        if (own) {
            val failed = TextView(context).apply {
                style(Type.BODY_SMALL, theme.onErrorContainer)
                setText(R.string.pintiv_delete_failed)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
                visibility = GONE
            }
            box.addView(failed, indented().apply { topMargin = dp(4) })
            replyFailures[r.id] = failed
            // Its ⋮ stays reachable for TalkBack: the reply isn't read as one block.
            box.isFocusable = false
        } else {
            box.contentDescription = listOf(author.text, age.text, r.text).filter { it.isNotEmpty() }.joinToString(". ")
        }
        replyBoxes[r.id] = box
        replies.addView(box)
        replyAuthorsShown[r.id] = author.text.toString() to r.byline?.takeIf { it.identified }?.initial
        renderReactions()
    }

    // ---- Archive and Delete ----

    /** A failed Archive ([archive]) or Delete on the feedback: the line under the comment. Null hides it. */
    fun showActionFailed(archive: Boolean?) {
        if (archive == null) {
            actionFailure.visibility = GONE
            return
        }
        actionFailure.setText(if (archive) R.string.pintiv_archive_failed else R.string.pintiv_delete_failed)
        actionFailure.visibility = VISIBLE
    }

    /** A failed delete of your reply [replyId] ([failed], with its line), or the line hidden again. */
    fun showReplyDeleteFailed(replyId: String, failed: Boolean, line: Int = R.string.pintiv_delete_failed) {
        val view = replyFailures[replyId] ?: return
        if (failed) view.setText(line)
        view.visibility = if (failed) VISIBLE else GONE
    }

    /** Your reply [replyId] can't be deleted any more (the team acted since): its ⋮ goes. */
    fun closeReply(replyId: String) {
        replyMores[replyId]?.let { more ->
            more.visibility = GONE
            more.isEnabled = false
        }
    }

    /** Whether your [index]th reply still shows its ⋮ (debug API and tests). */
    fun replyHasMore(index: Int): Boolean = replyMores.values.toList().getOrNull(index)?.visibility == VISIBLE

    /** Your reply [replyId] was deleted: it leaves the thread. True when it was shown. */
    fun removeReply(replyId: String): Boolean {
        val box = replyBoxes.remove(replyId) ?: return false
        replyMores.remove(replyId)
        replyFailures.remove(replyId)
        replyAuthorsShown.remove(replyId)
        messageViews.remove(replyId)
        if (choicesFor == replyId) choices.close()
        replies.removeView(box)
        return true
    }

    /** Your reply [replyId]'s failure line, or null when it doesn't show (debug API and tests). */
    fun replyFailureText(index: Int): String? =
        replyFailures[replyMores.keys.toList().getOrNull(index)]?.takeIf { it.visibility == VISIBLE }?.text?.toString()

    /** The replies shown now, oldest first (debug API and tests). */
    val replyCount: Int get() = replies.childCount

    /** The failure line under the comment, or null when none shows (debug API and tests). */
    val actionFailureText: String? get() = actionFailure.takeIf { it.visibility == VISIBLE }?.text?.toString()

    /** The status line under the thread when it shows, else null (debug API and tests). */
    val statusText: String? get() = status.takeIf { it.visibility == VISIBLE }?.text?.toString()

    /** The comment as shown (debug API and tests). */
    val commentText: String get() = comment.text?.toString().orEmpty()

    /** Whether the ⋮ shows on the feedback (debug API and tests). */
    val hasMore: Boolean get() = moreButton.visibility == VISIBLE

    // ---- Editing your comment ----

    private fun buildEditBox(): View {
        editBox.apply {
            orientation = VERTICAL
            visibility = GONE
        }
        editField.apply {
            style(Type.BODY_LARGE, theme.onSurface)
            // Its outline is the accent, moved as little as needed to show on the sheet (3:1): a white accent on the light
            // sheet, or a dark one on the dark sheet, still outlines the field.
            background = rounded(theme.surface, dpF(8f), BrandColors.readable(theme.primary, listOf(theme.surface or (0xFF shl 24)), 3.0), dp(2))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(48)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            maxLines = 8
            // At most 5,000 code points, as the web's editor and the API take: a longer paste is cut, so Save stays usable.
            filters = arrayOf(InputFilter { source, start, end, dest, dstart, dend ->
                try {
                    val kept = android.text.SpannableStringBuilder(dest).replace(dstart, dend, "")
                    OwnActions.fitted(kept, source.subSequence(start, end))
                } catch (_: Throwable) {
                    null
                }
            })
            // TalkBack reads the hint as the field's name (a content description would hide the text being edited).
            setHint(R.string.pintiv_edit_field_description)
            setHintTextColor(theme.onSurfaceVariant)
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = safely("edit text") { renderEdit() }
            })
        }
        editBox.addView(editField, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val buttons = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        editButton(editCancel, R.string.pintiv_edit_cancel, theme.surfaceContainer, theme.onSurface) { cancelEdit() }
        editButton(editSave, R.string.pintiv_edit_save, theme.primary, theme.onPrimary) { saveEdit() }
        buttons.addView(editCancel, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)))
        buttons.addView(editSave, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply { marginStart = dp(8) })
        editBox.addView(buttons, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        editFailure.apply {
            style(Type.BODY_SMALL, theme.onErrorContainer)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = GONE
        }
        editBox.addView(editFailure, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        return editBox
    }

    private fun editButton(v: TextView, text: Int, fill: Int, ink: Int, onClick: () -> Unit) {
        v.setText(text)
        v.style(Type.LABEL_LARGE, ink)
        v.gravity = Gravity.CENTER
        v.minWidth = dp(64)
        v.minimumWidth = dp(64)
        v.setPadding(dp(16), 0, dp(16), 0)
        v.isClickable = true
        v.isFocusable = true
        // A 40 dp button in a 48 dp touch target, as Material's. Filled with a light accent on the white card (or a very
        // dark one on the dark card), it gets an edge so its shape shows.
        val edge = if (fill == theme.primary) BrandColors.fillEdge(fill, theme.surface) else null
        val shape = if (edge != null) rounded(fill, dpF(20f), edge, Math.round(dpF(BrandColors.FILL_EDGE_DP))) else rounded(fill, dpF(20f))
        v.background = android.graphics.drawable.InsetDrawable(ripple(shape, rounded(Color.BLACK, dpF(20f)), SheetTheme.ripple(theme)), 0, dp(4), 0, dp(4))
        v.setOnClickListener { safely("thread edit button") { onClick() } }
    }

    private fun renderEdit() {
        val ok = edit.canSave(editField.text?.toString().orEmpty())
        val saving = edit.state == CommentEdit.State.SAVING
        editSave.isEnabled = ok
        editSave.alpha = if (ok) 1f else 0.38f
        // After the team's reply there's nothing to save: Save goes, Cancel goes back to reading.
        editSave.visibility = if (edit.closed) GONE else VISIBLE
        editField.isEnabled = !saving
        editCancel.isEnabled = !saving
        val line = edit.line
        if (line == null) {
            editFailure.visibility = GONE
        } else {
            editFailure.setText(line)
            editFailure.visibility = VISIBLE
        }
    }

    /** Whether Edit can be offered now: your own loaded feedback, still open for edits, and not being edited. */
    val canEdit: Boolean
        get() = loaded && threadMine && !edit.closed && edit.state == CommentEdit.State.IDLE &&
            OwnActions.editable(serverEditable, statusNow, replyAuthorsNow)

    /** Whether the comment's editor shows (debug API and tests). */
    val isEditing: Boolean get() = edit.state != CommentEdit.State.IDLE

    /** The text in the comment's editor (debug API and tests). */
    val editText: String get() = editField.text?.toString().orEmpty()

    /** Debug API: types [text] into the comment's editor; false when it isn't open. */
    fun typeEdit(text: String): Boolean {
        if (!isEditing) return false
        editField.setText(text)
        editField.setSelection(editField.text?.length ?: 0)
        return true
    }

    /** The line under the comment's editor, or null when none shows (debug API and tests). */
    val editFailureText: String? get() = editFailure.takeIf { it.visibility == VISIBLE }?.text?.toString()

    /**
     * Edit from the ⋮ menu: the comment becomes the field, with its text, the cursor at the end and the keyboard up;
     * Cancel and Save under it. False when it can't be edited now.
     */
    fun startEdit(): Boolean {
        if (!canEdit || !edit.start()) return false
        choices.close()
        showActionFailed(null)
        editField.setText(comment.text?.toString().orEmpty())
        editField.setSelection(editField.text?.length ?: 0)
        comment.visibility = GONE
        editBox.visibility = VISIBLE
        inputBar?.visibility = GONE
        renderEdit()
        renderReactions()
        editField.requestFocus()
        editField.post(safeRunnable("thread edit keyboard") {
            if (!isEditing) return@safeRunnable
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(editField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        })
        return true
    }

    /** Cancel (or Back): the comment as it was; nothing is sent. False when the editor wasn't open, or is saving. */
    fun cancelEdit(): Boolean {
        if (!edit.cancel()) return false
        showReading()
        return true
    }

    private fun showReading() {
        editBox.visibility = GONE
        comment.visibility = VISIBLE
        inputBar?.visibility = VISIBLE
        editField.clearFocus()
        hideKeyboard()
        renderEdit()
        renderReactions()
    }

    private fun saveEdit() {
        val text = editField.text?.toString().orEmpty()
        when (edit.save(text, comment.text?.toString().orEmpty())) {
            CommentEdit.Step.NOTHING -> Unit
            // The same text again changes nothing: back to reading, nothing sent.
            CommentEdit.Step.UNCHANGED -> showReading()
            CommentEdit.Step.SEND -> {
                renderEdit()
                actions.save(text.trim())
            }
        }
    }

    /** Save went through: the comment shows [newComment] (as the server keeps it). */
    fun editSaved(newComment: String) {
        if (!isEditing) return
        edit.saved()
        comment.text = newComment
        showReading()
    }

    /**
     * Save failed: the text stays in the field with a line under it: after the team's reply since (`409 edit_closed`),
     * "The team has replied, so this can't be edited now." (Save goes and Edit leaves the menu); else "Couldn't save.
     * Try again.".
     */
    fun editRefused(failure: PinsFailure) {
        if (!isEditing) return
        edit.refused(failure)
        renderEdit()
    }

    /**
     * Your images on a comment or reply (up to 3), small, under the text: each loads from its link and is decoded off the
     * main thread at the thumbnail's size; one that can't be had shows nothing.
     */
    private fun bindImages(row: LinearLayout, urls: List<String>) {
        row.removeAllViews()
        val shown = urls.take(3)
        row.visibility = if (shown.isEmpty()) GONE else VISIBLE
        row.contentDescription = if (shown.isEmpty()) null else context.resources.getQuantityString(R.plurals.pintiv_thread_images, shown.size, shown.size)
        row.importantForAccessibility = if (shown.isEmpty()) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_YES
        val side = dp(56)
        for (url in shown) {
            val v = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(theme.surfaceContainer, dpF(8f))
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) =
                        safely("thread image outline") { outline.setRoundRect(0, 0, view.width, view.height, view.dpF(8f)) }
                }
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(v, LayoutParams(side, side).apply { marginEnd = dp(6) })
            actions.image(url) { bytes ->
                if (bytes == null) return@image
                FeedbackFlow.offMain(Runnable {
                    val bmp = ThreadImages.decode(bytes, side)
                    FeedbackFlow.onMain(Runnable {
                        if (bmp != null && v.isAttachedToWindow) {
                            // In its fixed-size slot: it fades in, nothing moves.
                            v.alpha = 0f
                            v.setImageBitmap(bmp)
                            v.animate().alpha(1f).setDuration(IMAGE_FADE_MILLIS).start()
                        } else {
                            bmp?.recycle()
                        }
                    })
                })
            }
        }
    }

    /** Today's line, after a second failed load: "Couldn't load this thread." */
    fun showLoadFailed() {
        status.setText(R.string.pintiv_thread_failed)
        status.visibility = VISIBLE
    }

    /** The pin this thread is for, as the pins list knows it. */
    val pinId: String get() = pin.id

    /** Whether the thread's own copy (the server's, or a just-sent pin's words) is bound. */
    val isLoaded: Boolean get() = loaded

    /**
     * The person acted on the card (a touch on it, a reaction, a reply) after a quiet failed load: called once, then
     * cleared (the layer tries again, quietly).
     */
    var onActed: (() -> Unit)? = null

    private fun acted() {
        val a = onActed ?: return
        onActed = null
        safely("thread acted") { a() }
    }

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
        safely("thread card touch") { if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) acted() }
        return super.onInterceptTouchEvent(ev)
    }

    /**
     * The thread is on its way: nothing shows, but a screen reader hears "Loading…" when it hasn't come within
     * [InstantPins.SPOKEN_LOADING_AFTER_MILLIS] (so a thread fetched ahead says nothing).
     */
    fun speakLoadingSoon() {
        postDelayed({
            safely("thread loading spoken") {
                if (!loaded && isAttachedToWindow && touchExploration()) {
                    @Suppress("DEPRECATION")
                    announceForAccessibility(context.getString(R.string.pintiv_thread_loading))
                }
            }
        }, InstantPins.SPOKEN_LOADING_AFTER_MILLIS)
    }

    private fun touchExploration(): Boolean = try {
        (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager)?.isTouchExplorationEnabled == true
    } catch (_: Throwable) {
        false
    }

    // ---- Reactions ----

    /** ☺ or a long press: the message's choices open (another's close), or close when they're the ones open. */
    private fun openChoices(key: String, from: String) {
        if (!loaded && from == MessageReactions.FROM_LONG_PRESS) return
        if (choicesFor == key && from == MessageReactions.FROM_PICKER) {
            closeChoices()
            return
        }
        choices.open(key, from)
        renderChoices()
        // The choices come under the message: the card's scroll brings them (all of their 48 dp) into view.
        messageViews[key]?.choices?.let { c ->
            c.post {
                safely("reaction choices into view") {
                    if (choicesFor == key && c.isAttachedToWindow) c.requestRectangleOnScreen(android.graphics.Rect(0, 0, c.width, c.height), false)
                }
            }
        }
        if (from == MessageReactions.FROM_LONG_PRESS) {
            messageViews[key]?.choices?.let { c -> c.post { safely("reaction choices a11y") { c.getChildAt(0)?.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) } } }
        }
    }

    private fun closeChoices() {
        if (choicesFor == null) return
        val was = choicesFor
        choices.close()
        renderChoices()
        // Leaving them, TalkBack goes back to the message's ☺.
        val talkBack = try {
            (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager)?.isTouchExplorationEnabled == true
        } catch (_: Throwable) {
            false
        }
        if (talkBack) messageViews[was]?.add?.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
    }

    private fun renderChoices() {
        for ((k, v) in messageViews) {
            val open = choicesFor == k
            v.choices.visibility = if (open) VISIBLE else GONE
            v.lineEnd.isSelected = open
            v.rowAdd.isSelected = open
        }
    }

    /** Whether the thread has loaded: until then the chips take no tap (as on the web), so nothing is sent blind. */
    private var loaded = false

    /** A chip, a choice or a pick in the full picker: yours is added or taken back, shown at once; the answer sets it. */
    private fun toggle(key: String, emoji: String, from: String?) {
        acted()
        if (!loaded) return
        reactions.toggle(key, emoji, from)
    }

    /** The full picker's pick for the message [key]. */
    fun pickFromPicker(key: String, emoji: String, from: String) {
        if (key == MessageReactions.FEEDBACK || key in messageViews) toggle(key, emoji, from)
    }

    /** Whether your [emoji] is on the message [key] (the full picker tints it). */
    fun isMine(key: String, emoji: String): Boolean = reactions.isMine(key, emoji)

    /** The message [key]'s reactions shown now (the routes merge their answers with them). */
    fun given(key: String): List<ReviewReactionUi> = reactions.given(key)

    private fun renderReactions() {
        for ((key, v) in messageViews) {
            v.row.removeAllViews()
            v.chips.clear()
            val given = reactions.given(key)
            for (r in given) {
                val id = ReviewReactions.keyOf(r.emoji) ?: r.emoji
                val chip = chip(key, r)
                v.chips[id] = chip
                v.row.addView(chip, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            // Once there are reactions, the button follows the chips under the text; with none, it's at the line's end.
            val placement = ReactionRules.addPlacement(given.size)
            v.row.addView(v.rowAdd, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
            // While your text is the field (Edit), the comment's reactions step aside, as in the approved frame.
            val hidden = key == MessageReactions.FEEDBACK && isEditing
            v.row.visibility = if (!hidden && placement == ReactionRules.AddPlacement.UNDER_TEXT) VISIBLE else GONE
            // The line-end button keeps its room when the chips' row has it, so the text never re-wraps when
            // reactions come in or go (and takes no touch or focus while invisible).
            v.lineEnd.visibility = when {
                hidden -> GONE
                placement == ReactionRules.AddPlacement.LINE_END -> VISIBLE
                else -> INVISIBLE
            }
        }
        renderChoices()
    }

    private fun chip(key: String, r: ReviewReactionUi): TextView = TextView(context).apply {
        val count = r.count.coerceAtLeast(0)
        text = context.getString(R.string.pintiv_reaction_chip, r.emoji, count)
        style(Type.LABEL_LARGE, if (r.mine) theme.primary else theme.onSurface)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        val inset = dp(8)
        val shape = if (r.mine) {
            rounded(theme.primaryContainer, dpF(16f), theme.primary, dp(2))
        } else {
            rounded(theme.surfaceContainer, dpF(16f), theme.outlineVariant, dp(1))
        }
        background = ripple(InsetDrawable(shape, 0, inset, 0, inset), InsetDrawable(rounded(Color.BLACK, dpF(16f)), 0, inset, 0, inset), SheetTheme.ripple(theme))
        // After the background (an inset drawable's padding would replace it).
        setPadding(dp(12), 0, dp(12), 0)
        isClickable = true
        isFocusable = true
        contentDescription = context.resources.getQuantityString(
            if (r.mine) R.plurals.pintiv_reaction_chip_yours else R.plurals.pintiv_reaction_chip_description,
            count, ReactionViews.nameOf(context, r.emoji), count,
        )
        setOnClickListener { safely("reaction chip") { toggle(key, r.emoji, MessageReactions.FROM_CHIP) } }
    }

    // ---- Reply ----

    private fun renderSend() {
        val ok = !sending && field.text?.toString()?.isNotBlank() == true
        send.setBusy(sending)
        send.isEnabled = ok
        send.contentDescription = context.getString(if (sending) R.string.pintiv_sending_reply else R.string.pintiv_send_reply)
        field.isEnabled = !sending
    }

    private fun sendReply() {
        acted()
        val text = field.text?.toString()?.trim() ?: return
        if (text.isEmpty() || sending) return
        sending = true
        failure.visibility = GONE
        renderSend()
        actions.reply(text) { reply ->
            sending = false
            if (reply != null) {
                field.setText("")
                addReply(reply)
                scroll.post(safeRunnable("thread reply scroll") { scroll.fullScroll(View.FOCUS_DOWN) })
            } else {
                failure.visibility = VISIBLE
            }
            renderSend()
        }
    }

    fun hideKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    /**
     * Debug API and device tests: "Upvote" (the feedback's upvote box), "Field", "Send", "Add", "Back", "Close", "More" (⋮),
     * "EditField", "EditSave" and "EditCancel" (the comment's editor),
     * "ReplyMore.<n>" (your nth reply's ⋮), "Choice.<key or emoji>" and "ChoiceMore" (the open choices' + ), "Chip.<key
     * or emoji>" (the feedback's), "ReplyAdd.<n>" and "ReplyChip.<n>.<key or emoji>" (the nth reply's, from 0).
     */
    fun control(name: String): View? {
        val feedback = messageViews[MessageReactions.FEEDBACK]
        val open = choicesFor?.let { messageViews[it] }
        fun choice(id: String): View? = (ReactionRules.EMOJI[id] ?: id).let { e -> open?.choices?.findViewWithTag<View>("choice.$e") }
        fun reply(n: String?): MessageReactionViews? = n?.toIntOrNull()?.let { replyBoxes.keys.toList().getOrNull(it) }?.let { messageViews[it] }
        return when {
            name == "Upvote" -> upvoteBox
            name == "Field" -> field
            name == "Send" -> send
            name == "Add" -> feedback?.add
            name == "Back" -> backButton
            name == "Close" -> closeButton
            name == "More" -> moreButton.takeIf { it.visibility == VISIBLE }
            name == "EditField" -> editField.takeIf { editBox.visibility == VISIBLE }
            name == "EditSave" -> editSave.takeIf { editBox.visibility == VISIBLE && it.visibility == VISIBLE }
            name == "EditCancel" -> editCancel.takeIf { editBox.visibility == VISIBLE }
            // The Nth of your replies' ⋮, from 0, oldest first.
            name.startsWith("ReplyMore.") -> name.removePrefix("ReplyMore.").toIntOrNull()?.let { replyMores.values.toList().getOrNull(it) }
            name == "ChoiceMore" -> open?.choices?.findViewWithTag<View>("choice.more")
            name.startsWith("Choice.") -> choice(name.removePrefix("Choice."))
            name.startsWith("Chip.") -> feedback?.chips?.get(name.removePrefix("Chip."))
            name.startsWith("ReplyAdd.") -> reply(name.removePrefix("ReplyAdd."))?.add
            name.startsWith("ReplyChip.") -> name.removePrefix("ReplyChip.").split('.', limit = 2).let { p -> reply(p.getOrNull(0))?.chips?.get(p.getOrNull(1) ?: "") }
            else -> null
        }
    }

    fun typeReply(text: String): Boolean {
        field.setText(text)
        return true
    }

    val isReplyFailed: Boolean get() = failure.visibility == VISIBLE

    /** The upvote box's count ("5"), apart from 👍's chip (debug API and device tests). */
    val upvoteText: String get() = upvoteCount.text?.toString().orEmpty()

    /** A feedback chip's TalkBack label, by the five's key or the emoji (debug API and device tests). */
    fun chipDescription(key: String): String? = messageViews[MessageReactions.FEEDBACK]?.chips?.get(key)?.contentDescription?.toString()

    /**
     * Who wrote the comment and each reply shown, as "name" or "name (initial)" for someone the app identified, shown
     * with their initial (debug API and device tests; never logged).
     */
    val authorsShown: List<String> get() = (listOfNotNull(commentAuthorShown) + replyAuthorsShown.values).map { (name, initial) -> if (initial != null) "$name ($initial)" else name }

    /** The feedback's reactions shown, as "key:count:mine" (the five's keys, any other emoji itself; debug API). */
    val reactionsShown: List<String> get() = reactionsShown(MessageReactions.FEEDBACK)

    /** The message [key]'s reactions shown, as "key:count:mine". */
    fun reactionsShown(key: String): List<String> =
        reactions.given(key).map { "${ReviewReactions.keyOf(it.emoji) ?: it.emoji}:${it.count}:${it.mine}" }

    /** The nth reply's ID (from 0, oldest first), or null. */
    fun replyId(index: Int): String? = replyBoxes.keys.toList().getOrNull(index)

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("thread card a11y") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.FrameLayout"
    }

    companion object {
        const val MAX_REPLY: Int = 2000
        const val MAX_REPLIES_SHOWN: Int = 200
        const val AVATAR_DP: Int = 28
        const val GAP_DP: Int = 10

        /** The author's name at most this wide (then "…"). */
        const val AUTHOR_MAX_DP: Int = 160

        /** The card's shadow's strength (its outline's alpha), at the elevation the pins layer gives the card. */
        const val SHADOW_ALPHA: Float = 0.45f

        /** How long a thread's image takes to fade in, in its slot. */
        const val IMAGE_FADE_MILLIS: Long = 150
    }
}

/** The thread's images, decoded small (a power-of-two sample to about the thumbnail's size). */
internal object ThreadImages {
    fun sample(w: Int, h: Int, target: Int): Int {
        if (w <= 0 || h <= 0 || target <= 0) return 1
        var s = 1
        while (minOf(w, h) / (s * 2) >= target) s *= 2
        return s
    }

    fun decode(bytes: ByteArray, targetPx: Int): android.graphics.Bitmap? = try {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val opts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sample(bounds.outWidth, bounds.outHeight, targetPx)
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    } catch (_: Throwable) {
        null
    }
}

/** A round avatar with one letter (the team's). */
internal class InitialDrawable(private val letter: String, fg: Int, bg: Int, private val textPx: Float) : Drawable() {
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fg
        textAlign = Paint.Align.CENTER
        textSize = textPx
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    override fun draw(canvas: Canvas) {
        safely("thread avatar draw") {
            val b = bounds
            val d = minOf(b.width(), b.height()).toFloat()
            canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), d / 2f, circle)
            // A wide initial (the server's, any script) shrinks to fit the circle, down to half its size.
            text.textSize = textPx
            val w = text.measureText(letter)
            if (d > 0f && w > d * 0.7f) text.textSize = textPx * maxOf(0.5f, d * 0.7f / w)
            canvas.drawText(letter, b.exactCenterX(), b.exactCenterY() - (text.descent() + text.ascent()) / 2f, text)
        }
    }

    override fun setAlpha(alpha: Int) {
        circle.alpha = alpha
        text.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        text.colorFilter = colorFilter
    }

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * A thread header's title and status chip, side by side from the start edge, in the width the header leaves them
 * (the back button and the badge before them; ⋮ and close after them keep their 48 dp). The chip keeps its own width
 * and the title takes what's left, ending in an ellipsis, down to its first [MIN_TITLE_CHARS] characters and the
 * ellipsis at the current font size; below that the chip shortens too, ending in an ellipsis. Both sit centered on the
 * row's height, and follow the layout direction (right to left in an RTL language).
 */
@SuppressLint("ViewConstructor")
internal class TitleChipRow(
    context: Context,
    private val title: TextView,
    private val chip: TextView,
    private val gapPx: Int,
) : android.view.ViewGroup(context) {
    init {
        addView(title, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            val space = if (mode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE / 4 else MeasureSpec.getSize(widthMeasureSpec)
            val childHeight = getChildMeasureSpec(heightMeasureSpec, 0, LayoutParams.WRAP_CONTENT)
            val chipShown = chip.visibility != GONE
            var used = 0
            if (chipShown) {
                // The chip gets what the title's minimum leaves it, and shortens (an ellipsis) only below that.
                var chipRoom = (space - minOf(titleMinWidth(), space) - gapPx).coerceAtLeast(0)
                // Too little room even for its padding and the ellipsis: no chip, rather than an empty pill.
                val chipLeast = chip.compoundPaddingLeft + chip.compoundPaddingRight + kotlin.math.ceil(chip.paint.measureText(ELLIPSIS)).toInt()
                if (chipRoom < chipLeast) chipRoom = 0
                chip.measure(MeasureSpec.makeMeasureSpec(chipRoom, MeasureSpec.AT_MOST), childHeight)
                // No room at all for the chip: it takes no gap either.
                used = if (chip.measuredWidth > 0) chip.measuredWidth + gapPx else 0
            }
            title.measure(MeasureSpec.makeMeasureSpec((space - used).coerceAtLeast(0), MeasureSpec.AT_MOST), childHeight)
            val content = title.measuredWidth + used
            val tall = maxOf(title.measuredHeight, if (chipShown) chip.measuredHeight else 0)
            setMeasuredDimension(resolveSize(minOf(content, space), widthMeasureSpec), resolveSize(tall, heightMeasureSpec))
        } catch (t: Throwable) {
            setMeasuredDimension(getDefaultSize(0, widthMeasureSpec), getDefaultSize(0, heightMeasureSpec))
            failed("thread header measure", t)
        }
    }

    /**
     * The narrowest the title gets: its first [MIN_TITLE_CHARS] characters and an ellipsis (the whole title when it's
     * no longer), in its own paint, so it follows the font size.
     */
    private fun titleMinWidth(): Int {
        val text = title.text?.toString().orEmpty()
        if (text.isEmpty()) return 0
        val shown = if (text.codePointCount(0, text.length) <= MIN_TITLE_CHARS) {
            text
        } else {
            text.substring(0, text.offsetByCodePoints(0, MIN_TITLE_CHARS)) + ELLIPSIS
        }
        // One pixel more for rounding, so the title's own ellipsis never takes a character of the four; never more
        // than the whole title needs.
        val padding = title.compoundPaddingLeft + title.compoundPaddingRight
        val least = kotlin.math.ceil(title.paint.measureText(shown)).toInt() + 1
        val whole = kotlin.math.ceil(title.paint.measureText(text)).toInt()
        return minOf(least, whole) + padding
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        try {
            val width = r - l
            val height = b - t
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            var start = 0
            for (v in listOf(title, chip)) {
                if (v.visibility == GONE) continue
                // Never past the row's end, a view with no width included.
                val from = minOf(start, width)
                val w = minOf(v.measuredWidth, width - from)
                val top = (height - v.measuredHeight) / 2
                val left = if (rtl) width - from - w else from
                v.layout(left, top, left + w, top + v.measuredHeight)
                // A view with no width takes no gap either.
                if (w > 0) start += w + gapPx
            }
        } catch (e: Throwable) {
            failed("thread header layout", e)
        }
    }

    internal companion object {
        /** The title's characters that stay before its ellipsis, however long the status is. */
        const val MIN_TITLE_CHARS = 4
        private const val ELLIPSIS = "\u2026"
    }
}
