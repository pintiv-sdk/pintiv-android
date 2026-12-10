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
internal class MarkAvatarDrawable(context: Context, private val fg: Int, private val bg: Int, sizeDp: Float) : Drawable() {
    private val size = context.dp(Math.round(sizeDp))
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fg }
    private val glyph = PinGlyph.path()
    private val drawn = Path()
    private val m = Matrix()

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun draw(canvas: Canvas) {
        val b = bounds
        val d = minOf(b.width(), b.height()).toFloat()
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        canvas.drawCircle(cx, cy, d / 2f, circle)
        // The mark at 58% of the circle's height, centred.
        val h = d * 0.58f
        val s = h / PinGlyph.HEIGHT
        m.setScale(s, s)
        m.postTranslate(cx - PinGlyph.WIDTH * s / 2f, cy - h / 2f)
        glyph.transform(m, drawn)
        canvas.drawPath(drawn, mark)
    }

    override fun setAlpha(alpha: Int) {
        circle.alpha = alpha
        mark.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        mark.colorFilter = colorFilter
    }

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        const val TESTER_FG: Int = 0xFF7A7F9C.toInt()
        const val TESTER_BG: Int = 0xFFE8EAF2.toInt()

        fun you(context: Context, theme: PintivTheme, sizeDp: Float) = MarkAvatarDrawable(context, Color.WHITE, SheetTheme.pinColor(theme), sizeDp)
        fun tester(context: Context, sizeDp: Float) = MarkAvatarDrawable(context, TESTER_FG, TESTER_BG, sizeDp)
    }
}

/**
 * A pin's thread (Material): the header (back, the pin's number or your mark, the type, the status,
 * close); the feedback and its replies, each with its avatar, author and age, and its text and reactions starting under
 * the author's name; the feedback's reactions as chips once given (yours outlined in brand) and ☺ with today's five
 * choices; Reply at the bottom, in the dock's style. Never a screenshot, never a name.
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
        /** The new state, and the state before the tap (put back if the server refuses). */
        val upvote: (Boolean, UpvoteState) -> Unit,
        val reply: (String, (PinReply?) -> Unit) -> Unit,
        val close: () -> Unit,
        /** A reaction other than 👍 added or taken back; the reactions before the tap, put back on a refusal. */
        val react: (String, Boolean, List<PinReaction>) -> Unit = { _, _, _ -> },
        /** Back: the card closes, pin mode stays on the pins. */
        val back: () -> Unit = close,
        /** One of your images' bytes, from its link (null: it shows nothing). */
        val image: (String, (ByteArray?) -> Unit) -> Unit = { _, done -> done(null) },
    )

    private val scroll = ScrollView(context)
    private val body = LinearLayout(context)
    private val typeTitle = TextView(context)
    private val chip = TextView(context)
    private val backButton = ImageView(context)
    private val closeButton = ImageView(context)
    private val badge = TextView(context)
    private val commentAuthor = TextView(context)
    private val commentAge = TextView(context)
    private val commentAvatar = ImageView(context)
    private val comment = TextView(context)
    private val commentImages = LinearLayout(context)
    private val reactionsRow = WrapRow(context)
    private val choices = LinearLayout(context)
    private val replies = LinearLayout(context)
    private val status = TextView(context)
    private val field = EditText(context)
    private val send = RoundSendButton(context, theme)
    private val failure = TextView(context)
    private var reactions: List<PinReaction> = ReactionRules.full(emptyList(), pin.upvotes, pin.upvoted)
    private var sending = false
    private var choicesOpen = false
    private val reactionViews = LinkedHashMap<String, TextView>()
    private lateinit var addReaction: TextView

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
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = rounded(theme.surface, dpF(16f))
            elevation = dpF(6f)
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
            setText(R.string.pintiv_thread_loading)
        }
        body.addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(body)
        card.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        card.addView(buildInput(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bindTop(if (pin.mine) ThreadAuthor.YOU else ThreadAuthor.TESTER, null, pin.type, pin.statusId)
        comment.text = pin.preview
        renderReactions()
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
        // The pin's number, or your mark for your own feedback.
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
        top.addView(typeTitle, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        chip.apply {
            style(Type.LABEL_MEDIUM, theme.onSurface)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            visibility = GONE
        }
        top.addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        top.addView(View(context), LayoutParams(0, 1, 1f))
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
        row.addView(author)
        if (team) {
            row.addView(TextView(context).apply {
                style(Type.LABEL_MEDIUM, theme.onPrimaryContainer)
                setText(R.string.pintiv_team_badge)
                setPadding(dp(8), dp(1), dp(8), dp(1))
                background = rounded(theme.primaryContainer, dpF(10f))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        }
        age.style(Type.BODY_SMALL, theme.onSurfaceVariant)
        row.addView(age, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        return row
    }

    private fun indented(): LayoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        marginStart = dp(ReactionRules.bodyIndentDp(AVATAR_DP, GAP_DP))
    }

    private fun buildComment(): View {
        val box = LinearLayout(context).apply { orientation = VERTICAL }
        box.addView(authorRow(commentAvatar, commentAuthor, commentAge, team = false))
        comment.style(Type.BODY_LARGE, theme.onSurface)
        box.addView(comment, indented().apply { topMargin = dp(4) })
        commentImages.orientation = HORIZONTAL
        commentImages.visibility = GONE
        box.addView(commentImages, indented().apply { topMargin = dp(8) })
        // The reactions, under the text: chips once given, then ☺.
        reactionsRow.gapX = dp(8)
        reactionsRow.gapY = dp(4)
        addReaction = TextView(context).apply {
            text = "☺"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(theme.onSurfaceVariant)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.pintiv_reaction_add)
            background = ripple(null, android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Color.BLACK)
            }, SheetTheme.ripple(theme))
            setOnClickListener { safely("reaction choices") { setChoicesOpen(!choicesOpen) } }
        }
        box.addView(reactionsRow, indented())
        // ☺'s choices: today's five, on the feedback only.
        choices.apply {
            orientation = HORIZONTAL
            background = rounded(theme.surfaceContainer, dpF(24f), theme.outlineVariant, dp(1))
            setPadding(dp(4), 0, dp(4), 0)
            visibility = GONE
            if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_reaction_choices)
        }
        for (k in ReactionRules.KEYS) {
            choices.addView(TextView(context).apply {
                text = ReactionRules.EMOJI[k]
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                minWidth = dp(48)
                minHeight = dp(48)
                isClickable = true
                isFocusable = true
                tag = "choice.$k"
                contentDescription = context.getString(R.string.pintiv_reaction_choice, context.getString(nameOf(k)))
                background = ripple(null, android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Color.BLACK)
                }, SheetTheme.ripple(theme))
                setOnClickListener { safely("reaction choice") { setChoicesOpen(false); toggle(k) } }
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        box.addView(choices, indented().apply {
            width = LayoutParams.WRAP_CONTENT
            topMargin = dp(4)
        })
        return box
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
        super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST))
    }

    override fun dispatchDraw(canvas: Canvas) {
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

    // ---- Binding ----

    private fun avatarFor(author: ThreadAuthor): Drawable = when (author) {
        ThreadAuthor.YOU -> MarkAvatarDrawable.you(context, theme, AVATAR_DP.toFloat())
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

    private fun bindTop(author: ThreadAuthor, createdAt: Long?, type: FeedbackType?, statusId: String?) {
        // The header: the pin's number, or your mark; the type ("Feedback" without one); the status.
        if (pin.mine) {
            badge.text = ""
            badge.background = MarkAvatarDrawable.you(context, theme, 24f)
        } else {
            badge.text = pin.number.toString()
            badge.background = rounded(0, dpF(12f), theme.primary, dp(2))
        }
        typeTitle.setText(
            when (type) {
                FeedbackType.PROBLEM -> R.string.pintiv_type_problem
                FeedbackType.IDEA -> R.string.pintiv_type_idea_dock
                null -> R.string.pintiv_thread_feedback
            },
        )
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
        commentAvatar.setImageDrawable(avatarFor(author))
        commentAuthor.setText(AuthorLabels.commentLabel(author))
        commentAge.text = ageOf(createdAt)
    }

    fun bindThread(t: PinThread) {
        bindTop(t.author, t.createdAtMillis, t.type, t.statusId)
        comment.text = t.comment
        bindImages(commentImages, t.imageUrls)
        // A reaction waiting for its answer keeps the card's state; its answer sets it.
        if (!reactionBusy) {
            reactions = ReactionRules.full(t.reactions, t.upvotes, t.upvoted)
            renderReactions()
        }
        replies.removeAllViews()
        for (r in t.replies.takeLast(MAX_REPLIES_SHOWN)) addReply(r)
        status.visibility = GONE
        loaded = true
    }

    private fun addReply(r: PinReply) {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(12), 0, dp(4))
            isFocusable = true
        }
        val avatar = ImageView(context).apply { setImageDrawable(avatarFor(r.author)) }
        val author = TextView(context).apply { setText(AuthorLabels.replyLabel(r.author)) }
        val age = TextView(context).apply { text = ageOf(r.createdAtMillis) }
        box.addView(authorRow(avatar, author, age, team = r.author == ThreadAuthor.TEAM))
        box.addView(TextView(context).apply { style(Type.BODY_LARGE, theme.onSurface); text = r.text }, indented().apply { topMargin = dp(4) })
        if (r.imageUrls.isNotEmpty()) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            box.addView(row, indented().apply { topMargin = dp(8) })
            bindImages(row, r.imageUrls)
        }
        box.contentDescription = listOf(author.text, age.text, r.text).filter { it.isNotEmpty() }.joinToString(". ")
        replies.addView(box)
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
                    override fun getOutline(view: View, outline: android.graphics.Outline) = outline.setRoundRect(0, 0, view.width, view.height, view.dpF(8f))
                }
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(v, LayoutParams(side, side).apply { marginEnd = dp(6) })
            actions.image(url) { bytes ->
                if (bytes == null) return@image
                FeedbackFlow.offMain(Runnable {
                    val bmp = ThreadImages.decode(bytes, side)
                    FeedbackFlow.onMain(Runnable { if (bmp != null && v.isAttachedToWindow) v.setImageBitmap(bmp) else bmp?.recycle() })
                })
            }
        }
    }

    fun showLoadFailed() {
        status.setText(R.string.pintiv_thread_failed)
        status.visibility = VISIBLE
    }

    // ---- Reactions ----

    /** A reaction request is waiting for the server: the chips take no tap meanwhile. */
    private var reactionBusy = false

    private fun nameOf(key: String): Int = when (key) {
        "thumbs_up" -> R.string.pintiv_reaction_thumbs_up
        "eyes" -> R.string.pintiv_reaction_eyes
        "heart" -> R.string.pintiv_reaction_heart
        "tada" -> R.string.pintiv_reaction_tada
        else -> R.string.pintiv_reaction_joy
    }

    private fun setChoicesOpen(open: Boolean) {
        choicesOpen = open
        choices.visibility = if (open) VISIBLE else GONE
        addReaction.isSelected = open
    }

    /** Whether the thread has loaded: until then the chips take no tap (as on the web), so nothing is sent blind. */
    private var loaded = false

    /** A chip or a choice: yours is added or taken back, shown at once; the server's answer sets the counts. */
    private fun toggle(key: String) {
        if (reactionBusy || !loaded) return
        val before = reactions
        val on = !ReactionRules.isMine(reactions, key)
        reactionBusy = true
        reactions = ReactionRules.toggled(reactions, key, on)
        renderReactions()
        if (key == ReactionRules.UPVOTE) {
            val b = before.first { it.key == key }
            actions.upvote(on, UpvoteState(b.count, b.mine))
        } else {
            actions.react(key, on, before)
        }
    }

    /** The upvote's answer came (either way). */
    fun upvoteDone() {
        reactionBusy = false
    }

    fun setUpvote(count: Int, on: Boolean) {
        reactions = reactions.map { if (it.key == ReactionRules.UPVOTE) it.copy(count = count.coerceAtLeast(0), mine = on) else it }
        renderReactions()
    }

    /** A reaction's answer: the five now ([state]), or the ones from before the tap on a refusal. */
    fun reactionDone(state: ReactionsState?, before: List<PinReaction>) {
        reactionBusy = false
        reactions = if (state != null) ReactionRules.full(state.reactions, state.upvotes, state.upvoted) else before
        renderReactions()
    }

    private fun renderReactions() {
        reactionsRow.removeAllViews()
        reactionViews.clear()
        for (r in ReactionRules.shown(reactions)) {
            val v = TextView(context).apply {
                text = context.getString(R.string.pintiv_reaction_chip, ReactionRules.EMOJI[r.key] ?: "", r.count)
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
                    r.count, context.getString(nameOf(r.key)), r.count,
                )
                setOnClickListener { safely("reaction chip") { toggle(r.key) } }
            }
            reactionViews[r.key] = v
            reactionsRow.addView(v, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        reactionsRow.addView(addReaction, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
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
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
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

    /** Debug API and device tests: "Upvote" (👍's chip, else ☺), "Field", "Send", "Add", "Back", "Close", "Choice.<key>", "Chip.<key>". */
    fun control(name: String): View? = when {
        // 👍's chip; with none given yet, ☺'s choices open and 👍 there is the control.
        name == "Upvote" -> reactionViews[ReactionRules.UPVOTE] ?: run {
            if (!choicesOpen) setChoicesOpen(true)
            choices.findViewWithTag<View>("choice.${ReactionRules.UPVOTE}")
        }
        name == "Field" -> field
        name == "Send" -> send
        name == "Add" -> addReaction
        name == "Back" -> backButton
        name == "Close" -> closeButton
        name.startsWith("Choice.") -> choices.findViewWithTag<View>("choice.${name.removePrefix("Choice.")}")?.takeIf { choicesOpen }
        name.startsWith("Chip.") -> reactionViews[name.removePrefix("Chip.")]
        else -> null
    }

    fun typeReply(text: String): Boolean {
        field.setText(text)
        return true
    }

    val isReplyFailed: Boolean get() = failure.visibility == VISIBLE

    /** 👍's chip text ("👍 5"), or "" when none is given (no chip). */
    val upvoteText: String get() = reactionViews[ReactionRules.UPVOTE]?.text?.toString() ?: ""

    /** A chip's TalkBack label (debug API and device tests). */
    fun chipDescription(key: String): String? = reactionViews[key]?.contentDescription?.toString()

    /** The reactions shown, as "key:count:mine" (debug API). */
    val reactionsShown: List<String> get() = ReactionRules.shown(reactions).map { "${it.key}:${it.count}:${it.mine}" }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.FrameLayout"
    }

    companion object {
        const val MAX_REPLY: Int = 2000
        const val MAX_REPLIES_SHOWN: Int = 200
        const val AVATAR_DP: Int = 28
        const val GAP_DP: Int = 10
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
internal class InitialDrawable(private val letter: String, fg: Int, bg: Int, textPx: Float) : Drawable() {
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fg
        textAlign = Paint.Align.CENTER
        textSize = textPx
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), minOf(b.width(), b.height()) / 2f, circle)
        canvas.drawText(letter, b.exactCenterX(), b.exactCenterY() - (text.descent() + text.ascent()) / 2f, text)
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
