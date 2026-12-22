package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

/**
 * The dock (Material): no comment sheet. A bar on the keyboard (the overlay's bottom inset
 * follows the keyboard, as `imePadding` does) with the attachment chips (Screenshot, Updates) above a rounded field
 * and a round Send. Enter adds a line; Send sends. Its failure line and the offline note sit above the chips.
 */
@SuppressLint("ViewConstructor")
internal class DockView(
    context: Context,
    private val theme: PintivTheme,
    private val callbacks: Callbacks,
    onPoweredBy: () -> Unit = {},
    private val onSimilarUpvote: (SimilarEntry) -> Unit = {},
) : LinearLayout(context) {
    interface Callbacks {
        fun onCommentFocused()
        fun onCommentChanged(text: String)
        fun onSend()
        fun onTryAgain()

        /** The Screenshot chip: with a screenshot on, it asks first (the confirm dialog). */
        fun onScreenshotChip()
        fun onUpdates()

        /** The Images chip or the "+" tile: the Photo Picker, for the images still allowed. */
        fun onImagesChip()
        fun onRemoveImage(index: Int)

        /** The Draw chip: the drawing tools, on the frozen screen. */
        fun onDrawChip()

        /** ⋯'s type: "Something's wrong", "An idea", or none. */
        fun onTypeChosen(type: FeedbackType?)

        /** ⋯ opened or closed its type row (as any other chip, it closes the Updates popover). */
        fun onMoreChip() = Unit
    }

    private val errorLine = TextView(context)
    val offlineNote = OfflineNoteView(context, theme)
    private val chips = WrapRow(context)
    val screenshotChip = DockChip(context, theme, R.string.pintiv_chip_screenshot, DockChip.Glyph.IMAGE)
    val updatesChip = DockChip(context, theme, R.string.pintiv_chip_updates, DockChip.Glyph.BELL)
    val imagesChip = DockChip(context, theme, R.string.pintiv_chip_images, DockChip.Glyph.CLIP)
    val drawChip = DockChip(context, theme, R.string.pintiv_chip_draw, DockChip.Glyph.PEN)
    val moreChip = DockChip(context, theme, R.string.pintiv_chip_more, null)
    private val imagesRow = LinearLayout(context)

    /** ⋯'s row: the optional type. */
    private val typeRow = WrapRow(context)
    val problemChip = ChipView(context, theme, R.string.pintiv_type_problem)
    val ideaChip = ChipView(context, theme, R.string.pintiv_type_idea_dock)
    private var typeOpen = false

    /** Similar feedback: one line above the field, with its upvote, once there's a match (from 12 characters). */
    val similarLine = LinearLayout(context)
    private val similarText = TextView(context)
    val similarUpvote = TextView(context)
    private var similarItem: SimilarEntry? = null
    private val fieldRow = LinearLayout(context)
    val comment = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    val send = RoundSendButton(context, theme)
    private var binding = false
    private var failed = false
    private var offline = false

    /** "Powered by pintiv", under the field when the config keeps it on. */
    val poweredBy = PoweredByFooter(context, theme) { safely("powered by") { onPoweredBy() } }
    var poweredByShown: Boolean = false

    init {
        orientation = VERTICAL
        setBackgroundColor(theme.surface)
        // A hairline above the dock, as in the frames.
        background = android.graphics.drawable.LayerDrawable(
            arrayOf(android.graphics.drawable.ColorDrawable(theme.outlineVariant), android.graphics.drawable.ColorDrawable(theme.surface)),
        ).apply { setLayerInset(1, 0, dp(1), 0, 0) }
        setPadding(dp(12), dp(12), dp(12), dp(12))
        isClickable = true // taps on the dock never reach the frozen screen (they'd move the pin)
        contentDescription = null
        errorLine.apply {
            setText(R.string.pintiv_error_send)
            style(Type.BODY_MEDIUM, theme.onErrorContainer)
            background = rounded(theme.errorContainer, dpF(12f))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = GONE
        }
        addView(errorLine, lp().apply { bottomMargin = dp(8) })
        buildSimilarLine()
        addView(offlineNote, lp().apply { bottomMargin = dp(8) })
        offlineNote.visibility = GONE
        chips.gapX = dp(8)
        chips.gapY = dp(4)
        screenshotChip.setOnClickListener { safely("screenshot chip") { callbacks.onScreenshotChip() } }
        updatesChip.setOnClickListener { safely("updates chip") { callbacks.onUpdates() } }
        chips.addView(screenshotChip, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        imagesChip.setOnClickListener { safely("images chip") { callbacks.onImagesChip() } }
        // The frames' order: Screenshot, Images, (Draw), Updates.
        chips.addView(imagesChip, 1, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        drawChip.setOnClickListener { safely("draw chip") { callbacks.onDrawChip() } }
        chips.addView(drawChip, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        chips.addView(updatesChip, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        moreChip.contentDescription = context.getString(R.string.pintiv_chip_more_description)
        moreChip.setOnClickListener { safely("more chip") { callbacks.onMoreChip(); typeOpen = !typeOpen; typeRow.visibility = if (typeOpen) VISIBLE else GONE; moreChip.isChecked = typeOpen || chosenType != null } }
        chips.addView(moreChip, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(chips, lp().apply { bottomMargin = dp(4) })
        typeRow.gapX = dp(8)
        problemChip.setOnClickListener { safely("type") { choose(FeedbackType.PROBLEM) } }
        ideaChip.setOnClickListener { safely("type") { choose(FeedbackType.IDEA) } }
        typeRow.addView(problemChip, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        typeRow.addView(ideaChip, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        typeRow.visibility = GONE
        addView(typeRow, lp().apply { bottomMargin = dp(4) })
        imagesRow.orientation = HORIZONTAL
        imagesRow.visibility = GONE
        addView(imagesRow, lp().apply { bottomMargin = dp(4) })
        buildField()
    }

    private fun lp() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

    private var chosenType: FeedbackType? = null

    /** Opens ⋯'s row (the type), as a tap on ⋯ does. */
    fun openTypeRow() {
        if (typeOpen) return
        typeOpen = true
        typeRow.visibility = if (chips.visibility == VISIBLE) VISIBLE else GONE
        moreChip.isChecked = true
    }

    private fun choose(t: FeedbackType) {
        val next = if (chosenType == t) null else t
        chosenType = next
        problemChip.isChecked = next == FeedbackType.PROBLEM
        ideaChip.isChecked = next == FeedbackType.IDEA
        moreChip.isChecked = typeOpen || next != null
        callbacks.onTypeChosen(next)
    }

    private fun buildSimilarLine() {
        similarLine.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(theme.surfaceContainer, dpF(12f))
            setPaddingRelative(dp(12), 0, dp(4), 0)
            minimumHeight = dp(48)
            visibility = GONE
        }
        similarText.apply {
            style(Type.BODY_MEDIUM, theme.onSurface)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        similarLine.addView(similarText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        similarUpvote.apply {
            style(Type.LABEL_LARGE, theme.primary)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, dpF(20f)), SheetTheme.ripple(theme))
            setOnClickListener { safely("similar upvote") { similarItem?.let { onSimilarUpvote(it) } } }
        }
        similarLine.addView(similarUpvote, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(similarLine, lp().apply { bottomMargin = dp(8) })
    }

    /** The similar line: the best match, or none. */
    fun setSimilar(items: List<SimilarEntry>, comment: String) {
        val first = items.firstOrNull()
        similarItem = first
        val on = first != null && DockRules.similarLineVisible(comment, items.size)
        similarLine.visibility = if (on) VISIBLE else GONE
        if (first == null) return
        similarText.text = context.getString(R.string.pintiv_similar_line, first.preview)
        similarUpvote.text = context.getString(R.string.pintiv_similar_line_upvote, first.upvotes)
        similarUpvote.contentDescription = context.getString(R.string.pintiv_similar_upvote, first.upvotes)
    }

    private fun buildField() {
        fieldRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM
            background = rounded(theme.surfaceContainer, dpF(28f))
            setPadding(dp(16), dp(4), dp(4), dp(4))
        }
        comment.apply {
            style(Type.BODY_LARGE, theme.onSurface)
            setHint(R.string.pintiv_dock_hint)
            setHintTextColor(theme.onSurfaceVariant)
            // Enter adds a line (a multi-line field with no action key); Send is the round button.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            filters = arrayOf(InputFilter.LengthFilter(Draft.MAX_COMMENT_CHARS))
            maxLines = DockRules.FIELD_MAX_LINES
            isVerticalScrollBarEnabled = true
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            background = null
            setPadding(0, dp(10), dp(8), dp(10))
            minHeight = dp(48)
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setOnFocusChangeListener { _, has -> if (has && !droppingFocus) safely("dock focus") { callbacks.onCommentFocused() } }
            setOnClickListener { safely("dock focus") { callbacks.onCommentFocused() } }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (!binding) safely("dock comment") { callbacks.onCommentChanged(s?.toString() ?: "") }
                }
            })
            setAccessibilityDelegate(object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    safely("dock field accessibility") {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        AccessibilityHint.apply(info, (host as? android.widget.TextView)?.text, context.getString(R.string.pintiv_dock_description))
                        if (android.os.Build.VERSION.SDK_INT >= 28) info.maxTextLength = Draft.MAX_COMMENT_CHARS
                    }
                }
            })
        }
        fieldRow.addView(comment, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        send.setOnClickListener { safely("dock send") { if (failed) callbacks.onTryAgain() else callbacks.onSend() } }
        fieldRow.addView(send, LayoutParams(dp(48), dp(48)))
        addView(fieldRow, lp().apply { topMargin = dp(4) })
        addView(poweredBy, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(2)
        })
        poweredBy.visibility = GONE
    }

    /** The images now, as thumbnails with ✕, and "+" while there's room. */
    private var shownImages: List<PickedImage> = emptyList()
    private var imagesBusy = false

    private fun bindImages(images: List<PickedImage>, busy: Boolean) {
        val n = images.size
        val max = ImageRules.MAX_IMAGES
        imagesChip.text = if (n == 0) context.getString(R.string.pintiv_chip_images) else context.getString(R.string.pintiv_chip_images_count, n, max)
        imagesChip.isChecked = n > 0
        imagesChip.isEnabled = !busy && n < max
        imagesChip.contentDescription = context.getString(R.string.pintiv_chip_images_description, n, max)
        if (images == shownImages && busy == imagesBusy) return
        shownImages = ArrayList(images)
        imagesBusy = busy
        imagesRow.removeAllViews()
        images.forEachIndexed { i, img ->
            val tile = ImageTile(context, theme, img, i) { safely("remove image") { callbacks.onRemoveImage(i) } }
            tile.removeButton.isEnabled = !busy
            imagesRow.addView(tile, LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(8) })
        }
        if (n in 1 until max) {
            val add = FrameLayout(context).apply {
                background = ripple(rounded(theme.surfaceContainer, dpF(12f), theme.outline, dp(1)), rounded(Color.BLACK, dpF(12f)), SheetTheme.ripple(theme))
                isClickable = true
                isFocusable = true
                isEnabled = !busy
                contentDescription = context.getString(R.string.pintiv_image_add_description)
                setOnClickListener { safely("add image") { callbacks.onImagesChip() } }
                addView(ImageView(context).apply {
                    setImageDrawable(IconDrawable(context, Icon.PLUS, 14f, theme.onSurfaceVariant))
                    scaleType = ImageView.ScaleType.CENTER
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }
            imagesRow.addView(add, LayoutParams(dp(64), dp(64)))
        }
        imagesRow.visibility = if (n > 0) VISIBLE else GONE
    }

    /** Shows [draft] in [state]: the text, the chips' states, Send's. */
    fun bind(draft: Draft, state: SendState, updates: UpdatesChip, upvoting: Boolean, drawingOn: Boolean = false) {
        binding = true
        try {
            if (comment.text.toString() != draft.comment) {
                comment.setText(draft.comment)
                comment.setSelection(comment.text.length)
            }
        } finally {
            binding = false
        }
        failed = state == SendState.FAILED
        val busy = state == SendState.SENDING || state == SendState.STILL_SENDING
        errorLine.visibility = if (failed) VISIBLE else GONE
        offlineNote.visibility = if (offline && !failed && !busy) VISIBLE else GONE
        poweredBy.visibility = if (poweredByShown && !busy) VISIBLE else GONE
        comment.isEnabled = !busy
        screenshotChip.isChecked = draft.hasScreenshot
        screenshotChip.visibility = if (draft.hasScreenshot) VISIBLE else GONE
        screenshotChip.isEnabled = !busy
        screenshotChip.contentDescription = context.getString(
            if (draft.hasScreenshot) R.string.pintiv_chip_screenshot_on_description else R.string.pintiv_chip_screenshot_off_description,
        )
        bindUpdates(updates, busy)
        bindImages(draft.images, busy)
        drawChip.visibility = if (drawingOn && draft.hasScreenshot) VISIBLE else GONE
        drawChip.isChecked = draft.drawing.marks.isNotEmpty() || draft.drawing.hides.isNotEmpty()
        drawChip.isEnabled = !busy
        chosenType = draft.type
        problemChip.isChecked = draft.type == FeedbackType.PROBLEM
        ideaChip.isChecked = draft.type == FeedbackType.IDEA
        moreChip.isChecked = typeOpen || draft.type != null
        // The chips once there's text, as on the web and iOS.
        val chipsOn = DockRules.chipsVisible(draft.comment, draft.images.size)
        chips.visibility = if (chipsOn) VISIBLE else GONE
        typeRow.visibility = if (chipsOn && typeOpen) VISIBLE else GONE
        if (!chipsOn) imagesRow.visibility = GONE
        send.setBusy(busy)
        send.isEnabled = DockRules.sendEnabled(draft.comment, busy, upvoting)
    }

    /**
     * The Updates chip: pintiv's sign-in ("Updates", then on once signed in), or, for a person the app's identity covers,
     * "Updates ✓" while on (outlined in the accent, a tap shows where they go) and "Updates" once turned off.
     */
    private fun bindUpdates(updates: UpdatesChip, busy: Boolean) {
        updatesChip.visibility = if (updates == UpdatesChip.HIDDEN) GONE else VISIBLE
        updatesChip.outlined = updates == UpdatesChip.APP_ON
        updatesChip.isChecked = updates == UpdatesChip.SIGNED_IN || updates == UpdatesChip.APP_ON
        val label = if (updates == UpdatesChip.APP_ON) R.string.pintiv_chip_updates_app_on else R.string.pintiv_chip_updates
        val labelText = context.getString(label)
        if (updatesChip.text.toString() != labelText) updatesChip.text = labelText
        updatesChip.isEnabled = !busy && updates != UpdatesChip.SIGNED_IN
        updatesChip.contentDescription = context.getString(
            when (updates) {
                UpdatesChip.SIGNED_IN -> R.string.pintiv_chip_updates_on_description
                UpdatesChip.APP_ON -> R.string.pintiv_chip_updates_app_on_description
                UpdatesChip.APP_OFF -> R.string.pintiv_chip_updates_app_off_description
                UpdatesChip.SIGN_IN, UpdatesChip.HIDDEN -> R.string.pintiv_chip_updates_off_description
            },
        )
    }

    /** Whether the chips show now. */
    val chipsShown: Boolean get() = chips.visibility == VISIBLE

    fun setOffline(on: Boolean) {
        offline = on
        offlineNote.visibility = if (offline && !failed) VISIBLE else GONE
    }

    /**
     * Drops the field's focus without reopening the comment field: before Android 9 (API 28), `clearFocus()` gives the
     * focus straight back to the first view that takes it in touch mode, which is this field, and its focus would set
     * the stage back to composing (a tap above the dock, or TalkBack's Lower, never lowered it).
     */
    fun dropFocus() {
        droppingFocus = true
        try {
            comment.clearFocus()
        } finally {
            droppingFocus = false
        }
    }

    private var droppingFocus = false

    /** Runs after the keyboard has had time to rise (the overlay re-checks that the pin stays above the dock). */
    var onKeyboardSettled: (() -> Unit)? = null

    private val keyboardSettled = Runnable { safely("keyboard settled") { onKeyboardSettled?.invoke() } }

    /** Set while the field waits for its window's focus to ask for the keyboard (see [focusField]). */
    private var focusWaiter: android.view.ViewTreeObserver.OnWindowFocusChangeListener? = null

    fun focusField() {
        comment.requestFocus()
        if (onKeyboardSettled != null) {
            removeCallbacks(keyboardSettled)
            postDelayed(keyboardSettled, KEYBOARD_SETTLE_MILLIS)
        }
        // The system ignores a keyboard request for a window that doesn't have the input focus yet ("not served"): a
        // dock shown again after the activity's recreation (a rotation) asks right after its window is added. It then
        // asks once that window gets the focus, or the keyboard never comes back.
        if (comment.hasWindowFocus()) showKeyboard() else showKeyboardOnWindowFocus()
    }

    private fun showKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(comment, 0)
        } catch (_: Throwable) {
        }
    }

    private fun showKeyboardOnWindowFocus() {
        if (focusWaiter != null) return
        val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                safely("dock keyboard") {
                    // Removed after this dispatch (the observer's listener list is being walked).
                    post { safely("dock keyboard") { dropFocusWaiter() } }
                    if (comment.isFocused) showKeyboard()
                }
            }
        }
        try {
            val observer = comment.viewTreeObserver
            observer.addOnWindowFocusChangeListener(listener)
            focusWaiter = listener
            focusWaiterObserver = observer
        } catch (_: Throwable) {
        }
    }

    /** The observer [focusWaiter] was added to: a view detached from its window hands out a new, empty one. */
    private var focusWaiterObserver: android.view.ViewTreeObserver? = null

    private fun dropFocusWaiter() {
        val listener = focusWaiter ?: return
        val observer = focusWaiterObserver
        focusWaiter = null
        focusWaiterObserver = null
        try {
            if (observer != null && observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        } catch (_: Throwable) {
        }
    }

    /** Whether the field waits for its window's focus to ask for the keyboard (tests). */
    internal val awaitsWindowFocus: Boolean get() = focusWaiter != null

    override fun onDetachedFromWindow() {
        safely("dock detach") {
            dropFocusWaiter()
            removeCallbacks(keyboardSettled)
        }
        super.onDetachedFromWindow()
    }
}

private const val KEYBOARD_SETTLE_MILLIS = 450L

/** The dock's round Send: pintiv's filled button with an arrow, a spinner while sending. A 48 dp target. */
@SuppressLint("ViewConstructor")
internal class RoundSendButton(context: Context, private val theme: PintivTheme) : FrameLayout(context) {
    private val arrowOn = IconDrawable(context, Icon.ARROW_UP, 16f, theme.onPrimary)
    private val arrowOff = IconDrawable(context, Icon.ARROW_UP, 16f, theme.onSurfaceVariant)
    private val arrow = ImageView(context)
    private val spinner = SpinnerView(context, theme.onPrimary)
    private var busy = false

    init {
        isClickable = true
        isFocusable = true
        arrow.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(arrow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(spinner, LayoutParams(dp(20), dp(20), Gravity.CENTER))
        spinner.visibility = GONE
        restyle()
    }

    fun setBusy(on: Boolean) {
        busy = on
        restyle()
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        restyle()
    }

    private fun restyle() {
        val on = isEnabled || busy
        background = ripple(
            android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(if (on) theme.primary else theme.outlineVariant)
            },
            android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Color.BLACK) },
        )
        arrow.setImageDrawable(if (on) arrowOn else arrowOff)
        arrow.scaleType = ImageView.ScaleType.CENTER
        arrow.visibility = if (busy) INVISIBLE else VISIBLE
        spinner.visibility = if (busy) VISIBLE else GONE
        contentDescription = context.getString(if (busy) R.string.pintiv_dock_sending_description else R.string.pintiv_dock_send_description)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("dock arrow accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Button"
        }
    }
}

/**
 * A Material 3 filter chip for the dock (Screenshot, Updates): 32 dp drawn in a 48 dp target, an icon before the
 * label, filled in pintiv's container color while on.
 */
@SuppressLint("ViewConstructor")
internal class DockChip(context: Context, private val theme: PintivTheme, labelRes: Int, private val glyph: Glyph?) : TextView(context) {
    enum class Glyph { IMAGE, BELL, CLIP, PEN }

    var isChecked: Boolean = false
        set(value) {
            field = value
            restyle()
        }

    /** While checked: outlined in the accent, the label in the accent too (the Updates chip covered by the app). */
    var outlined: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            restyle()
        }

    init {
        text = context.getString(labelRes)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        isClickable = true
        isFocusable = true
        compoundDrawablePadding = dp(8)
        restyle()
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled || isChecked) 1f else 0.6f
    }

    private fun restyle() {
        val accent = isChecked && outlined
        val fg = when {
            accent -> theme.primary
            isChecked -> theme.onPrimaryContainer
            else -> theme.onSurfaceVariant
        }
        style(Type.LABEL_LARGE, fg)
        val inset = dp(8)
        val r = dpF(8f)
        val fill = when {
            accent -> rounded(theme.primaryContainer, r, theme.primary, dp(1))
            isChecked -> rounded(theme.primaryContainer, r)
            else -> rounded(theme.surfaceContainer, r, theme.outlineVariant, dp(1))
        }
        background = ripple(
            android.graphics.drawable.InsetDrawable(fill, 0, inset, 0, inset),
            android.graphics.drawable.InsetDrawable(rounded(Color.BLACK, r), 0, inset, 0, inset),
            SheetTheme.ripple(theme),
        )
        val icon = when (glyph) {
            Glyph.IMAGE -> IconDrawable(context, Icon.IMAGE, 18f, fg)
            Glyph.BELL -> IconDrawable(context, Icon.BELL, 14f, fg)
            Glyph.CLIP -> IconDrawable(context, Icon.ATTACH, 20f, fg)
            Glyph.PEN -> IconDrawable(context, Icon.EDIT, 18f, fg)
            null -> null
        }
        icon?.setBounds(0, 0, dp(18), dp(18))
        setCompoundDrawablesRelative(icon, null, null, null)
        // "Updates ✓" takes the room its check needs from the padding, so the chips' row doesn't reflow when it turns.
        if (accent) {
            compoundDrawablePadding = dp(2)
            setPaddingRelative(dp(8), 0, dp(6), 0)
        } else {
            compoundDrawablePadding = dp(8)
            setPaddingRelative(if (icon == null) dp(14) else dp(12), 0, dp(14), 0)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("dock chip accessibility") {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isCheckable = true
            info.isChecked = isChecked
            info.className = "android.widget.CompoundButton"
        }
    }
}

/** An added image in the dock: its thumbnail, rounded, with a ✕ to remove it (a 48 dp target). */
@SuppressLint("ViewConstructor")
internal class ImageTile(context: Context, theme: PintivTheme, image: PickedImage, index: Int, onRemove: () -> Unit) : FrameLayout(context) {
    val removeButton = ImageView(context)

    init {
        clipChildren = false
        val pic = ImageView(context).apply {
            setImageBitmap(image.thumbnail)
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) =
                    safely("dock tile outline") { outline.setRoundRect(0, 0, view.width, view.height, view.dpF(12f)) }
            }
            background = rounded(theme.surfaceContainer, dpF(12f))
        }
        addView(pic, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        removeButton.apply {
            val dot = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(theme.inverseSurface)
                setStroke(dp(2), Color.WHITE)
            }
            val icon = IconDrawable(context, Icon.CLOSE, 9f, theme.inverseOnSurface)
            setImageDrawable(android.graphics.drawable.LayerDrawable(arrayOf(dot, icon)).apply {
                // A 22 dp dot in the target's top right corner (the thumbnail's).
                setLayerInset(0, dp(22), dp(4), dp(4), dp(22))
                setLayerInset(1, dp(22), dp(4), dp(4), dp(22))
            })
            scaleType = ImageView.ScaleType.FIT_XY
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.pintiv_image_remove_description, index + 1)
            setOnClickListener { onRemove() }
        }
        // A 48 dp target in the thumbnail's top right corner, its dot at the corner as in the frame.
        addView(removeButton, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END))
    }
}

/**
 * The Sent toast (as a Material snackbar): "Sent", Undo and ✕, on the inverse surface, above the Done bar.
 * A polite live region: TalkBack reads it once.
 */
@SuppressLint("ViewConstructor")
internal class SentToastView(
    context: Context,
    theme: PintivTheme,
    onUndo: () -> Unit,
    onDismiss: () -> Unit,
) : LinearLayout(context) {
    val message = TextView(context)
    val undo = TextView(context)
    val dismiss = ImageView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(theme.inverseSurface, dpF(16f))
        elevation = dpF(6f)
        setPaddingRelative(dp(20), dp(4), dp(4), dp(4))
        minimumHeight = dp(48)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        message.apply {
            setText(R.string.pintiv_toast_sent)
            style(Type.BODY_LARGE, theme.inverseOnSurface)
        }
        addView(message, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        undo.apply {
            setText(R.string.pintiv_toast_undo)
            style(Type.LABEL_LARGE, theme.inverseOnSurface)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(64)
            setPadding(dp(12), 0, dp(12), 0)
            val chip = rounded(Color.argb(36, 255, 255, 255), dpF(10f))
            background = ripple(android.graphics.drawable.InsetDrawable(chip, 0, dp(6), 0, dp(6)), android.graphics.drawable.InsetDrawable(rounded(Color.BLACK, dpF(10f)), 0, dp(6), 0, dp(6)), 0x33FFFFFF)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.pintiv_toast_undo_description)
            setOnClickListener { safely("undo") { onUndo() } }
        }
        addView(undo, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        dismiss.apply {
            setImageDrawable(IconDrawable(context, Icon.CLOSE, 12f, theme.inverseOnSurface))
            scaleType = ImageView.ScaleType.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.pintiv_toast_dismiss_description)
            background = ripple(null, android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Color.BLACK) }, 0x33FFFFFF)
            setOnClickListener { safely("toast dismiss") { onDismiss() } }
        }
        addView(dismiss, LayoutParams(dp(48), dp(48)))
    }

    /** Shows [textRes]; Undo only while it can still be used. */
    fun show(textRes: Int, withUndo: Boolean) {
        message.setText(textRes)
        undo.visibility = if (withUndo) VISIBLE else GONE
    }
}

/** The Done bar: "✓ Done" and "Tap anywhere to comment again", on the inverse surface. Pin mode stays on. */
@SuppressLint("ViewConstructor")
internal class DoneBarView(context: Context, theme: PintivTheme, onDone: () -> Unit) : LinearLayout(context) {
    val done = TextView(context)
    val hint = TextView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(theme.inverseSurface, dpF(28f))
        elevation = dpF(6f)
        setPaddingRelative(dp(6), dp(6), dp(20), dp(6))
        done.apply {
            text = "✓ " + context.getString(R.string.pintiv_done)
            style(Type.LABEL_BUTTON, theme.onPrimary)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), 0, dp(16), 0)
            background = ripple(rounded(theme.primary, dpF(24f)), rounded(Color.BLACK, dpF(24f)), 0x33FFFFFF)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.pintiv_done_description)
            setOnClickListener { safely("done") { onDone() } }
        }
        addView(done, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        hint.apply {
            setText(R.string.pintiv_comment_again)
            style(Type.BODY_LARGE, theme.inverseOnSurface)
        }
        addView(hint, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    }
}

/**
 * The comments sent in this pin-mode session, as your pins where they were: your initial when you're
 * identified, else a person icon. Display only: a sibling over the frozen screen, never in a screenshot.
 */
internal class SentMarkersView(
    context: Context,
    private val theme: PintivTheme,
    private val initial: () -> String?,
    private val place: (NormalizedPoint, FloatArray) -> Boolean,
) : View(context) {
    var markers: List<SentComment> = emptyList()
        set(value) {
            field = ArrayList(value)
            invalidate()
            contentDescription = if (value.any { it.shown }) context.getString(R.string.pintiv_your_pin_person) else null
        }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.primary }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = context.dpF(2f) }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(40, 0, 0, 0) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.onPrimary
        textAlign = Paint.Align.CENTER
        textSize = context.dpF(13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val mark = MarkAvatarDrawable.you(context, theme, 28f)
    private val out = FloatArray(2)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        safely("sent markers") {
            val r = dpF(14f)
            // Your pins: pintiv's mark, white on brand blue (the design's rule), also when your initial is known.
            val half = r.toInt()
            for (m in markers) {
                if (!m.shown) continue
                val p = m.pin ?: continue
                if (!place(p, out)) continue
                val cx = out[0]
                val cy = out[1] - r
                canvas.drawCircle(cx, cy + dpF(2f), r + dpF(1f), shadow)
                canvas.drawCircle(cx, cy, r + dpF(2f), ring)
                mark.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
                mark.draw(canvas)
            }
        }
    }
}

/**
 * A sent pin's tap target: 48 dp over its marker, drawing nothing. A tap opens its thread (or
 * Sample feedback's "Your feedback" box); TalkBack reads it as your pin, as the pins already on the server.
 */
@SuppressLint("ViewConstructor")
internal class SentPinTarget(context: Context, val sent: SentComment, onTap: () -> Unit) : View(context) {
    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.pintiv_your_pin_description, InstantPins.preview(sent.comment))
        setOnClickListener { onTap() }
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) = safely("sent pin accessibility") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.addAction(
            android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.pintiv_pin_open_action),
            ),
        )
    }
}

/**
 * The screenshot's confirm, as a Material dialog: the question, why, and its answers stacked: "Remove
 * anyway" (a text button in the error color), "Hide part" (tonal) and, at the bottom, "Keep it", the filled brand
 * button and the default (back and a tap outside keep it too).
 */
@SuppressLint("ViewConstructor")
internal class ScreenshotConfirmView(
    context: Context,
    theme: PintivTheme,
    hidePart: Boolean,
    onChoice: (ScreenshotChoice) -> Unit,
) : FrameLayout(context) {
    val card = LinearLayout(context)
    val keep = PintivButton(context, theme, ButtonKind.FILLED, R.string.pintiv_shot_confirm_keep, 48, Type.LABEL_BUTTON)
    val hide = PintivButton(context, theme, ButtonKind.TONAL, R.string.pintiv_shot_confirm_hide, 48, Type.LABEL_BUTTON)
    val remove = PintivButton(context, theme, ButtonKind.TEXT, R.string.pintiv_shot_confirm_remove, 48, Type.LABEL_BUTTON)

    init {
        setBackgroundColor(Color.argb(82, 0, 0, 0))
        isClickable = true
        setOnClickListener { safely("shot confirm outside") { onChoice(DockRules.screenshotDefault) } }
        card.apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(theme.surface, dpF(28f))
            elevation = dpF(6f)
            setPadding(dp(24), dp(24), dp(24), dp(20))
            isClickable = true // a tap on the card isn't a tap outside
            if (android.os.Build.VERSION.SDK_INT >= 28) isScreenReaderFocusable = false
        }
        val title = TextView(context).apply {
            setText(R.string.pintiv_shot_confirm_title)
            style(Type.HEADLINE_SMALL, theme.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
        card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val body = TextView(context).apply {
            setText(R.string.pintiv_shot_confirm_body)
            style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
            setLineSpacing(0f, 1.15f)
        }
        card.addView(body, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        remove.setTextColor(SheetTheme.errorText(theme))
        remove.setOnClickListener { safely("shot remove") { onChoice(ScreenshotChoice.REMOVE) } }
        hide.setOnClickListener { safely("shot hide") { onChoice(ScreenshotChoice.HIDE_PART) } }
        keep.setOnClickListener { safely("shot keep") { onChoice(ScreenshotChoice.KEEP) } }
        val buttons = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        card.addView(remove, LinearLayout.LayoutParams(buttons).apply { topMargin = dp(16) })
        if (hidePart) card.addView(hide, LinearLayout.LayoutParams(buttons).apply { topMargin = dp(8) })
        card.addView(keep, LinearLayout.LayoutParams(buttons).apply { topMargin = dp(8) })
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = dp(24)
            rightMargin = dp(24)
        })
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // The default answer has focus, so Enter or a switch keeps the screenshot.
        safely("screenshot confirm attach") { post { safely("shot confirm focus") { keep.requestFocus() } } }
    }
}
