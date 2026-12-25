@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import java.lang.ref.WeakReference

/**
 * "Is this fixed for you?" (the ask and the reply; Android in Material): a bottom sheet over the app, in its own
 * dialog window (excluded from capture, so "Attach this screen" sends the app's screen without it). The ask shows the
 * person's own comment, their screenshot's thumbnail and the version, with "Yes, it's fixed", "Still happening" and
 * "Not now"; ✕, a tap outside, swiping it down and back count as Not now. Still happening turns the sheet into a short
 * reply. It follows the font size (the sheet scrolls when tall) and TalkBack reads each control. Main thread.
 */
@SuppressLint("ViewConstructor")
internal class FixAskDialog(
    activity: Activity,
    theme: PintivTheme,
    private val state: FixAskCardState,
    /** The running app's version name, for "Attach this screen (3.2.2)"; null leaves it out. */
    private val appVersion: String?,
    private val listener: Listener,
) : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {
    interface Listener {
        /** "Yes, it's fixed". */
        fun onFixed()

        /** Not now, ✕, a tap outside, a swipe down or back. */
        fun onNotNow()

        /** "Send to the team": [text] as typed (may be empty), [attach] whether "Attach this screen" is on. */
        fun onSend(text: String?, attach: Boolean)
    }

    val activityRef: WeakReference<Activity> = WeakReference(activity)
    private val hostAppearance = HostBars.read(activity)
    private val night = ChooserPalette.isNight(activity)
    private val colors = FixAskTheme.of(theme, night)
    private val palette = colors.palette
    private val sheetTheme = colors.theme
    private var finished = false
    val root: ChooserRoot = ChooserRoot(activity, palette, ::notNowByUser, colors.sheetBorder).apply {
        // While they write a reply, a swipe down or a tap outside never throws it away: ✕, Not now's back and Send do.
        dismissible = { !state.replying }
        onOutsideWhileKept = { safely("fix ask outside") { hideKeyboard() } }
    }

    private var thumbnailSlot: FrameLayout? = null
    private var thumbnailView: ImageView? = null
    private var sentOnView: TextView? = null
    private var sendButton: PintivButton? = null
    private var field: EditText? = null
    private val controls = HashMap<String, View>()

    init {
        setCancelable(false) // back is handled below, as Not now
        setCanceledOnTouchOutside(false)
        if (Build.VERSION.SDK_INT >= 28) root.accessibilityPaneTitle = activity.getString(R.string.pintiv_fix_ask_pane)
        render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        safely("fix ask sheet create") {
            super.onCreate(savedInstanceState)
            setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val w = window ?: return
            OverlayWindow.configure(w, hostAppearance)
            try {
                w.setTitle(context.getString(R.string.pintiv_fix_ask_pane))
                // The reply's field takes the keyboard; the ask itself opens with it hidden.
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStart() = safely("fix ask sheet show") {
        super.onStart()
        root.animateIn()
    }

    @Deprecated("Dialog back handling")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        safely("fix ask back") { notNowByUser() }
    }

    /** Not now, ✕, outside, a swipe down or back: once. */
    private fun notNowByUser() {
        if (finished) return
        finished = true
        root.animateOut { closeWindow() }
        safely("fix ask") { listener.onNotNow() }
    }

    /** Closes after an answer (the coordinator's call): at once, with no event. */
    fun close() {
        finished = true
        closeWindow()
    }

    /** Closes without an event (the activity went away, or pintiv was reset). */
    fun closeQuietly() {
        finished = true
        closeWindow()
    }

    private fun closeWindow() {
        try {
            if (isShowing) dismiss()
        } catch (_: Throwable) {
        }
    }

    /** My feedback's date and thumbnail (an older server's ask) arrived after the card showed. */
    fun setReport(r: FixAskReport) {
        applyReport()
    }

    /** The ask's own thumbnail loaded, or its one load failed (the card without one). */
    fun setThumbnail(s: FixAskCardState) {
        if (s === state) applyReport()
    }

    /** Whether the thumbnail's slot shows (tests). */
    val isThumbnailShown: Boolean get() = thumbnailSlot?.visibility == View.VISIBLE

    /** Whether the thumbnail's slot has its picture (tests). */
    val isThumbnailLoaded: Boolean get() = isThumbnailShown && thumbnailView?.drawable != null

    /** The report line as shown, or null (tests). */
    val reportLineText: String? get() = sentOnView?.takeIf { it.visibility == View.VISIBLE }?.text?.toString()

    /** While the screen is captured and the answer handed over: Send waits. */
    fun setSending(sending: Boolean) {
        sendButton?.isEnabled = !sending
        field?.isEnabled = !sending
    }

    /** Whether the reply (Still happening) shows. */
    val isReplying: Boolean get() = state.replying

    /** The on-screen center of "fixAskYes", "fixAskStill", "fixAskNotNow", "fixAskClose", "fixAskField", "fixAskAttach" or "fixAskSend". */
    fun controlCenterOnScreen(name: String): IntArray? {
        val v = controls[name] ?: return null
        if (!v.isAttachedToWindow || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /** The reply's text (tests only). */
    val replyText: String get() = state.text

    /** Whether "Attach this screen" is on. */
    val attachOn: Boolean get() = state.attach

    // --- The sheet ---

    private fun render() {
        val ctx = context
        val sheet = root.content
        sheet.removeAllViews()
        controls.clear()
        thumbnailSlot = null
        thumbnailView = null
        sentOnView = null
        sendButton = null
        field = null
        sheet.addView(header(ctx), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = ctx.dp(12)
        })
        sheet.addView(reportCard(ctx), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (state.replying) reply(ctx, sheet) else ask(ctx, sheet)
        applyReport()
    }

    /** The pintiv mark, "Your feedback" (or "Still happening") and ✕. */
    private fun header(ctx: Context): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(View(ctx).apply {
            background = mark(ctx)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)).apply { marginEnd = ctx.dp(10) })
        row.addView(TextView(ctx).apply {
            setText(if (state.replying) R.string.pintiv_fix_ask_still else R.string.pintiv_fix_ask_title)
            style(Type.LABEL_BUTTON, palette.onSurface)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val close = ImageView(ctx).apply {
            setImageDrawable(IconDrawable(ctx, Icon.CLOSE, 14f, palette.onSurfaceVariant))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = ctx.getString(R.string.pintiv_close)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, ctx.dpF(24f)), palette.ripple)
            setOnClickListener { safely("fix ask close") { notNowByUser() } }
            setAccessibilityDelegate(ButtonRole)
        }
        controls["fixAskClose"] = close
        // 48 dp to touch; the ✕ sits at the sheet's edge, as in the frame.
        row.addView(close, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)).apply { marginEnd = -ctx.dp(12) })
        return row
    }

    /** pintiv's mark: a disc in the accent with a white dot. */
    private fun mark(ctx: Context): LayerDrawable {
        val disc = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(sheetTheme.primary)
        }
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(sheetTheme.onPrimary)
        }
        return LayerDrawable(arrayOf(disc, dot)).apply {
            val inset = ctx.dp(6)
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    /** The person's own feedback: their screenshot's thumbnail, “their comment” and "You sent this Dec 14". */
    private fun reportCard(ctx: Context): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(16), ctx.dp(12))
            background = rounded(palette.card, ctx.dpF(12f))
            // TalkBack reads the card as one: the comment, then when it was sent.
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        // The thumbnail slot: 48 × 64 dp, 8 dp corners, a hairline border; hidden when there's no thumbnail to show.
        val slot = FrameLayout(ctx).apply {
            background = rounded(colors.slotFill, ctx.dpF(8f), colors.slotBorder, ctx.dp(1))
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = safely("fix ask sheet thumbnail outline") {
                    outline.setRoundRect(0, 0, view.width, view.height, view.context.dpF(8f))
                }
            }
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // Never in a screenshot: it's the person's own earlier screen.
            pintivExcludedFromCapture = true
            visibility = View.GONE
        }
        val thumb = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        slot.addView(thumb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        thumbnailSlot = slot
        thumbnailView = thumb
        card.addView(slot, LinearLayout.LayoutParams(ctx.dp(FixAskRules.SHOT_WIDTH_DP), ctx.dp(FixAskRules.SHOT_HEIGHT_DP)).apply { marginEnd = ctx.dp(12) })
        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val quote = ctx.getString(R.string.pintiv_fix_ask_quote, FixAskRules.quoted(state.ask.comment))
        column.addView(TextView(ctx).apply {
            text = quote
            style(Type.BODY_LARGE, palette.onSurface)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        val sentOn = TextView(ctx).apply {
            style(Type.BODY_SMALL, palette.onSurfaceVariant)
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        sentOnView = sentOn
        column.addView(sentOn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = ctx.dp(4)
        })
        card.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.contentDescription = quote
        return card
    }

    /**
     * The report line and the thumbnail, from the ask itself; My feedback's date and thumbnail ([FixAskCardState.report])
     * only for what the ask left out (an older server). A null field shows nothing.
     */
    private fun applyReport() {
        val ctx = context
        val ask = state.ask
        applyThumbnail()
        val sentOn = sentOnView ?: return
        val millis = FixAskRules.reportedAt(ask, state.report?.createdAtMillis)
        val line = FixAskRules.reportLine(
            millis?.let { ctx.getString(R.string.pintiv_fix_ask_sent_on, MyFeedbackDates.day(it, System.currentTimeMillis())) },
            ask.reportedVersion.value,
            // A dialog or sheet with no name of its own reads as the sheet on its screen ("a sheet on Home").
            ask.screenName.value?.let { key -> SheetScreens.label(key) { base -> ctx.getString(R.string.pintiv_draft_offer_sheet, base) } },
        )
        if (line == null) {
            sentOn.visibility = View.GONE
        } else {
            sentOn.text = line
            sentOn.visibility = View.VISIBLE
        }
        (sentOn.parent?.parent as? View)?.contentDescription = listOfNotNull(
            ctx.getString(R.string.pintiv_fix_ask_quote, FixAskRules.quoted(state.ask.comment)),
            sentOn.text?.toString()?.takeIf { sentOn.visibility == View.VISIBLE },
        ).joinToString(". ")
    }

    /**
     * The thumbnail's slot: the ask's own (while it loads, its slot; at the size given, scaled to fit), or, when the ask
     * left it out, My feedback's once it came; none when the ask's is null or its load failed.
     */
    private fun applyThumbnail() {
        val slot = thumbnailSlot ?: return
        val view = thumbnailView ?: return
        val ctx = context
        val own = state.ask.thumbnail.value
        val bitmap: android.graphics.Bitmap?
        val show: Boolean
        if (own != null) {
            bitmap = state.thumbnail?.takeIf { !it.isRecycled }
            show = !state.thumbnailFailed
            val (w, h) = FixAskRules.shotSize(own.width, own.height)
            view.scaleType = ImageView.ScaleType.FIT_XY
            view.layoutParams = FrameLayout.LayoutParams(ctx.dp(w), ctx.dp(h), Gravity.CENTER)
        } else if (FixAskRules.usesMyFeedbackThumbnail(state.ask)) {
            bitmap = state.report?.thumbnail?.takeIf { !it.isRecycled }
            show = bitmap != null
        } else {
            bitmap = null
            show = false
        }
        view.setImageBitmap(bitmap)
        slot.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** The ask: "The team fixed this in 3.2.2. Is it fixed for you?", then Yes, Still happening and Not now. */
    private fun ask(ctx: Context, sheet: LinearLayout) {
        val version = FixAskRules.version(state.ask.shippedInVersion)
        sheet.addView(TextView(ctx).apply {
            text = if (version != null) ctx.getString(R.string.pintiv_fix_ask_question, version) else ctx.getString(R.string.pintiv_fix_ask_question_no_version)
            style(Type.TITLE_LARGE, palette.onSurface)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = ctx.dp(20)
            bottomMargin = ctx.dp(16)
        })
        val yes = PintivButton(ctx, sheetTheme, ButtonKind.FILLED, R.string.pintiv_fix_ask_yes, 48, Type.LABEL_BUTTON)
        yes.setOnClickListener { safely("fix ask yes") { answer { listener.onFixed() } } }
        controls["fixAskYes"] = yes
        sheet.addView(yes, buttonParams(ctx, 0))
        val still = PintivButton(ctx, sheetTheme, ButtonKind.OUTLINED, R.string.pintiv_fix_ask_still, 48, Type.LABEL_BUTTON).apply {
            // The outlined button's label in the sheet's text color, as the frame draws it.
            setTextColor(palette.onSurface)
        }
        still.setOnClickListener { safely("fix ask still") { if (!finished) toReply() } }
        controls["fixAskStill"] = still
        sheet.addView(still, buttonParams(ctx, 8))
        val notNow = PintivButton(ctx, sheetTheme, ButtonKind.TEXT, R.string.pintiv_fix_ask_not_now, 48, Type.LABEL_BUTTON).apply {
            setTextColor(palette.onSurfaceVariant)
        }
        notNow.setOnClickListener { safely("fix ask not now") { notNowByUser() } }
        controls["fixAskNotNow"] = notNow
        sheet.addView(notNow, buttonParams(ctx, 8))
    }

    private fun buttonParams(ctx: Context, top: Int) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(top) }

    /** An answer: once. */
    private inline fun answer(block: () -> Unit) {
        if (finished) return
        finished = true
        block()
    }

    /** Still happening: the sheet turns into the reply, and TalkBack hears the new title. */
    private fun toReply() {
        state.replying = true
        render()
        @Suppress("DEPRECATION")
        root.announceForAccessibility(context.getString(R.string.pintiv_fix_ask_still))
    }

    /** The reply: "What's still wrong?", the field, "Attach this screen", "Send to the team" and where the reply goes. */
    private fun reply(ctx: Context, sheet: LinearLayout) {
        val label = TextView(ctx).apply {
            setText(R.string.pintiv_fix_ask_whats_wrong)
            style(Type.LABEL_BUTTON, palette.onSurface)
        }
        sheet.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = ctx.dp(20)
            bottomMargin = ctx.dp(8)
        })
        val edit = EditText(ctx).apply {
            id = View.generateViewId()
            style(Type.BODY_LARGE, palette.onSurface)
            setHintTextColor(palette.onSurfaceVariant)
            minHeight = ctx.dp(56)
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            maxLines = 5
            filters = arrayOf(InputFilter.LengthFilter(FixAskRules.MAX_REPLY_CHARS))
            setText(state.text)
            background = fieldBackground(ctx, focused = false)
            setOnFocusChangeListener { v, hasFocus -> safely("fix ask sheet field focus") { v.background = fieldBackground(ctx, hasFocus) } }
            // Never in a screenshot (the card's window is excluded too).
            pintivExcludedFromCapture = true
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = safely("fix ask sheet typing") {
                    state.text = s?.toString().orEmpty()
                }
            })
        }
        label.labelFor = edit.id
        field = edit
        controls["fixAskField"] = edit
        sheet.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val attach = CheckBox(ctx).apply {
            text = FixAskRules.version(appVersion)?.let { ctx.getString(R.string.pintiv_fix_ask_attach, it) }
                ?: ctx.getString(R.string.pintiv_fix_ask_attach_no_version)
            style(Type.BODY_LARGE, palette.onSurface)
            // pintiv's own box, as the design draws it: the brand blue square with a white check, no highlight behind it.
            buttonDrawable = PintivCheckDrawable(ctx, sheetTheme.primary, sheetTheme.onPrimary, palette.onSurfaceVariant)
            // The gap between the box and its label, on the label's side in either direction.
            setPaddingRelative(ctx.dp(8), 0, 0, 0)
            minHeight = ctx.dp(48)
            background = null
            isChecked = state.attach
            setOnCheckedChangeListener { _, on -> safely("fix ask sheet attach") { state.attach = on } }
        }
        controls["fixAskAttach"] = attach
        sheet.addView(attach, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = ctx.dp(8)
        })
        val send = PintivButton(ctx, sheetTheme, ButtonKind.FILLED, R.string.pintiv_fix_ask_send, 48, Type.LABEL_BUTTON)
        send.setOnClickListener {
            safely("fix ask send") {
                if (finished) return@safely
                finished = true
                setSending(true)
                hideKeyboard()
                listener.onSend(state.text, state.attach)
            }
        }
        sendButton = send
        controls["fixAskSend"] = send
        sheet.addView(send, buttonParams(ctx, 12))
        sheet.addView(TextView(ctx).apply {
            setText(R.string.pintiv_fix_ask_footnote)
            style(Type.BODY_SMALL, palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(12) })
    }

    private fun fieldBackground(ctx: Context, focused: Boolean): GradientDrawable =
        rounded(palette.surface, ctx.dpF(12f), if (focused) sheetTheme.primary else palette.rowBorder.takeIf { night } ?: sheetTheme.outline, ctx.dp(if (focused) 2 else 1))

    private fun hideKeyboard() {
        try {
            val f = field ?: return
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(f.windowToken, 0)
        } catch (_: Throwable) {
        }
    }
}

/**
 * The thanks after Yes: "Thanks! The team will see that it's fixed." in a dark pill at the bottom, gone after 3 seconds. A
 * window over the activity: not focusable, not touchable (touches go to the app), never in a screenshot; TalkBack
 * reads it once.
 */
internal class FixAskToast private constructor(private val wm: WindowManager, private val root: View, activity: Activity) {
    private val owner = WeakReference(activity)
    val isShowing: Boolean get() = root.isAttachedToWindow

    /** Whether it's [activity]'s window. */
    fun isOf(activity: Activity): Boolean = owner.get() === activity

    fun remove() {
        try {
            if (root.isAttachedToWindow) wm.removeViewImmediate(root)
        } catch (_: Throwable) {
        }
    }

    companion object {
        fun show(activity: Activity, base: PintivTheme): FixAskToast? = try {
            val colors = FixAskTheme.of(base, ChooserPalette.isNight(activity))
            val theme = colors.theme
            val text = activity.getString(R.string.pintiv_fix_ask_thanks)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(activity.dp(16), activity.dp(12), activity.dp(20), activity.dp(12))
                background = if (colors.sheetBorder != 0) {
                    rounded(theme.inverseSurface, activity.dpF(24f), colors.sheetBorder, activity.dp(1))
                } else {
                    rounded(theme.inverseSurface, activity.dpF(24f))
                }
                elevation = activity.dpF(6f)
                contentDescription = text
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            val disc = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(theme.primary)
            }
            val dot = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(theme.onPrimary)
            }
            row.addView(View(activity).apply {
                background = LayerDrawable(arrayOf(disc, dot)).apply {
                    val inset = activity.dp(6)
                    setLayerInset(1, inset, inset, inset, inset)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(activity.dp(20), activity.dp(20)).apply { marginEnd = activity.dp(12) })
            row.addView(TextView(activity).apply {
                this.text = text
                style(Type.LABEL_LARGE, theme.inverseOnSurface)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            val root = FrameLayout(activity).apply {
                pintivExcludedFromCapture = true
                setPadding(activity.dp(24), activity.dp(8), activity.dp(24), activity.dp(PillPlacement.PAD_BOTTOM_DP))
                addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            }
            val wm = activity.windowManager
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    (if (Build.VERSION.SDK_INT < 30) WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN else 0),
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM
                token = activity.window?.decorView?.windowToken
                title = "pintiv fix ask thanks"
                windowAnimations = android.R.style.Animation_Toast
            }
            if (lp.token == null) {
                null
            } else {
                if (Build.VERSION.SDK_INT < 30) {
                    root.setOnApplyWindowInsetsListener { v, insets ->
                        safelyOr("fix ask toast insets", insets) {
                            @Suppress("DEPRECATION")
                            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, v.context.dp(PillPlacement.PAD_BOTTOM_DP) + insets.systemWindowInsetBottom)
                            insets
                        }
                    }
                }
                wm.addView(root, lp)
                // TalkBack reads it once (the window takes no focus).
                @Suppress("DEPRECATION")
                root.announceForAccessibility(text)
                FixAskToast(wm, root, activity)
            }
        } catch (t: Throwable) {
            UiLog.d("fix ask toast: couldn't show (${t.javaClass.simpleName})")
            null
        }
    }
}

/** The card's colors: the sheet's theme and palette, and the few the frames add. */
internal class FixAskColors(
    val theme: PintivTheme,
    val palette: ChooserPalette,
    /** The sheet's hairline border (0: none). */
    val sheetBorder: Int,
    /** The thumbnail slot's fill (while it loads) and its hairline border. */
    val slotFill: Int,
    val slotBorder: Int,
)

/**
 * The colors of "Is this fixed for you?" (the ask, the reply and the thanks). Light: the sheet's, as before. Dark, when
 * the app kept pintiv's default colors: the values of the dark frames the owner approved, with Branding's dark
 * accent when there is one. An app that set its own [PintivTheme] keeps it in both modes.
 */
internal object FixAskTheme {
    /** The dark design's values: the card, the quote, the text, the secondary text, the outlined button's border. */
    const val DARK_SURFACE: Int = 0xFF1E1F26.toInt()
    const val DARK_CARD: Int = 0xFF2A2B34.toInt()
    const val DARK_ON_SURFACE: Int = 0xFFF2F3F8.toInt()
    const val DARK_ON_SURFACE_VARIANT: Int = 0xFF9EA3B8.toInt()

    /** White at 14% (the card's border), 28% (the outlined button's) and 12% (the thumbnail's). */
    const val DARK_SHEET_BORDER: Int = 0x24FFFFFF
    const val DARK_OUTLINE: Int = 0x47FFFFFF
    const val DARK_SLOT_BORDER: Int = 0x1FFFFFFF

    /** The ask's thumbnail border (light). */
    const val LIGHT_SLOT_BORDER: Int = 0xFFE3E5EE.toInt()

    /** The dark roles: the approved dark design's, and the sheet's dark ones for roles the frame doesn't draw. */
    val DARK: PintivTheme = PintivTheme(
        primary = PintivTheme.DEFAULT_PRIMARY,
        onPrimary = 0xFFFFFFFF.toInt(),
        surface = DARK_SURFACE,
        onSurface = DARK_ON_SURFACE,
        onSurfaceVariant = DARK_ON_SURFACE_VARIANT,
        screenshotDim = SheetTheme.DARK.screenshotDim,
        scrimDim = SheetTheme.DARK.scrimDim,
        primaryContainer = SheetTheme.DARK.primaryContainer,
        onPrimaryContainer = SheetTheme.DARK.onPrimaryContainer,
        // The thanks: a dark pill with the card's border (the frame's quote color and text), as the web SDK's.
        inverseSurface = DARK_CARD,
        inverseOnSurface = DARK_ON_SURFACE,
        outline = DARK_OUTLINE,
        outlineVariant = DARK_OUTLINE,
        surfaceContainer = DARK_CARD,
        errorContainer = SheetTheme.DARK.errorContainer,
        onErrorContainer = SheetTheme.DARK.onErrorContainer,
        pinPlacedDim = SheetTheme.DARK.pinPlacedDim,
    )

    fun of(theme: PintivTheme, night: Boolean): FixAskColors {
        if (!night || !SheetTheme.isDefault(theme)) {
            val palette = ChooserPalette.of(theme, night)
            val light = !night && SheetTheme.isDefault(theme)
            return FixAskColors(
                theme = SheetTheme.of(theme, night),
                palette = palette,
                sheetBorder = 0,
                slotFill = withAlpha(palette.onSurfaceVariant, 0.12f),
                slotBorder = if (light) LIGHT_SLOT_BORDER else palette.rowBorder,
            )
        }
        val accent = BrandingEnvironment.accent(true)
        val dark = BrandingEnvironment.apply(withDims(theme), accent, true)
        val base = ChooserPalette(
            surface = DARK_SURFACE,
            onSurface = DARK_ON_SURFACE,
            onSurfaceVariant = DARK_ON_SURFACE_VARIANT,
            card = DARK_CARD,
            iconContainer = SheetTheme.DARK.primaryContainer,
            accent = SheetTheme.DARK.primary,
            scrimDim = theme.scrimDim.takeIf { it != PintivTheme.DEFAULT.scrimDim } ?: SheetTheme.DARK.scrimDim,
            hint = DARK_ON_SURFACE,
            onHint = DARK_SURFACE,
            ripple = withAlpha(DARK_ON_SURFACE, 0.12f),
            row = DARK_SURFACE,
            rowBorder = DARK_OUTLINE,
            highlight = SheetTheme.DARK.primaryContainer,
            highlightIcon = SheetTheme.DARK.primary,
            onHighlightIcon = DARK_SURFACE,
        )
        return FixAskColors(
            theme = dark,
            palette = ChooserPalette.branded(base, accent, true),
            sheetBorder = DARK_SHEET_BORDER,
            slotFill = withAlpha(DARK_ON_SURFACE_VARIANT, 0.12f),
            slotBorder = DARK_SLOT_BORDER,
        )
    }

    /** [DARK] with the app's own dims, when it changed them. */
    private fun withDims(theme: PintivTheme): PintivTheme {
        val d = PintivTheme.DEFAULT
        if (theme.scrimDim == d.scrimDim && theme.screenshotDim == d.screenshotDim && theme.pinPlacedDim == d.pinPlacedDim) return DARK
        return PintivTheme(
            primary = DARK.primary, onPrimary = DARK.onPrimary, surface = DARK.surface, onSurface = DARK.onSurface,
            onSurfaceVariant = DARK.onSurfaceVariant, screenshotDim = theme.screenshotDim, scrimDim = theme.scrimDim,
            primaryContainer = DARK.primaryContainer, onPrimaryContainer = DARK.onPrimaryContainer,
            inverseSurface = DARK.inverseSurface, inverseOnSurface = DARK.inverseOnSurface, outline = DARK.outline,
            outlineVariant = DARK.outlineVariant, surfaceContainer = DARK.surfaceContainer,
            errorContainer = DARK.errorContainer, onErrorContainer = DARK.onErrorContainer, pinPlacedDim = theme.pinPlacedDim,
        )
    }
}

/** TalkBack calls the ✕ a button, as the chooser's Close. */
private object ButtonRole : View.AccessibilityDelegate() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) = safely("fix ask sheet close role") {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = android.widget.Button::class.java.name
    }
}

/**
 * The reply's checkbox, as the design draws it: a 20 dp square with 4 dp corners, the brand blue with a white check when on, a 2 dp
 * outline when off; faded when disabled; a 2 dp ring around it while it has keyboard or switch focus. Nothing else drawn
 * behind it.
 */
internal class PintivCheckDrawable(
    context: Context,
    private val on: Int,
    private val onCheck: Int,
    private val off: Int,
) : android.graphics.drawable.Drawable() {
    private val size = context.dp(20)
    private val box = context.dp(32)
    private val radius = context.dpF(4f)
    private val stroke = context.dpF(2f)
    private val check = IconDrawable(context, Icon.CHECK, 14f, onCheck)
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.FILL }
    private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = stroke }
    private val rect = android.graphics.RectF()
    private var checked = false
    private var enabled = true
    private var focused = false
    private val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = stroke
        color = on
    }

    override fun getIntrinsicWidth(): Int = box
    override fun getIntrinsicHeight(): Int = box
    override fun isStateful(): Boolean = true

    override fun onStateChange(state: IntArray): Boolean = safelyOr("fix ask sheet checkbox state", false) {
        val c = state.contains(android.R.attr.state_checked)
        val e = state.contains(android.R.attr.state_enabled)
        val f = state.contains(android.R.attr.state_focused)
        val changed = c != checked || e != enabled || f != focused
        checked = c
        enabled = e
        focused = f
        changed
    }

    override fun draw(canvas: android.graphics.Canvas) = safely("fix ask sheet checkbox paint") {
        val b = bounds
        val left = b.left + (b.width() - size) / 2f
        val top = b.top + (b.height() - size) / 2f
        val a = if (enabled) 255 else 97
        if (focused) {
            // Inside the 32 dp box: 2 dp out from the square, 2 dp wide.
            val o = stroke + stroke / 2f
            rect.set(left - o, top - o, left + size + o, top + size + o)
            canvas.drawRoundRect(rect, radius + o, radius + o, ring)
        }
        if (checked) {
            rect.set(left, top, left + size, top + size)
            fill.color = on
            fill.alpha = a
            canvas.drawRoundRect(rect, radius, radius, fill)
            check.alpha = a
            val cw = check.intrinsicWidth
            val ch = check.intrinsicHeight
            val cx = Math.round(left + (size - cw) / 2f)
            val cy = Math.round(top + (size - ch) / 2f)
            check.setBounds(cx, cy, cx + cw, cy + ch)
            check.draw(canvas)
        } else {
            val h = stroke / 2f
            rect.set(left + h, top + h, left + size - h, top + size - h)
            line.color = off
            line.alpha = a
            canvas.drawRoundRect(rect, radius, radius, line)
        }
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
