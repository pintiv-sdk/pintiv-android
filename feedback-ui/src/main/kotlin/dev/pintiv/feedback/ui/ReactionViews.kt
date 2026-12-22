package dev.pintiv.feedback.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

/** The reactions' shared pieces in pin mode's and App Review's thread cards. */
internal object ReactionViews {
    /** The choices' width: pintiv's five and +, 48 dp each, and 4 dp either side. */
    const val CHOICES_WIDTH_DP: Int = 6 * 48 + 8

    /** How far a review card's choices reach into its message column's right padding (46 dp, the add button's room). */
    const val REVIEW_CHOICES_OVERHANG_DP: Int = 32

    /** The room a review card's choices have on a [rootDp]-wide screen (the card: 361 dp at most, 16 dp from each side). */
    fun reviewChoicesRoomDp(rootDp: Int): Int = minOf(361, maxOf(rootDp - 32, 200)) - 14 - 46 + REVIEW_CHOICES_OVERHANG_DP

    /** The room pin mode's choices have (not indented: the card's 16 dp padding either side; 360 dp at most). */
    fun threadChoicesRoomDp(rootDp: Int): Int = minOf(360, maxOf(rootDp - 32, 200)) - 32

    /**
     * What TalkBack reads for [emoji]: the five's names ("party popper"), else the picker's name for it when its catalog
     * is in memory ("fire"), else the emoji itself (TalkBack reads it).
     */
    fun nameOf(context: Context, emoji: String): String = when (ReviewReactions.keyOf(emoji)) {
        "thumbs_up" -> context.getString(R.string.pintiv_reaction_thumbs_up)
        "eyes" -> context.getString(R.string.pintiv_reaction_eyes)
        "heart" -> context.getString(R.string.pintiv_reaction_heart)
        "tada" -> context.getString(R.string.pintiv_reaction_tada)
        "joy" -> context.getString(R.string.pintiv_reaction_joy)
        else -> try {
            EmojiPickerData.current?.name(emoji)
        } catch (_: Throwable) {
            null
        } ?: emoji
    }

    /**
     * The choices a message's ☺ (or a long press on it) opens: pintiv's five, then + for every emoji. Each a 48 dp
     * target with its TalkBack label. [onPick] gets the emoji; [onMore] opens the full picker.
     */
    fun choices(context: Context, theme: PintivTheme, onPick: (String) -> Unit, onMore: () -> Unit): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(theme.surfaceContainer, context.dpF(24f), theme.outlineVariant, context.dp(1))
            setPadding(context.dp(4), 0, context.dp(4), 0)
            visibility = View.GONE
            if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_reaction_quick)
        }
        for (emoji in ReviewReactions.CHOICES) {
            row.addView(TextView(context).apply {
                text = emoji
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                minWidth = context.dp(48)
                minHeight = context.dp(48)
                isClickable = true
                isFocusable = true
                tag = "choice.$emoji"
                contentDescription = context.getString(R.string.pintiv_reaction_choice, nameOf(context, emoji))
                background = ripple(null, GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }, SheetTheme.ripple(theme))
                setOnClickListener { safely("reaction choice") { onPick(emoji) } }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        row.addView(FrameLayout(context).apply {
            addView(ImageView(context).apply {
                setImageDrawable(IconDrawable(context, Icon.PLUS, 12f, theme.onSurfaceVariant))
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(context.dp(24), context.dp(24), Gravity.CENTER))
            isClickable = true
            isFocusable = true
            tag = "choice.more"
            contentDescription = context.getString(R.string.pintiv_reaction_more)
            background = ripple(null, GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }, SheetTheme.ripple(theme))
            setOnClickListener { safely("reaction more") { onMore() } }
        }, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
        return row
    }

    /**
     * A long press on [target] (a message's author and text) opens its choices, as iOS's long press does; TalkBack gets
     * the same as a custom action ("Add a reaction"). [enabled]: whether it can react now.
     */
    fun longPress(target: View, enabled: () -> Boolean, open: () -> Unit) {
        target.isLongClickable = true
        target.setOnLongClickListener {
            var done = false
            safely("reaction long press") {
                if (enabled()) {
                    Haptics.tick(target)
                    open()
                    done = true
                }
            }
            done
        }
        try {
            target.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    safely("reaction long press a11y") {
                        if (enabled()) {
                            info.addAction(
                                android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                                    android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK,
                                    host.context.getString(R.string.pintiv_reaction_long_press),
                                ),
                            )
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }
}

/**
 * Opens the full emoji picker over [root] (one at a time) for a message, and closes it: pin mode's and App Review's
 * layers each hold one. Main thread.
 */
internal class EmojiPickerHost(
    private val root: FrameLayout,
    private val theme: PintivTheme,
    private val insets: () -> SafeInsets,
) {
    private var sheet: EmojiPickerSheet? = null

    /** The overlay's other views, hidden from TalkBack while the sheet is open, with what they had before. */
    private var hidden: List<Pair<View, Int>> = emptyList()

    val isOpen: Boolean get() = sheet != null

    /** The sheet open now (debug API and device tests). */
    val current: EmojiPickerSheet? get() = sheet

    /**
     * Opens it: [isMine] tints the emoji the message has from the person; [onPick] gets a pick (the sheet closes first);
     * [onSearched] a settled search's count.
     */
    fun open(isMine: (String) -> Boolean, onPick: (String, String) -> Unit, onSearched: (Int) -> Unit) {
        close()
        val s = EmojiPickerSheet(root.context, theme, isMine, object : EmojiPickerSheet.Listener {
            override fun onPick(emoji: String, from: String) {
                close()
                onPick(emoji, from)
            }

            override fun onDismiss() {
                close()
            }

            override fun onSearched(count: Int) = onSearched(count)
        })
        sheet = s
        s.setInsets(insets())
        s.insetsSource = insets
        // TalkBack stays in the sheet: what's behind it (the thread card, the pins) is hidden from it until it closes.
        hidden = (0 until root.childCount).map { root.getChildAt(it) }
            .filter { it.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
            .map { it to it.importantForAccessibility }
        for ((v, _) in hidden) v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        // Over everything in pin mode: the thread card, the pins and the hint stay under its scrim.
        s.translationZ = root.context.dpF(32f)
        root.addView(s, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        s.start()
        s.post { safely("reaction emoji a11y") { s.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) } }
    }

    /** Closes it (a search waiting to be counted is counted). True when it was open. */
    fun close(): Boolean {
        val s = sheet ?: return false
        sheet = null
        for ((v, mode) in hidden) {
            try {
                v.importantForAccessibility = mode
            } catch (_: Throwable) {
            }
        }
        hidden = emptyList()
        try {
            s.close()
        } catch (_: Throwable) {
        }
        try {
            root.removeView(s)
        } catch (_: Throwable) {
        }
        return true
    }
}
