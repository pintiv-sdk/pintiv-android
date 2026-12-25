package dev.pintiv.feedback.ui

/** One reply in a pin's thread. */
internal data class PinReply(
    val id: String,
    val author: ThreadAuthor,
    val text: String,
    val createdAtMillis: Long?,
    /** Its images' links (your own replies only), at most 3. */
    val imageUrls: List<String> = emptyList(),
    /** Its reactions, any emoji: those given, in the order first given (👍 is ordinary on a reply). */
    val reactions: List<ReviewReactionUi> = emptyList(),
    /** Who wrote it, as the server shows it; null from a server without bylines. */
    val byline: Byline? = null,
    /** On your own reply: whether it can still be changed, as the server says; null when it doesn't say. */
    val editable: Boolean? = null,
)

/**
 * Who wrote a comment or reply, as the server shows it to this caller (`byline`): [name] and [initial] are shown as
 * they are (the SDK keeps no naming rules). [identified]: someone the app identified, shown with their initial.
 */
internal class Byline(val identified: Boolean, val name: String, val initial: String) {
    override fun equals(other: Any?): Boolean =
        other is Byline && other.identified == identified && other.name == name && other.initial == initial

    override fun hashCode(): Int = (identified.hashCode() * 31 + name.hashCode()) * 31 + initial.hashCode()

    // Never the name or the initial: logs carry kinds and counts only.
    override fun toString(): String = "Byline(identified=$identified)"
}

/** A pin's thread (`GET /v1/sdk/feedback/{id}/thread`): never a screenshot; a name only as the server's [byline]. */
internal data class PinThread(
    val id: String,
    val author: ThreadAuthor,
    val comment: String,
    val statusId: String?,
    val type: FeedbackType?,
    val version: String?,
    val createdAtMillis: Long?,
    val upvotes: Int,
    val upvoted: Boolean,
    val replies: List<PinReply>,
    /** All five reactions on the feedback, in the API's order (👍 an ordinary one, apart from [upvotes]). */
    val reactions: List<PinReaction> = emptyList(),
    /** The comment's images' links (your own feedback only), at most 3. */
    val imageUrls: List<String> = emptyList(),
    /** Every emoji given on the feedback, any emoji, in the order first given (👍 too, apart from [upvotes]). */
    val emojiReactions: List<ReviewReactionUi> = emptyList(),
    /** Who wrote the comment, as the server shows it; null from a server without bylines. */
    val byline: Byline? = null,
    /**
     * On your own feedback: whether its comment can still be edited, as the server says; null when it doesn't say
     * (anyone else's, or an older server: [OwnActions.editable] then decides).
     */
    val editable: Boolean? = null,
)

/** A status the app's users may see (`config.statuses`), with its color parsed. */
internal data class PinStatus(val id: String, val name: String, val color: Int?)

/** `GET /v1/sdk/pins`'s query. */
internal data class PinsRequest(
    val screen: String,
    val scope: PinsScope,
    val versions: List<String>,
    val sinceMillis: Long?,
    val statusIds: List<String>,
    val types: List<FeedbackType>,
) {
    companion object {
        fun of(screen: String, f: PinFilters, nowMillis: Long): PinsRequest =
            PinsRequest(screen, f.scope, f.sortedVersions, f.since.sinceMillis(nowMillis), f.sortedStatusIds, f.sortedTypes)
    }
}

/**
 * How a pins call ended. [FEATURE_OFF] (`403 feature_off`) quietly turns pins off; [NOT_FOUND] closes the thread;
 * [EDIT_CLOSED] (`409 edit_closed`): the team has replied or set a status since, so an edit or a reply's delete is
 * refused for good.
 */
internal enum class PinsFailure { FEATURE_OFF, NOT_FOUND, EDIT_CLOSED, FAILED }

internal sealed class PinsAnswer<out T> {
    data class Ok<out T>(val value: T) : PinsAnswer<T>()
    data class Failed(val failure: PinsFailure) : PinsAnswer<Nothing>()
}

/** `GET /v1/sdk/pins`'s answer: the pins (at most 50) and the versions seen (newest first). */
internal data class PinsPage(val pins: List<PinItem>, val versions: List<String>)

/** The upvote's answer. */
internal data class UpvoteState(val upvotes: Int, val upvoted: Boolean)

/**
 * The pins API for the overlay: `feedback-net` ([NetworkPins]) or the debug fake. Answers come on the main thread;
 * nothing here throws.
 */
internal interface PinsClient {
    fun pins(request: PinsRequest, done: (PinsAnswer<PinsPage>) -> Unit)
    fun thread(id: String, done: (PinsAnswer<PinThread>) -> Unit)
    fun reply(id: String, text: String, done: (PinsAnswer<PinReply>) -> Unit)
    fun upvote(id: String, upvoted: Boolean, done: (PinsAnswer<UpvoteState>) -> Unit)

    /** Adds ([on]) or takes back your reaction [key] (`PUT`/`DELETE .../reactions/{key}`) on the feedback [id]. */
    fun react(id: String, key: String, on: Boolean, done: (PinsAnswer<ReactionsState>) -> Unit) = done(PinsAnswer.Failed(PinsFailure.FAILED))

    /**
     * Adds ([on]) or takes back any one [emoji] (`PUT`/`DELETE .../reactions/{emoji}`) on the feedback [id] ([replyId]
     * null) or one of its replies; [from]: where it was picked. The answer's [ReactionsState.emoji] is the message's
     * reactions now (on the feedback, with its upvotes, which a reaction never changes: 👍 included).
     */
    fun reactEmoji(id: String, replyId: String?, emoji: String, on: Boolean, from: String?, done: (PinsAnswer<ReactionsState>) -> Unit) =
        done(PinsAnswer.Failed(PinsFailure.FAILED))

    /** One of your images' bytes from its thread link; null when it can't be had (it then shows nothing). */
    fun image(url: String, done: (ByteArray?) -> Unit) = done(null)

    /**
     * Archives ([on]) your own feedback [id] for you only, or puts it back (`POST`/`DELETE /v1/sdk/me/feedback/{id}/archive`).
     * [from] is where (`menu`, `toast` or `my_feedback`; the API's `from` takes `menu` or `my_feedback`). One attempt.
     */
    fun archive(id: String, on: Boolean, from: String, done: (PinsAnswer<Unit>) -> Unit) = done(PinsAnswer.Failed(PinsFailure.FAILED))

    /** Deletes your own feedback [id] for everyone (`DELETE /v1/sdk/feedback/{id}`). One attempt. */
    fun deleteFeedback(id: String, done: (PinsAnswer<Unit>) -> Unit) = done(PinsAnswer.Failed(PinsFailure.FAILED))

    /**
     * Edits your own comment on feedback [id] (`PATCH /v1/sdk/feedback/{id}` with `{text}`): the answer is the comment
     * as the server keeps it. [PinsFailure.EDIT_CLOSED] once the team has replied or set a status. One attempt.
     */
    fun editFeedback(id: String, text: String, done: (PinsAnswer<String>) -> Unit) = done(PinsAnswer.Failed(PinsFailure.FAILED))

    /** Deletes your own reply [replyId] on feedback [id] (`DELETE /v1/sdk/feedback/{id}/replies/{replyId}`). One attempt. */
    fun deleteReply(id: String, replyId: String, done: (PinsAnswer<Unit>) -> Unit) = done(PinsAnswer.Failed(PinsFailure.FAILED))
}

/** What pin mode needs to know to show pins: the level, whether this install is a tester, the statuses. */
internal class PinsSetup(
    val level: PinsLevel,
    val tester: Boolean,
    val statuses: List<PinStatus>,
    val client: PinsClient,
) {
    val isOn: Boolean get() = PinsGate.isOn(level, tester)
}

/**
 * Where pin mode reads its setup: the debug fake's, when it sets one, else the network's config. Main thread. A `403
 * feature_off` keeps pins off for the session (until the config's `features.pins` changes).
 */
internal object PinsEnvironment {
    @Volatile
    var override: (() -> PinsSetup?)? = null

    /** The pins level the last `feature_off` answered under, or null. */
    private var featureOffUnder: PinsLevel? = null

    fun setup(): PinsSetup? = try {
        val s = override?.invoke() ?: NetworkPins.setup()
        when {
            s == null || !s.isOn -> null
            featureOffUnder == s.level -> null
            else -> {
                featureOffUnder = null
                s
            }
        }
    } catch (t: Throwable) {
        UiLog.d("pins setup failed: ${t.javaClass.simpleName}")
        null
    }

    /** Whether the project has pins off (`features.pins` is `off`, or there's no config): `pointOut` and `pinHere` then act as `open()`. */
    fun projectPinsOff(): Boolean = try {
        val s = override?.invoke() ?: NetworkPins.setup()
        s == null || s.level == PinsLevel.OFF
    } catch (_: Throwable) {
        true
    }

    /**
     * The pins client in use (the debug fake's, else the network's), whatever pins' level now: a pin deleted during its
     * upload is deleted with it once it lands, even after pin mode closed.
     */
    fun client(): PinsClient? = try {
        override?.invoke()?.client ?: NetworkPins
    } catch (_: Throwable) {
        null
    }

    fun recordFeatureOff(level: PinsLevel) {
        featureOffUnder = level
    }

    /** `Pintiv.reset()`, or another key or host: pins are asked for again, and the filters start over. */
    fun reset() {
        featureOffUnder = null
        PinsSessionStore.clear()
    }
}

/** Parses a status color (`#RRGGBB`), or null. */
internal fun parseStatusColor(s: String?): Int? {
    if (s == null || !Regex("^#[0-9A-Fa-f]{6}$").matches(s)) return null
    return (0xFF000000.toInt()) or s.substring(1).toInt(16)
}

/**
 * Reads an RFC 3339 time (`2026-12-04T15:12:09Z`, `…09.250Z` or `…09+02:00`) as epoch milliseconds, or null. Fractions
 * are dropped; the offset is applied.
 */
internal fun parseIsoMillis(s: String?): Long? {
    if (s == null || s.length < 20 || s.length > 40) return null
    return try {
        val f = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        f.isLenient = false
        val base = f.parse(s.substring(0, 19))?.time ?: return null
        var i = 19
        if (i < s.length && s[i] == '.') {
            i++
            while (i < s.length && s[i].isDigit()) i++
        }
        val zone = s.substring(i)
        val offsetMinutes = when {
            zone == "Z" || zone == "z" -> 0
            Regex("^[+-]\\d{2}:\\d{2}$").matches(zone) -> {
                val sign = if (zone[0] == '-') -1 else 1
                sign * (zone.substring(1, 3).toInt() * 60 + zone.substring(4, 6).toInt())
            }
            else -> return null
        }
        base - offsetMinutes * 60_000L
    } catch (_: Throwable) {
        null
    }
}
