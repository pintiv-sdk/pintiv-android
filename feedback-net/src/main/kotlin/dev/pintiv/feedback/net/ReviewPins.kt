package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

// App Review on the phone: in a tester build with App Review on, pin mode also shows the
// team's review pins set to Team and testers (`GET /v1/sdk/review-build/pins`). Testers reply through the thread's reply
// route and react through its reaction routes, with the pin's ID and the build's headers (`X-Pintiv-Platform`,
// `X-Pintiv-App-Version`, `X-Pintiv-App-Build`). No votes on a review pin. Network side only: the models, their lenient
// bounded parsing and the requests. Logs carry the route and status only, never a comment, a name or a screen.

/**
 * The team member who left a review pin, as testers see them (`SdkTeamByline`): their first name and last name's
 * initial (`Alex K.`) and their initials for the avatar (`AK`); `The team` (`T`) when the server has no name to show.
 * Never a full name, an email or an ID.
 */
@PintivInternalApi
public class ReviewPinByline internal constructor(public val name: String, public val initials: String) {
    /** What the pin and the avatar draw: the first two characters (whole code points, so an accented letter stays whole). */
    public val shortInitials: String get() = ReviewPinsParser.firstCodePoints(initials, SHOWN_INITIALS)

    override fun toString(): String = "ReviewPinByline"

    public companion object {
        public const val SHOWN_INITIALS: Int = 2
    }
}

/** One emoji on a review pin or one of its replies (`SdkReaction`): how many gave it, never who, and whether you did. */
@PintivInternalApi
public class ReviewReaction internal constructor(
    /** The emoji itself (`👀`), as the server sends it. */
    public val emoji: String,
    public val count: Int,
    public val reacted: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is ReviewReaction && other.emoji == emoji && other.count == count && other.reacted == reacted

    override fun hashCode(): Int = (emoji.hashCode() * 31 + count) * 31 + reacted.hashCode()

    override fun toString(): String = "ReviewReaction($count, $reacted)"
}

/** One reply on a review pin (`SdkThreadReply`): a tester's (`you`, `tester`) or the team's (`team`, with [team]). */
@PintivInternalApi
public class ReviewPinReply internal constructor(
    public val id: String,
    public val author: Author,
    public val text: String,
    /** The server's ISO 8601 time, as sent ("" when missing). */
    public val createdAt: String,
    /** The `byline`'s name as the server shows it to this caller (`SdkByline`), or null (an older server). */
    public val bylineName: String?,
    /** The team member's name and initials on the team's reply (`teamByline`), else null. */
    public val team: ReviewPinByline?,
    /** Its reactions: only the emoji someone gave, in the order first given, at most 21. */
    public val reactions: List<ReviewReaction>,
    /** The whole `byline` (its kind and initial too), or null when it's missing or malformed. */
    public val byline: SdkByline? = null,
) {
    override fun toString(): String = "ReviewPinReply($author)"
}

/** One of the team's review pins on this screen of this build (`SdkReviewBuildTeamPin`). */
@PintivInternalApi
public class SdkReviewPin internal constructor(
    /** A UUID: the reply and reaction routes take it. */
    public val id: String,
    /** Across and down the screen, 0 to 1 from the top left. */
    public val x: Double,
    public val y: Double,
    public val byline: ReviewPinByline,
    /** The team's comment, in full. */
    public val comment: String,
    public val createdAt: String,
    /** Every reply on the pin; [replies] holds the newest 20 at most, oldest first. */
    public val replyCount: Int,
    public val replies: List<ReviewPinReply>,
    /** The pin's own reactions. No upvote: 👍 is an ordinary reaction on a review pin. */
    public val reactions: List<ReviewReaction>,
) {
    override fun toString(): String = "SdkReviewPin(${replies.size} replies)"
}

/**
 * What pin mode needs of App Review, from the config in memory: the build it is for and the screens the team asked
 * testers to open. Only for a tester build named in full whose config says `reviewBuild.capture` (the server's gates).
 */
@PintivInternalApi
public class ReviewPinsSetup internal constructor(
    public val app: AppBuild,
    /** The screen keys the team asked this build's testers to open (`reviewBuild.openRequests`), at most 100. */
    public val openRequests: List<String>,
) {
    /** The key "Got it" is kept under: the build (its version and build number), never a person or a screen. */
    public val buildKey: String get() = app.version + "\u001F" + app.buildNumber

    override fun toString(): String = "ReviewPinsSetup(${openRequests.size} open requests)"

    internal companion object {
        /** The gate, pure: an enabled config saying `capture`, a tester build (never `store`) and the app's build known. */
        fun make(config: SdkConfig?, build: SdkBuild, app: AppBuild?): ReviewPinsSetup? {
            if (config == null || !config.enabled || !config.reviewBuild.capture || !build.isTester || app == null) return null
            return ReviewPinsSetup(app, config.reviewBuild.openRequests.filter { BuildReviewKey.isValid(it) }.distinct().take(100))
        }
    }
}

/** Reads what the review pin routes answer. Pure (org.json only), for the JVM tests. Never throws. */
internal object ReviewPinsParser {
    const val MAX_PINS: Int = 500
    const val MAX_REPLIES: Int = 20
    const val MAX_COMMENT: Int = 2000
    const val MAX_REPLY_TEXT: Int = 5000
    const val MAX_NAME: Int = 160
    const val MAX_INITIALS: Int = 32
    const val MAX_REACTIONS: Int = 21
    const val MAX_EMOJI_BYTES: Int = 32

    /** The largest answer read (a larger one fails, and pin mode goes on without them): a screen's pins fit well under it. */
    const val MAX_RESPONSE_BYTES: Int = 2 * 1024 * 1024

    /** The first [n] code points of [s]. */
    fun firstCodePoints(s: String, n: Int): String {
        val count = s.codePointCount(0, s.length)
        if (count <= n) return s
        return s.substring(0, s.offsetByCodePoints(0, n))
    }

    /** [v] as shown text: control characters dropped, trimmed; null when it isn't a string, is over [max] code points or ends empty. */
    fun shown(v: Any?, max: Int): String? {
        val s = v as? String ?: return null
        if (s.codePointCount(0, s.length) > max) return null
        val kept = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                if (!Character.isISOControl(cp)) appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }.trim()
        return kept.ifEmpty { null }
    }

    /** A reaction's emoji as a path segment takes it: 1 to 32 UTF-8 bytes, no control character, space or slash. */
    fun isEmoji(s: String?): Boolean {
        if (s.isNullOrEmpty()) return false
        if (s.toByteArray(Charsets.UTF_8).size > MAX_EMOJI_BYTES) return false
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            // `#` only as a keycap's base (#️⃣): the segment is percent-encoded either way.
            val keycap = cp == '#'.code && i + 1 < s.length && (s[i + 1].code == 0xFE0F || s[i + 1].code == 0x20E3)
            if (Character.isISOControl(cp) || Character.isWhitespace(cp) || cp == '/'.code || cp == '%'.code || cp == '?'.code || (cp == '#'.code && !keycap)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    /** [emoji] percent-encoded UTF-8 for the path (👍 is `%F0%9F%91%8D`). */
    fun emojiPath(emoji: String): String = URLEncoder.encode(emoji, "UTF-8").replace("+", "%20")

    /** `SdkTeamByline`: null unless it has a `name` (1 to 160 code points) and `initials` (1 to 32). */
    fun byline(o: JSONObject?): ReviewPinByline? {
        if (o == null) return null
        val name = shown(o.opt("name"), MAX_NAME) ?: return null
        val initials = shown(o.opt("initials"), MAX_INITIALS) ?: return null
        return ReviewPinByline(name, initials)
    }

    /**
     * `SdkReactions`: by `emoji` (an older `reaction` key alone is read as its emoji), each once (the first kept),
     * counts never negative, those nobody gave left out, at most 21, in the server's order.
     */
    fun reactions(a: JSONArray?): List<ReviewReaction> {
        if (a == null) return emptyList()
        val out = ArrayList<ReviewReaction>()
        val seen = HashSet<String>()
        for (i in 0 until minOf(a.length(), MAX_REACTIONS * 2)) {
            val r = a.optJSONObject(i) ?: continue
            val emoji = (r.opt("emoji") as? String)?.takeIf { isEmoji(it) }
                ?: KEY_EMOJI[r.opt("reaction") as? String]
                ?: continue
            if (!seen.add(emoji)) continue
            val count = (r.opt("count") as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { it.coerceIn(0.0, 1_000_000.0).toInt() } ?: continue
            val reacted = r.opt("reacted") == true
            if (count == 0 && !reacted) continue
            out.add(ReviewReaction(emoji, count, reacted))
            if (out.size == MAX_REACTIONS) break
        }
        return out
    }

    /** The five older keys (`ReactionKey`) and their emoji (a list's entry for one of these may carry its key). */
    val KEY_EMOJI: Map<String, String> = linkedMapOf(
        "thumbs_up" to "👍",
        "eyes" to "👀",
        "heart" to "❤️",
        "tada" to "🎉",
        "joy" to "😂",
    )

    /** One reply; null when its ID isn't a UUID or its text is empty. */
    fun reply(o: JSONObject?): ReviewPinReply? {
        if (o == null) return null
        val id = (o.opt("id") as? String)?.takeIf { PinsParser.isUuid(it) } ?: return null
        val text = (o.opt("text") as? String)?.takeIf { it.isNotBlank() } ?: return null
        val author = Author.fromWire(o.opt("author"))
        return ReviewPinReply(
            id = id,
            author = author,
            text = ApiClient.clip(text, MAX_REPLY_TEXT),
            createdAt = (o.opt("createdAt") as? String)?.let { ApiClient.clip(it, 64) } ?: "",
            bylineName = o.optJSONObject("byline")?.let { shown(it.opt("name"), MAX_NAME) },
            // Only the team's reply carries the member's name.
            team = if (author == Author.TEAM) byline(o.optJSONObject("teamByline")) else null,
            reactions = reactions(o.optJSONArray("reactions")),
            byline = PinsParser.byline(o.opt("byline")),
        )
    }

    fun reply(body: ByteArray): ReviewPinReply? = try {
        reply(JSONObject(String(body, Charsets.UTF_8)))
    } catch (_: Throwable) {
        null
    }

    /** One pin; null when its ID isn't a UUID, its position isn't two numbers, it has no byline or its comment is empty. */
    fun pin(o: JSONObject?): SdkReviewPin? {
        if (o == null) return null
        val id = (o.opt("id") as? String)?.takeIf { PinsParser.isUuid(it) } ?: return null
        val x = fraction(o.opt("x")) ?: return null
        val y = fraction(o.opt("y")) ?: return null
        val byline = byline(o.optJSONObject("byline")) ?: return null
        val comment = (o.opt("comment") as? String)?.takeIf { it.isNotBlank() } ?: return null
        val replies = ArrayList<ReviewPinReply>()
        o.optJSONArray("replies")?.let { a ->
            // Oldest first: the newest 20 (the last) are kept.
            val from = (a.length() - MAX_REPLIES).coerceAtLeast(0)
            for (i in from until a.length()) reply(a.optJSONObject(i))?.let { replies.add(it) }
        }
        val count = (o.opt("replyCount") as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { it.coerceIn(0.0, 1_000_000.0).toInt() } ?: replies.size
        return SdkReviewPin(
            id = id,
            x = x,
            y = y,
            byline = byline,
            comment = ApiClient.clip(comment, MAX_COMMENT),
            createdAt = (o.opt("createdAt") as? String)?.let { ApiClient.clip(it, 64) } ?: "",
            replyCount = maxOf(count, replies.size),
            replies = replies,
            reactions = reactions(o.optJSONArray("reactions")),
        )
    }

    /**
     * `GET /v1/sdk/review-build/pins`'s answer (`SdkReviewBuildTeamPins`): null unless it's an object with a `pins`
     * list; bad pins are dropped, an ID seen twice is kept once, at most 500, in the server's order (oldest first).
     */
    fun pins(body: ByteArray): List<SdkReviewPin>? = try {
        val a = JSONObject(String(body, Charsets.UTF_8)).optJSONArray("pins")
        if (a == null) {
            null
        } else {
            val out = ArrayList<SdkReviewPin>()
            val seen = HashSet<String>()
            for (i in 0 until minOf(a.length(), MAX_PINS * 2)) {
                val p = pin(a.optJSONObject(i)) ?: continue
                if (!seen.add(p.id.lowercase(java.util.Locale.ROOT))) continue
                out.add(p)
                if (out.size == MAX_PINS) break
            }
            out
        }
    } catch (_: Throwable) {
        null
    }

    /** A reaction route's answer (`SdkReplyReactionState`, or `SdkReactionState` on the pin): its `reactions`, or null. */
    fun reactionAnswer(body: ByteArray): List<ReviewReaction>? = try {
        JSONObject(String(body, Charsets.UTF_8)).optJSONArray("reactions")?.let { reactions(it) }
    } catch (_: Throwable) {
        null
    }

    private fun fraction(v: Any?): Double? {
        val d = (v as? Number)?.toDouble() ?: return null
        if (!d.isFinite()) return null
        return d.coerceIn(0.0, 1.0)
    }
}

/** The review pin routes' requests, with the build's headers. Pure. */
internal object ReviewPinsRequests {
    /** The headers that name the build: the platform (`android`), the app's version and its build number. */
    fun buildHeaders(app: AppBuild): Map<String, String> = mapOf(
        ApiClient.HEADER_PLATFORM to ApiClient.PLATFORM,
        ApiClient.HEADER_APP_VERSION to app.version,
        ApiClient.HEADER_APP_BUILD to app.buildNumber,
    )

    /** `GET /v1/sdk/review-build/pins?screen=…`; null for a screen key the spec refuses. */
    fun pins(baseUrl: String, headers: Map<String, String>, screen: String, app: AppBuild): HttpRequest? {
        if (!BuildReviewKey.isValid(screen)) return null
        val q = URLEncoder.encode(screen, "UTF-8").replace("+", "%20")
        return HttpRequest(
            "GET", "$baseUrl/v1/sdk/review-build/pins?screen=$q", headers + buildHeaders(app),
            maxResponseBytes = ReviewPinsParser.MAX_RESPONSE_BYTES,
        )
    }

    /** `POST /v1/sdk/feedback/{id}/replies` on a review pin: `{ text }`, no images. Null for a bad ID or text. */
    fun reply(baseUrl: String, headers: Map<String, String>, pinId: String, text: String, app: AppBuild): HttpRequest? {
        if (!PinsParser.isUuid(pinId) || !PinsParser.isValidReply(text)) return null
        return HttpRequest(
            "POST", "$baseUrl/v1/sdk/feedback/${pinId.lowercase(java.util.Locale.ROOT)}/replies", headers + buildHeaders(app),
            JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8",
        )
    }

    /**
     * `PUT` ([on]) or `DELETE` a reaction on a review pin ([replyId] null: `.../feedback/{id}/reactions/{emoji}`) or on
     * one of its replies (`.../replies/{replyId}/reactions/{emoji}`), the emoji percent-encoded. Null for a bad ID or emoji.
     * [app]: the build's headers (a review pin's routes), or null on pin mode's own pins.
     */
    fun reaction(baseUrl: String, headers: Map<String, String>, pinId: String, replyId: String?, emoji: String, on: Boolean, app: AppBuild?, from: String? = null): HttpRequest? {
        if (!PinsParser.isUuid(pinId) || !ReviewPinsParser.isEmoji(emoji)) return null
        if (replyId != null && !PinsParser.isUuid(replyId)) return null
        val pin = "$baseUrl/v1/sdk/feedback/${pinId.lowercase(java.util.Locale.ROOT)}"
        val path = if (replyId == null) {
            "$pin/reactions/${ReviewPinsParser.emojiPath(emoji)}"
        } else {
            "$pin/replies/${replyId.lowercase(java.util.Locale.ROOT)}/reactions/${ReviewPinsParser.emojiPath(emoji)}"
        }
        // `from` (where it was picked) is for the server's counts only, on an added one; one the spec doesn't list isn't sent.
        val query = if (on && from != null && from in REACTION_FROM) "?from=$from" else ""
        return HttpRequest(if (on) "PUT" else "DELETE", path + query, if (app == null) headers else headers + buildHeaders(app))
    }

    /** The spec's `SdkReactionFrom` values. */
    val REACTION_FROM: List<String> = listOf("chip", "picker", "frequent", "search", "long_press")
}
