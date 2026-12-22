package dev.pintiv.feedback.ui

/** One emoji reaction on a piece of feedback (the API's `SdkReaction`): its key, how many gave it, whether you did. */
internal data class PinReaction(val key: String, val count: Int, val mine: Boolean)

/**
 * A reaction's answer: all five reactions now, with the upvotes (👍 is the upvote), and [emoji], the emoji given as the
 * answer lists them (called with one of the five's keys, the five only).
 */
internal data class ReactionsState(
    val reactions: List<PinReaction>,
    val upvotes: Int,
    val upvoted: Boolean,
    val emoji: List<ReviewReactionUi> = emptyList(),
)

/**
 * The thread card's reactions: chips only once given (a count of 1 or more, never "👍 0"), yours
 * outlined in brand; ☺ offers today's five choices on the feedback; 👍 is the upvote. Pure, for the JVM tests.
 */
internal object ReactionRules {
    /** The API's keys (`ReactionKey`), in its order. */
    val KEYS: List<String> = listOf("thumbs_up", "eyes", "heart", "tada", "joy")

    val EMOJI: Map<String, String> = mapOf(
        "thumbs_up" to "👍", "eyes" to "👀", "heart" to "❤️", "tada" to "🎉", "joy" to "😂",
    )

    const val UPVOTE: String = "thumbs_up"

    /** All five in order, from what came (unknown keys dropped, missing ones none given); 👍 from the upvotes. */
    fun full(list: List<PinReaction>, upvotes: Int, upvoted: Boolean): List<PinReaction> = KEYS.map { k ->
        if (k == UPVOTE) {
            PinReaction(k, upvotes.coerceAtLeast(0), upvoted)
        } else {
            list.firstOrNull { it.key == k }?.let { it.copy(count = it.count.coerceAtLeast(0)) } ?: PinReaction(k, 0, false)
        }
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
}
