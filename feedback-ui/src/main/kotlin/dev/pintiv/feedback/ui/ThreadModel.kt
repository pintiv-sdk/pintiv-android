package dev.pintiv.feedback.ui

/** One emoji reaction on a piece of feedback (the API's `SdkReaction`): its key, how many gave it, whether you did. */
internal data class PinReaction(val key: String, val count: Int, val mine: Boolean)

/**
 * A reaction's answer: all five reactions now, with the upvotes (apart from 👍, an ordinary reaction),
 * and [emoji], the emoji given as the answer lists them (called with one of the five's keys, the five only).
 */
internal data class ReactionsState(
    val reactions: List<PinReaction>,
    val upvotes: Int,
    val upvoted: Boolean,
    val emoji: List<ReviewReactionUi> = emptyList(),
)

/**
 * The thread card's reactions: chips only once given (a count of 1 or more, never "👍 0"), yours
 * outlined in brand; ☺ offers today's five choices on the feedback. 👍 is one of them like any other, on the feedback
 * too: the upvote is the feedback's own box ([UpvoteBoxState]). Pure, for the JVM tests.
 */
internal object ReactionRules {
    /** The API's keys (`ReactionKey`), in its order. */
    val KEYS: List<String> = listOf("thumbs_up", "eyes", "heart", "tada", "joy")

    val EMOJI: Map<String, String> = mapOf(
        "thumbs_up" to "👍", "eyes" to "👀", "heart" to "❤️", "tada" to "🎉", "joy" to "😂",
    )

    /** 👍's key: an ordinary reaction, never the upvote. */
    const val THUMBS_UP: String = "thumbs_up"

    /** All five in order, from what came (unknown keys dropped, missing ones none given); 👍 too, never the upvotes. */
    fun full(list: List<PinReaction>): List<PinReaction> = KEYS.map { k ->
        list.firstOrNull { it.key == k }?.let { it.copy(count = it.count.coerceAtLeast(0)) } ?: PinReaction(k, 0, false)
    }

    /** The chips that show: given at least once, in order. */
    fun shown(list: List<PinReaction>): List<PinReaction> = list.filter { it.count >= 1 }

    /** [list] after you add ([on]) or take back your [key], as shown at once before the server answers. */
    fun toggled(list: List<PinReaction>, key: String, on: Boolean): List<PinReaction> = list.map { r ->
        if (r.key != key || r.mine == on) r else r.copy(count = (r.count + if (on) 1 else -1).coerceAtLeast(0), mine = on)
    }

    /** The five as emoji reactions (a server that sent the five's keys only), those given, in the API's order. */
    fun emojiOf(list: List<PinReaction>): List<ReviewReactionUi> = list.mapNotNull { r ->
        EMOJI[r.key]?.takeIf { r.count > 0 || r.mine }?.let { ReviewReactionUi(it, r.count.coerceAtLeast(0), r.mine) }
    }

    /** Whether [key] is yours now. */
    fun isMine(list: List<PinReaction>, key: String): Boolean = list.any { it.key == key && it.mine }

    /** The comment's text, images and reactions start under the author's name: the avatar's width plus the gap. */
    fun bodyIndentDp(avatarDp: Int, gapDp: Int): Int = avatarDp + gapDp

    /** Where a message's add-reaction button sits: at the right of the text's first line, or after the chips under it. */
    enum class AddPlacement { LINE_END, UNDER_TEXT }

    /** With no reactions given ([given] chips), the button sits at the line's end; once there are some, under the text. */
    fun addPlacement(given: Int): AddPlacement = if (given > 0) AddPlacement.UNDER_TEXT else AddPlacement.LINE_END

    /** The add-reaction button: a 26 × 20 dp pill with the outlined smiley, in a 40 dp touch target. */
    const val ADD_PILL_W_DP: Int = 26
    const val ADD_PILL_H_DP: Int = 20
    const val ADD_TARGET_DP: Int = 40
}

/**
 * The feedback's upvote box in pin mode's thread: the only way to upvote, apart from 👍 (an ordinary
 * reaction). A tap shows at once (count and yours), the server's answer sets both, a refusal puts back what was there;
 * one request at a time (a tap while one is on its way does nothing). Main thread; pure apart from [send].
 */
internal class UpvoteBoxState(
    upvotes: Int,
    upvoted: Boolean,
    /** The upvote route: on or off, then done with the upvotes now, or null when it was refused. */
    private val send: (Boolean, (UpvoteState?) -> Unit) -> Unit,
) {
    var upvotes: Int = upvotes.coerceAtLeast(if (upvoted) 1 else 0)
        private set
    var upvoted: Boolean = upvoted
        private set

    /** Waiting for the server's answer. */
    var busy: Boolean = false
        private set

    /** Something shown changed (a tap, an answer). */
    var onChange: (() -> Unit)? = null

    /** The server took one: on or off. */
    var onUpvoted: ((Boolean) -> Unit)? = null

    /** The upvotes as the server last gave them (a thread loaded); one waiting for its answer keeps the tap's state. */
    fun set(upvotes: Int, upvoted: Boolean) {
        if (busy) return
        this.upvotes = upvotes.coerceAtLeast(if (upvoted) 1 else 0)
        this.upvoted = upvoted
    }

    /** Yours flips at once and goes back if the server says no. False when nothing was sent (one already on its way). */
    fun toggle(): Boolean {
        if (busy) return false
        val was = upvotes to upvoted
        val on = !upvoted
        upvoted = on
        upvotes = (upvotes + if (on) 1 else -1).coerceAtLeast(if (on) 1 else 0)
        busy = true
        onChange?.invoke()
        send(on) { now ->
            busy = false
            if (now != null) {
                upvotes = now.upvotes.coerceAtLeast(if (now.upvoted) 1 else 0)
                upvoted = now.upvoted
                onUpvoted?.invoke(on)
            } else {
                upvotes = was.first
                upvoted = was.second
            }
            onChange?.invoke()
        }
        return true
    }
}
