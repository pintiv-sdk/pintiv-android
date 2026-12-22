package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

/**
 * The composer: the title, the screenshot's thumbnail with "Review", the
 * required comment, the optional type chips, "Get updates on this", Send and the footer; the error banner with "Try
 * again" and Close after a failure. Compact (title, comment, Send) while the pin can still move.
 */
@SuppressLint("ViewConstructor")
internal class ComposerView(
    context: Context,
    private val theme: PintivTheme,
    private val callbacks: Callbacks,
) : LinearLayout(context) {
    interface Callbacks {
        fun onCommentFocused()
        fun onCommentChanged(text: String)
        fun onTypeChosen(type: FeedbackType?)
        fun onReview()

        /** "Remove" under the thumbnail: the screenshot goes, and the feedback sends without it. */
        fun onRemoveShot()
        fun onUpdates()
        fun onSend()
        fun onTryAgain()
        fun onClose()

        /** Similar feedback: an item's upvote button. */
        fun onSimilarUpvote(item: SimilarEntry) = Unit

        /** "Powered by pintiv" was tapped. */
        fun onPoweredBy() = Unit
    }

    private val banner = LinearLayout(context)
    private val bannerText = TextView(context)
    private val title = TextView(context)

    /** The heading ("What could we improve here?"), shown by the sheet above its scrolling page. */
    val header: View get() = title
    private val thumbColumn = LinearLayout(context)
    val thumbnail = ThumbnailView(context, theme)
    private val reviewLabel = TextView(context)
    private val shotColumn = LinearLayout(context)
    val removeShot = TextView(context)
    val comment = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    private val chips = WrapRow(context)
    val ideaChip = ChipView(context, theme, dev.pintiv.feedback.ui.R.string.pintiv_type_idea)
    val problemChip = ChipView(context, theme, dev.pintiv.feedback.ui.R.string.pintiv_type_problem)
    val updatesRow = LinearLayout(context)
    private val updatesSubtitle = TextView(context)
    private val sendFrame = FrameLayout(context)
    val send = PintivButton(context, theme, ButtonKind.FILLED, dev.pintiv.feedback.ui.R.string.pintiv_send, 56, Type.LABEL_BUTTON)
    private val sending = LinearLayout(context)
    private val sendingText = TextView(context)
    private val failureButtons = LinearLayout(context)
    val tryAgain = PintivButton(context, theme, ButtonKind.FILLED, dev.pintiv.feedback.ui.R.string.pintiv_try_again, 56, Type.LABEL_BUTTON)
    val close = PintivButton(context, theme, ButtonKind.TEXT, dev.pintiv.feedback.ui.R.string.pintiv_close, 56, Type.LABEL_BUTTON)
    private val footer = TextView(context)
    private var binding = false

    /** Offline: the note above Send while the device has no network. */
    val offlineNote = OfflineNoteView(context, theme)
    private var offline = false
    private var noteAllowed = false

    /** "Similar on this screen", under the comment while it's written. */
    val similar = SimilarSection(context, theme) { item -> callbacks.onSimilarUpvote(item) }

    /** "Powered by pintiv", at the very bottom, when the config keeps it on. */
    val poweredBy = PoweredByFooter(context, theme) { callbacks.onPoweredBy() }
    private var similarItems: List<SimilarEntry> = emptyList()
    private var similarStatuses: List<PinStatus> = emptyList()
    var poweredByShown: Boolean = true

    init {
        orientation = VERTICAL
        setPadding(dp(24), 0, dp(24), 0)
        buildBanner()
        title.apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_composer_title)
            style(Type.TITLE_LARGE, theme.onSurface)
            isFocusable = true
            accessibilityHeading()
        }
        // The heading isn't part of the scrolling page: the sheet pins it above, so it stays on screen while typing,
        // with the keyboard up and large text.
        title.setPadding(dp(24), 0, dp(24), dp(16))
        buildCommentRow()
        addView(similar, lp().apply { topMargin = dp(16) })
        buildChips()
        buildUpdatesRow()
        addView(offlineNote, lp().apply { topMargin = dp(12) })
        buildSend()
        buildFailureButtons()
        footer.apply {
            style(Type.BODY_SMALL, theme.onSurfaceVariant)
            setText(dev.pintiv.feedback.ui.R.string.pintiv_footer)
        }
        addView(footer, lp().apply { topMargin = dp(12) })
        addView(poweredBy, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(4)
        })
    }

    /** A similar item's upvote is on its way: Send waits for it. */
    private var upvoting = false
    private var expandedNow = false

    fun setUpvoting(on: Boolean) {
        upvoting = on
        val enable = !on && comment.text.isNotBlank()
        send.isEnabled = enable
        tryAgain.isEnabled = enable
    }

    /** Shows similar feedback (empty hides it). */
    fun setSimilar(items: List<SimilarEntry>, statuses: List<PinStatus>) {
        similarItems = items
        similarStatuses = statuses
        similar.bind(items, statuses)
        if (!expandedNow) similar.visibility = GONE
    }

    private fun lp() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

    private fun TextView.accessibilityHeading() {
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }

    private fun buildBanner() {
        banner.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(theme.errorContainer, dpF(16f))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(68)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = GONE
        }
        val icon = ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.ERROR, 20f, theme.onErrorContainer))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        banner.addView(icon, LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(16) })
        bannerText.apply {
            style(Type.BODY_MEDIUM, theme.onErrorContainer)
            setText(dev.pintiv.feedback.ui.R.string.pintiv_error_send)
        }
        banner.addView(bannerText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(banner, lp().apply { bottomMargin = dp(24) })
    }

    private fun buildCommentRow() {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        thumbColumn.apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_thumbnail_description)
            background = ripple(null, rounded(0xFF000000.toInt(), dpF(12f)), SheetTheme.ripple(theme))
            setOnClickListener { safely("review") { callbacks.onReview() } }
        }
        thumbnail.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        thumbColumn.addView(thumbnail, LayoutParams(dp(72), dp(160)))
        reviewLabel.apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_review)
            style(Type.LABEL_MEDIUM, BrandingEnvironment.accentText(theme))
            gravity = Gravity.CENTER
            minHeight = dp(32)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        thumbColumn.addView(reviewLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        // "Remove" under the thumbnail: a text button in a 48 dp target, apart from the thumbnail's own tap.
        shotColumn.apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        shotColumn.addView(thumbColumn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        removeShot.apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_remove)
            // Right under Review, smaller and gray; its 48 dp target reaches down, the text sits at its top.
            style(Type.LABEL_MEDIUM, theme.onSurfaceVariant)
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            minHeight = dp(48)
            minWidth = dp(72)
            setPadding(dp(8), dp(2), dp(8), 0)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_remove_description)
            background = ripple(null, rounded(0xFF000000.toInt(), dpF(20f)), SheetTheme.ripple(theme))
            setOnClickListener { safely("remove screenshot") { callbacks.onRemoveShot() } }
        }
        shotColumn.addView(removeShot, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        row.addView(shotColumn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(16) })

        comment.apply {
            style(Type.BODY_LARGE, theme.onSurface)
            setHint(dev.pintiv.feedback.ui.R.string.pintiv_comment_hint)
            setHintTextColor(theme.onSurfaceVariant)
            contentDescription = null
            // The keyboard's own dictation (its microphone key) keeps working: a plain multi-line text field.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            filters = arrayOf(InputFilter.LengthFilter(Draft.MAX_COMMENT_CHARS))
            gravity = Gravity.TOP or Gravity.START
            background = fieldBackground()
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setLineSpacing(0f, 1.15f)
            isVerticalScrollBarEnabled = true
            minHeight = dp(112)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            setOnFocusChangeListener { _, has -> if (has) safely("focus") { callbacks.onCommentFocused() } }
            setOnClickListener { safely("focus") { callbacks.onCommentFocused() } }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (!binding) safely("comment") { callbacks.onCommentChanged(s?.toString() ?: "") }
                }
            })
            setAccessibilityDelegate(object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) = safely("composer comment accessibility") {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    AccessibilityHint.apply(info, (host as? android.widget.TextView)?.text,
                        context.getString(dev.pintiv.feedback.ui.R.string.pintiv_comment_description))
                    if (android.os.Build.VERSION.SDK_INT >= 28) info.maxTextLength = Draft.MAX_COMMENT_CHARS
                }
            })
        }
        row.addView(comment, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(row, lp())
    }

    private fun fieldBackground(): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(theme.surface, dpF(4f), theme.primary, dp(2)))
        addState(intArrayOf(), rounded(theme.surface, dpF(4f), theme.outline, dp(1)))
    }

    private fun buildChips() {
        chips.gapX = dp(16)
        ideaChip.setOnClickListener { safely("chip") { choose(FeedbackType.IDEA) } }
        problemChip.setOnClickListener { safely("chip") { choose(FeedbackType.PROBLEM) } }
        chips.addView(ideaChip, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        chips.addView(problemChip, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(chips, lp().apply { topMargin = dp(12) })
    }

    private fun choose(t: FeedbackType) {
        val next = if ((t == FeedbackType.IDEA && ideaChip.isChecked) || (t == FeedbackType.PROBLEM && problemChip.isChecked)) null else t
        ideaChip.isChecked = next == FeedbackType.IDEA
        problemChip.isChecked = next == FeedbackType.PROBLEM
        callbacks.onTypeChosen(next)
    }

    private fun buildUpdatesRow() {
        updatesRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(66)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = ripple(rounded(theme.surfaceContainer, dpF(16f)), rounded(0xFF000000.toInt(), dpF(16f)), SheetTheme.ripple(theme))
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("updates") { callbacks.onUpdates() } }
        }
        val bell = ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.BELL, 16f, theme.onSurface))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        updatesRow.addView(bell, LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        texts.addView(TextView(context).apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_updates_title)
            style(Type.BODY_LARGE, theme.onSurface)
        })
        updatesSubtitle.apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_updates_subtitle)
            style(Type.BODY_SMALL, theme.onSurfaceVariant)
        }
        texts.addView(updatesSubtitle)
        updatesRow.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val chevron = ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.CHEVRON, 7.4f, theme.onSurface).apply { isAutoMirrored = true })
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        updatesRow.addView(chevron, LayoutParams(dp(24), dp(24)).apply { marginStart = dp(8) })
        addView(updatesRow, lp().apply { topMargin = dp(12) })
    }

    private fun buildSend() {
        send.setOnClickListener { safely("send") { callbacks.onSend() } }
        sendFrame.addView(send, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        sending.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(56)
            background = rounded(theme.primaryContainer, dpF(28f))
            isClickable = true // swallows taps while sending: nothing sends twice
            isFocusable = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = GONE
        }
        sending.addView(SpinnerView(context, theme.primary), LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        sendingText.apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_sending)
            style(Type.LABEL_LARGE, theme.onPrimaryContainer)
        }
        sending.addView(sendingText)
        sendFrame.addView(sending, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(56), Gravity.CENTER_VERTICAL))
        addView(sendFrame, lp().apply { topMargin = dp(12) })
    }

    private fun buildFailureButtons() {
        failureButtons.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
        }
        tryAgain.setOnClickListener { safely("try again") { callbacks.onTryAgain() } }
        close.setOnClickListener { safely("close") { callbacks.onClose() } }
        failureButtons.addView(tryAgain, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        failureButtons.addView(close, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) })
        addView(failureButtons, lp().apply { topMargin = dp(24) })
    }

    /**
     * Shows the draft in the state given: [expanded] is the full composer (else compact), [screenshot] the bitmap for
     * the thumbnail (null: text-only, no thumbnail).
     */
    fun bind(
        draft: Draft,
        screenshot: Bitmap?,
        expanded: Boolean,
        state: SendState,
        showUpdates: Boolean,
        signedIn: Boolean,
    ) {
        binding = true
        try {
            if (comment.text.toString() != draft.comment) {
                comment.setText(draft.comment)
                comment.setSelection(comment.text.length)
            }
        } finally {
            binding = false
        }
        val failed = state == SendState.FAILED
        val busy = state == SendState.SENDING || state == SendState.STILL_SENDING
        expandedNow = expanded
        val withThumb = expanded && screenshot != null && draft.hasScreenshot
        banner.visibility = if (failed) VISIBLE else GONE
        shotColumn.visibility = if (withThumb) VISIBLE else GONE
        thumbnail.set(if (withThumb) screenshot else null, draft.paintedMasks, draft.pin)
        comment.minHeight = dp(if (withThumb) 192 else 112)
        comment.isEnabled = !busy
        comment.setTextColor(theme.onSurface)
        val showChips = expanded && !failed
        chips.visibility = if (showChips) VISIBLE else GONE
        ideaChip.isChecked = draft.type == FeedbackType.IDEA
        problemChip.isChecked = draft.type == FeedbackType.PROBLEM
        ideaChip.isEnabled = !busy
        problemChip.isEnabled = !busy
        updatesRow.visibility = if (showChips && showUpdates) VISIBLE else GONE
        updatesRow.isEnabled = !busy
        updatesSubtitle.setText(
            if (signedIn) dev.pintiv.feedback.ui.R.string.pintiv_updates_on_subtitle else dev.pintiv.feedback.ui.R.string.pintiv_updates_subtitle,
        )
        thumbColumn.isEnabled = !busy
        removeShot.isEnabled = !busy
        sendFrame.visibility = if (failed) GONE else VISIBLE
        send.visibility = if (busy) INVISIBLE else VISIBLE
        sending.visibility = if (busy) VISIBLE else GONE
        sendingText.setText(
            if (state == SendState.STILL_SENDING) dev.pintiv.feedback.ui.R.string.pintiv_still_sending else dev.pintiv.feedback.ui.R.string.pintiv_sending,
        )
        send.isEnabled = draft.comment.isNotBlank() && !upvoting
        failureButtons.visibility = if (failed) VISIBLE else GONE
        tryAgain.isEnabled = draft.comment.isNotBlank()
        footer.visibility = if (expanded && !failed && !busy) VISIBLE else GONE
        // The offline note: on the full comment sheet, before a send or a failure (Send itself keeps its words).
        noteAllowed = expanded && !failed && !busy
        offlineNote.visibility = if (noteAllowed && offline) VISIBLE else GONE
        poweredBy.visibility = if (expanded && poweredByShown) VISIBLE else GONE
        // Only on the full comment sheet, where an upvote is taken.
        similar.visibility = if (similarItems.isNotEmpty() && expanded && !failed && !busy) VISIBLE else GONE
        footer.setText(if (draft.hasScreenshot) dev.pintiv.feedback.ui.R.string.pintiv_footer else dev.pintiv.feedback.ui.R.string.pintiv_footer_text_only)
    }

    /** Offline: whether the device has no network now (the note above Send). */
    fun setOffline(on: Boolean) {
        offline = on
        offlineNote.visibility = if (noteAllowed && offline) VISIBLE else GONE
    }

    /** Sending's text, for the announcement. */
    fun sendingLabel(): CharSequence = sendingText.text
}

/** A Material 3 filter chip, 32 dp drawn in a 48 dp touch target, with a check when selected. */
@SuppressLint("ViewConstructor")
internal class ChipView(context: Context, private val theme: PintivTheme, private val label: String) : TextView(context) {
    constructor(context: Context, theme: PintivTheme, textRes: Int) : this(context, theme, context.getString(textRes))

    var isChecked: Boolean = false
        set(value) {
            field = value
            restyle()
        }

    init {
        text = label
        gravity = Gravity.CENTER
        minHeight = dp(48)
        isClickable = true
        isFocusable = true
        compoundDrawablePadding = dp(8)
        restyle()
    }

    private fun restyle() {
        style(Type.LABEL_LARGE, if (isChecked) theme.onPrimaryContainer else theme.onSurfaceVariant)
        val inset = dp(8)
        val r = dpF(8f)
        val fill = if (isChecked) rounded(theme.primaryContainer, r) else rounded(0, r, theme.outlineVariant, dp(1))
        background = ripple(InsetDrawable(fill, 0, inset, 0, inset), InsetDrawable(rounded(0xFF000000.toInt(), r), 0, inset, 0, inset), SheetTheme.ripple(theme))
        if (isChecked) {
            val check = IconDrawable(context, Icon.CHECK, 12f, theme.onPrimaryContainer)
            check.setBounds(0, 0, dp(18), dp(18))
            setCompoundDrawablesRelative(check, null, null, null)
            setPaddingRelative(dp(8), 0, dp(16), 0)
        } else {
            setCompoundDrawablesRelative(null, null, null, null)
            setPaddingRelative(dp(16), 0, dp(16), 0)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("composer chip accessibility") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        info.isChecked = isChecked
        info.className = "android.widget.CompoundButton"
    }
}

/** The screenshot's thumbnail: the masked image, the person's masks in black and the pin, fit in its box. */
internal class ThumbnailView(context: Context, theme: PintivTheme) : View(context) {
    private var bitmap: Bitmap? = null
    private var masks: List<NormalizedRect> = emptyList()
    private var pin: NormalizedPoint? = null
    // The pin as on the screen: pintiv blue, also on the dark sheet (whose primary is the lighter tone for buttons).
    private val pinDrawing = PinDrawing(context, SheetTheme.pinColor(theme), sizeDp = 16f)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val maskPaint = Paint().apply { color = 0xFF121214.toInt() }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.outlineVariant; style = Paint.Style.STROKE; strokeWidth = context.dpF(1f)
    }
    private val bg = Paint().apply { color = theme.surface }
    private val clip = android.graphics.Path()
    private val m = Matrix()
    private val box = RectF()

    fun set(b: Bitmap?, masks: List<NormalizedRect>, pin: NormalizedPoint?) {
        bitmap = b
        this.masks = ArrayList(masks)
        this.pin = pin
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        safely("thumbnail") {
            val r = dpF(12f)
            box.set(0f, 0f, width.toFloat(), height.toFloat())
            clip.reset()
            clip.addRoundRect(box, r, r, android.graphics.Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)
            canvas.drawRect(box, bg)
            val b = bitmap
            if (b != null && !b.isRecycled && b.width > 0 && b.height > 0) {
                val s = minOf(width / b.width.toFloat(), height / b.height.toFloat())
                val dx = (width - b.width * s) / 2f
                val dy = (height - b.height * s) / 2f
                m.setScale(s, s)
                m.postTranslate(dx, dy)
                canvas.drawBitmap(b, m, paint)
                val iw = b.width * s
                val ih = b.height * s
                for (mk in masks) canvas.drawRect(dx + mk.left * iw, dy + mk.top * ih, dx + mk.right * iw, dy + mk.bottom * ih, maskPaint)
                pin?.let { p -> pinDrawing.draw(canvas, dx + p.x.toFloat() * iw, dy + p.y.toFloat() * ih, 1f, 1f) }
            }
            canvas.restore()
            box.inset(border.strokeWidth / 2f, border.strokeWidth / 2f)
            canvas.drawRoundRect(box, r, r, border)
        }
    }
}

/** Lays its children out in a row and wraps to a new row when they don't fit (the chips at large font sizes). */
internal class WrapRow(context: Context) : ViewGroup(context) {
    var gapX: Int = 0
    var gapY: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            val maxW = MeasureSpec.getSize(widthMeasureSpec).let { if (it == 0) Int.MAX_VALUE else it } - paddingLeft - paddingRight
            var x = 0
            var y = 0
            var rowH = 0
            var widest = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                c.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                if (x > 0 && x + c.measuredWidth > maxW) {
                    x = 0
                    y += rowH + gapY
                    rowH = 0
                }
                x += c.measuredWidth + gapX
                widest = maxOf(widest, x - gapX)
                rowH = maxOf(rowH, c.measuredHeight)
            }
            val w = resolveSize(widest + paddingLeft + paddingRight, widthMeasureSpec)
            setMeasuredDimension(w, resolveSize(y + rowH + paddingTop + paddingBottom, heightMeasureSpec))
        } catch (t: Throwable) {
            setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
            failed("composer chips measure", t)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = safely("composer chips layout") {
        val maxW = r - l - paddingLeft - paddingRight
        var x = 0
        var y = 0
        var rowH = 0
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            if (x > 0 && x + c.measuredWidth > maxW) {
                x = 0
                y += rowH + gapY
                rowH = 0
            }
            val left = if (rtl) r - l - paddingRight - x - c.measuredWidth else paddingLeft + x
            c.layout(left, paddingTop + y, left + c.measuredWidth, paddingTop + y + c.measuredHeight)
            x += c.measuredWidth + gapX
            rowH = maxOf(rowH, c.measuredHeight)
        }
    }
}
