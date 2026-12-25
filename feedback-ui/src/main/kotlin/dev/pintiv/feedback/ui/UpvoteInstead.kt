package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivTheme

// "Sounds like…": while someone types, the dock asks for feedback on this screen that sounds alike (from 3
// words, after a pause) and shows the top match in a band on top of the comment sheet: "Sounds like", the item's first
// line, and "▲ n · Upvote". Upvote adds the person's upvote to that item instead of sending their comment: the comment
// and its pin go, and "Upvoted instead. Your text wasn't sent." shows with Undo for 5 seconds (Undo takes the upvote
// back and brings the comment back as it was). The comment is held in memory only (never sent, never written to disk)
// and dropped for good when the 5 seconds run out, a new pin drops or pin mode closes. Counts only: `similarUpvoted`,
// `upvotedInstead`, `upvotedInsteadUndone` (never the text or the item).

/** Words, as "Sounds like…" counts them. Pure, for the JVM tests. */
internal object SimilarWords {
    /** Similar feedback is never asked for (nor shown) with fewer words than this. */
    const val MIN: Int = 3

    private val JOINERS = intArrayOf('\''.code, '’'.code, '-'.code)

    /**
     * The words in [text]: runs of letters or digits split by spaces and punctuation, counted up to [upTo] (no more is
     * needed). An apostrophe or a hyphen between two letters stays inside the word ("can't", "doesn’t" and "e-mail" are
     * one word each). As on iOS.
     */
    fun count(text: String, upTo: Int = MIN): Int {
        var count = 0
        var inWord = false
        var i = 0
        val n = text.length
        while (i < n) {
            val cp = text.codePointAt(i)
            val next = i + Character.charCount(cp)
            val joins = inWord && cp in JOINERS && next < n && Character.isLetterOrDigit(text.codePointAt(next))
            val part = joins || Character.isLetterOrDigit(cp)
            if (part && !inWord) {
                count++
                if (count >= upTo) return count
            }
            inWord = part
            i = next
        }
        return count
    }

    /** Whether [text] has enough words to be asked about. */
    fun enough(text: String): Boolean = count(text) >= MIN

    /** The first line of an item's text (the band shows only that). */
    fun firstLine(text: String): String {
        val line = text.lineSequence().firstOrNull { it.isNotBlank() } ?: text
        return line.trim()
    }
}

/** When the band's Upvote can take the comment's place. Pure, for the JVM tests. */
internal object UpvoteInsteadRules {
    /** From the dock (the pin down, or writing), with no send under way or done and no other upvote on its way. */
    fun canUpvote(stage: Stage, send: SendState, upvoting: Boolean): Boolean =
        (stage == Stage.COMPOSING || stage == Stage.PINNED) && !upvoting &&
            send != SendState.SENDING && send != SendState.STILL_SENDING && send != SendState.SENT
}

/**
 * The band's Upvote: the person's upvote goes to the similar item instead of their comment. The upvote is asked for at
 * once while the comment stays in the dock (Send waits for the answer). Once the server took it, in pin mode, the comment
 * and its pin are set aside for Undo ([undoMillis]); after that (or a new pin, or pin mode closing) they're dropped for
 * good. A failed upvote drops nothing: the comment and the band stay. Text only, the flow ends as before ("Upvoted.
 * Thanks!"). Main thread only.
 */
internal class UpvoteInstead(
    private val scheduler: Scheduler,
    private val upvoter: () -> PinsClient,
    private val ui: Ui,
) {
    /** What the flow does for it. */
    interface Ui {
        /** The dock's comment, or null when there's none to upvote instead of. */
        fun draft(): Draft?

        /** Whether the dock's comment can take the upvote's place now (the dock up, nothing sending). */
        fun canUpvote(): Boolean

        /** The upvote is on its way ([on]) or answered: Send and the band's Upvote wait meanwhile. */
        fun setUpvoting(on: Boolean)

        /** Whether the comment is held for Undo (pin mode); false: text only, the flow ends instead. */
        fun holdsForUndo(): Boolean

        /** The comment and its pin leave the dock (pin mode stays); its pin, to put back on Undo. */
        fun setAside(draft: Draft): NormalizedPoint?

        /** Undo: the comment comes back into the dock as it was, its pin where it was, with the keyboard. */
        fun putBack(draft: Draft, pin: NormalizedPoint?)

        /** Text only: the flow ends with "Upvoted. Thanks!". */
        fun endUpvoted()

        fun showToast()
        fun hideToast()

        /** How long Undo is offered. */
        fun undoMillis(): Long

        /** The item's pin, when it's on this screen, shows with a halo ([itemId]); null takes it away. */
        fun halo(itemId: String?)

        /** The item's pin's upvotes now. */
        fun pinUpvotes(itemId: String, state: UpvoteState)

        /** The upvote couldn't be given: a quiet note (the comment stays). */
        fun failed()

        /** The comment is gone for good: what's kept of it goes too. */
        fun dropped(draft: Draft)

        fun emit(event: PintivEvent)
    }

    /** A comment set aside for an upvote, while Undo is offered. */
    private class Held(val itemId: String, val draft: Draft, val pin: NormalizedPoint?, val state: UpvoteState) {
        var timer: Runnable? = null
    }

    private var held: Held? = null
    private var closed = false

    /** Pin mode closed while an upvote was on its way: told, on its answer, whether the upvote was taken. */
    var onAnsweredAfterClose: ((upvoted: Boolean) -> Unit)? = null

    /** The item whose upvote is on its way, or null. */
    var upvotingId: String? = null
        private set

    /** Whether a comment waits behind "Upvoted instead." (Undo can bring it back). */
    val isHolding: Boolean get() = held != null

    /** The band's Upvote on [item]. False when it can't be given now (nothing is asked). */
    fun upvote(item: SimilarEntry): Boolean {
        if (closed || upvotingId != null || item.upvoted || !ui.canUpvote()) return false
        val draft = ui.draft() ?: return false
        // Only one comment waits behind the toast: one held from before is dropped now.
        finish()
        upvotingId = item.id
        ui.setUpvoting(true)
        try {
            upvoter().upvote(item.id, true) { answer -> safely("upvote instead answer") { answered(item, draft, answer) } }
        } catch (_: Throwable) {
            answered(item, draft, PinsAnswer.Failed(PinsFailure.FAILED))
        }
        return true
    }

    private fun answered(item: SimilarEntry, draft: Draft, answer: PinsAnswer<UpvoteState>) {
        if (upvotingId != item.id) return
        upvotingId = null
        val state = (answer as? PinsAnswer.Ok)?.value?.takeIf { it.upvoted }
        // Closed meanwhile: the upvote stays (the person asked for it); there's nothing left to set aside. The comment
        // the close held back is kept only if the upvote failed.
        if (closed) {
            val after = onAnsweredAfterClose
            onAnsweredAfterClose = null
            after?.invoke(state != null)
            return
        }
        ui.setUpvoting(false)
        if (state == null) {
            UiLog.d("upvote instead failed")
            ui.failed()
            return
        }
        ui.emit(PintivEvent.SIMILAR_UPVOTED)
        ui.emit(PintivEvent.UPVOTED_INSTEAD)
        ui.pinUpvotes(item.id, state)
        // The comment went some other way meanwhile: the upvote stays, nothing more.
        if (ui.draft() !== draft) return
        if (!ui.holdsForUndo()) {
            ui.dropped(draft)
            ui.endUpvoted()
            return
        }
        val pin = ui.setAside(draft)
        val h = Held(item.id, draft, pin, state)
        held = h
        ui.halo(item.id)
        ui.showToast()
        val r = Runnable { safely("upvote instead ended") { if (held === h) finish() } }
        h.timer = r
        scheduler.postDelayed(r, ui.undoMillis().coerceAtLeast(0L))
    }

    /**
     * Undo while it's offered: the upvote is taken back (`DELETE …/upvote`; a failure stays quiet) and the comment comes
     * back. False when nothing waits (the Sent toast's Undo then).
     */
    fun undo(): Boolean {
        val h = held ?: return false
        if (closed) return false
        held = null
        h.timer?.let { scheduler.cancel(it) }
        h.timer = null
        try {
            upvoter().upvote(h.itemId, false) { answer ->
                safely("upvote instead undo answer") {
                    if (closed) return@safely
                    if (answer is PinsAnswer.Ok) ui.pinUpvotes(h.itemId, answer.value) else UiLog.d("upvote instead: undo failed")
                }
            }
        } catch (_: Throwable) {
            UiLog.d("upvote instead: undo failed")
        }
        ui.pinUpvotes(h.itemId, UpvoteState((h.state.upvotes - 1).coerceAtLeast(0), false))
        ui.halo(null)
        ui.hideToast()
        ui.putBack(h.draft, h.pin)
        ui.emit(PintivEvent.UPVOTED_INSTEAD_UNDONE)
        return true
    }

    /** The comment waiting behind the toast is dropped for good (the time ran out, a new pin): the toast goes. */
    fun finish() {
        val h = held ?: return
        held = null
        h.timer?.let { scheduler.cancel(it) }
        h.timer = null
        if (closed) return
        ui.halo(null)
        ui.hideToast()
        ui.dropped(h.draft)
    }

    /** Pin mode closed: the comment waiting is dropped, the timer stops, late answers change nothing. */
    fun close() {
        if (closed) return
        val h = held
        held = null
        closed = true
        h?.timer?.let { scheduler.cancel(it) }
        if (h != null) safely("upvote instead close") { ui.dropped(h.draft) }
    }
}

/**
 * "Sounds like…": the band on top of the comment sheet, above its grabber, with a hairline under it: "Sounds like"
 * (small, the variant color) over the top match's first line (bold, one line), and on the right an outlined pill in the
 * primary color, "▲ 5 · Upvote", in a 48 dp touch target.
 */
@SuppressLint("ViewConstructor")
internal class SoundsLikeBand(
    context: Context,
    private val theme: PintivTheme,
    private val colors: CommentSheetColors,
    private val dark: Boolean,
    private val onUpvote: (SimilarEntry) -> Unit,
) : LinearLayout(context) {
    private val texts = LinearLayout(context)
    private val label = TextView(context)
    val title = TextView(context)
    val upvote = TextView(context)
    private var item: SimilarEntry? = null
    private var busy = false
    private val line = Paint().apply {
        color = if (dark) CommentSheetLook.DARK_GRABBER else theme.outlineVariant
        strokeWidth = context.dpF(1f)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        setPaddingRelative(dp(SIDE), dp(PAD_V), dp(SIDE), dp(PAD_V))
        minimumHeight = dp(HEIGHT)
        visibility = GONE
        texts.orientation = VERTICAL
        texts.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        texts.isFocusable = true
        label.apply {
            setText(R.string.pintiv_similar_dock_prefix)
            setTextColor(theme.onSurfaceVariant.takeUnless { dark } ?: CommentSheetLook.DARK_PLACEHOLDER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, LABEL_SP)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 1
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        texts.addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        title.apply {
            setTextColor(colors.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TITLE_SP)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        texts.addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(GAP) })
        upvote.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, PILL_SP)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 1
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(PILL_PAD_H), 0, dp(PILL_PAD_H), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("similar upvote") { item?.takeIf { !busy && !it.upvoted }?.let { onUpvote(it) } } }
        }
        // The pill's 30 dp sits in the middle of its 48 dp touch target; the band keeps its own height (the target
        // reaches into the band's padding).
        addView(upvote, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply { topMargin = -dp(9); bottomMargin = -dp(9) })
        paint(false)
    }

    private fun paint(upvoted: Boolean) {
        val inset = dp(9)
        val r = dpF(999f)
        val stroke = Math.round(dpF(PILL_STROKE))
        val fill = if (upvoted) theme.primary else withAlpha(theme.primary, PILL_FILL_ALPHA)
        val shape = android.graphics.drawable.InsetDrawable(rounded(fill, r, theme.primary, stroke), 0, inset, 0, inset)
        val mask = android.graphics.drawable.InsetDrawable(rounded(0xFF000000.toInt(), r), 0, inset, 0, inset)
        upvote.background = ripple(shape, mask, withAlpha(theme.primary, 0.16f))
        upvote.setTextColor(if (upvoted) theme.onPrimary else theme.primary)
        // A background's own padding (the inset) replaces the view's: the pill's sides are set again after it.
        upvote.setPadding(dp(PILL_PAD_H), 0, dp(PILL_PAD_H), 0)
    }

    /** Shows [entry] (the top match). */
    fun bind(entry: SimilarEntry) {
        item = entry
        val first = SimilarWords.firstLine(entry.preview)
        val n = entry.upvotes.coerceAtLeast(0)
        title.text = first
        upvote.text = context.getString(if (entry.upvoted) R.string.pintiv_similar_dock_upvoted else R.string.pintiv_similar_dock_upvote, n)
        upvote.contentDescription = context.resources.getQuantityString(
            if (entry.upvoted) R.plurals.pintiv_similar_dock_upvoted_description else R.plurals.pintiv_similar_dock_upvote_description, n, n,
        )
        texts.contentDescription = context.getString(R.string.pintiv_similar_dock_description, first)
        paint(entry.upvoted)
        applyEnabled()
    }

    /** The upvote is on its way: the pill waits (dimmed). */
    fun setBusy(on: Boolean) {
        busy = on
        applyEnabled()
    }

    private fun applyEnabled() {
        val on = !busy && item?.upvoted != true
        upvote.isEnabled = on
        upvote.alpha = if (busy) 0.6f else 1f
    }

    override fun onDraw(canvas: Canvas) {
        safely("similar band line") {
            super.onDraw(canvas)
            // The hairline between the band and the sheet's grabber.
            val y = height - line.strokeWidth / 2f
            canvas.drawLine(0f, y, width.toFloat(), y, line)
        }
    }

    override fun onTouchEvent(event: android.view.MotionEvent?): Boolean {
        // Taps on the band never reach the frozen screen (they'd move the pin).
        super.onTouchEvent(event)
        return true
    }

    /** The pill's center on screen (debug API), or null. */
    fun upvoteCenterOnScreen(): IntArray? {
        if (!upvote.isShown || upvote.width == 0) return null
        val loc = IntArray(2)
        upvote.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + upvote.width / 2, loc[1] + upvote.height / 2)
    }

    companion object {
        /** The band: 54 tall, 14 from the screen's sides, 10 above and below, 10 between the texts and the pill. */
        const val HEIGHT = 54
        const val SIDE = 14
        const val PAD_V = 10
        const val GAP = 10
        const val LABEL_SP = 11f
        const val TITLE_SP = 13f

        /** The pill: 30 tall drawn, 10 at its sides, a 1.5 ring in the primary color over a 5% tint of it, text 12. */
        const val PILL_SP = 12f
        const val PILL_PAD_H = 10
        const val PILL_STROKE = 1.5f
        const val PILL_FILL_ALPHA = 0.05f
    }
}
