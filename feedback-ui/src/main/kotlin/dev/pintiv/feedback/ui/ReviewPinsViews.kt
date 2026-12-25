package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

// App Review's views in pin mode, from their approved design:
// the team's review pin, its thread card and the open-a-screen tip. Views only: ReviewThreadModel holds the thread.

/** The design's colors App Review adds. */
internal object ReviewColors {
    /** The Reply field's placeholder (#9A9FB5). */
    const val PLACEHOLDER: Int = 0xFF9A9FB5.toInt()

    /** The send button with nothing to send (#C9CCD8). */
    const val SEND_OFF: Int = 0xFFC9CCD8.toInt()

    /** The card's and the tip's soft shadow color (#050838). */
    const val SHADOW: Int = 0xFF050838.toInt()
}

/**
 * The accent as text on the card (the Team label, your chip's count, Got it): the frames' accent on a light card (made
 * readable for a Branding accent); on a dark card, the theme's on-container color, which reads on it.
 */
internal fun reviewAccentText(theme: PintivTheme): Int {
    val s = theme.surface
    val light = (0.299 * Color.red(s) + 0.587 * Color.green(s) + 0.114 * Color.blue(s)) > 128
    return if (light) BrandingEnvironment.onWhite(theme.primary) else theme.onPrimaryContainer
}

/** The design's semibold (600): sans-serif-medium, the nearest the platform has on every supported version. */
internal fun TextView.reviewText(sp: Float, color: Int, medium: Boolean = false, lineHeightSp: Float? = null) {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    setTextColor(color)
    includeFontPadding = false
    if (lineHeightSp != null) {
        val target = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, lineHeightSp, resources.displayMetrics)
        val natural = paint.getFontMetricsInt(null).toFloat()
        setLineSpacing((target - natural).coerceAtLeast(0f), 1f)
    }
}

/**
 * A review pin: a 30 dp circle in the accent, a 2 dp ring and its author's initials (11 sp, semibold) in the pin's edge
 * color (white, or dark ink on a light accent),
 * and the design's soft shadow, in a 48 dp touch target. TalkBack reads "Review pin by Alex K., Team: …".
 */
@SuppressLint("ViewConstructor")
internal class TeamPinView(context: Context, private val theme: PintivTheme, val pin: ReviewPin) : View(context) {
    val targetPx: Int = dp(48)
    private val radius = dpF(15f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.primary }
    // The pin visibility rule: the ring and the initials in the pin's edge color (white, or dark ink on a light accent).
    private val edge = BrandColors.pinEdge(theme.primary)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpF(2f); color = edge }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = edge
        // Scales with the font size, within the circle.
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics).coerceAtMost(dpF(14f))
    }
    var onOpenAction: (() -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        // The design's shadow (#050838 at 16 %, 8 dp down, 24 dp blur), as Material's elevation draws it.
        elevation = dpF(6f)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            outlineSpotShadowColor = ReviewColors.SHADOW
            outlineAmbientShadowColor = ReviewColors.SHADOW
        }
        contentDescription = context.getString(R.string.pintiv_review_pin_description, pin.name, pin.comment.take(120))
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) = safely("review pin outline") {
                val c = targetPx / 2
                val r = Math.round(radius)
                outline.setOval(c - r, c - r, c + r, c + r)
            }
        }
        tag = "pintiv.reviewPin"
    }

    /** The drawn circle's box when centered at ([cx], [cy]): what the controls keep clear of. */
    fun visualBox(cx: Float, cy: Float): Box = Box(cx - radius - dpF(2f), cy - radius - dpF(2f), cx + radius + dpF(2f), cy + radius + dpF(2f))

    override fun onDraw(canvas: Canvas) {
        safely("review pin draw") {
            val cx = width / 2f
            val cy = height / 2f
            canvas.drawCircle(cx, cy, radius, fill)
            canvas.drawCircle(cx, cy, radius - ring.strokeWidth / 2f, ring)
            // Two letters at most; a wide pair shrinks to fit inside the ring.
            val label = pin.initials
            val room = (radius - ring.strokeWidth) * 2f - dpF(4f)
            val base = text.textSize
            val w = text.measureText(label)
            if (w > room && w > 0f) text.textSize = base * room / w
            canvas.drawText(label, cx, cy - (text.descent() + text.ascent()) / 2f, text)
            text.textSize = base
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("review pin a11y") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Button::class.java.name
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.pintiv_review_pin_open_action)))
    }
}

/** A round avatar with one or two letters (the team member's initials): white on the accent. */
internal class InitialsAvatarDrawable(private val letters: String, fg: Int, bg: Int, private val textPx: Float) : Drawable() {
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fg
        textAlign = Paint.Align.CENTER
        textSize = textPx
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    override fun draw(canvas: Canvas) {
        safely("review thread avatar draw") {
            val b = bounds
            val d = minOf(b.width(), b.height()).toFloat()
            canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), d / 2f, circle)
            val room = d - d / 6f
            val w = text.measureText(letters)
            text.textSize = if (w > room && w > 0f) textPx * room / w else textPx
            canvas.drawText(letters, b.exactCenterX(), b.exactCenterY() - (text.descent() + text.ascent()) / 2f, text)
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
 * A view drawn small inside a 48 dp touch target: [drawnW] by [drawnH] dp, centered (the add-reaction pill, a chip, the
 * send button).
 */
internal open class TouchBox(context: Context) : FrameLayout(context) {
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("review thread button a11y") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Button::class.java.name
    }
}

/**
 * A review pin's thread card: "Feedback" with ⋯ and × over a hairline; the team's comment (the
 * member's initials avatar, name, the Team label and its age, then the text); each reply the same way (yours with
 * pintiv's mark, as Android's pin mode draws you); each message's reactions (none given: the add-reaction button at the
 * end of the text's first line; else the chips, then the button, under the text; ☺'s choices under them); the Reply
 * field with its send button. No upvote. Never a screenshot.
 */
@SuppressLint("ViewConstructor")
internal class ReviewThreadCard(
    context: Context,
    private val theme: PintivTheme,
    val model: ReviewThreadModel,
    private val onClose: () -> Unit,
    /** A message's + (after the five): the full emoji picker opens for it ("" the pin, else a reply's ID). */
    private val onMore: (String) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
) : LinearLayout(context) {
    private val scroll = ScrollView(context)
    private val body = LinearLayout(context)
    private val closeButton = ImageView(context)
    private val moreButton = ImageView(context)
    private val field = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    private val send = ReviewSendButton(context, theme)
    private val failure = TextView(context)
    private var shownReplies: List<String> = emptyList()

    /** Each message's reactions row, add-reaction button and choices, by its key ("" the pin). */
    private val messages = LinkedHashMap<String, MessageViews>()

    private class MessageViews(val box: FrameLayout, val lineEnd: View, val row: WrapRow, val rowAdd: View, val choices: LinearLayout)

    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    init {
        orientation = VERTICAL
        isClickable = true // the card takes its own taps: none drop a pin under it
        if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_review_thread_description)
        background = rounded(theme.surface, dpF(16f), theme.outlineVariant, dp(1))
        elevation = dpF(8f)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            outlineSpotShadowColor = ReviewColors.SHADOW
            outlineAmbientShadowColor = ReviewColors.SHADOW
        }
        clipToOutline = true
        addView(buildHeader(), LayoutParams(LayoutParams.MATCH_PARENT, dp(38)))
        addView(View(context).apply { setBackgroundColor(theme.outlineVariant) }, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
        body.orientation = VERTICAL
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(body)
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(buildInput(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        model.onChange = { safely("review thread refresh") { refresh() } }
        refresh()
    }

    // ---- Building ----

    private fun headerButton(v: ImageView, d: Drawable, desc: Int, onClick: () -> Unit) {
        v.setImageDrawable(d)
        v.scaleType = ImageView.ScaleType.CENTER
        v.isClickable = true
        v.isFocusable = true
        v.contentDescription = context.getString(desc)
        v.background = ripple(null, GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }, SheetTheme.ripple(theme))
        v.setOnClickListener { safely("review thread header") { onClick() } }
    }

    private fun buildHeader(): View {
        // 14 in, 10 from the top and bottom; ⋯ and × (18 dp, 12 apart) 10 from the right, each in a wider touch area.
        val top = FrameLayout(context)
        top.addView(TextView(context).apply {
            reviewText(13f, theme.onSurface, medium = true)
            setText(R.string.pintiv_thread_feedback)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(14)
        })
        headerButton(moreButton, IconDrawable(context, Icon.MORE_VERT, 3.5f, theme.onSurfaceVariant), R.string.pintiv_review_more) { openMore() }
        // ⋯: the vertical dots turned on their side.
        moreButton.rotation = 90f
        headerButton(closeButton, IconDrawable(context, Icon.CLOSE, 11f, theme.onSurfaceVariant), R.string.pintiv_thread_close) { onClose() }
        // × centered 19 dp from the right edge (10 + 18 / 2), ⋯ 30 dp further left; each 38 by 30 dp.
        top.addView(closeButton, FrameLayout.LayoutParams(dp(30), dp(38), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(4) })
        top.addView(moreButton, FrameLayout.LayoutParams(dp(38), dp(30), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(30) })
        return top
    }

    /** ⋯: Close, as pin mode's threads that aren't the person's own. */
    private fun openMore() {
        safely("review thread menu open") {
            val menu = android.widget.PopupMenu(context, moreButton)
            menu.menu.add(0, 1, 0, R.string.pintiv_review_close)
            menu.setOnMenuItemClickListener { safely("review thread menu close") { onClose() }; true }
            menu.show()
        }
    }

    private fun buildInput(): View {
        val wrap = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        // Reply: a 40 dp pill (20 dp corners), 14 dp in, the 30 dp send button 5 dp from its edge.
        val pill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(theme.surfaceContainer, dpF(20f))
            setPaddingRelative(dp(14), 0, 0, 0)
            minimumHeight = dp(40)
        }
        field.apply {
            reviewText(15f, theme.onSurface, lineHeightSp = 19.5f)
            setHint(R.string.pintiv_thread_reply_hint)
            setHintTextColor(ReviewColors.PLACEHOLDER)
            background = null
            setPaddingRelative(0, dp(10), dp(8), dp(10))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            // The API takes at most 2,000 characters.
            filters = arrayOf(InputFilter.LengthFilter(ReviewThreadModel.MAX_REPLY))
            maxLines = 4
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            contentDescription = null
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = safely("review reply text") { renderSend() }
            })
        }
        pill.addView(field, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        send.setOnClickListener { safely("review reply") { sendReply() } }
        pill.addView(send, LayoutParams(dp(40), dp(40)))
        wrap.addView(pill, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        failure.apply {
            reviewText(13f, theme.onErrorContainer, medium = true)
            setText(R.string.pintiv_reply_failed)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("review reply retry") { sendReply() } }
            visibility = GONE
        }
        wrap.addView(failure, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        renderSend()
        return wrap
    }

    /** One message: 14 dp in (46 on the right, where the add-reaction button sits), 12 above, 4 below. */
    private fun buildMessage(
        key: String, initials: String?, you: Boolean, name: String, team: Boolean, createdAt: Long?, text: String,
        identifiedInitial: String? = null,
    ): MessageViews {
        val box = FrameLayout(context)
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(dp(14), dp(12), dp(46), dp(4))
        }
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(24)
        }
        val avatar = ImageView(context).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(
                when {
                    you -> MarkAvatarDrawable.you(context, theme, 24f)
                    initials != null -> InitialsAvatarDrawable(initials, BrandingEnvironment.onFill(theme.primary, Color.WHITE), theme.primary,
                        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, if (initials.length > 1) 8.5f else 11f, resources.displayMetrics))
                    // A tester the app identified: their initial in the identified avatar's colors, as in any thread.
                    identifiedInitial != null -> InitialDrawable(identifiedInitial, SheetTheme.onIdentifiedAvatar(theme), SheetTheme.identifiedAvatar(theme),
                        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics))
                    else -> MarkAvatarDrawable.tester(context, 24f)
                },
            )
        }
        row.addView(avatar, LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
        val nameView = TextView(context).apply {
            reviewText(13f, theme.onSurface, medium = true)
            this.text = name
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(nameView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0f))
        if (team) {
            row.addView(TextView(context).apply {
                reviewText(12f, reviewAccentText(theme), medium = true)
                setText(R.string.pintiv_team_badge)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = rounded(theme.primaryContainer, dpF(10f))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                tag = "pintiv.reviewThread.teamLabel"
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        }
        val age = ageOf(createdAt)
        if (age.isNotEmpty()) {
            row.addView(TextView(context).apply {
                reviewText(12f, theme.onSurfaceVariant)
                this.text = age
                maxLines = 1
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        }
        col.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val textView = TextView(context).apply {
            reviewText(15f, theme.onSurface, lineHeightSp = 19.5f)
            this.text = text
        }
        col.addView(textView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        // TalkBack reads the message as one: "Alex K., Team, just now, Does the total…".
        val spoken = listOfNotNull(name, if (team) context.getString(R.string.pintiv_team_badge) else null, age.takeIf { it.isNotEmpty() }, text)
        val head = LinearLayout(context).apply {
            orientation = VERTICAL
            isFocusable = true
            contentDescription = spoken.joinToString(", ")
        }
        col.removeView(row)
        col.removeView(textView)
        head.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        head.addView(textView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        row.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        textView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        col.addView(head, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        // A long press on the message opens its five and + (as iOS's long press does).
        ReactionViews.longPress(head, enabled = { model.canReact }) { model.togglePicker(key, MessageReactions.FROM_LONG_PRESS) }
        // The chips, then the add-reaction button, under the text (6 dp apart), once a reaction is given.
        val reactions = WrapRow(context).apply {
            gapX = dp(6)
            gapY = dp(6)
            visibility = GONE
        }
        col.addView(reactions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        val choices = buildChoices(key)
        // The five and + need 296 dp: they reach into the column's right padding (where the add button sits), so they
        // fit on a 360 dp phone too.
        col.clipToPadding = false
        col.addView(choices, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
            marginEnd = -dp(ReactionViews.REVIEW_CHOICES_OVERHANG_DP)
        })
        box.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        // None given: the add-reaction button at the end of the text's first line, 11 dp from the card's edge.
        val lineEnd = addReactionButton(key)
        box.addView(lineEnd, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.END or Gravity.TOP).apply {
            // Its 26 by 20 dp pill at the text's top (12 + the 24 dp row + 6), 11 dp from the edge, in a 40 dp target.
            marginEnd = dp(11) - dp(7)
            topMargin = dp(12 + 24 + 6) - dp(10)
        })
        val rowAdd = addReactionButton(key)
        return MessageViews(box, lineEnd, reactions, rowAdd, choices)
    }

    /** The add-reaction button: a 26 by 20 dp gray pill (10 dp corners) with the smiley, in a 40 dp touch target. */
    private fun addReactionButton(key: String): View = TouchBox(context).apply {
        val pill = View(context).apply {
            background = rounded(theme.surfaceContainer, dpF(10f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(pill, FrameLayout.LayoutParams(dp(26), dp(20), Gravity.CENTER))
        addView(ImageView(context).apply {
            setImageDrawable(SmileyDrawable(context, theme.onSurfaceVariant))
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.pintiv_reaction_add)
        background = ripple(null, rounded(Color.BLACK, dpF(10f)), SheetTheme.ripple(theme))
        tag = "pintiv.reviewThread.addReaction.$key"
        setOnClickListener { safely("review reaction choices") { model.togglePicker(key) } }
    }

    /** ☺'s choices (or a long press's): pintiv's five (👍 is an ordinary reaction here), then + for every emoji. */
    private fun buildChoices(key: String): LinearLayout = ReactionViews.choices(
        context, theme,
        onPick = { emoji -> model.toggleReaction(key, emoji, model.pickerFrom) },
        onMore = {
            model.closePicker()
            onMore(key)
        },
    )

    private fun nameOf(emoji: String): String = ReactionViews.nameOf(context, emoji)

    /** A reaction given: "👀 1" (13 sp), 24 dp tall with 11 dp corners; yours outlined in the accent on its container. */
    private fun chip(key: String, r: ReviewReactionUi): View = TextView(context).apply {
        val count = r.count.coerceAtLeast(0)
        reviewText(13f, if (r.mine) reviewAccentText(theme) else theme.onSurface, medium = true)
        text = context.getString(R.string.pintiv_reaction_chip, r.emoji, count)
        gravity = Gravity.CENTER
        setPadding(dp(8), 0, dp(8), 0)
        minHeight = dp(24)
        val shape = if (r.mine) {
            rounded(theme.primaryContainer, dpF(11f), theme.primary, Math.round(dpF(1.5f)))
        } else {
            rounded(theme.surfaceContainer, dpF(11f))
        }
        background = ripple(shape, rounded(Color.BLACK, dpF(11f)), SheetTheme.ripple(theme))
        val toggles = model.canReact
        isClickable = toggles
        isFocusable = true
        tag = "chip.$key.${r.emoji}"
        contentDescription = context.resources.getQuantityString(
            if (r.mine) R.plurals.pintiv_reaction_chip_yours else R.plurals.pintiv_reaction_chip_description,
            count, nameOf(r.emoji), count,
        )
        if (toggles) setOnClickListener { safely("review reaction chip") { model.toggleReaction(key, r.emoji, MessageReactions.FROM_CHIP) } }
    }

    // ---- Binding ----

    private fun ageOf(at: Long?): String = at?.let {
        // Under a minute (a clock a little ahead too): "just now", as the frames and iOS say it.
        if (kotlin.math.abs(clock() - it) < 60_000L) return@let context.getString(R.string.pintiv_my_feedback_just_now)
        try {
            android.text.format.DateUtils.getRelativeTimeSpanString(it, clock(), android.text.format.DateUtils.MINUTE_IN_MILLIS).toString()
        } catch (_: Throwable) {
            null
        }
    } ?: ""

    /** The messages, their reactions, the field and the send button as the model has them. */
    private fun refresh() {
        val ids = model.replies.map { it.id }
        if (messages.isEmpty() || ids != shownReplies) {
            body.removeAllViews()
            messages.clear()
            val pin = model.pin
            val comment = buildMessage(ReviewThreadModel.PIN, pin.initials, you = false, name = pin.name, team = true, createdAt = pin.createdAtMillis, text = pin.comment)
            comment.box.tag = "pintiv.reviewThread.comment"
            messages[ReviewThreadModel.PIN] = comment
            body.addView(comment.box)
            for (r in model.replies) {
                val you = r.author == ThreadAuthor.YOU
                val team = r.author == ThreadAuthor.TEAM
                val name = when {
                    you -> context.getString(R.string.pintiv_author_you)
                    r.name != null -> r.name
                    team -> context.getString(R.string.pintiv_author_team)
                    else -> context.getString(R.string.pintiv_author_another_tester)
                }
                val initials = if (team) (r.teamInitials ?: context.getString(R.string.pintiv_author_team).take(1)) else null
                val m = buildMessage(
                    r.id, initials, you = you, name = name, team = team, createdAt = r.createdAtMillis, text = r.text,
                    identifiedInitial = r.identifiedInitial.takeIf { !you && !team },
                )
                m.box.tag = "pintiv.reviewThread.reply"
                messages[r.id] = m
                body.addView(m.box)
            }
            shownReplies = ids
        }
        for ((key, m) in messages) {
            val given = if (model.canReact) model.reactions(key) else emptyList()
            m.row.removeAllViews()
            if (given.isEmpty()) {
                m.row.visibility = GONE
                m.lineEnd.visibility = if (model.canReact) VISIBLE else GONE
            } else {
                m.lineEnd.visibility = GONE
                for (r in given) m.row.addView(chip(key, r), ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                (m.rowAdd.parent as? ViewGroup)?.removeView(m.rowAdd)
                // The button in the row: its pill 26 by 20 dp, centered on the chips' 24 dp line.
                m.row.addView(m.rowAdd, ViewGroup.LayoutParams(dp(26), dp(24)))
                m.row.visibility = VISIBLE
                // The pill is drawn 26 by 24 dp; its touch target reaches 48 dp (the column's padding has room).
                val row = m.row
                val add = m.rowAdd
                row.post {
                    safely("review reaction touch target") {
                        if (add.parent !== row || !row.isAttachedToWindow) return@safely
                        val r = android.graphics.Rect()
                        add.getHitRect(r)
                        val dx = ((dp(48) - r.width()) / 2).coerceAtLeast(0)
                        val dy = ((dp(48) - r.height()) / 2).coerceAtLeast(0)
                        r.inset(-dx, -dy)
                        (row.parent as? View)?.let { col ->
                            // In the column's coordinates (the row's own parent), so the target reaches past the row.
                            r.offset(row.left, row.top)
                            col.touchDelegate = android.view.TouchDelegate(r, add)
                        }
                    }
                }
            }
            val open = model.pickerFor == key
            val opening = open && m.choices.visibility != VISIBLE
            m.choices.visibility = if (open) VISIBLE else GONE
            // Opening, the card's scroll brings them (all of their 48 dp) into view.
            if (opening) {
                val c = m.choices
                c.post { safely("review reaction choices into view") { if (c.isAttachedToWindow && c.visibility == VISIBLE) c.requestRectangleOnScreen(android.graphics.Rect(0, 0, c.width, c.height), false) } }
            }
            m.lineEnd.isSelected = open
            m.rowAdd.isSelected = open
        }
        val sending = model.replyState == ReviewReplyState.SENDING
        failure.visibility = if (model.replyState == ReviewReplyState.FAILED) VISIBLE else GONE
        field.isEnabled = !sending && model.canReply
        renderSend()
    }

    private fun renderSend() {
        val sending = model.replyState == ReviewReplyState.SENDING
        val ok = model.canSend(field.text?.toString().orEmpty())
        send.set(enabled = ok, busy = sending)
        send.contentDescription = context.getString(if (sending) R.string.pintiv_sending_reply else R.string.pintiv_send_reply)
    }

    private fun sendReply() {
        val text = field.text?.toString().orEmpty()
        if (!model.canSend(text)) return
        model.sendReply(text) { ok ->
            if (ok) {
                field.setText("")
                scroll.post { safely("review thread reply scroll") { scroll.fullScroll(View.FOCUS_DOWN) } }
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST))
        } catch (t: Throwable) {
            setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
            failed("review thread measure", t)
        }
    }

    fun hideKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    fun cardWidth(rootWidth: Int): Int = minOf(dp(361), (rootWidth - dp(32)).coerceAtLeast(dp(200)))

    // ---- Debug API and device tests ----

    /**
     * "Field", "Send", "Close", "More", "Retry", "Add.<key>" (a message's add-reaction button, "" the pin, else a reply's
     * index from 0: "Add.0"), "Choice.<emoji>" (the open choices'), "Chip.<n>.<emoji>" (n: "pin" or a reply's index).
     */
    fun control(name: String): View? {
        fun keyOf(s: String): String? = if (s == "pin") ReviewThreadModel.PIN else s.toIntOrNull()?.let { model.replies.getOrNull(it)?.id }
        return when {
            name == "Field" -> field
            name == "Send" -> send
            name == "Close" -> closeButton
            name == "More" -> moreButton
            name == "Retry" -> failure.takeIf { it.visibility == VISIBLE }
            name.startsWith("Add.") -> keyOf(name.removePrefix("Add."))?.let { k -> messages[k]?.let { m -> if (m.lineEnd.visibility == VISIBLE) m.lineEnd else m.rowAdd } }
            name.startsWith("Choice.") -> messages[model.pickerFor ?: return null]?.choices?.findViewWithTag("choice.${name.removePrefix("Choice.")}")
            name.startsWith("Chip.") -> {
                val parts = name.removePrefix("Chip.").split('.', limit = 2)
                val k = keyOf(parts[0]) ?: return null
                messages[k]?.row?.findViewWithTag("chip.$k.${parts.getOrElse(1) { "" }}")
            }
            else -> null
        }
    }

    fun typeReply(text: String) {
        field.setText(text)
    }

    /** The messages shown: the comment and each reply. */
    val messageCount: Int get() = messages.size

    /** A message's reactions shown ("pin" or a reply's index), as "emoji:count:mine". */
    fun reactionsShown(which: String): List<String> {
        val k = if (which == "pin") ReviewThreadModel.PIN else which.toIntOrNull()?.let { model.replies.getOrNull(it)?.id } ?: return emptyList()
        return model.reactions(k).map { "${it.emoji}:${it.count}:${it.mine}" }
    }

    val isReplyFailed: Boolean get() = failure.visibility == VISIBLE

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("review thread a11y") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.FrameLayout"
    }
}

/** The 30 dp send button (accent with work to send, #C9CCD8 without; a white arrow) in a 40 dp touch target. */
@SuppressLint("ViewConstructor")
internal class ReviewSendButton(context: Context, private val theme: PintivTheme) : TouchBox(context) {
    private val circle = View(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val arrow = ImageView(context).apply {
        setImageDrawable(IconDrawable(context, Icon.ARROW_UP, 14f, Color.WHITE))
        scaleType = ImageView.ScaleType.CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val spinner = SpinnerView(context, Color.WHITE)

    init {
        addView(circle, LayoutParams(dp(30), dp(30), Gravity.CENTER))
        addView(arrow, LayoutParams(dp(30), dp(30), Gravity.CENTER))
        addView(spinner, LayoutParams(dp(18), dp(18), Gravity.CENTER))
        spinner.visibility = GONE
        isClickable = true
        isFocusable = true
        set(enabled = false, busy = false)
    }

    fun set(enabled: Boolean, busy: Boolean) {
        isEnabled = enabled
        val on = enabled || busy
        circle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (on) theme.primary else ReviewColors.SEND_OFF)
        }
        arrow.visibility = if (busy) INVISIBLE else VISIBLE
        spinner.visibility = if (busy) VISIBLE else GONE
    }
}

/**
 * The tip: "Your team asked you to open <screen>", its line, and "Got it", on a white card (16 dp corners,
 * 20 dp inside, the design's soft shadow) at the bottom of pin mode.
 */
@SuppressLint("ViewConstructor")
internal class ReviewAskCard(context: Context, private val theme: PintivTheme, screen: String, onGotIt: () -> Unit) : LinearLayout(context) {
    val gotIt = TextView(context)
    val title = TextView(context)

    init {
        orientation = VERTICAL
        isClickable = true // the card takes its own taps: none drop a pin under it
        setPadding(dp(20), dp(20), dp(20), dp(20))
        background = rounded(theme.surface, dpF(16f))
        elevation = dpF(8f)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            outlineSpotShadowColor = ReviewColors.SHADOW
            outlineAmbientShadowColor = ReviewColors.SHADOW
            accessibilityPaneTitle = context.getString(R.string.pintiv_review_ask_title, screen)
        }
        title.apply {
            reviewText(15f, theme.onSurface, medium = true, lineHeightSp = 19.5f)
            text = context.getString(R.string.pintiv_review_ask_title, screen)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(TextView(context).apply {
            reviewText(13f, theme.onSurfaceVariant, lineHeightSp = 19f)
            setText(R.string.pintiv_review_ask_body)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        gotIt.apply {
            reviewText(14f, reviewAccentText(theme), medium = true)
            setText(R.string.pintiv_review_got_it)
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            // 36 dp drawn (the frame's) in a 48 dp touch target: 6 dp of it above and below the background.
            minHeight = dp(48)
            val inset = dp(6)
            // The accent at 6 % on the card (#F4EFFF on pintiv's blue).
            background = ripple(
                android.graphics.drawable.InsetDrawable(rounded(withAlpha(theme.primary, 0.06f), dpF(10f)), 0, inset, 0, inset),
                android.graphics.drawable.InsetDrawable(rounded(Color.BLACK, dpF(10f)), 0, inset, 0, inset), SheetTheme.ripple(theme),
            )
            // After the background (an inset drawable's padding would replace it).
            setPadding(dp(16), 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("review tip got it") { onGotIt() } }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) = safely("review tip got it a11y") {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                    // TalkBack: "Double-tap to hide this tip for this build".
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.pintiv_review_got_it_hint)))
                }
            }
        }
        // 8 dp, then the actions' 6 dp above the 36 dp button (its 48 dp target takes 6 of them).
        addView(gotIt, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8); bottomMargin = -dp(6) })
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("review tip a11y") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.FrameLayout"
    }

    companion object {
        const val MAX_WIDTH_DP: Int = 560
    }
}
