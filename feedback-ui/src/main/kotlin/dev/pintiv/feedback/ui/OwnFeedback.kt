package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

// Edit, Archive and Delete on your own feedback: the rules first (unit-tested),
// then the ⋮ menu and the delete dialog. Main thread; every tap is guarded.

/** What the ⋮ menu offers, and the rules around it. Pure. */
internal object OwnActions {
    enum class Item { EDIT, ARCHIVE, DELETE }

    /** Archive's `from`, and Restore's. */
    const val FROM_MENU: String = "menu"
    const val FROM_TOAST: String = "toast"
    const val FROM_MY_FEEDBACK: String = "my_feedback"

    /** How long the "Archived" snackbar (and its Undo) stays: 5 seconds, or 20 with TalkBack on (as the Sent toast's Undo). */
    const val SNACKBAR_MILLIS: Long = 5_000

    fun snackbarMillis(accessibilityOn: Boolean): Long = if (accessibilityOn) DockRules.HOLD_ACCESSIBLE_MILLIS else SNACKBAR_MILLIS

    /**
     * The ⋮ menu's items: on your own feedback, Edit (while [editable]), Archive (while the project's My feedback is on,
     * [archive]: its Archived list is the only way back) and Delete; on your own reply, Delete only; on anyone else's,
     * no menu at all.
     */
    fun items(mine: Boolean, reply: Boolean, editable: Boolean = false, archive: Boolean = true): List<Item> = when {
        !mine -> emptyList()
        reply -> listOf(Item.DELETE)
        else -> listOfNotNull(Item.EDIT.takeIf { editable }, Item.ARCHIVE.takeIf { archive }, Item.DELETE)
    }

    /**
     * Whether your comment can still be edited: the server's `editable` when it says; else (an older server) while the
     * team hasn't replied and no status is set. A refused edit (`409 edit_closed`) closes it either way.
     */
    fun editable(server: Boolean?, statusId: String?, replyAuthors: List<ThreadAuthor>): Boolean =
        server ?: (statusId == null && replyAuthors.none { it == ThreadAuthor.TEAM })

    /**
     * Whether Archive is offered: only while the project's My feedback is on for this person, as the chooser reads it
     * (its Archived list is the only way to bring archived feedback back after Undo's few seconds).
     */
    fun archiveAllowed(features: FeaturesSetup): Boolean = features.isOn(Feature.MY_FEEDBACK)

    /** The longest comment the edit route takes, in Unicode code points. */
    const val MAX_COMMENT_CODE_POINTS: Int = 5000

    /** Whether an edited comment (trimmed) can be saved: not empty, at most 5,000 code points. */
    /**
     * What of [source] fits when it goes into the editor's text, [kept] being the text around where it goes, so the
     * whole stays at [max] code points (as the web's editor cuts it): null when all of it fits, else its start that
     * fits (never half of a surrogate pair).
     */
    fun fitted(kept: CharSequence, source: CharSequence, max: Int = MAX_COMMENT_CODE_POINTS): CharSequence? {
        val room = max - Character.codePointCount(kept, 0, kept.length)
        val incoming = Character.codePointCount(source, 0, source.length)
        if (incoming <= room) return null
        if (room <= 0) return ""
        return source.subSequence(0, Character.offsetByCodePoints(source, 0, room))
    }

    fun editSendable(text: String): Boolean =
        text.isNotBlank() && text.codePointCount(0, text.length) <= MAX_COMMENT_CODE_POINTS

    /**
     * "Kept here {days} days": the plan's period, read off an archived item (`listUntil` − `archivedAt`, to the nearest
     * day), the first item that has both; null when none does (the note then shows no number, so it doesn't show).
     */
    fun keptDays(items: List<MyFeedbackEntry>): Int? {
        for (i in items) {
            val a = i.archivedAtMillis ?: continue
            val u = i.listUntilMillis ?: continue
            if (u <= a) continue
            val days = Math.round((u - a) / DAY_MILLIS.toDouble())
            if (days in 1..3650) return days.toInt()
        }
        return null
    }

    /**
     * Whether the reply at [index] (of a thread's replies by author, oldest first) can be deleted: your own, with no
     * team reply after it. The API refuses a reply's delete once the team replied after it (`409 edit_closed`, as for an
     * edit); the feedback's own delete has no such cut-off.
     */
    fun replyDeletable(authors: List<ThreadAuthor>, index: Int): Boolean =
        authors.getOrNull(index) == ThreadAuthor.YOU && authors.drop(index + 1).none { it == ThreadAuthor.TEAM }

    /**
     * [replyDeletable] for [replies], with the server's word on each of your replies when it gives one (it also counts
     * a status the team set after the reply): its ⋮ shows only while nothing from the team follows it.
     */
    fun repliesDeletable(replies: List<PinReply>): List<Boolean> {
        val authors = replies.map { it.author }
        return replies.mapIndexed { i, r -> replyDeletable(authors, i) && r.editable != false }
    }

    /** The line under the comment's editor after a refused Save: the team has replied since, or "Couldn't save". */
    fun editFailureLine(failure: PinsFailure): Int =
        if (failure == PinsFailure.EDIT_CLOSED) R.string.pintiv_edit_closed else R.string.pintiv_edit_failed

    /** The line under your reply after a refused delete: the team has replied since, or "Couldn't delete". */
    fun replyDeleteFailureLine(failure: PinsFailure): Int =
        if (failure == PinsFailure.EDIT_CLOSED) R.string.pintiv_reply_change_closed else R.string.pintiv_delete_failed

    /** Whether a refused delete of your reply takes its ⋮ away: the team has replied since, or it's gone. */
    fun replyDeleteClosed(failure: PinsFailure): Boolean = failure == PinsFailure.EDIT_CLOSED || failure == PinsFailure.NOT_FOUND

    /** A pin's preview of an edited comment: its first 140 code points, as the server's pins send it. */
    fun preview(comment: String): String {
        val t = comment.trim()
        if (t.codePointCount(0, t.length) <= PREVIEW_CODE_POINTS) return t
        return t.substring(0, t.offsetByCodePoints(0, PREVIEW_CODE_POINTS))
    }

    private const val PREVIEW_CODE_POINTS: Int = 140

    /** [pins] with [pin] back in it (Undo), in number order; unchanged when it's there already. */
    fun withPin(pins: List<PinItem>, pin: PinItem): List<PinItem> =
        if (pins.any { it.id == pin.id }) pins else (pins + pin).sortedBy { it.number }

    /** The snackbar's Undo: the accent, moved toward white until it reads on the dark bar at 4.5:1. */
    fun undoColor(accent: Int, bar: Int): Int = ChipColors.readable(accent, bar)

    /** Your archived list after Restore of [id]: that item goes. */
    fun afterRestore(items: List<MyFeedbackEntry>, id: String): List<MyFeedbackEntry> = items.filterNot { it.id == id }

    private const val DAY_MILLIS: Long = 24L * 60 * 60 * 1000
}

/**
 * Editing your own comment, apart from its views (unit-tested): reading ([State.IDLE]), editing, or saving. Save
 * sends the trimmed text unless it's empty, too long or unchanged; a refusal keeps the text with its line, and the
 * team's reply since (`409 edit_closed`) closes Edit for good. Main thread.
 */
internal class CommentEdit {
    enum class State { IDLE, EDITING, SAVING }

    /** What Save does with the text. */
    enum class Step { NOTHING, UNCHANGED, SEND }

    var state: State = State.IDLE
        private set

    /** The server refused an edit because the team has replied since: Edit doesn't come back. */
    var closed: Boolean = false
        private set

    /** The line under the field (a string resource), or null. */
    var line: Int? = null
        private set

    /** Edit: the editor opens (false when it can't: already open, or closed for good). */
    fun start(): Boolean {
        if (state != State.IDLE || closed) return false
        state = State.EDITING
        line = null
        return true
    }

    /** Cancel or Back while editing (not while saving): back to reading. */
    fun cancel(): Boolean {
        if (state != State.EDITING) return false
        state = State.IDLE
        line = null
        return true
    }

    /** Whether Save can be tapped with [text] in the field. */
    fun canSave(text: String): Boolean = state == State.EDITING && !closed && OwnActions.editSendable(text.trim())

    /**
     * Save with [text] in the field and [current] the comment shown: [Step.SEND] (now saving), [Step.UNCHANGED] (the
     * same text: back to reading, nothing sent) or [Step.NOTHING].
     */
    fun save(text: String, current: String): Step {
        if (!canSave(text)) return Step.NOTHING
        if (text.trim() == current) {
            state = State.IDLE
            line = null
            return Step.UNCHANGED
        }
        state = State.SAVING
        line = null
        return Step.SEND
    }

    /** The server took it: back to reading. */
    fun saved() {
        if (state == State.IDLE) return
        state = State.IDLE
        line = null
    }

    /** The server refused it: still editing (the text stays), with the line; [PinsFailure.EDIT_CLOSED] closes Edit. */
    fun refused(failure: PinsFailure) {
        if (state == State.IDLE) return
        state = State.EDITING
        if (failure == PinsFailure.EDIT_CLOSED) closed = true
        line = OwnActions.editFailureLine(failure)
    }
}

/** The red of Delete (Material 3's error): the design's #B3261E on a light sheet, #F2B8B5 on a dark one. */
internal fun deleteRed(surface: Int): Int = deleteRedFor(dark = Color.luminance(surface) < 0.5f)

internal fun deleteRedFor(dark: Boolean): Int = if (dark) 0xFFF2B8B5.toInt() else 0xFFB3261E.toInt()

/**
 * The ⋮ menu: a Material menu card under the ⋮, with Edit (pencil), Archive (archive icon) and Delete (red, trash), as
 * the feedback allows, or Delete alone on a reply. A tap outside, or back, closes it. Added over the whole overlay (it takes the taps around it).
 */
@SuppressLint("ViewConstructor")
internal class OwnMenuView(
    context: Context,
    theme: PintivTheme,
    items: List<OwnActions.Item>,
    private val onPick: (OwnActions.Item) -> Unit,
    private val onDismiss: () -> Unit,
) : FrameLayout(context) {
    val card = LinearLayout(context)
    private val rows = HashMap<OwnActions.Item, View>()

    init {
        isClickable = true
        setOnClickListener { safely("thread own menu outside") { onDismiss() } }
        card.apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(theme.surface, dpF(4f))
            elevation = dpF(3f)
            setPadding(0, dp(8), 0, dp(8))
            isClickable = true
            minimumWidth = dp(160)
            if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_own_menu)
        }
        val red = deleteRed(theme.surface)
        for (item in items) {
            val color = if (item == OwnActions.Item.DELETE) red else theme.onSurface
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(12), 0, dp(16), 0)
                isClickable = true
                isFocusable = true
                background = ripple(null, rounded(Color.BLACK, 0f), SheetTheme.ripple(theme))
                setOnClickListener { safely("thread own menu item") { onPick(item) } }
            }
            row.addView(ImageView(context).apply {
                val icon = when (item) {
                    OwnActions.Item.EDIT -> Icon.EDIT
                    OwnActions.Item.ARCHIVE -> Icon.ARCHIVE
                    OwnActions.Item.DELETE -> Icon.TRASH
                }
                setImageDrawable(IconDrawable(context, icon, if (item == OwnActions.Item.DELETE) 14f else 18f, color))
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
            row.addView(TextView(context).apply {
                setText(
                    when (item) {
                        OwnActions.Item.EDIT -> R.string.pintiv_own_edit
                        OwnActions.Item.ARCHIVE -> R.string.pintiv_own_archive
                        OwnActions.Item.DELETE -> R.string.pintiv_own_delete
                    },
                )
                style(Type.BODY_LARGE, color)
            })
            rows[item] = row
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addView(card, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
    }

    /** Puts the card under [anchor] (its top right at the anchor's bottom right), inside [inset] of this view's edges. */
    fun placeUnder(anchor: View, inset: Int) {
        val me = IntArray(2)
        val at = IntArray(2)
        getLocationOnScreen(me)
        anchor.getLocationOnScreen(at)
        card.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val cw = card.measuredWidth
        val ch = card.measuredHeight
        val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val right = at[0] - me[0] + anchor.width
        var top = at[1] - me[1] + anchor.height - dp(8)
        if (top + ch > h - inset) top = (at[1] - me[1] - ch + dp(8)).coerceAtLeast(inset)
        card.translationX = (right - cw).toFloat().coerceIn(inset.toFloat(), (w - inset - cw).toFloat().coerceAtLeast(inset.toFloat()))
        card.translationY = top.toFloat()
    }

    fun row(item: OwnActions.Item): View? = rows[item]

    /** TalkBack lands on the menu's first item when it opens. */
    fun focusFirst() {
        card.getChildAt(0)?.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }
}

/**
 * Delete's question: a Material 3 dialog over a scrim. "Delete this comment?" (the pin and its thread go for
 * everyone) or "Delete this reply?" (it goes for everyone), then Cancel and Delete (red). A tap on the scrim, or back,
 * is Cancel.
 */
@SuppressLint("ViewConstructor")
internal class DeleteDialogView(
    context: Context,
    theme: PintivTheme,
    reply: Boolean,
    private val onAnswer: (Boolean) -> Unit,
) : FrameLayout(context) {
    val cancel: TextView
    val delete: TextView
    val box = LinearLayout(context)

    init {
        setBackgroundColor(Color.argb(82, 0, 0, 0))
        isClickable = true
        setOnClickListener { safely("delete dialog outside") { onAnswer(false) } }
        val dark = Color.luminance(theme.surface) < 0.5f
        val title = if (reply) R.string.pintiv_delete_reply_title else R.string.pintiv_delete_comment_title
        box.apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(if (dark) theme.surfaceContainer else theme.surface, dpF(28f))
            setPadding(dp(24), dp(24), dp(24), dp(16))
            elevation = dpF(6f)
            isClickable = true
            if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(title)
        }
        box.addView(TextView(context).apply {
            setText(title)
            style(Type.HEADLINE_SMALL, theme.onSurface)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16) })
        box.addView(TextView(context).apply {
            setText(if (reply) R.string.pintiv_delete_reply_message else R.string.pintiv_delete_comment_message)
            style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(24) })
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        cancel = button(theme, R.string.pintiv_delete_cancel, theme.primary) { onAnswer(false) }
        delete = button(theme, R.string.pintiv_delete_confirm, deleteRed(theme.surface)) { onAnswer(true) }
        buttons.addView(cancel)
        buttons.addView(delete, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        box.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val w = resources.displayMetrics.widthPixels
        addView(box, LayoutParams(minOf(dp(312), w - dp(48)).coerceAtLeast(dp(240)), LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    private fun button(theme: PintivTheme, textRes: Int, color: Int, onClick: () -> Unit): TextView = TextView(context).apply {
        setText(textRes)
        style(Type.LABEL_LARGE, color)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = dp(64)
        minimumWidth = dp(64)
        setPadding(dp(12), 0, dp(12), 0)
        isClickable = true
        isFocusable = true
        background = ripple(null, rounded(Color.BLACK, dpF(20f)), SheetTheme.ripple(theme))
        setOnClickListener { safely("delete dialog answer") { onAnswer(textRes == R.string.pintiv_delete_confirm) } }
    }

    fun focusTitle() {
        box.post {
            safely("delete dialog a11y") {
                box.getChildAt(0)?.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
                box.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
            }
        }
    }
}
