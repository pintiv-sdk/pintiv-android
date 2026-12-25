@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import dev.pintiv.feedback.net.EntryOption
import dev.pintiv.feedback.net.SdkEntry
import kotlin.math.abs

/**
 * The chooser's and the pick-a-screen pin's colors. Light: the host's [PintivTheme] (the approved design's values by
 * default). Dark (the system or app in night mode): pintiv's dark roles, the same layout with Material 3 dark tones of
 * pintiv's primary.
 */
internal class ChooserPalette(
    val surface: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val card: Int,
    val iconContainer: Int,
    val accent: Int,
    val scrimDim: Float,
    val hint: Int,
    val onHint: Int,
    val ripple: Int,
    /** An option row's fill and hairline border. */
    val row: Int,
    val rowBorder: Int,
    /** The highlighted (first capture) option: its fill, its icon tile and the pin on it. */
    val highlight: Int,
    val highlightIcon: Int,
    val onHighlightIcon: Int,
) {
    companion object {
        /** Whether pintiv's UI is dark: Branding's forced theme, else the app's night mode ([BrandingEnvironment]). */
        fun isNight(context: Context): Boolean = BrandingEnvironment.isNight(context)

        /** The palette of the mode, with the Branding's accent for it when there is one. */
        fun of(theme: PintivTheme, night: Boolean): ChooserPalette =
            branded(base(theme, night), BrandingEnvironment.accent(night), night)

        /** [p] with [accent] (null: [p] itself): the accent, its container and the icon on it. Pure. */
        fun branded(p: ChooserPalette, accent: Int?, night: Boolean): ChooserPalette {
            if (accent == null) return p
            val t = BrandTones(accent, p.surface, night, p.onSurfaceVariant)
            return ChooserPalette(
                surface = p.surface, onSurface = p.onSurface, onSurfaceVariant = p.onSurfaceVariant, card = p.card,
                iconContainer = t.container, accent = t.text, scrimDim = p.scrimDim, hint = p.hint, onHint = p.onHint,
                ripple = p.ripple, row = p.row, rowBorder = p.rowBorder, highlight = t.container,
                highlightIcon = t.primary, onHighlightIcon = t.onPrimary,
            )
        }

        private fun base(theme: PintivTheme, night: Boolean): ChooserPalette = if (!night) {
            ChooserPalette(
                surface = theme.surface,
                onSurface = theme.onSurface,
                onSurfaceVariant = theme.onSurfaceVariant,
                card = theme.surfaceContainer,
                iconContainer = theme.primaryContainer,
                accent = theme.primary,
                scrimDim = theme.scrimDim,
                hint = theme.inverseSurface,
                onHint = theme.inverseOnSurface,
                ripple = withAlpha(theme.onSurface, 0.12f),
                row = theme.surface,
                rowBorder = theme.outlineVariant,
                highlight = theme.primaryContainer,
                highlightIcon = theme.primary,
                onHighlightIcon = theme.onPrimary,
            )
        } else {
            ChooserPalette(
                surface = 0xFF1B1C2B.toInt(),
                onSurface = 0xFFE4E3F4.toInt(),
                onSurfaceVariant = 0xFFC6C6DA.toInt(),
                card = 0xFF262838.toInt(),
                iconContainer = 0xFF2F2A6B.toInt(),
                accent = 0xFFC3C0FF.toInt(),
                scrimDim = 0.5f,
                hint = 0xFFE4E3F4.toInt(),
                onHint = 0xFF1B1C2B.toInt(),
                ripple = 0x1FE4E3F4,
                row = 0xFF1B1C2B.toInt(),
                rowBorder = 0xFF3A3C52.toInt(),
                highlight = 0xFF2F2A6B.toInt(),
                highlightIcon = 0xFFC3C0FF.toInt(),
                onHighlightIcon = 0xFF1B1C2B.toInt(),
            )
        }
    }
}

/**
 * The feedback chooser: a Material 3 bottom sheet over the app, in its own dialog window (excluded from
 * capture). A tap outside, swiping it down, Close and back all close it ([Listener.onDismissed], once). Each option
 * is one control for TalkBack; the text is in sp, and the sheet scrolls when the font is large. Main thread.
 */
@SuppressLint("ViewConstructor")
internal class ChooserDialog(
    activity: Activity,
    private val entry: SdkEntry,
    private val palette: ChooserPalette,
    private val listener: Listener,
    /** The My feedback option and the "Powered by pintiv" footer. */
    private val extras: Extras = Extras(),
) : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {
    interface Listener {
        fun onChosen(option: EntryOption)
        fun onDismissed()

        /** My feedback was chosen (the chooser closes first). */
        fun onMyFeedback() = Unit

        /** "Powered by pintiv" was tapped. */
        fun onPoweredBy() = Unit
    }

    class Extras(val myFeedback: Boolean = false, val poweredBy: Boolean = false)

    private var myFeedbackPill: TextView? = null

    fun myFeedbackPillText(): String? = myFeedbackPill?.takeIf { it.visibility == View.VISIBLE }?.text?.toString()

    /** The My feedback row's new-reply pill ("1 reply", "N replies"); null hides it. */
    fun setMyFeedbackPill(text: String?) {
        val p = myFeedbackPill ?: return
        p.text = text ?: ""
        p.visibility = if (text == null) View.GONE else View.VISIBLE
        (p.parent as? View)?.let { row ->
            val base = row.getTag(R.id.pintiv_tag_label) as? String ?: return@let
            row.contentDescription = if (text == null) base else "$base. $text"
        }
    }

    private val hostAppearance = HostBars.read(activity)
    private var finished = false
    val root: ChooserRoot = ChooserRoot(activity, palette, ::cancelByUser)
    private val optionViews = ArrayList<View>()

    /** The chosen option's icon on screen, when it was tapped (the pintiv pin's flight starts there). */
    private var chosenIcon: android.graphics.RectF? = null
    private val iconViews = HashMap<View, View>()

    /** The tapped option's icon on screen, or null. */
    fun pickIconOnScreen(): android.graphics.RectF? = chosenIcon
    private var cancelView: View? = null

    init {
        setCancelable(false) // back is handled below, with its event
        setCanceledOnTouchOutside(false)
        buildSheet(activity)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        safely("chooser create") {
            super.onCreate(savedInstanceState)
            setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val w = window ?: return
            OverlayWindow.configure(w, hostAppearance)
            try {
                w.setTitle(context.getString(R.string.pintiv_chooser_title))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStart() = safely("chooser show") {
        super.onStart()
        root.animateIn()
    }

    @Deprecated("Dialog back handling")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        safely("chooser back") { cancelByUser() }
    }

    /** Closed by the person (Close, outside, swipe, back): [Listener.onDismissed]. */
    private fun cancelByUser() {
        if (finished) return
        finished = true
        root.animateOut { closeWindow() }
        safely("chooser") { listener.onDismissed() }
    }

    private fun choose(option: EntryOption) {
        if (finished) return
        finished = true
        // The window goes at once: a capture must not see it, and a Custom Tab opens over the app.
        closeWindow()
        safely("chooser") { listener.onChosen(option) }
    }

    /** Closes without an event (the activity went away, or pintiv was reset); returns whether it was still open. */
    fun closeQuietly(): Boolean {
        val was = !finished
        finished = true
        closeWindow()
        return was
    }

    val isFinished: Boolean get() = finished

    private fun closeWindow() {
        try {
            if (isShowing) dismiss()
        } catch (_: Throwable) {
        }
    }

    /** The on-screen center of "option0".."option3" or "close" ("cancel" too), for the debug API; null when not shown. */
    fun controlCenterOnScreen(name: String): IntArray? {
        val v = when {
            name == "close" || name == "cancel" -> cancelView
            name == "poweredBy" -> poweredByView
            name.startsWith("option") -> name.removePrefix("option").toIntOrNull()?.let { optionViews.getOrNull(it) }
            else -> null
        } ?: return null
        if (!v.isAttachedToWindow || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    private fun buildSheet(ctx: Context) {
        val sheet = root.content
        sheet.addView(TextView(ctx).apply {
            text = entry.title ?: ctx.getString(R.string.pintiv_chooser_title)
            // Larger and medium weight.
            style(Type.HEADLINE_SMALL, palette.onSurface)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ctx.dp(4) })
        sheet.addView(TextView(ctx).apply {
            text = entry.subtitle ?: ctx.getString(R.string.pintiv_chooser_subtitle)
            style(Type.BODY_MEDIUM, palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ctx.dp(20) })
        val highlighted = ChooserRules.highlightedIndex(entry.options)
        // My feedback goes before the first link (Point out something, My feedback, Explore ideas).
        val myAt = if (extras.myFeedback) ChooserRules.myFeedbackIndex(entry.options) else -1
        var shown = 0
        entry.options.forEachIndexed { i, option ->
            if (i == myAt) {
                val my = myFeedbackRow(ctx)
                optionViews.add(my)
                sheet.addView(my, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (shown > 0) topMargin = ctx.dp(12)
                })
                shown++
            }
            val row = optionRow(ctx, option, i == highlighted)
            optionViews.add(row)
            sheet.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (shown > 0) topMargin = ctx.dp(12)
            })
            shown++
        }
        if (myAt == entry.options.size) {
            val my = myFeedbackRow(ctx)
            optionViews.add(my)
            sheet.addView(my, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (shown > 0) topMargin = ctx.dp(12)
            })
        }
        // "ⓘ {link title} opens the community feedback board.", when there's a link option.
        ChooserRules.linkNoteTitle(entry.options) { ctx.getString(it) }?.let { linkTitle ->
            sheet.addView(TextView(ctx).apply {
                text = ctx.getString(R.string.pintiv_chooser_link_note, linkTitle)
                // TalkBack reads the sentence, not the ⓘ symbol's name.
                contentDescription = ChooserRules.withoutInfoGlyph(text.toString())
                style(Type.BODY_SMALL, palette.onSurfaceVariant)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(16) })
        }
        val close = TextView(ctx).apply {
            setText(R.string.pintiv_chooser_close)
            style(Type.LABEL_LARGE, palette.accent)
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            minWidth = ctx.dp(88)
            setPadding(ctx.dp(16), 0, ctx.dp(16), 0)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, ctx.dpF(24f)), palette.ripple)
            setOnClickListener { safely("chooser close") { cancelByUser() } }
            setAccessibilityDelegate(ButtonRole)
        }
        cancelView = close
        sheet.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = ctx.dp(8)
        })
        if (extras.poweredBy) {
            val footer = PoweredByFooter(ctx, palette.onSurfaceVariant, palette.onSurface, palette.surface != Color.WHITE && Color.luminance(palette.surface) < 0.5f, palette.ripple) {
                listener.onPoweredBy()
            }
            poweredByView = footer
            sheet.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            })
        }
    }

    private var poweredByView: View? = null

    /** The My feedback row: the person icon, title and subtitle, the new-reply pill and ›. */
    private fun myFeedbackRow(ctx: Context): View {
        val title = ctx.getString(R.string.pintiv_my_feedback_title)
        val subtitle = ctx.getString(R.string.pintiv_my_feedback_subtitle)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
            minimumHeight = ctx.dp(48)
            background = ripple(rounded(palette.row, ctx.dpF(16f), palette.rowBorder, Math.max(1, ctx.dp(1))), rounded(Color.BLACK, ctx.dpF(16f)), palette.ripple)
            isClickable = true
            isFocusable = true
            val label = ChooserRules.accessibilityLabel(title, subtitle, false, "")
            contentDescription = label
            setTag(R.id.pintiv_tag_label, label)
            setAccessibilityDelegate(ButtonRole)
            setOnClickListener { safely("chooser my feedback") { chooseMyFeedback() } }
        }
        val icon = FrameLayout(ctx).apply {
            background = rounded(palette.iconContainer, ctx.dpF(12f))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        icon.addView(ImageView(ctx).apply { setImageDrawable(IconDrawable(ctx, Icon.CHAT, 20f, palette.accent)) }, FrameLayout.LayoutParams(ctx.dp(24), ctx.dp(24), Gravity.CENTER))
        row.addView(icon, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)).apply { marginEnd = ctx.dp(16) })
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        texts.addView(TextView(ctx).apply { text = title; style(Type.BODY_LARGE, palette.onSurface); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
        texts.addView(TextView(ctx).apply { text = subtitle; style(Type.BODY_MEDIUM, palette.onSurfaceVariant) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(2) })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // The new-reply pill: a light lavender pill with pintiv-blue text (dark: the dark tones); no chevron.
        val pill = TextView(ctx).apply {
            style(Type.LABEL_MEDIUM, palette.accent)
            background = rounded(palette.iconContainer, ctx.dpF(12f))
            setPadding(ctx.dp(10), ctx.dp(3), ctx.dp(10), ctx.dp(3))
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        myFeedbackPill = pill
        row.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        return row
    }

    private fun chooseMyFeedback() {
        if (finished) return
        finished = true
        closeWindow()
        safely("chooser") { listener.onMyFeedback() }
    }

    /**
     * One option: a white 16 dp card with a hairline border, the icon on a 12 dp rounded tile,
     * the title and subtitle, and › or ↗. The [highlighted] one (the first capture option) has a pintiv-tint fill, no
     * border, and a solid pintiv-blue tile with a white pin.
     */
    private fun optionRow(ctx: Context, option: EntryOption, highlighted: Boolean): View {
        val (titleRes, subtitleRes) = ChooserRules.defaultTexts(option)
        val title = ChooserRules.text(option.title, titleRes) { ctx.getString(it) }
        val subtitle = ChooserRules.text(option.subtitle, subtitleRes) { ctx.getString(it) }
        val isLink = option is EntryOption.Link
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
            minimumHeight = ctx.dp(48)
            val shape = if (highlighted) {
                rounded(palette.highlight, ctx.dpF(16f))
            } else {
                rounded(palette.row, ctx.dpF(16f), palette.rowBorder, Math.max(1, ctx.dp(1)))
            }
            background = ripple(shape, rounded(Color.BLACK, ctx.dpF(16f)), palette.ripple)
            isClickable = true
            isFocusable = true
            contentDescription = ChooserRules.accessibilityLabel(title, subtitle, isLink, ctx.getString(R.string.pintiv_chooser_opens_browser))
            setAccessibilityDelegate(ButtonRole)
            setOnClickListener { v ->
                safely("chooser option") {
                    chosenIcon = iconViews[v]?.let { ic ->
                        if (!ic.isAttachedToWindow || ic.width == 0) return@let null
                        val loc = IntArray(2)
                        ic.getLocationOnScreen(loc)
                        android.graphics.RectF(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + ic.width).toFloat(), (loc[1] + ic.height).toFloat())
                    }
                    choose(option)
                }
            }
        }
        val icon = FrameLayout(ctx).apply {
            background = rounded(if (highlighted) palette.highlightIcon else palette.iconContainer, ctx.dpF(12f))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val glyphColor = if (highlighted) palette.onHighlightIcon else palette.accent
        val glyph: Drawable = when (option) {
            is EntryOption.Capture -> PinMarkDrawable(ctx, glyphColor)
            is EntryOption.Link -> LightbulbDrawable(ctx, glyphColor)
        }
        val glyphView = ImageView(ctx).apply { setImageDrawable(glyph) }
        icon.addView(glyphView, FrameLayout.LayoutParams(ctx.dp(24), ctx.dp(24), Gravity.CENTER))
        iconViews[row] = glyphView
        row.addView(icon, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)).apply { marginEnd = ctx.dp(16) })
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        texts.addView(TextView(ctx).apply { text = title; style(Type.BODY_LARGE, palette.onSurface); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
        texts.addView(TextView(ctx).apply { text = subtitle; style(Type.BODY_MEDIUM, palette.onSurfaceVariant) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(2) })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val trailing = ImageView(ctx).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(
                if (isLink) {
                    OpenExternallyDrawable(ctx, palette.onSurface)
                } else {
                    IconDrawable(ctx, Icon.CHEVRON, 7.4f, palette.onSurface).apply { isAutoMirrored = true }
                },
            )
        }
        row.addView(trailing, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)).apply { marginStart = ctx.dp(16) })
        return row
    }

    /** TalkBack says "button" for the rows and Close. */
    private object ButtonRole : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) = safely("chooser accessibility") {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = android.widget.Button::class.java.name
        }
    }
}

/**
 * The chooser's window content: the scrim (a tap closes) and the sheet at the bottom (28 dp top corners, the drag
 * handle, and a scrolling column). Dragging the sheet down past a quarter of its height, or flinging it down, closes it.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class ChooserRoot(
    context: Context,
    private val palette: ChooserPalette,
    private val onDismiss: () -> Unit,
    /** The sheet's hairline border ("Is this fixed for you?" in dark: the approved dark design's); 0, none. */
    sheetBorder: Int = 0,
) : FrameLayout(context) {
    /** Whether a tap outside or a swipe down closes the sheet now (always, for the chooser). */
    var dismissible: () -> Boolean = { true }

    /** A tap outside while it may not close (the reply's keyboard goes instead). */
    var onOutsideWhileKept: (() -> Unit)? = null

    private val scrim = View(context).apply {
        setBackgroundColor(withAlpha(Color.BLACK, palette.scrimDim))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { safely("chooser scrim") { if (dismissible()) onDismiss() else onOutsideWhileKept?.invoke() } }
    }
    private val sheet = SheetFrame(context)
    private val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER }

    /** The sheet's column: the title, the subtitle, the options and Cancel. */
    val content: LinearLayout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private var insets = SafeInsets.ZERO

    init {
        pintivExcludedFromCapture = true
        if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_chooser_title)
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        sheet.background = GradientDrawable().apply {
            setColor(palette.surface)
            val r = context.dpF(28f)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            if (sheetBorder != 0) setStroke(context.dp(1), sheetBorder)
        }
        sheet.isClickable = true // touches on the sheet never reach the scrim
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        // The drag handle (32 × 4 dp, 40% of on-surface) in a 12 dp row, then 20 dp.
        val handleRow = FrameLayout(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        handleRow.addView(View(context).apply { background = rounded(withAlpha(palette.onSurfaceVariant, 0.4f), context.dpF(2f)) },
            LayoutParams(context.dp(32), context.dp(4), Gravity.CENTER))
        column.addView(handleRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dp(12)).apply { topMargin = context.dp(12); bottomMargin = context.dp(20) })
        content.setPadding(context.dp(24), 0, context.dp(24), context.dp(24))
        scroll.addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        column.addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        sheet.addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setOnApplyWindowInsetsListener { _, wi ->
            safelyOr("chooser insets", wi) {
                insets = SafeInsets.of(wi)
                // Above the navigation bar, or the keyboard when it's up ("Is this fixed for you?"'s reply; the chooser
                // has no field).
                sheet.setPadding(insets.left, 0, insets.right, insets.sheetBottom + context.dp(8))
                requestLayout()
                wi
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            // The sheet is at most 640 dp wide (centered on tablets and in landscape) and leaves the status bar and 48 dp
            // of scrim above it; beyond that its column scrolls (the largest font scale).
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            val lp = sheet.layoutParams as LayoutParams
            val maxW = context.dp(640)
            lp.width = if (width > maxW) maxW else LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            sheet.maxHeight = (height - insets.top - context.dp(48)).coerceAtLeast(context.dp(160))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        } catch (t: Throwable) {
            setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
            failed("chooser measure", t)
        }
    }

    fun animateIn() {
        if (!animationsEnabled(context)) return
        sheet.post {
            safely("chooser animation") {
                sheet.translationY = sheet.height.toFloat()
                scrim.alpha = 0f
                sheet.animate().translationY(0f).setDuration(250).setInterpolator(DecelerateInterpolator()).start()
                scrim.animate().alpha(1f).setDuration(250).start()
            }
        }
    }

    fun animateOut(done: () -> Unit) {
        if (!animationsEnabled(context) || !isAttachedToWindow) return done()
        scrim.animate().alpha(0f).setDuration(150).start()
        sheet.animate().translationY(sheet.height.toFloat()).setDuration(150).setListener(object : AnimatorListenerAdapter() {
            private var ran = false
            override fun onAnimationEnd(animation: Animator) = once()
            override fun onAnimationCancel(animation: Animator) = once()
            private fun once() {
                if (ran) return
                ran = true
                safely("chooser close") { done() }
            }
        }).start()
    }

    /** The sheet: capped in height, and dragged down from anywhere while its column is scrolled to the top. */
    private inner class SheetFrame(context: Context) : FrameLayout(context) {
        var maxHeight: Int = Int.MAX_VALUE
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity
        private var downY = 0f
        private var downX = 0f
        private var dragging = false
        private var velocity: VelocityTracker? = null

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            try {
                val h = MeasureSpec.getSize(heightMeasureSpec)
                val cap = minOf(h, maxHeight)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
            } catch (t: Throwable) {
                setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
                failed("chooser sheet measure", t)
            }
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            try {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY; dragging = false
                        velocity?.recycle()
                        velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocity?.addMovement(e)
                        val dy = e.rawY - downY
                        val dx = e.rawX - downX
                        if (dy > slop && abs(dy) > abs(dx) && !scroll.canScrollVertically(-1) && dismissible()) {
                            dragging = true
                            downY = e.rawY
                            return true
                        }
                    }
                }
            } catch (t: Throwable) {
                failed("chooser sheet drag", t)
            }
            return false
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            try {
                velocity?.addMovement(e)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY
                        velocity?.recycle()
                        velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.rawY - downY
                        if (!dragging && dy > slop && dismissible()) {
                            dragging = true
                            downY = e.rawY
                        }
                        if (dragging) translationY = (e.rawY - downY).coerceAtLeast(0f)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            val v = velocity
                            v?.computeCurrentVelocity(1000)
                            val vy = v?.yVelocity ?: 0f
                            if (SheetDrag.closes(translationY, height.toFloat(), vy, minFling * 4f, e.actionMasked == MotionEvent.ACTION_UP)) {
                                onDismiss()
                            } else {
                                animate().translationY(0f).setDuration(150).start()
                            }
                        }
                        dragging = false
                        velocity?.recycle()
                        velocity = null
                    }
                }
            } catch (t: Throwable) {
                failed("chooser sheet touch", t)
            }
            return true
        }
    }
}

/** When letting go of a dragged sheet closes it. Pure, for the JVM tests. */
internal object SheetDrag {
    /**
     * Closes when let go ([released]; a cancel never closes) after a drag past a quarter of its [height], or a downward
     * fling faster than [flingVelocity] that moved it at all.
     */
    fun closes(offset: Float, height: Float, velocityY: Float, flingVelocity: Float, released: Boolean): Boolean =
        released && offset > 0f && (offset > height / 4f || velocityY > flingVelocity)
}

/** pintiv's pin mark, 20 × 24 within a 24 dp box, in [color]. */
internal class PinMarkDrawable(context: Context, color: Int) : Drawable() {
    private val size = context.dp(24)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
    private val path = Path()

    init {
        val gh = context.dpF(22f)
        val s = gh / PinGlyph.HEIGHT
        val m = android.graphics.Matrix()
        m.setScale(s, s)
        m.postTranslate((size - PinGlyph.WIDTH * s) / 2f, (size - gh) / 2f)
        PinGlyph.path().transform(m, path)
        path.fillType = Path.FillType.EVEN_ODD
    }

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun draw(canvas: Canvas) = safely("chooser icon paint") {
        canvas.save()
        canvas.translate(bounds.left + (bounds.width() - size) / 2f, bounds.top + (bounds.height() - size) / 2f)
        canvas.drawPath(path, paint)
        canvas.restore()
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

/** "Open externally": an arrow to the top corner, stroked, 20 dp. Mirrored in right-to-left layouts. */
internal class OpenExternallyDrawable(context: Context, color: Int) : Drawable() {
    private val size = context.dp(20)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1.75f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    init {
        // The SVG's 24-unit path, drawn 10 dp across in the middle of the 20 dp box.
        val s = context.dpF(10f) / 20.43f
        val o = (size - context.dpF(10f)) / 2f
        fun x(v: Float) = o + (v - 1.787f) * s
        path.moveTo(x(1.787f), x(22.213f)); path.lineTo(x(22.213f), x(1.787f))
        path.moveTo(x(22.213f), x(16.085f)); path.lineTo(x(22.213f), x(1.787f)); path.lineTo(x(7.915f), x(1.787f))
    }

    override fun isAutoMirrored(): Boolean = true

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun draw(canvas: Canvas) = safely("chooser icon paint") {
        canvas.save()
        canvas.translate(bounds.left + (bounds.width() - size) / 2f, bounds.top + (bounds.height() - size) / 2f)
        if (layoutDirection == android.util.LayoutDirection.RTL) canvas.scale(-1f, 1f, size / 2f, size / 2f)
        canvas.drawPath(path, paint)
        canvas.restore()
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

/** A lightbulb (the `ideas` icon), stroked in a 24 dp box, in [color]. */
internal class LightbulbDrawable(context: Context, color: Int) : Drawable() {
    private val size = context.dp(24)
    private val unit = size / 24f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 2f * unit
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path().apply {
        // The bulb: most of a circle, open at the bottom where it narrows into the neck.
        val r = 6.5f * unit
        addArc(android.graphics.RectF(12f * unit - r, 9f * unit - r, 12f * unit + r, 9f * unit + r), 135f, 270f)
        moveTo(7.4f * unit, 13.6f * unit); lineTo(9f * unit, 16f * unit); lineTo(15f * unit, 16f * unit); lineTo(16.6f * unit, 13.6f * unit)
        moveTo(9.5f * unit, 19f * unit); lineTo(14.5f * unit, 19f * unit)
        moveTo(10.5f * unit, 22f * unit); lineTo(13.5f * unit, 22f * unit)
    }

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun draw(canvas: Canvas) = safely("chooser icon paint") {
        canvas.save()
        canvas.translate(bounds.left + (bounds.width() - size) / 2f, bounds.top + (bounds.height() - size) / 2f)
        canvas.drawPath(path, paint)
        canvas.restore()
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
