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
 * The comment sheet: a rounded sheet whose background runs to the screen's bottom
 * edge, behind the keyboard and the navigation bar (the overlay pads its content above them), so the app never shows
 * between or through them. From the top: the grabber, the field, then the round buttons under it (Screenshot, Images,
 * Draw, Updates) with × and Send on the right; [CommentSheetLook]'s sizes and colors. Enter adds a line; Send sends. The
 * failure line, the similar line, the offline note and the added images sit between the grabber and the field.
 * × and the grabber close the sheet and the keyboard with pin mode still on: the pin lifts, what's written is kept,
 * and the next tap drops the pin again and opens the sheet with it.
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

        /** Screenshot: with a screenshot on, it asks first (the confirm dialog). */
        fun onScreenshotChip()
        fun onUpdates()

        /** Images or the "+" tile: the Photo Picker, for the images still allowed. */
        fun onImagesChip()
        fun onRemoveImage(index: Int)

        /** Draw: the drawing tools, on the frozen screen. */
        fun onDrawChip()

        /** ×: the sheet and the keyboard close, pin mode stays on, and the comment is kept for the pin's next drop. */
        fun onCloseComment() = Unit

        /** The grabber dragged down (or tapped): as ×. False when the sheet can't close now (it springs back). */
        fun onGrabberClose(): Boolean = false
    }

    /** The sheet's colors: the design's light ones, or its dark ones in the dark theme. */
    val colors: CommentSheetColors = CommentSheetLook.colors(theme, SheetTheme.isDark(theme), SheetTheme.pinColor(theme))

    private val errorLine = TextView(context)
    val offlineNote = OfflineNoteView(context, theme)
    val grabber = SheetGrabber(context, colors)
    private val toggles = WrapRow(context)
    private val buttonRow = LinearLayout(context)
    val screenshotChip = SheetRoundButton(context, colors, SheetGlyph.IMAGE, SheetRoundButton.Style.TOGGLE)
    val imagesChip = SheetRoundButton(context, colors, SheetGlyph.CLIP, SheetRoundButton.Style.TOGGLE)
    val drawChip = SheetRoundButton(context, colors, SheetGlyph.PEN, SheetRoundButton.Style.TOGGLE)
    val updatesChip = SheetRoundButton(context, colors, SheetGlyph.BELL, SheetRoundButton.Style.TOGGLE)
    val closeButton = SheetRoundButton(context, colors, SheetGlyph.CLOSE, SheetRoundButton.Style.RING)
    val send = SheetRoundButton(context, colors, SheetGlyph.ARROW_UP, SheetRoundButton.Style.FILLED)
    private val sendSpinner = SpinnerView(context, colors.sendIcon)
    private val imagesRow = LinearLayout(context)

    /** "Sounds like…": the top similar match and its Upvote, on top of the sheet, once there's a match (from 3 words). */
    val similarLine = SoundsLikeBand(context, theme, colors, SheetTheme.isDark(theme)) { onSimilarUpvote(it) }
    val similarUpvote: TextView get() = similarLine.upvote
    val comment = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    private var binding = false
    private var failed = false
    private var offline = false

    /** "Powered by pintiv", under the buttons when the config keeps it on. */
    val poweredBy = PoweredByFooter(context, theme) { safely("powered by") { onPoweredBy() } }
    var poweredByShown: Boolean = false

    init {
        orientation = VERTICAL
        background = CommentSheetBackground(context, colors)
        setPadding(dp(CommentSheetLook.SIDE), 0, dp(CommentSheetLook.SIDE), dp(CommentSheetLook.BOTTOM))
        // The circles' touch targets reach 2 dp past the content's edges, and Images' badge above its circle.
        clipChildren = false
        clipToPadding = false
        isClickable = true // taps on the sheet never reach the frozen screen (they'd move the pin)
        contentDescription = null
        grabber.contentDescription = context.getString(R.string.pintiv_dock_grabber)
        grabber.onTap = { closeFromGrabber() }
        grabber.onDrag = { dy, done -> onGrabberDrag(dy, done) }
        buildSimilarLine()
        // The grabber's strip reaches the field: 8 above the bar, the bar, then the 12 under it.
        addView(grabber, lp(dp(CommentSheetLook.GRABBER_TOP + CommentSheetLook.GRABBER_H + CommentSheetLook.GAP)))
        errorLine.apply {
            setText(R.string.pintiv_error_send)
            style(Type.BODY_MEDIUM, theme.onErrorContainer)
            background = rounded(theme.errorContainer, dpF(12f))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = GONE
        }
        addView(errorLine, lp().apply { bottomMargin = dp(CommentSheetLook.GAP) })
        addView(offlineNote, lp().apply { bottomMargin = dp(CommentSheetLook.GAP) })
        offlineNote.visibility = GONE
        buildField()
        buildButtons()
        addView(poweredBy, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(4) + dp(CommentSheetLook.INSET)
        })
        poweredBy.visibility = GONE
    }

    private fun lp(height: Int = LayoutParams.WRAP_CONTENT) = LayoutParams(LayoutParams.MATCH_PARENT, height)

    private fun buildSimilarLine() {
        // Above the grabber, across the whole sheet (past its side padding).
        addView(similarLine, lp().apply {
            marginStart = -dp(CommentSheetLook.SIDE)
            marginEnd = -dp(CommentSheetLook.SIDE)
        })
    }

    /** The similar line: the best match, or none. */
    fun setSimilar(items: List<SimilarEntry>, comment: String) {
        val first = items.firstOrNull()
        val on = first != null && DockRules.similarLineVisible(comment, items.size)
        if (similarWanted != on) {
            similarWanted = on
            refreshOptional()
            refit()
        }
        if (first == null) return
        similarLine.bind(first)
    }

    /** The band's Upvote is on its way: the pill waits. */
    fun setSimilarBusy(busy: Boolean) = similarLine.setBusy(busy)

    private fun buildField() {
        comment.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, CommentSheetLook.FIELD_TEXT_SP)
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setTextColor(colors.text)
            setHint(R.string.pintiv_dock_hint)
            setHintTextColor(colors.placeholder)
            // Enter adds a line (a multi-line field with no action key); Send is the round button.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            filters = arrayOf(InputFilter.LengthFilter(Draft.MAX_COMMENT_CHARS))
            maxLines = DockRules.FIELD_MAX_LINES
            isVerticalScrollBarEnabled = true
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            background = rounded(colors.field, dpF(CommentSheetLook.FIELD_CORNER))
            // The frame's padding, less the font's own (the text is 21 tall in a 52 tall field).
            includeFontPadding = false
            setPadding(dp(CommentSheetLook.FIELD_PAD_H), dp(CommentSheetLook.FIELD_PAD_V), dp(CommentSheetLook.FIELD_PAD_H), dp(CommentSheetLook.FIELD_PAD_V))
            minHeight = dp(CommentSheetLook.FIELD_MIN_H)
            minimumHeight = dp(CommentSheetLook.FIELD_MIN_H)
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
        addView(comment, lp())
        // The field grows with the text: what fits is checked again (after this layout pass).
        comment.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) refit()
        }
    }

    private fun buildButtons() {
        val inset = dp(CommentSheetLook.INSET)
        val gap = dp(CommentSheetLook.TARGET_GAP)
        screenshotChip.contentDescription = context.getString(R.string.pintiv_chip_screenshot)
        imagesChip.contentDescription = context.getString(R.string.pintiv_chip_images)
        imagesChip.checkable = false
        drawChip.contentDescription = context.getString(R.string.pintiv_chip_draw)
        drawChip.checkable = false
        updatesChip.contentDescription = context.getString(R.string.pintiv_chip_updates)
        closeButton.contentDescription = context.getString(R.string.pintiv_dock_close)
        screenshotChip.setOnClickListener { safely("screenshot chip") { callbacks.onScreenshotChip() } }
        imagesChip.setOnClickListener { safely("images chip") { callbacks.onImagesChip() } }
        drawChip.setOnClickListener { safely("draw chip") { callbacks.onDrawChip() } }
        updatesChip.setOnClickListener { safely("updates chip") { callbacks.onUpdates() } }
        closeButton.setOnClickListener { safely("dock close") { callbacks.onCloseComment() } }
        send.setOnClickListener { safely("dock send") { if (failed) callbacks.onTryAgain() else callbacks.onSend() } }
        // The frames' order: Screenshot, Images, Draw, Updates; they wrap to a second row before anything clips.
        toggles.gapX = gap
        toggles.gapY = dp(4)
        for (b in listOf(screenshotChip, imagesChip, drawChip, updatesChip)) {
            toggles.addView(b, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        toggles.clipChildren = false
        toggles.clipToPadding = false
        buttonRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            clipChildren = false
            clipToPadding = false
        }
        buttonRow.addView(toggles, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
        buttonRow.addView(closeButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        val sendBox = FrameLayout(context).apply { clipChildren = false }
        sendBox.addView(send, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        sendBox.addView(sendSpinner, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        sendSpinner.visibility = GONE
        buttonRow.addView(sendBox, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        // The thumbnails between the field and the buttons, 12 under the field (their badges use 6 of it).
        imagesRow.orientation = HORIZONTAL
        imagesRow.visibility = GONE
        imagesRow.clipChildren = false
        imagesRow.clipToPadding = false
        // Each cell reaches above its picture for the remove targets: the pictures still sit 12 under the field.
        val picTop = CommentSheetLook.thumbnailCell().third
        addView(imagesRow, lp().apply { topMargin = dp(CommentSheetLook.GAP) - dp(picTop) })
        // The circles line up with the field's edges, 12 under it (their targets reach 2 past both).
        addView(buttonRow, lp().apply {
            topMargin = dp(CommentSheetLook.GAP) - inset
            marginStart = -inset
            marginEnd = -inset
            bottomMargin = -inset
        })
        // TalkBack's order: the field, the buttons, ×, Send, then the grabber.
        for (v in listOf(comment, screenshotChip, imagesChip, drawChip, updatesChip, closeButton, send, grabber)) v.id = View.generateViewId()
        grabber.accessibilityTraversalAfter = send.id
        comment.accessibilityTraversalAfter = View.NO_ID
    }

    /** Image [n]'s (from 1) remove ×, or null (debug API and device tests). */
    fun removeImageButton(n: Int): View? = (imagesRow.getChildAt(n - 1) as? SheetThumbnail)?.removeButton

    /** The images now, as thumbnails with ✕. */
    private var shownImages: List<PickedImage> = emptyList()
    private var imagesBusy = false

    private fun bindImages(images: List<PickedImage>, busy: Boolean) {
        val n = images.size
        val max = ImageRules.MAX_IMAGES
        imagesChip.isOn = n > 0
        imagesChip.badge = CommentSheetLook.badge(n)
        imagesChip.isEnabled = !busy && n < max
        imagesChip.state = context.getString(R.string.pintiv_dock_images_state, n, max)
        if (images == shownImages && busy == imagesBusy) {
            if (imagesWanted != n > 0) {
                imagesWanted = n > 0
                refreshOptional()
            }
            return
        }
        shownImages = ArrayList(images)
        imagesBusy = busy
        imagesRow.removeAllViews()
        // No "+" tile: the Images button adds them.
        images.forEachIndexed { i, img ->
            val tile = SheetThumbnail(context, colors, img, i) { safely("remove image") { callbacks.onRemoveImage(i) } }
            tile.removeButton.isEnabled = !busy
            val (cellW, cellH, _) = CommentSheetLook.thumbnailCell()
            // Cells overlap where a target reaches past its picture: the pictures stay 10 apart.
            val overRight = cellW - CommentSheetLook.THUMB
            imagesRow.addView(tile, LayoutParams(dp(cellW), dp(cellH)).apply { if (i > 0) marginStart = dp(CommentSheetLook.THUMB_GAP) - dp(overRight) })
        }
        imagesWanted = n > 0
        refreshOptional()
    }

    /** Shows [draft] in [state]: the text, the buttons' states, Send's. */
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
        poweredByWanted = poweredByShown && !busy
        comment.isEnabled = !busy
        screenshotChip.isOn = draft.hasScreenshot
        screenshotChip.visibility = if (draft.hasScreenshot) VISIBLE else GONE
        screenshotChip.isEnabled = !busy
        screenshotChip.state = context.getString(if (draft.hasScreenshot) R.string.pintiv_dock_on else R.string.pintiv_dock_off)
        bindUpdates(updates, busy)
        bindImages(draft.images, busy)
        drawChip.visibility = if (drawingOn && draft.hasScreenshot) VISIBLE else GONE
        drawChip.isOn = draft.drawing.marks.isNotEmpty() || draft.drawing.hides.isNotEmpty()
        drawChip.isEnabled = !busy
        closeButton.isEnabled = !busy
        setSend(DockRules.sendEnabled(draft.comment, busy, upvoting), busy)
        refreshOptional()
        fit()
    }

    // ---- Room: the sheet never runs past the top of the screen (landscape, large text, the keyboard up) ----

    private var poweredByWanted = false
    private var imagesWanted = false
    private var similarWanted = false

    /** How tall the sheet may be (px, its padding included), and its bottom padding once the keyboard settles; 0: no limit. */
    private var room = 0
    private var settledBottom = 0

    /** [CommentSheetLook.compactLevel]'s level now: what's left out for room. */
    var compact: Int = 0
        private set

    /**
     * The room above the keyboard changed: [roomPx] for the whole sheet, with [bottomPaddingPx] under its content once
     * the keyboard has settled (while it slides the padding follows it, frame by frame).
     */
    fun setRoom(roomPx: Int, bottomPaddingPx: Int) {
        if (room == roomPx && settledBottom == bottomPaddingPx) return
        room = roomPx
        settledBottom = bottomPaddingPx
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // A new width (a rotation, the first layout) changes what fits: checked again after this layout pass.
        if (w != oldw) refit()
    }

    private var refitPosted = false

    /** [fit] once after this layout pass (the field grew, a row came or went, a new width); never twice queued. */
    private fun refit() {
        if (refitPosted) return
        refitPosted = true
        post {
            refitPosted = false
            fit()
        }
    }

    /** Shows the optional rows that are wanted and fit the [compact] level. */
    private fun refreshOptional() {
        imagesRow.visibility = if (imagesWanted && compact < 1) VISIBLE else GONE
        similarLine.visibility = if (similarWanted && compact < 2) VISIBLE else GONE
        poweredBy.visibility = if (poweredByWanted && compact < 3) VISIBLE else GONE
        val lines = if (compact >= 4) CommentSheetLook.COMPACT_FIELD_LINES else DockRules.FIELD_MAX_LINES
        if (comment.maxLines != lines) comment.maxLines = lines
    }

    /**
     * Leaves out what the sheet can do without, step by step, until it fits [room], in this order: the thumbnails (Images
     * keeps its count), then the similar line, then "Powered by", then the field's extra lines (it scrolls). The field
     * and the buttons always show; the buttons wrap before they clip.
     */
    private fun fit() = safely("dock fit") {
        val w = width.takeIf { it > 0 } ?: (parent as? View)?.width ?: 0
        if (room <= 0 || w <= 0) {
            if (compact != 0) {
                compact = 0
                refreshOptional()
            }
            return@safely
        }
        val before = compact
        val spec = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (level in 0..CommentSheetLook.MAX_COMPACT) {
            compact = level
            refreshOptional()
            measure(spec, unbounded)
            if (CommentSheetLook.fits(measuredHeight, paddingBottom, settledBottom, room)) break
        }
        // The trial measures above leave this view's measured size stale: laid out again only when something changed.
        if (compact != before) requestLayout()
    }

    /** Send: enabled with text, at 40% and disabled without; while sending, full and turning (TalkBack: "Sending"). */
    private fun setSend(enabled: Boolean, busy: Boolean) {
        send.isEnabled = enabled
        if (busy) send.alpha = 1f
        send.iconShown = !busy
        sendSpinner.visibility = if (busy) VISIBLE else GONE
        send.contentDescription = context.getString(if (busy) R.string.pintiv_dock_sending_description else R.string.pintiv_dock_send)
    }

    /** Send's state as the field changes (no full bind). */
    fun setSendEnabled(enabled: Boolean) {
        val busy = sendSpinner.visibility == VISIBLE
        setSend(enabled && !busy, busy)
    }

    /**
     * Updates: pintiv's sign-in (off, then on once signed in), or, for a person the app's identity covers, on (a tap
     * shows where they go) and off once turned off.
     */
    private fun bindUpdates(updates: UpdatesChip, busy: Boolean) {
        updatesChip.visibility = if (updates == UpdatesChip.HIDDEN) GONE else VISIBLE
        val on = updates == UpdatesChip.SIGNED_IN || updates == UpdatesChip.APP_ON
        updatesChip.isOn = on
        updatesChip.isEnabled = !busy && updates != UpdatesChip.SIGNED_IN
        updatesChip.state = context.getString(if (on) R.string.pintiv_dock_on else R.string.pintiv_dock_off)
    }

    /** The grabber follows the finger down; released far enough, the sheet closes (the pin lifts), else springs back. */
    private fun onGrabberDrag(dy: Float, done: Boolean) = safely("dock grabber drag") {
        if (!done) {
            translationY = dy.coerceAtLeast(0f)
            return@safely
        }
        if (dy > CommentSheetLook.dragThresholdPx(height, resources.displayMetrics.density) && callbacks.onGrabberClose()) {
            translationY = 0f
        } else {
            animate().translationY(0f).setDuration(150).start()
        }
    }

    private fun closeFromGrabber() {
        callbacks.onGrabberClose()
    }

    /**
     * Whether the grabber can close the sheet (pin mode: a screenshot to drop the pin on again). Text only, it's drawn
     * as in the frames but takes no touch and TalkBack skips it (it would promise what it can't do).
     */
    fun setGrabberActive(on: Boolean) {
        if (grabber.isEnabled == on) return
        grabber.isEnabled = on
        grabber.isClickable = on
        grabber.isFocusable = on
        grabber.importantForAccessibility = if (on) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO
    }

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
            animate().cancel()
            translationY = 0f
        }
        super.onDetachedFromWindow()
    }
}

private const val KEYBOARD_SETTLE_MILLIS = 450L

/** The dock's round Send: pintiv's filled button with an arrow, a spinner while sending. A 48 dp target. */
@SuppressLint("ViewConstructor")
internal class RoundSendButton(
    context: Context,
    private val theme: PintivTheme,
    /** What it sits on (the reply field's pill): a light accent on it, or a very dark one on the dark card, gets an edge. */
    private val behind: Int = theme.surfaceContainer,
) : FrameLayout(context) {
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
                // Filled with the accent: an edge when the accent barely shows on what's behind it.
                if (on) BrandColors.fillEdge(theme.primary, behind)?.let { setStroke(Math.round(dpF(BrandColors.FILL_EDGE_DP)), it) }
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

    /** Shows [textRes]; Undo only while it can still be used (read as [undoDescription]); ✕ with [withDismiss]. */
    fun show(textRes: Int, withUndo: Boolean, withDismiss: Boolean = true, undoDescription: Int = R.string.pintiv_toast_undo_description) {
        message.setText(textRes)
        undo.visibility = if (withUndo) VISIBLE else GONE
        undo.contentDescription = context.getString(undoDescription)
        dismiss.visibility = if (withDismiss) VISIBLE else GONE
        setPaddingRelative(dp(20), dp(4), if (withDismiss) dp(4) else dp(8), dp(4))
    }
}

/**
 * The comments sent in this pin-mode session, as your pins where they were: your initial, as your pins from the
 * server show it. Display only: a sibling over the frozen screen, never in a screenshot.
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
    // The pin visibility rule: the ring and the letter in the pin's edge color (white, or dark ink on a light pin color).
    private val pinColor = SheetTheme.pinColor(theme)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pinColor }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BrandColors.pinEdge(pinColor)
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(2f)
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(40, 0, 0, 0) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ring.color
        textAlign = Paint.Align.CENTER
        textSize = context.dpF(13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val out = FloatArray(2)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        safely("sent markers") {
            val r = dpF(14f)
            // Your pins: your initial (as your pins from the server show it) in the edge color on the pin color, ringed in
            // it, from the moment they're sent.
            for (m in markers) {
                if (!m.shown) continue
                val p = m.pin ?: continue
                if (!place(p, out)) continue
                val cx = out[0]
                val cy = out[1] - r
                canvas.drawCircle(cx, cy + dpF(2f), r + dpF(1f), shadow)
                canvas.drawCircle(cx, cy, r + ring.strokeWidth / 2f, ring)
                canvas.drawCircle(cx, cy, r, fill)
                canvas.drawText(PinMarkerView.YOUR_PIN_MARK, cx, cy - (label.descent() + label.ascent()) / 2f, label)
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
