@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.net.AppBuild
import dev.pintiv.feedback.net.BuildReviewKey
import dev.pintiv.feedback.net.BylineKind
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.ReviewPinReply
import dev.pintiv.feedback.net.ReviewReaction
import dev.pintiv.feedback.net.SdkReviewPin

// App Review on the phone (the code name stays `buildReview`). In a tester build with App Review on
// (never a store install), pin mode also shows the team's review pins set to Team and testers on this screen of this
// build: a filled pin with its author's initials. Tapping one opens its thread: the comment, testers' and the team's
// replies in order (the team's with the member's initials, name and the Team label), each message's reactions with the
// add-reaction button, and Reply. No votes on a review pin: 👍 is an ordinary reaction. When the team asked this
// build's testers to open a screen, pin mode shows a tip saying which, until "Got it" hides it for this build. Nothing
// runs until feedback opens, and nothing of it is logged but counts. This file holds the pure parts (JVM-tested).

/** One emoji on a review pin or reply: how many gave it, and whether you did. */
internal data class ReviewReactionUi(val emoji: String, val count: Int, val mine: Boolean)

/** One reply on a review pin: a tester's ([ThreadAuthor.YOU], [ThreadAuthor.TESTER]) or the team's, with its byline. */
internal data class ReviewReply(
    val id: String,
    val author: ThreadAuthor,
    val text: String,
    val createdAtMillis: Long?,
    /** The name the server shows for it (`byline`, or the team member's), or null. */
    val name: String?,
    /** The team member's initials on the team's reply (`teamByline`), else null. */
    val teamInitials: String?,
    val reactions: List<ReviewReactionUi> = emptyList(),
    /** A tester the app identified (`byline` kind `identified`): the initial for their round avatar, as the server gives it. */
    val identifiedInitial: String? = null,
)

/** One of the team's review pins on this screen, as pin mode shows it. */
internal data class ReviewPin(
    val id: String,
    val x: Double,
    val y: Double,
    /** The member's name as testers see it ("Alex K.", or "The team"). */
    val name: String,
    /** At most two characters ("AK", or "T"). */
    val initials: String,
    val comment: String,
    val createdAtMillis: Long?,
    val replyCount: Int,
    val replies: List<ReviewReply>,
    val reactions: List<ReviewReactionUi>,
)

/** The review pin calls pin mode makes: the network's ([NetworkReviewPins]) or a fake. Answers on the main thread; never throws. */
internal interface ReviewPinsClient {
    fun pins(screen: String, done: (PinsAnswer<List<ReviewPin>>) -> Unit)
    fun reply(pinId: String, text: String, done: (PinsAnswer<ReviewReply>) -> Unit)

    /** Adds ([on]) or takes back [emoji] on the pin ([replyId] null) or one of its replies: the message's reactions now. */
    fun react(pinId: String, replyId: String?, emoji: String, on: Boolean, done: (PinsAnswer<List<ReviewReactionUi>>) -> Unit)
}

/** What pin mode needs for App Review, decided once per open. */
internal class ReviewSetup(
    /** The key "Got it" is kept under: the build, never a person. */
    val buildKey: String,
    /** The screens the team asked this build's testers to open. */
    val openRequests: List<String>,
    /** This screen's key, as App Review's captures send it (null: no review pins are asked for). */
    val screenKey: String?,
    val client: ReviewPinsClient,
)

/**
 * Where pin mode reads App Review's setup: a test's override, else the network's (the config in memory: a tester build
 * named in full with `reviewBuild.capture`). Main thread; never throws.
 */
internal object ReviewPinsEnvironment {
    @Volatile
    var override: ((String?) -> ReviewSetup?)? = null

    fun setup(screenKey: String?): ReviewSetup? = try {
        val key = BuildReviewKey.clean(screenKey)
        override?.invoke(key) ?: NetworkReviewPins.setup(key)
    } catch (t: Throwable) {
        UiLog.d("review pins setup failed: ${t.javaClass.simpleName}")
        null
    }
}

/** The tip's screen: the first screen the team asked for that isn't the one on show. Null: no tip. Pure. */
internal object ReviewAskLogic {
    fun screen(openRequests: List<String>, current: String?): String? {
        val now = BuildReviewKey.clean(current)
        return openRequests.firstOrNull { BuildReviewKey.isValid(it) && it != now }
    }
}

/** The reactions' rules, on review pins and in pin mode: the five under ☺, then any emoji from the full picker. Pure. */
internal object ReviewReactions {
    /** The choices under ☺ (and a long press): pintiv's five, in the API's order, then + for every emoji. */
    val CHOICES: List<String> = ReactionRules.KEYS.mapNotNull { ReactionRules.EMOJI[it] }

    /** A message takes at most 20 different emoji. */
    const val MAX_DIFFERENT: Int = 20

    /** The fixed key of one of the five ([emoji]'s `ReactionKey`), for the events; null for any other emoji. */
    fun keyOf(emoji: String): String? = ReactionRules.EMOJI.entries.firstOrNull { same(it.value, emoji) }?.key

    /** ❤ and ❤️ are the same reaction (the server takes the one without U+FE0F as the one with it). */
    fun same(a: String, b: String): Boolean = a.replace("\uFE0F", "") == b.replace("\uFE0F", "")

    /**
     * What a reaction's events carry as `emoji`: the fixed key of one of the five (`thumbs_up`, …), or any other emoji
     * itself (iOS's rule; pintiv's usage counts take both).
     */
    fun eventEmoji(emoji: String): String = keyOf(emoji) ?: emoji

    /** [list] after you add ([on]) or take back [emoji], as shown at once: added last when new, gone when nobody has it. */
    fun toggled(list: List<ReviewReactionUi>, emoji: String, on: Boolean): List<ReviewReactionUi> {
        val i = list.indexOfFirst { same(it.emoji, emoji) }
        if (i < 0) return if (on) list + ReviewReactionUi(emoji, 1, true) else list
        val r = list[i]
        if (r.mine == on) return list
        val next = r.copy(count = (r.count + if (on) 1 else -1).coerceAtLeast(0), mine = on)
        return if (next.count == 0 && !next.mine) list.filterIndexed { j, _ -> j != i } else list.mapIndexed { j, x -> if (j == i) next else x }
    }

    /** Whether adding [emoji] would be a 21st different emoji on the message (refused here, as the server would). */
    fun overLimit(list: List<ReviewReactionUi>, emoji: String): Boolean =
        list.none { same(it.emoji, emoji) } && list.count { it.count > 0 || it.mine } >= MAX_DIFFERENT

    /** The event's `target`: the pin itself, or a reply by who wrote it. */
    fun target(replyAuthor: ThreadAuthor?): String = when (replyAuthor) {
        null -> "feedback"
        ThreadAuthor.TEAM -> "team_reply"
        else -> "reply"
    }
}

/** A review pin's reply state. */
internal enum class ReviewReplyState { IDLE, SENDING, FAILED }

/**
 * One review pin's thread: its replies (the newest 20), each message's reactions (the pin's under "", a reply's under
 * its ID), the reply being sent and which message's choices are open. Reactions flip at once and go back when the
 * server says no; one request at a time per message and emoji. No votes. Main thread; pure apart from the two calls.
 */
internal class ReviewThreadModel(
    val pin: ReviewPin,
    /** The reply route (null: none, the field can't send). */
    private val send: ((String, (ReviewReply?) -> Unit) -> Unit)?,
    /** The reaction routes: (reply ID or null, emoji, on, done with the message's reactions or null on a refusal). */
    private val react: ((String?, String, Boolean, (List<ReviewReactionUi>?) -> Unit) -> Unit)?,
) {
    var replies: List<ReviewReply> = pin.replies.takeLast(MAX_REPLIES)
        private set
    private val store = MessageReactions { key, emoji, on, _, done ->
        val call = react
        if (call == null) done(null) else call(if (key == PIN) null else key, emoji, on, done)
    }

    /** The message whose choices (☺) are open: "" the pin, a reply's ID, or null. */
    var pickerFor: String? = null
        private set

    /** How the open choices were opened: `picker` (☺) or `long_press` (a long press on the message). */
    var pickerFrom: String = MessageReactions.FROM_PICKER
        private set
    var replyState: ReviewReplyState = ReviewReplyState.IDLE
        private set
    private var closed = false

    /** Something the card shows changed. */
    var onChange: (() -> Unit)? = null

    /** A reply went in (pin mode's copy keeps it, and counts it). */
    var onReplied: ((ReviewReply) -> Unit)? = null

    /**
     * The server took a reaction: the message ("" the pin), its reactions now, the emoji, on or off, the event's target and
     * where it was picked.
     */
    var onReacted: ((String, List<ReviewReactionUi>, String, Boolean, String, String?) -> Unit)? = null

    /** The server refused one: the message's reactions, rolled back (pin mode's copy takes them too). No event. */
    var onRolledBack: ((String, List<ReviewReactionUi>) -> Unit)? = null

    init {
        store[PIN] = pin.reactions
        for (r in replies) store[r.id] = r.reactions
        store.onReacted = { key, list, emoji, on, from -> onReacted?.invoke(key, list, emoji, on, target(key), from) }
        store.onRolledBack = { key, list -> onRolledBack?.invoke(key, list) }
        store.onChange = { if (!closed) onChange?.invoke() }
    }

    /** The event's `target` for the message [key]: the pin, or a reply by who wrote it. */
    fun target(key: String): String =
        ReviewReactions.target(if (key == PIN) null else replies.firstOrNull { it.id == key }?.author ?: ThreadAuthor.TESTER)

    val canReact: Boolean get() = react != null
    val canReply: Boolean get() = send != null

    /** A message's reactions given (count at least 1, or yours), in the order first given. */
    fun reactions(key: String): List<ReviewReactionUi> = store.given(key)

    fun isFlying(key: String, emoji: String): Boolean = store.isFlying(key, emoji)

    /** Whether your [emoji] is on the message [key] (the full picker tints it). */
    fun isMine(key: String, emoji: String): Boolean = store.isMine(key, emoji)

    /** ☺ ([from] `picker`) or a long press (`long_press`): opens the message's choices, or closes them when they're open. */
    fun togglePicker(key: String, from: String = MessageReactions.FROM_PICKER) {
        if (closed || !canReact) return
        pickerFor = if (pickerFor == key) null else key
        pickerFrom = from
        onChange?.invoke()
    }

    /** The open choices close (their + opened the full picker, or a tap outside them). */
    fun closePicker() {
        if (pickerFor == null) return
        pickerFor = null
        onChange?.invoke()
    }

    /**
     * A chip, a choice or the full picker: your [emoji] (any one emoji) on the message [key] flips at once and goes back
     * if the server says no. [from]: where it was picked. False when nothing was sent.
     */
    fun toggleReaction(key: String, emoji: String, from: String? = null): Boolean {
        if (pickerFor == key) pickerFor = null
        if (closed || react == null) return false.also { onChange?.invoke() }
        if (key != PIN && replies.none { it.id == key }) return false.also { onChange?.invoke() }
        return store.toggle(key, emoji, from).also { sent -> if (!sent) onChange?.invoke() }
    }

    /** Whether Send can send [text] now: a route, not sending, and 1 to 2,000 characters that aren't only white space. */
    fun canSend(text: String): Boolean = send != null && replyState != ReviewReplyState.SENDING && !closed &&
        text.isNotBlank() && text.trim().length <= MAX_REPLY

    /** Sends [text] (also the retry after a failure). [done] with true when it went in (the field empties). */
    fun sendReply(text: String, done: (Boolean) -> Unit = {}) {
        val call = send
        if (call == null || !canSend(text)) return
        replyState = ReviewReplyState.SENDING
        onChange?.invoke()
        call(text.trim().take(MAX_REPLY)) { reply ->
            if (reply != null) {
                // Pin mode's copy takes it even when the card closed meanwhile.
                onReplied?.invoke(reply)
                replies = (replies + reply).takeLast(MAX_REPLIES)
                // Only the thread's own messages keep reactions.
                store.retain(setOf(PIN) + replies.map { it.id })
                store[reply.id] = reply.reactions
                replyState = ReviewReplyState.IDLE
            } else {
                replyState = ReviewReplyState.FAILED
            }
            if (!closed) {
                done(reply != null)
                onChange?.invoke()
            }
        }
    }

    /** The card closed: nothing new starts; a reply or reaction already sent still reaches pin mode's copy. */
    fun close() {
        closed = true
        store.closed = true
        onChange = null
    }

    companion object {
        /** The pin's own key among the messages. */
        const val PIN: String = ""
        const val MAX_REPLIES: Int = 20
        const val MAX_REPLY: Int = 2000
    }
}

/** The review pin routes on the SDK's network (`feedback-net`), with the build's headers. Answers on the main thread. */
internal object NetworkReviewPins : ReviewPinsClient {
    /** From the network's config in memory: null unless App Review is on for this tester build. */
    fun setup(screenKey: String?): ReviewSetup? {
        val s = PintivNetwork.reviewPinsSetup() ?: return null
        app = s.app
        return ReviewSetup(s.buildKey, s.openRequests, screenKey, this)
    }

    /** The build the setup was read for (its routes name it). */
    @Volatile
    private var app: AppBuild? = null

    override fun pins(screen: String, done: (PinsAnswer<List<ReviewPin>>) -> Unit) {
        val a = app ?: return done(PinsAnswer.Failed(PinsFailure.FAILED))
        // The pins' dates are parsed off the main thread.
        NetworkPins.call({ cb -> PintivNetwork.fetchReviewPins(screen, a, cb) }, done, mapOffMain = true) { list ->
            list.take(MAX_PINS).map { pin(it) }
        }
    }

    override fun reply(pinId: String, text: String, done: (PinsAnswer<ReviewReply>) -> Unit) {
        val a = app ?: return done(PinsAnswer.Failed(PinsFailure.FAILED))
        NetworkPins.call({ cb -> PintivNetwork.replyToReviewPin(pinId, text, a, cb) }, done, mapOffMain = true) { reply(it) }
    }

    override fun react(pinId: String, replyId: String?, emoji: String, on: Boolean, done: (PinsAnswer<List<ReviewReactionUi>>) -> Unit) {
        val a = app ?: return done(PinsAnswer.Failed(PinsFailure.FAILED))
        NetworkPins.call({ cb -> PintivNetwork.setReviewPinReaction(pinId, replyId, emoji, on, a, cb) }, done) { reactions(it) }
    }

    const val MAX_PINS: Int = 500

    fun pin(p: SdkReviewPin): ReviewPin = ReviewPin(
        id = p.id,
        x = p.x,
        y = p.y,
        name = p.byline.name,
        initials = p.byline.shortInitials,
        comment = p.comment,
        createdAtMillis = parseIsoMillis(p.createdAt),
        replyCount = p.replyCount,
        replies = p.replies.map { reply(it) },
        reactions = reactions(p.reactions),
    )

    fun reply(r: ReviewPinReply): ReviewReply = ReviewReply(
        id = r.id,
        author = NetworkPins.author(r.author),
        text = r.text,
        createdAtMillis = parseIsoMillis(r.createdAt),
        name = r.team?.name ?: r.bylineName,
        teamInitials = r.team?.shortInitials,
        reactions = reactions(r.reactions),
        identifiedInitial = identifiedInitial(NetworkPins.author(r.author), r.byline?.kind, r.byline?.initial),
    )

    /** The initial for a reply's round avatar: only a tester the app identified (never yours or the team's). */
    fun identifiedInitial(author: ThreadAuthor, kind: BylineKind?, initial: String?): String? =
        initial?.takeIf { kind == BylineKind.IDENTIFIED && author == ThreadAuthor.TESTER }

    fun reactions(list: List<ReviewReaction>): List<ReviewReactionUi> = list.map { ReviewReactionUi(it.emoji, it.count, it.reacted) }
}
