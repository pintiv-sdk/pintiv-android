package dev.pintiv.feedback.ui

// Reactions with any emoji: every message's reactions (a pin's feedback and each reply, in pin mode
// and on App Review's review pins), toggled from a chip, the five under ☺ (or a long press), or the full emoji picker
// behind their +. One set of rules for both: a tap shows at once, the server's answer sets the counts, a refusal puts
// back what was there for that emoji alone, one request at a time per message and emoji, at most 20 different emoji.

/**
 * Each message's reactions, by its key (a review pin's "" or a reply's ID; pin mode's [FEEDBACK] or a reply's ID), and
 * the reactions waiting for the server. Main thread; pure apart from [send].
 */
internal class MessageReactions(
    /**
     * The message whose 👍 is the upvote (pin mode's [FEEDBACK]; null on review pins, where 👍 is ordinary): there 👍
     * is never refused and doesn't count toward the 20 different emoji (the API's rule, and iOS's).
     */
    private val upvoteOn: String? = null,
    /**
     * The route: (message key, emoji, on, where it was picked, done with the message's reactions now, or null when the
     * server refused it).
     */
    private val send: (String, String, Boolean, String?, (List<ReviewReactionUi>?) -> Unit) -> Unit,
) {
    private val lists = HashMap<String, List<ReviewReactionUi>>()
    private val flying = HashSet<String>()

    /** Nothing new is sent once closed (an answer already on its way still lands, and reports). */
    var closed: Boolean = false

    /** The server took one: the message, its reactions now, the emoji, on or off, and where it was picked. */
    var onReacted: ((String, List<ReviewReactionUi>, String, Boolean, String?) -> Unit)? = null

    /** The server refused one: the message and its reactions, that emoji put back as it was. No event. */
    var onRolledBack: ((String, List<ReviewReactionUi>) -> Unit)? = null

    /** Something shown changed (a tap, an answer). */
    var onChange: (() -> Unit)? = null

    /** The message [key]'s reactions as the server last gave them (a thread loaded, a reply came). */
    operator fun set(key: String, list: List<ReviewReactionUi>) {
        // One waiting for its answer keeps the state the tap gave it.
        var kept = list
        for (f in flying) {
            val (k, e) = split(f)
            if (k != key) continue
            val mine = lists[key].orEmpty().firstOrNull { ReviewReactions.same(it.emoji, e) }
            kept = kept.filterNot { ReviewReactions.same(it.emoji, e) } + listOfNotNull(mine)
        }
        lists[key] = kept
    }

    /** Only these messages keep their reactions. */
    fun retain(keys: Set<String>) {
        lists.keys.retainAll(keys)
    }

    /** The message's reactions given (count at least 1, or yours), in the order first given. */
    fun given(key: String): List<ReviewReactionUi> = lists[key].orEmpty().filter { it.count > 0 || it.mine }

    /** Whether your [emoji] is on the message. */
    fun isMine(key: String, emoji: String): Boolean = lists[key].orEmpty().any { ReviewReactions.same(it.emoji, emoji) && it.mine }

    fun isFlying(key: String, emoji: String): Boolean = flights(key).any { ReviewReactions.same(it, emoji) }

    private fun flights(key: String): List<String> = flying.map { split(it) }.filter { it.first == key }.map { it.second }

    private fun split(f: String): Pair<String, String> = f.split('\u0000').let { it[0] to it.getOrElse(1) { "" } }

    /**
     * Your [emoji] on the message [key] flips at once (added when you haven't given it, else taken back) and goes back if
     * the server says no. [from]: where it was picked (`chip`, `picker`, `frequent`, `search` or `long_press`). False when
     * nothing was sent: closed, the same emoji still waiting, or it would be a 21st different emoji.
     */
    fun toggle(key: String, emoji: String, from: String?): Boolean {
        if (closed || emoji.isEmpty()) return false
        if (isFlying(key, emoji)) return false
        val before = lists[key].orEmpty()
        val on = before.none { ReviewReactions.same(it.emoji, emoji) && it.mine }
        if (on && Limits.refused(before, emoji, upvote = key == upvoteOn)) return false
        // The form the message has (❤ or ❤️), so a chip takes back what the server keeps.
        val sent = before.firstOrNull { ReviewReactions.same(it.emoji, emoji) }?.emoji ?: emoji
        val flight = "$key\u0000$sent"
        flying.add(flight)
        lists[key] = ReviewReactions.toggled(before, sent, on)
        onChange?.invoke()
        send(key, sent, on, from) { now ->
            flying.remove(flight)
            if (now != null) {
                // The message's reactions now; another still in flight keeps its own state.
                var merged: List<ReviewReactionUi> = now
                for (e in flights(key)) {
                    val mine = lists[key].orEmpty().firstOrNull { ReviewReactions.same(it.emoji, e) }
                    merged = merged.filterNot { ReviewReactions.same(it.emoji, e) } + listOfNotNull(mine)
                }
                lists[key] = merged
                onReacted?.invoke(key, merged, sent, on, from)
            } else {
                // Back as it was for this emoji; the others stay.
                val was = before.firstOrNull { ReviewReactions.same(it.emoji, sent) }
                val list = lists[key].orEmpty().filterNot { ReviewReactions.same(it.emoji, sent) }
                lists[key] = if (was == null) list else insertAt(list, was, before.indexOf(was))
                onRolledBack?.invoke(key, lists[key].orEmpty())
            }
            if (!closed) onChange?.invoke()
        }
        return true
    }

    private fun insertAt(list: List<ReviewReactionUi>, r: ReviewReactionUi, index: Int): List<ReviewReactionUi> {
        val out = list.toMutableList()
        out.add(index.coerceIn(0, out.size), r)
        return out
    }

    /** The 20 different emoji a message takes. Pure. */
    object Limits {
        /**
         * Whether adding [emoji] to [list] would be a 21st different emoji. With [upvote] (the feedback in pin mode), 👍
         * is never refused and isn't counted.
         */
        fun refused(list: List<ReviewReactionUi>, emoji: String, upvote: Boolean): Boolean {
            if (!upvote) return ReviewReactions.overLimit(list, emoji)
            val thumbs = ReactionRules.EMOJI.getValue(ReactionRules.UPVOTE)
            if (ReviewReactions.same(emoji, thumbs)) return false
            return ReviewReactions.overLimit(list.filterNot { ReviewReactions.same(it.emoji, thumbs) }, emoji)
        }
    }

    /**
     * Which message's choices (the five and +) are open, and how they opened: `picker` (☺) or `long_press`. A pick
     * reads where it came from before they close. Pure.
     */
    class Choices {
        var openFor: String? = null
            private set
        var from: String = FROM_PICKER
            private set

        fun open(key: String, from: String) {
            openFor = key
            this.from = from
        }

        fun close() {
            openFor = null
            from = FROM_PICKER
        }

        /** A pick in [key]'s choices: where it came from (read first), and they close. */
        fun pick(key: String): String {
            val was = if (openFor == null || openFor == key) from else FROM_PICKER
            close()
            return was
        }
    }

    companion object {
        /** Pin mode's feedback (its replies go by their IDs). */
        const val FEEDBACK: String = ""

        /** `from` for each way a reaction is picked (the API's `SdkReactionFrom`). */
        const val FROM_CHIP: String = "chip"
        const val FROM_PICKER: String = "picker"
        const val FROM_FREQUENT: String = "frequent"
        const val FROM_SEARCH: String = "search"
        const val FROM_LONG_PRESS: String = "long_press"

        /**
         * The emoji route's answer when it was called with one of the five's keys on the feedback: the server lists the
         * five only, so the other emoji the feedback has stay as they were (in their order); the five follow the answer.
         */
        fun mergedFive(before: List<ReviewReactionUi>, five: List<ReviewReactionUi>): List<ReviewReactionUi> {
            val out = ArrayList<ReviewReactionUi>()
            for (r in before) {
                if (ReviewReactions.keyOf(r.emoji) == null) {
                    out.add(r)
                } else {
                    five.firstOrNull { ReviewReactions.same(it.emoji, r.emoji) }?.let { out.add(it) }
                }
            }
            for (r in five) if (out.none { ReviewReactions.same(it.emoji, r.emoji) }) out.add(r)
            return out.filter { it.count > 0 || it.mine }
        }

        /** [list] with 👍 as the feedback's upvotes now (gone when nobody upvoted it). */
        fun withUpvotes(list: List<ReviewReactionUi>, upvotes: Int, upvoted: Boolean): List<ReviewReactionUi> {
            val thumbs = ReactionRules.EMOJI.getValue(ReactionRules.UPVOTE)
            val r = ReviewReactionUi(thumbs, upvotes.coerceAtLeast(if (upvoted) 1 else 0), upvoted)
            val i = list.indexOfFirst { ReviewReactions.same(it.emoji, thumbs) }
            return when {
                r.count == 0 && !r.mine -> list.filterNot { ReviewReactions.same(it.emoji, thumbs) }
                i < 0 -> listOf(r) + list
                else -> list.mapIndexed { j, x -> if (j == i) r else x }
            }
        }
    }
}

/** Where pin mode's thread card may reach. Pure. */
internal object ThreadPlacement {
    /**
     * The card's lowest edge: above the stepper ([stepperTop]) when it's higher than the safe [floor], but never above
     * [minimum] (the card's least room under its pin, 160 dp: there it scrolls rather than vanish).
     */
    fun maxBottom(floor: Float, stepperTop: Float, minimum: Float): Float = maxOf(minOf(floor, stepperTop), minOf(floor, minimum))
}
