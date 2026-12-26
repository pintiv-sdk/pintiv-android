package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// --- Features and statuses (the config's `features` and `statuses`) ---

/** Who gets an in-app feature (`FeatureLevel`): nobody, the app's testers only, or every user. */
@PintivInternalApi
public enum class FeatureLevel(public val wireName: String) {
    OFF("off"),
    TESTERS("testers"),
    EVERYONE("everyone"),
    ;

    internal companion object {
        /** An unknown or missing level is [OFF]. */
        fun fromWire(name: Any?): FeatureLevel = entries.firstOrNull { it.wireName == name } ?: OFF
    }
}

/** Each switchable in-app feature's level (`SdkFeatures`). A feature the server didn't send is [FeatureLevel.OFF]. */
@PintivInternalApi
public class SdkFeatures internal constructor(
    public val drawing: FeatureLevel = FeatureLevel.OFF,
    public val similar: FeatureLevel = FeatureLevel.OFF,
    public val pins: FeatureLevel = FeatureLevel.OFF,
    public val myFeedback: FeatureLevel = FeatureLevel.OFF,
    public val screenshotPrompt: FeatureLevel = FeatureLevel.OFF,
    public val shake: FeatureLevel = FeatureLevel.OFF,
) {
    override fun toString(): String =
        "SdkFeatures(drawing=$drawing, similar=$similar, pins=$pins, myFeedback=$myFeedback, screenshotPrompt=$screenshotPrompt, shake=$shake)"

    public companion object {
        /** Every feature off: an absent or invalid `features`. */
        @JvmField
        public val ALL_OFF: SdkFeatures = SdkFeatures()
    }
}

/** What a status means (`StatusGroup`): to do, in progress or done. */
@PintivInternalApi
public enum class StatusGroup(public val wireName: String) {
    TODO("todo"),
    IN_PROGRESS("in_progress"),
    DONE("done"),
}

/** A status the SDK may show the app's users (`SdkStatus`), one of the config's `statuses`. */
@PintivInternalApi
public class SdkStatus internal constructor(
    /** A UUID, as the pins' and threads' `statusId` name it. */
    public val id: String,
    /** 1 to 32 characters. */
    public val name: String,
    /** `#RRGGBB`, or null when the server's wasn't one (the UI picks a default). */
    public val color: String?,
    public val group: StatusGroup,
    /** Whether setting it asks for the version the fix shipped in (false when the server didn't say). */
    public val asksVersion: Boolean = false,
) {
    // Never the name: it's the project's, but logs carry kinds and counts only.
    override fun toString(): String = "SdkStatus($group)"
}

/** Whether an in-app feature at a [FeatureLevel] is on for this caller. Pure. */
@PintivInternalApi
public object FeatureGate {
    /** [FeatureLevel.EVERYONE]: on; [FeatureLevel.TESTERS]: on for a [tester] only; [FeatureLevel.OFF]: off. */
    @JvmStatic
    public fun isOn(level: FeatureLevel, tester: Boolean): Boolean = when (level) {
        FeatureLevel.EVERYONE -> true
        FeatureLevel.TESTERS -> tester
        FeatureLevel.OFF -> false
    }
}

/**
 * What kind of build of the host app is calling (`X-Pintiv-Build`, on every request): a debuggable app is [DEBUG],
 * else one that `configure` marked a testing build is [INTERNAL], else [STORE]. [DEBUG] and [INTERNAL] are testers.
 * The API host never makes a build a tester's: a store release left on staging by mistake stays [STORE], so App
 * Review never records its users' screens.
 */
@PintivInternalApi
public enum class SdkBuild(public val wireName: String) {
    DEBUG("debug"),
    INTERNAL("internal"),
    STORE("store"),
    ;

    /** Whether the server counts this build as a tester's. */
    public val isTester: Boolean get() = this != STORE

    internal companion object {
        /**
         * [debuggable] wins (a debug base URL override included); then a [testing] build (`configure`'s
         * `PintivBuild.TESTING`, on any server: Google Play doesn't tell an app its track), the only way a
         * non-debuggable app becomes a tester's; else the store, on staging too.
         */
        fun of(debuggable: Boolean, testing: Boolean = false): SdkBuild = when {
            debuggable -> DEBUG
            testing -> INTERNAL
            else -> STORE
        }
    }
}

// --- Pins, threads, replies, upvotes ---

/** Whose feedback `GET /v1/sdk/pins` lists: the caller's own ([MINE], the default) or everyone's ([ALL]). */
@PintivInternalApi
public enum class PinScope(public val wireName: String) {
    MINE("mine"),
    ALL("all"),
}

/**
 * What `GET /v1/sdk/pins` asks for. [screen] is the name the app gave the screen (`meta.screenId`), clipped to 200
 * characters. The filters are left out when empty: [versions] (each 1 to 64 characters, no comma; at most 20),
 * [sinceMillis] (epoch milliseconds, sent as ISO 8601 UTC), [statusIds] (UUIDs, at most 12) and [types].
 */
@PintivInternalApi
public class PinsQuery @JvmOverloads public constructor(
    public val screen: String,
    public val scope: PinScope = PinScope.MINE,
    public val versions: List<String> = emptyList(),
    public val sinceMillis: Long? = null,
    public val statusIds: List<String> = emptyList(),
    public val types: Set<FeedbackType> = emptySet(),
) {
    override fun toString(): String = "PinsQuery($scope, ${versions.size} versions, ${statusIds.size} statuses, ${types.size} types)"
}

/** Who wrote a thread's feedback or reply (`SdkAuthor`). Never a name. An unknown value reads as [TESTER]. */
@PintivInternalApi
public enum class Author(public val wireName: String) {
    TESTER("tester"),
    YOU("you"),
    TEAM("team"),
    ;

    internal companion object {
        fun fromWire(name: Any?): Author = entries.firstOrNull { it.wireName == name } ?: TESTER
    }
}

/** What kind of author a [SdkByline] names (`SdkByline.kind`). */
@PintivInternalApi
public enum class BylineKind(public val wireName: String) {
    YOU("you"),
    IDENTIFIED("identified"),
    TESTER("tester"),
    TEAM("team"),
    ;

    internal companion object {
        /** The kind sent as [name], or null for an unknown one (the byline is then left out). */
        fun fromWire(name: Any?): BylineKind? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * Who wrote it, as the server shows it to this caller (`SdkByline`): a display name and its initial, shown as they are.
 * The SDK keeps no naming rules of its own. Null on a pin, thread or reply from a server without bylines (then
 * [Author] decides, as before).
 */
@PintivInternalApi
public class SdkByline internal constructor(
    public val kind: BylineKind,
    /** The display name: 1 to 160 code points. */
    public val name: String,
    /** The name's first character, for the avatar: 1 to 16 code points. */
    public val initial: String,
) {
    // Never the name or the initial: logs carry kinds and counts only.
    override fun toString(): String = "SdkByline($kind)"

    override fun equals(other: Any?): Boolean =
        other is SdkByline && other.kind == kind && other.name == name && other.initial == initial

    override fun hashCode(): Int = (kind.hashCode() * 31 + name.hashCode()) * 31 + initial.hashCode()
}

/** One pin on the screen (`SdkPin`). [x] and [y] are 0 to 1 across and down the screenshot. */
@PintivInternalApi
public class SdkPin internal constructor(
    /** A UUID: the thread, reply and upvote routes take it. */
    public val id: String,
    /** The pin's stable number on this screen, from 1. */
    public val number: Int,
    public val x: Double,
    public val y: Double,
    /** One of the config's statuses, or null. */
    public val statusId: String?,
    public val type: FeedbackType?,
    /** The app version it was sent from, or null. */
    public val version: String?,
    public val upvotes: Int,
    public val replies: Int,
    /** Whether it is the caller's own. */
    public val mine: Boolean,
    /** Whether the caller upvoted it. */
    public val upvoted: Boolean,
    /** The comment's first 140 characters. */
    public val preview: String,
    /** What the pin points at in the app's view tree (`PinAnchor`), when it was sent with one. */
    public val anchor: SdkPinAnchor? = null,
    /** Who wrote it, as the server shows it; null from a server without bylines. */
    public val byline: SdkByline? = null,
    /** When it was sent: the server's ISO 8601 time, as sent; null from a server without it. */
    public val createdAt: String? = null,
    /**
     * Its comment's reactions, any emoji (as a thread's): only those someone gave, in the order first given, so its
     * thread can show them from its first frame.
     */
    public val emojiReactions: List<ReviewReaction> = emptyList(),
) {
    override fun toString(): String = "SdkPin(#$number)"
}

/**
 * A pin's anchor (`PinAnchor`): its target view's path, the offset in it (0 to 1), and its scroll container's path,
 * offset and content size (dp), when sent. Identities and numbers only.
 */
@PintivInternalApi
public class SdkPinAnchor internal constructor(
    public val target: String,
    public val offsetX: Double,
    public val offsetY: Double,
    public val container: String?,
    public val scrollX: Double,
    public val scrollY: Double,
    public val contentWidth: Double,
    public val contentHeight: Double,
) {
    override fun toString(): String = "SdkPinAnchor(scroll=${container != null})"
}

/** `GET /v1/sdk/pins`'s answer: at most 50 pins in `number` order, and at most 50 app versions, newest first. */
@PintivInternalApi
public class PinList internal constructor(
    public val pins: List<SdkPin>,
    public val versions: List<String>,
) {
    override fun toString(): String = "PinList(${pins.size} pins, ${versions.size} versions)"
}

/** One reply in a thread (`SdkThreadReply`). [createdAt] is the server's ISO 8601 time, as sent. */
@PintivInternalApi
public class SdkThreadReply internal constructor(
    public val id: String,
    public val author: Author,
    public val text: String,
    public val createdAt: String,
    /** Its images' links (your own replies only), in order; at most 3. */
    public val imageUrls: List<String> = emptyList(),
    /** Its reactions, any emoji: only those someone gave, in the order first given, at most 21 (👍 is ordinary here). */
    public val reactions: List<ReviewReaction> = emptyList(),
    /** Who wrote it, as the server shows it; null from a server without bylines. */
    public val byline: SdkByline? = null,
    /**
     * On the caller's own reply in a thread: whether it can still be changed (until the team replies or sets a status
     * after it). Null on anyone else's, and from a server that doesn't say.
     */
    public val editable: Boolean? = null,
) {
    override fun toString(): String = "SdkThreadReply($author)"
}

/** One piece of feedback and its thread (`SdkThread`): [replies] oldest first, at most 200. */
@PintivInternalApi
public class SdkThread internal constructor(
    public val id: String,
    /** [Author.YOU] for the caller's own feedback, else [Author.TESTER]. */
    public val author: Author,
    /** The comment in full. */
    public val comment: String,
    public val statusId: String?,
    public val type: FeedbackType?,
    public val version: String?,
    /** The server's ISO 8601 time, as sent. */
    public val createdAt: String,
    public val upvotes: Int,
    public val upvoted: Boolean,
    public val replies: List<SdkThreadReply>,
    /** All five reactions, always, in [ReactionKey] order (`thumbs_up` first: 👍 reactions, never [upvotes]). */
    public val reactions: List<SdkReaction>,
    /** The comment's images' links (your own feedback only), in order; at most 3. */
    public val imageUrls: List<String> = emptyList(),
    /**
     * Every emoji given on the feedback (any one emoji, not only the five), in the order first given; 👍 is an ordinary
     * reaction, apart from [upvotes] and [upvoted].
     */
    public val emojiReactions: List<ReviewReaction> = emptyList(),
    /** Who wrote it, as the server shows it; null from a server without bylines. */
    public val byline: SdkByline? = null,
    /**
     * On the caller's own feedback: whether its comment can still be edited (until the team replies or sets a status).
     * Null on anyone else's, and from a server that doesn't say.
     */
    public val editable: Boolean? = null,
) {
    override fun toString(): String = "SdkThread($author, ${replies.size} replies)"
}

/** The caller's comment after an edit (`SdkFeedbackEdited`). [editedAt] is the server's ISO 8601 time, as sent. */
@PintivInternalApi
public class FeedbackEdited internal constructor(
    public val comment: String,
    public val editedAt: String?,
) {
    // Never the text: logs carry kinds and counts only.
    override fun toString(): String = "FeedbackEdited"
}

/** An emoji reaction (`ReactionKey`), by its wire name. [THUMBS_UP] is 👍, an ordinary reaction (never the upvote). */
@PintivInternalApi
public enum class ReactionKey(public val wire: String) {
    THUMBS_UP("thumbs_up"),
    EYES("eyes"),
    HEART("heart"),
    TADA("tada"),
    JOY("joy"),
    ;

    public companion object {
        /** The key sent as [wire], or null for an unknown one. */
        @JvmStatic
        public fun fromWire(wire: Any?): ReactionKey? = entries.firstOrNull { it.wire == wire }
    }
}

/** One reaction on a piece of feedback (`SdkReaction`): how many gave it ([count], never negative), and whether the caller did. */
@PintivInternalApi
public class SdkReaction internal constructor(
    public val key: ReactionKey,
    public val count: Int,
    public val reacted: Boolean,
) {
    override fun toString(): String = "SdkReaction(${key.wire}, $count, $reacted)"
}

/** The feedback's reactions after a change (`SdkReactionState`): all five in [ReactionKey] order, with its upvotes. */
@PintivInternalApi
public class ReactionState internal constructor(
    public val reactions: List<SdkReaction>,
    public val upvotes: Int,
    public val upvoted: Boolean,
    /**
     * The emoji given now, as the answer lists them (those nobody gave left out). Called with one of the five's keys,
     * the server answers with the five only: any other emoji the feedback has isn't in it.
     */
    public val emojiReactions: List<ReviewReaction> = emptyList(),
) {
    override fun toString(): String = "ReactionState(${reactions.size} reactions, $upvotes, $upvoted)"
}

/** The feedback's upvotes after a change (`SdkUpvoteState`), and whether the caller's is among them. */
@PintivInternalApi
public class UpvoteState internal constructor(
    public val upvotes: Int,
    public val upvoted: Boolean,
) {
    override fun toString(): String = "UpvoteState($upvotes, $upvoted)"
}

/**
 * Reads and checks what the pins, thread, reply and upvote routes send and answer. Pure (org.json only), for the JVM
 * tests. Never throws: anything malformed is skipped, or the whole answer is null.
 */
internal object PinsParser {
    const val MAX_PINS: Int = 50
    const val MAX_VERSIONS: Int = 50
    const val MAX_REPLIES: Int = 200
    const val MAX_STATUSES: Int = 12
    const val MAX_PREVIEW: Int = 140

    /** `SdkByline`'s limits, in code points: the name, and its initial. */
    const val MAX_BYLINE_NAME: Int = 160
    const val MAX_BYLINE_INITIAL: Int = 16
    const val MAX_VERSION_CHARS: Int = 64
    const val MAX_SCREEN_CHARS: Int = 200
    const val MAX_QUERY_VERSIONS: Int = 20
    const val MAX_QUERY_STATUSES: Int = 12
    const val MAX_REPLY_CHARS: Int = 2000
    const val MAX_TEXT_CHARS: Int = 5000
    const val MAX_STATUS_NAME: Int = 32

    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val COLOR = Regex("^#[0-9A-Fa-f]{6}$")

    /** Whether [id] is UUID-shaped: only such an ID goes into a URL path. */
    fun isUuid(id: String?): Boolean = id != null && UUID.matches(id)

    /** The config's `features`: absent or not an object gives [SdkFeatures.ALL_OFF]; an unknown level is off. */
    fun features(config: JSONObject): SdkFeatures = try {
        val f = config.optJSONObject("features")
        if (f == null) {
            SdkFeatures.ALL_OFF
        } else {
            SdkFeatures(
                drawing = FeatureLevel.fromWire(f.opt("drawing")),
                similar = FeatureLevel.fromWire(f.opt("similar")),
                pins = FeatureLevel.fromWire(f.opt("pins")),
                myFeedback = FeatureLevel.fromWire(f.opt("myFeedback")),
                screenshotPrompt = FeatureLevel.fromWire(f.opt("screenshotPrompt")),
                shake = FeatureLevel.fromWire(f.opt("shake")),
            )
        }
    } catch (_: Throwable) {
        SdkFeatures.ALL_OFF
    }

    /** The config's `statuses`: the first 12 well-formed ones (a UUID, a name, a known group), in order. */
    fun statuses(config: JSONObject): List<SdkStatus> = try {
        val a = config.optJSONArray("statuses")
        if (a == null) {
            emptyList()
        } else {
            val out = ArrayList<SdkStatus>()
            val seen = HashSet<String>()
            for (i in 0 until a.length()) {
                if (out.size >= MAX_STATUSES) break
                val s = status(a.optJSONObject(i)) ?: continue
                if (seen.add(s.id.lowercase(Locale.ROOT))) out.add(s)
            }
            out
        }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun status(o: JSONObject?): SdkStatus? {
        if (o == null) return null
        val id = o.opt("id") as? String ?: return null
        if (!isUuid(id)) return null
        val name = (o.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val group = StatusGroup.entries.firstOrNull { it.wireName == o.opt("group") } ?: return null
        val color = (o.opt("color") as? String)?.takeIf { COLOR.matches(it) }
        return SdkStatus(id, ApiClient.clip(name, MAX_STATUS_NAME), color, group, o.opt("asksVersion") == true)
    }

    // --- Requests ---

    /** The pins query string (no leading `?`), every value URL-encoded; null when [q] has no usable screen. */
    fun pinsQuery(q: PinsQuery): String? {
        val screen = ApiClient.clip(q.screen, MAX_SCREEN_CHARS)
        if (screen.isEmpty() || screen.indexOf('\u0000') >= 0) return null
        val parts = ArrayList<String>()
        parts += "screen=${enc(screen)}"
        parts += "scope=${q.scope.wireName}"
        val versions = q.versions
            .filter { ApiClient.codePoints(it) in 1..MAX_VERSION_CHARS && it.indexOf(',') < 0 && it.indexOf('\u0000') < 0 }
            .distinct()
            .take(MAX_QUERY_VERSIONS)
        if (versions.isNotEmpty()) parts += "versions=${enc(versions.joinToString(","))}"
        q.sinceMillis?.takeIf { it >= 0 }?.let { parts += "since=${enc(isoUtc(it))}" }
        val statuses = q.statusIds.filter { isUuid(it) }.map { it.lowercase(Locale.ROOT) }.distinct().take(MAX_QUERY_STATUSES)
        if (statuses.isNotEmpty()) parts += "status=${enc(statuses.joinToString(","))}"
        val types = FeedbackType.entries.filter { it in q.types }
        if (types.isNotEmpty()) parts += "type=${enc(types.joinToString(",") { it.wireName })}"
        return parts.joinToString("&")
    }

    /** Epoch milliseconds as ISO 8601 UTC, to the millisecond (`2026-12-04T15:12:09.000Z`). */
    fun isoUtc(epochMillis: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(epochMillis))
    }

    /**
     * Whether a reply's text is sendable (`SdkReplyCreate`): 1 to 2,000 code points, not only white space, no NUL and
     * no unpaired surrogate.
     */
    fun isValidReply(text: String?): Boolean = isValidText(text, MAX_REPLY_CHARS)

    /**
     * Whether an edited comment is sendable (`SdkFeedbackUpdate`): 1 to 5,000 code points, not only white space, no NUL
     * and no unpaired surrogate.
     */
    fun isValidComment(text: String?): Boolean = isValidText(text, MAX_TEXT_CHARS)

    private fun isValidText(text: String?, max: Int): Boolean {
        if (text == null || text.isBlank()) return false
        if (ApiClient.codePoints(text) !in 1..max) return false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '\u0000' -> return false
                Character.isHighSurrogate(ch) -> {
                    if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
                    i++
                }
                Character.isLowSurrogate(ch) -> return false
            }
            i++
        }
        return true
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // --- Answers ---

    /** Reads `SdkPinList`; null when it isn't an object. Malformed pins and versions are skipped; 50 of each at most. */
    fun pinList(body: ByteArray): PinList? = try {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val pins = ArrayList<SdkPin>()
        o.optJSONArray("pins")?.let { a ->
            for (i in 0 until a.length()) {
                if (pins.size >= MAX_PINS) break
                pin(a.optJSONObject(i))?.let { pins.add(it) }
            }
        }
        val versions = ArrayList<String>()
        o.optJSONArray("versions")?.let { a ->
            for (i in 0 until a.length()) {
                if (versions.size >= MAX_VERSIONS) break
                val v = a.opt(i) as? String ?: continue
                if (ApiClient.codePoints(v) in 1..MAX_VERSION_CHARS && v !in versions) versions.add(v)
            }
        }
        PinList(pins, versions)
    } catch (_: Throwable) {
        null
    }

    private fun pin(o: JSONObject?): SdkPin? {
        if (o == null) return null
        val id = o.opt("id") as? String ?: return null
        if (!isUuid(id)) return null
        val number = int(o.opt("number")) ?: return null
        if (number < 1) return null
        val x = fraction(o.opt("x")) ?: return null
        val y = fraction(o.opt("y")) ?: return null
        return SdkPin(
            id = id,
            number = number,
            x = x,
            y = y,
            statusId = statusId(o.opt("statusId")),
            type = type(o.opt("type")),
            version = version(o.opt("version")),
            upvotes = count(o.opt("upvotes")),
            replies = count(o.opt("replies")),
            mine = o.opt("mine") == true,
            upvoted = o.opt("upvoted") == true,
            preview = (o.opt("preview") as? String)?.let { ApiClient.clip(it, MAX_PREVIEW) } ?: "",
            anchor = anchor(o.optJSONObject("anchor")),
            byline = byline(o.opt("byline")),
            createdAt = (o.opt("createdAt") as? String)?.let { ApiClient.clip(it, 64) },
            emojiReactions = ReviewPinsParser.reactions(o.optJSONArray("reactions")),
        )
    }

    /**
     * Reads `SdkByline` as the server sent it (no naming rules here): null when it's missing or malformed (an unknown
     * kind, a name that isn't 1 to 160 code points, an initial that isn't 1 to 16), and then [Author] decides.
     */
    fun byline(v: Any?): SdkByline? = try {
        val o = v as? JSONObject
        val kind = BylineKind.fromWire(o?.opt("kind"))
        val name = o?.opt("name") as? String
        val initial = o?.opt("initial") as? String
        if (kind == null || name == null || initial == null || name.isBlank() || initial.isBlank() ||
            ApiClient.codePoints(name) !in 1..MAX_BYLINE_NAME || ApiClient.codePoints(initial) !in 1..MAX_BYLINE_INITIAL
        ) {
            null
        } else {
            SdkByline(kind, name, initial)
        }
    } catch (_: Throwable) {
        null
    }

    /** Reads `PinAnchor`; null when it's missing or malformed (the pin then goes by its x and y). */
    private fun anchor(o: JSONObject?): SdkPinAnchor? = try {
        if (o == null) {
            null
        } else {
            val target = (o.opt("target") as? String)?.takeIf { it.length in 1..1024 && it.none { c -> c.isWhitespace() } }
            val off = o.optJSONObject("offset")
            val ox = off?.let { fraction(it.opt("x")) }
            val oy = off?.let { fraction(it.opt("y")) }
            if (target == null || ox == null || oy == null) {
                null
            } else {
                val s = o.optJSONObject("scroll")
                val container = (s?.opt("container") as? String)?.takeIf { it.length in 1..1024 && it.none { c -> c.isWhitespace() } }
                val so = s?.optJSONObject("offset")
                val cs = s?.optJSONObject("contentSize")
                fun n(v: Any?): Double? = (v as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 && it <= 10_000_000 }
                val sx = n(so?.opt("x"))
                val sy = n(so?.opt("y"))
                val cw = n(cs?.opt("w"))
                val ch = n(cs?.opt("h"))
                val scrollOk = container != null && sx != null && sy != null && cw != null && ch != null
                SdkPinAnchor(
                    target, ox, oy,
                    if (scrollOk) container else null,
                    if (scrollOk) sx ?: 0.0 else 0.0, if (scrollOk) sy ?: 0.0 else 0.0,
                    if (scrollOk) cw ?: 0.0 else 0.0, if (scrollOk) ch ?: 0.0 else 0.0,
                )
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** Reads `SdkThread`; null when its ID or comment is missing. Malformed replies are skipped; the newest 200 kept. */
    fun thread(body: ByteArray): SdkThread? = try {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val id = (o.opt("id") as? String)?.takeIf { isUuid(it) }
        val comment = (o.opt("comment") as? String)?.takeIf { it.isNotEmpty() }
        if (id == null || comment == null) {
            null
        } else {
            val replies = ArrayList<SdkThreadReply>()
            o.optJSONArray("replies")?.let { a ->
                // Oldest first: when more than 200 come, the newest (the last) are kept.
                val from = (a.length() - MAX_REPLIES).coerceAtLeast(0)
                for (i in from until a.length()) reply(a.optJSONObject(i))?.let { replies.add(it) }
            }
            val upvotes = count(o.opt("upvotes"))
            val upvoted = o.opt("upvoted") == true
            SdkThread(
                id = id,
                author = Author.fromWire(o.opt("author")),
                comment = ApiClient.clip(comment, MAX_TEXT_CHARS),
                statusId = statusId(o.opt("statusId")),
                type = type(o.opt("type")),
                version = version(o.opt("version")),
                createdAt = (o.opt("createdAt") as? String)?.let { ApiClient.clip(it, 64) } ?: "",
                upvotes = upvotes,
                upvoted = upvoted,
                replies = replies,
                reactions = reactions(o.optJSONArray("reactions")),
                imageUrls = imageUrls(o.optJSONArray("images")),
                emojiReactions = ReviewPinsParser.reactions(o.optJSONArray("reactions")),
                byline = byline(o.opt("byline")),
                editable = if (Author.fromWire(o.opt("author")) == Author.YOU) o.opt("editable") as? Boolean else null,
            )
        }
    } catch (_: Throwable) {
        null
    }

    /** Reads `SdkFeedbackEdited`; null when its comment is missing. */
    fun feedbackEdited(body: ByteArray): FeedbackEdited? = try {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val comment = (o.opt("comment") as? String)?.takeIf { it.isNotEmpty() }
        if (comment == null) {
            null
        } else {
            FeedbackEdited(ApiClient.clip(comment, MAX_TEXT_CHARS), (o.opt("editedAt") as? String)?.let { ApiClient.clip(it, 64) })
        }
    } catch (_: Throwable) {
        null
    }

    /** Reads one `SdkThreadReply` (a thread's, or the reply route's answer); null when it's malformed. */
    fun reply(o: JSONObject?): SdkThreadReply? {
        if (o == null) return null
        val id = (o.opt("id") as? String)?.takeIf { isUuid(it) } ?: return null
        val text = (o.opt("text") as? String)?.takeIf { it.isNotEmpty() } ?: return null
        return SdkThreadReply(
            id = id,
            author = Author.fromWire(o.opt("author")),
            text = ApiClient.clip(text, MAX_TEXT_CHARS),
            createdAt = (o.opt("createdAt") as? String)?.let { ApiClient.clip(it, 64) } ?: "",
            imageUrls = imageUrls(o.optJSONArray("images")),
            reactions = ReviewPinsParser.reactions(o.optJSONArray("reactions")),
            byline = byline(o.opt("byline")),
            editable = if (Author.fromWire(o.opt("author")) == Author.YOU) o.opt("editable") as? Boolean else null,
        )
    }

    /** The `SdkImage` links of a comment or reply, at most 3, https only; malformed ones left out. */
    fun imageUrls(a: org.json.JSONArray?): List<String> {
        if (a == null) return emptyList()
        val out = ArrayList<String>(3)
        for (i in 0 until a.length()) {
            if (out.size >= 3) break
            val url = (a.optJSONObject(i)?.opt("url") as? String) ?: continue
            if (url.length <= 2048 && (url.startsWith("https://") || url.startsWith("http://127.0.0.1") || url.startsWith("http://10.0.2.2"))) out.add(url)
        }
        return out
    }

    fun reply(body: ByteArray): SdkThreadReply? = try {
        reply(JSONObject(String(body, Charsets.UTF_8)))
    } catch (_: Throwable) {
        null
    }

    /** Reads `SdkUpvoteState`; null when `upvoted` is missing. */
    fun upvote(body: ByteArray): UpvoteState? = try {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val upvoted = o.opt("upvoted") as? Boolean
        if (upvoted == null) null else UpvoteState(count(o.opt("upvotes")), upvoted)
    } catch (_: Throwable) {
        null
    }

    /** Reads `SdkReactionState`; null when it isn't an object, `upvoted` is missing or `reactions` isn't an array. */
    /**
     * An emoji route's answer: `SdkReactionState` on the feedback (with its upvotes) or `SdkReplyReactionState` on a
     * reply (no upvotes: 0 and false). Null when it isn't an object or `reactions` isn't an array.
     */
    fun emojiReactionState(body: ByteArray): ReactionState? = try {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val a = o.optJSONArray("reactions")
        if (a == null) {
            null
        } else {
            val upvotes = count(o.opt("upvotes"))
            val upvoted = o.opt("upvoted") == true
            ReactionState(reactions(a), upvotes, upvoted, ReviewPinsParser.reactions(a))
        }
    } catch (_: Throwable) {
        null
    }

    fun reactionState(body: ByteArray): ReactionState? = try {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val upvoted = o.opt("upvoted") as? Boolean
        val a = o.optJSONArray("reactions")
        if (upvoted == null || a == null) {
            null
        } else {
            val upvotes = count(o.opt("upvotes"))
            ReactionState(reactions(a), upvotes, upvoted, ReviewPinsParser.reactions(a))
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Reads `SdkReactions` as all five, in [ReactionKey] order: unknown keys and malformed entries are skipped (the
     * first of each key kept), and a missing one is 0 and not reacted (`thumbs_up` too: 👍 is never the upvotes).
     */
    fun reactions(a: JSONArray?): List<SdkReaction> {
        val found = HashMap<ReactionKey, SdkReaction>()
        if (a != null) {
            for (i in 0 until a.length()) {
                val r = a.optJSONObject(i) ?: continue
                val key = ReactionKey.fromWire(r.opt("reaction")) ?: continue
                if (key in found) continue
                val n = int(r.opt("count")) ?: continue
                found[key] = SdkReaction(key, n.coerceAtLeast(0), r.opt("reacted") == true)
            }
        }
        return ReactionKey.entries.map { key ->
            found[key] ?: SdkReaction(key, 0, false)
        }
    }

    private fun statusId(v: Any?): String? = (v as? String)?.takeIf { isUuid(it) }

    private fun type(v: Any?): FeedbackType? = FeedbackType.entries.firstOrNull { it.wireName == v }

    private fun version(v: Any?): String? = (v as? String)?.takeIf { it.isNotEmpty() }?.let { ApiClient.clip(it, MAX_VERSION_CHARS) }

    /** A whole number in Int range, or null. */
    private fun int(v: Any?): Int? {
        val n = v as? Number ?: return null
        val d = n.toDouble()
        if (!d.isFinite() || d != Math.floor(d) || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
        return d.toInt()
    }

    /** A count: 0 when missing or malformed, never negative. */
    private fun count(v: Any?): Int = int(v)?.coerceAtLeast(0) ?: 0

    /** A finite number clamped to 0..1, or null. */
    private fun fraction(v: Any?): Double? {
        val d = (v as? Number)?.toDouble() ?: return null
        if (!d.isFinite()) return null
        return d.coerceIn(0.0, 1.0)
    }
}

/**
 * Reads the `tester` claim of the host app's identity token (a JWT), unverified: the server checks the signature, the
 * SDK only uses the claim to decide what to show. Pure and Android-free (its own base64url decoder: minSdk 24 has no
 * `java.util.Base64`). Never throws.
 */
internal object IdentityClaims {
    /** Whether [token]'s payload has `"tester": true`; false for anything else, malformed included. */
    fun isTester(token: String?): Boolean = try {
        val parts = token?.split('.')
        if (parts == null || parts.size != 3 || parts[1].isEmpty()) {
            false
        } else {
            val payload = base64Url(parts[1])
            payload != null && JSONObject(String(payload, Charsets.UTF_8)).opt("tester") == true
        }
    } catch (_: Throwable) {
        false
    }

    /** [token]'s `sub` (read unverified; the server checks the signature), or null when it has none. Never throws. */
    fun subject(token: String?): String? = try {
        val parts = token?.split('.')
        if (parts == null || parts.size != 3 || parts[1].isEmpty() || token.length > NetCore.MAX_IDENTITY_TOKEN) {
            null
        } else {
            base64Url(parts[1])?.let { (JSONObject(String(it, Charsets.UTF_8)).opt("sub") as? String)?.takeIf { s -> s.isNotEmpty() } }
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Your initial for your pins, from [token]'s `name` (else `email`): the first letter or digit, upper-cased; null
     * when there's no token or neither has one (then a person icon). As sdk-web's `initialFromToken`. Read
     * unverified, for display only; never logged. Never throws.
     */
    fun initial(token: String?): String? = try {
        val parts = token?.split('.')
        if (parts == null || parts.size != 3 || parts[1].isEmpty() || token.length > NetCore.MAX_IDENTITY_TOKEN) {
            null
        } else {
            base64Url(parts[1])?.let { bytes ->
                val o = JSONObject(String(bytes, Charsets.UTF_8))
                initialOf(o.opt("name") as? String, o.opt("email") as? String)
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** The first letter or digit of [name], else of [email], upper-cased; null when neither has one. */
    fun initialOf(name: String?, email: String?): String? {
        for (v in listOf(name, email)) {
            val t = v?.trim() ?: continue
            var i = 0
            while (i < t.length) {
                val cp = t.codePointAt(i)
                if (Character.isLetterOrDigit(cp)) return String(Character.toChars(cp)).uppercase(java.util.Locale.ROOT)
                i += Character.charCount(cp)
            }
        }
        return null
    }

    /** Decodes unpadded (or padded) base64url; null when [s] isn't. */
    fun base64Url(s: String): ByteArray? {
        val text = s.trimEnd('=')
        if (text.length % 4 == 1) return null
        val out = java.io.ByteArrayOutputStream(text.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (ch in text) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '-' -> 62
                '_' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
