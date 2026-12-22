package dev.pintiv.feedback.net

import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * "Is this fixed for you?" (the API's `SdkFixAsk`): a due ask for one of the caller's own reports,
 * served with the config (`fixAsk`). Never shown in pin mode, nor in a session's first [minSessionSeconds] seconds.
 */
@PintivInternalApi
public class SdkFixAsk internal constructor(
    public val id: String,
    /** The report's ID. */
    public val reportId: String,
    /** The start of the person's own comment, at most 140 characters. */
    public val comment: String,
    /** The version the fix shipped in (at most 64 characters). */
    public val shippedInVersion: String,
    /** 1, or 2 after a Not now (the last ask). */
    public val askNumber: Int,
    public val skipInPinMode: Boolean,
    public val minSessionSeconds: Int,
    /**
     * The report's own fields: [reportedAt], [reportedVersion], [screenName] and [thumbnail]. Each
     * is null either when the ask left it out (an older server; or a value that isn't one, read as absent) or when the
     * server sent null (nothing to show): its `has…` flag tells which. Only an absent field may be looked up elsewhere
     * (My feedback).
     */
    public val reportedAt: SdkFixAskField<Long> = SdkFixAskField.absent(),
    /** The app version the report came from (at most 64 characters). */
    public val reportedVersion: SdkFixAskField<String> = SdkFixAskField.absent(),
    /** The screen the report came from (at most 200 characters). */
    public val screenName: SdkFixAskField<String> = SdkFixAskField.absent(),
    /** The report's screenshot, small: a signed link to this ask's own thumbnail route. */
    public val thumbnail: SdkFixAskField<SdkFixAskThumbnail> = SdkFixAskField.absent(),
) {
    override fun equals(other: Any?): Boolean =
        other is SdkFixAsk && other.id == id && other.reportId == reportId && other.comment == comment &&
            other.shippedInVersion == shippedInVersion && other.askNumber == askNumber &&
            other.skipInPinMode == skipInPinMode && other.minSessionSeconds == minSessionSeconds &&
            other.reportedAt == reportedAt && other.reportedVersion == reportedVersion && other.screenName == screenName &&
            other.thumbnail == thumbnail

    override fun hashCode(): Int = id.hashCode() * 31 + askNumber

    /** IDs only: never the comment. */
    override fun toString(): String = "SdkFixAsk($id, ask $askNumber)"

    public companion object {
        /** Debug builds and tests: an ask as the config would serve it; null when a field doesn't fit the spec. */
        @JvmStatic
        public fun of(json: String): SdkFixAsk? = try {
            FixAskParser.parse(JSONObject(json))
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * One of the ask's optional report fields, as sent: [sent] false when the ask left it out (or sent a value that isn't
 * one: read leniently, as absent); else [value], null when the server said there's nothing.
 */
@PintivInternalApi
public class SdkFixAskField<out T : Any> private constructor(public val sent: Boolean, public val value: T?) {
    override fun equals(other: Any?): Boolean = other is SdkFixAskField<*> && other.sent == sent && other.value == value

    override fun hashCode(): Int = (value?.hashCode() ?: 0) * 31 + if (sent) 1 else 0

    /** Never the value (a screen name or a signed link). */
    override fun toString(): String = if (!sent) "absent" else if (value == null) "null" else "sent"

    public companion object {
        private val ABSENT = SdkFixAskField<Nothing>(false, null)
        private val NULL = SdkFixAskField<Nothing>(true, null)

        @JvmStatic
        public fun <T : Any> absent(): SdkFixAskField<T> = ABSENT

        @JvmStatic
        public fun <T : Any> none(): SdkFixAskField<T> = NULL

        @JvmStatic
        public fun <T : Any> of(value: T): SdkFixAskField<T> = SdkFixAskField(true, value)
    }
}

/**
 * The ask's thumbnail (the API's `SdkFixAskThumbnail`): a signed link on the API's own host
 * (`…/v1/sdk/fix-asks/{id}/thumbnail?token=…`, no headers needed), the size it's served at (each side 1 to 160), and
 * when the link stops working ([expiresAtMillis], the server's clock). The link is never logged.
 */
@PintivInternalApi
public class SdkFixAskThumbnail internal constructor(
    public val url: String,
    public val width: Int,
    public val height: Int,
    public val expiresAtMillis: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is SdkFixAskThumbnail && other.url == url && other.width == width && other.height == height && other.expiresAtMillis == expiresAtMillis

    override fun hashCode(): Int = url.hashCode()

    /** Never the link. */
    override fun toString(): String = "SdkFixAskThumbnail(${width}x$height)"
}

/** The person's answer to "Is this fixed for you?", as `POST /v1/sdk/fix-asks/{id}/answer` takes it. */
@PintivInternalApi
public enum class FixAnswer(public val wire: String) {
    FIXED("fixed"),
    STILL_HAPPENING("still_happening"),
    NOT_NOW("not_now"),
    ;

    internal companion object {
        fun fromWire(s: String?): FixAnswer? = entries.firstOrNull { it.wire == s }
    }
}

/** What became of an answer: sent, saved on the device to send later (offline), or dropped for good. */
@PintivInternalApi
public enum class FixAnswerResult { SENT, SAVED, DROPPED }

/**
 * One try at sending an answer: [SENT]; [OFFLINE] (no connection: it waits, and no try is counted); [RETRY] later (a
 * `5xx`, `408`, `429`, or a `401` for an identity token or session that may be renewed: one try counted); or [DROP]
 * (refused for good).
 */
internal enum class FixSendOutcome { SENT, OFFLINE, RETRY, DROP }

/** Reads the config's `fixAsk` (tolerant: anything that doesn't fit the spec is no ask, never a failed config). */
internal object FixAskParser {
    const val MAX_COMMENT: Int = 140
    const val MAX_VERSION: Int = 64

    fun fromConfig(config: JSONObject): SdkFixAsk? = try {
        config.optJSONObject("fixAsk")?.let { parse(it) }
    } catch (_: Throwable) {
        null
    }

    fun parse(o: JSONObject): SdkFixAsk? {
        val id = o.opt("id") as? String ?: return null
        val reportId = o.opt("reportId") as? String ?: return null
        if (!PinsParser.isUuid(id) || !PinsParser.isUuid(reportId)) return null
        val comment = o.opt("comment") as? String ?: return null
        val version = (o.opt("shippedInVersion") as? String)?.takeIf { it.length <= MAX_VERSION } ?: return null
        val askNumber = (o.opt("askNumber") as? Number)?.toInt()?.takeIf { it in 1..2 } ?: return null
        val rules = o.optJSONObject("rules") ?: return null
        // The spec's constants; a value it doesn't list is read the safe way (pin mode skipped, at least 5 s).
        val minSeconds = (rules.opt("minSessionSeconds") as? Number)?.toInt()?.coerceIn(MIN_SESSION_SECONDS, MAX_SESSION_SECONDS)
            ?: MIN_SESSION_SECONDS
        return SdkFixAsk(
            id = id.lowercase(java.util.Locale.ROOT),
            reportId = reportId.lowercase(java.util.Locale.ROOT),
            comment = ApiClient.clip(comment, MAX_COMMENT),
            shippedInVersion = version,
            askNumber = askNumber,
            skipInPinMode = true,
            minSessionSeconds = minSeconds,
            reportedAt = field(o, "reportedAt") { date(it) },
            reportedVersion = field(o, "reportedVersion") { line(it, MAX_VERSION) },
            screenName = field(o, "screenName") { line(it, MAX_SCREEN_NAME) },
            thumbnail = field(o, "thumbnail") { thumbnail(it, id.lowercase(java.util.Locale.ROOT)) },
        )
    }

    /** The screen name's limit (the spec's `screenName`: at most 200 characters). */
    const val MAX_SCREEN_NAME: Int = 200

    /** A thumbnail's side, at most (the spec's: the long side at most 160 pixels). */
    const val MAX_THUMBNAIL_SIDE: Int = 160

    private const val MAX_URL: Int = 2048

    /** [key] as sent: absent when left out or not readable by [read]; null when sent as null; else its value. */
    private fun <T : Any> field(o: JSONObject, key: String, read: (Any) -> T?): SdkFixAskField<T> {
        if (!o.has(key)) return SdkFixAskField.absent()
        val v = o.opt(key)
        if (v == null || v == JSONObject.NULL) return SdkFixAskField.none()
        val value = try {
            read(v)
        } catch (_: Throwable) {
            null
        }
        return if (value != null) SdkFixAskField.of(value) else SdkFixAskField.absent()
    }

    /** A line of text: control characters as spaces, trimmed, 1 to [max] characters; else null (malformed). */
    internal fun line(v: Any, max: Int): String? {
        val s = v as? String ?: return null
        val t = s.replace(Regex("[\\u0000-\\u001f\\u007f]+"), " ").trim()
        return t.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= max }
    }

    /** An ISO 8601 date-time with its zone (`2026-12-14T09:12:00.000Z`) as epoch milliseconds; else null. */
    internal fun date(v: Any): Long? {
        val s = v as? String ?: return null
        if (s.length < 20 || s.length > 40) return null
        val m = ISO.matchEntire(s) ?: return null
        return try {
            val f = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("UTC")
            f.isLenient = false
            val base = f.parse(m.groupValues[1])?.time ?: return null
            val frac = m.groupValues[2].takeIf { it.isNotEmpty() }?.padEnd(3, '0')?.take(3)?.toLong() ?: 0L
            val zone = m.groupValues[3]
            val offset = if (zone == "Z" || zone == "z") {
                0L
            } else {
                val sign = if (zone[0] == '-') -1 else 1
                val h = zone.substring(1, 3).toInt()
                val min = zone.substring(4, 6).toInt()
                if (h > 23 || min > 59) return null
                sign * (h * 60L + min) * 60_000L
            }
            base + frac - offset
        } catch (_: Throwable) {
            null
        }
    }

    private val ISO = Regex("^(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d{1,9}))?(Z|z|[+-]\\d{2}:\\d{2})$")

    /**
     * The thumbnail as sent: an http(s) link to this ask's own thumbnail route (no user info), each side an integer 1 to
     * [MAX_THUMBNAIL_SIDE], and its expiry; else null (malformed). The link's host is checked where it loads (the API's
     * own only).
     */
    internal fun thumbnail(v: Any, askId: String): SdkFixAskThumbnail? {
        val t = v as? JSONObject ?: return null
        val url = t.opt("url") as? String ?: return null
        val width = side(t.opt("width")) ?: return null
        val height = side(t.opt("height")) ?: return null
        val expires = date(t.opt("expiresAt") ?: return null) ?: return null
        if (url.length > MAX_URL || !isOwnThumbnailLink(url, askId)) return null
        return SdkFixAskThumbnail(url, width, height, expires)
    }

    /** Whether [url] is an http(s) link, with no user info, to `…/v1/sdk/fix-asks/{askId}/thumbnail`. */
    internal fun isOwnThumbnailLink(url: String, askId: String): Boolean = try {
        val u = java.net.URI(url)
        val scheme = u.scheme?.lowercase(java.util.Locale.ROOT)
        (scheme == "https" || scheme == "http") && u.rawUserInfo == null && u.host != null && u.rawFragment == null &&
            u.rawPath == "/v1/sdk/fix-asks/${askId.lowercase(java.util.Locale.ROOT)}/thumbnail"
    } catch (_: Throwable) {
        false
    }

    private fun side(v: Any?): Int? {
        val n = v as? Number ?: return null
        // An integer only (any number type the JSON reader made: 74.5 is no side).
        val d = n.toDouble()
        if (d.isNaN() || d != Math.floor(d)) return null
        return if (d >= 1 && d <= MAX_THUMBNAIL_SIDE) d.toInt() else null
    }

    /** The spec's `rules.minSessionSeconds` (5): never less. */
    const val MIN_SESSION_SECONDS: Int = 5
    private const val MAX_SESSION_SECONDS: Int = 600
}

/** The fix-ask routes' requests, exactly as the API's contract has them. Pure: no I/O. */
internal object FixAskRequests {
    /** `text`: 1 to 1,000 characters, with `still_happening` only. */
    const val MAX_TEXT: Int = 1000

    /** The answer's image: the API takes at most 5 MB; the SDK sends its masked JPEG, far smaller. */
    const val MAX_IMAGE_BYTES: Int = 2_097_152

    /** [text] as sent: trimmed, at most [MAX_TEXT] characters, null when empty (or not a still-happening answer). */
    fun text(answer: FixAnswer, text: String?): String? {
        if (answer != FixAnswer.STILL_HAPPENING) return null
        val t = text?.trim()?.replace("\u0000", "") ?: return null
        return ApiClient.clip(t, MAX_TEXT).takeIf { it.isNotBlank() }
    }

    /** [jpeg] as sent: a JPEG of at most [MAX_IMAGE_BYTES], with `still_happening` only; else none. */
    fun image(answer: FixAnswer, jpeg: ByteArray?): ByteArray? =
        jpeg?.takeIf { answer == FixAnswer.STILL_HAPPENING && it.size in 4..MAX_IMAGE_BYTES && BuildReviewRequests.isJpeg(it) }

    fun shownUrl(baseUrl: String, askId: String): String? = askUrl(baseUrl, askId, "shown")

    fun answerUrl(baseUrl: String, askId: String): String? = askUrl(baseUrl, askId, "answer")

    private fun askUrl(baseUrl: String, askId: String, route: String): String? {
        if (!PinsParser.isUuid(askId)) return null
        return "$baseUrl/v1/sdk/fix-asks/${askId.lowercase(java.util.Locale.ROOT)}/$route"
    }

    /** The JSON answer: `{"answer": …, "text"?: …}`. */
    fun json(answer: FixAnswer, text: String?): ByteArray {
        val o = JSONObject().put("answer", answer.wire)
        text(answer, text)?.let { o.put("text", it) }
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    /** The multipart answer (still happening with the masked screen): `answer`, optional `text`, one `image`. */
    fun multipart(text: String?, jpeg: ByteArray, boundary: String): ByteArray {
        val out = ByteArrayOutputStream(jpeg.size + 1024)
        fun line(s: String) = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"answer\"")
        line("Content-Type: text/plain; charset=utf-8")
        line("")
        line(FixAnswer.STILL_HAPPENING.wire)
        text(FixAnswer.STILL_HAPPENING, text)?.let { t ->
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"text\"")
            line("Content-Type: text/plain; charset=utf-8")
            line("")
            line(t)
        }
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"image\"; filename=\"screen.jpg\"")
        line("Content-Type: image/jpeg")
        line("")
        out.write(jpeg)
        line("")
        line("--$boundary--")
        return out.toByteArray()
    }

    /**
     * Whether an answer that failed with [status] (and error [code]) may be sent again later: a `408`, `429` or `5xx`,
     * and a `401` for an identity token or session (the host may renew the token; a dropped session may sign in again),
     * as saved reports treat them.
     */
    fun retries(status: Int, code: String? = null): Boolean =
        status == 408 || status == 429 || status >= 500 || (status == 401 && (code == "invalid_identity_token" || code == "invalid_session"))
}

/**
 * How an answer goes (pure of Android, for the JVM tests): [send] tries it once; one that may wait (no connection, a
 * `5xx`, `408` or `429`) is saved in [outbox] and sent later by [flush], oldest first, as the reports' outbox does.
 * Worker thread only (FixAskExecutor in the app: one at a time).
 */
internal class FixAnswerQueue(
    private val outbox: () -> FixAnswerOutbox?,
    private val send: (askId: String, answer: FixAnswer, text: String?, jpeg: ByteArray?) -> FixSendOutcome,
) {
    /** The answer now: sent, saved to send later, or dropped (refused for good, or it couldn't be saved). */
    fun answer(scope: String, askId: String, answer: FixAnswer, text: String?, jpeg: ByteArray?): FixAnswerResult = try {
        when (send(askId, answer, text, jpeg)) {
            FixSendOutcome.SENT -> FixAnswerResult.SENT
            FixSendOutcome.DROP -> FixAnswerResult.DROPPED
            FixSendOutcome.OFFLINE, FixSendOutcome.RETRY ->
                if (outbox()?.save(scope, askId, answer, text, jpeg) == true) FixAnswerResult.SAVED else FixAnswerResult.DROPPED
        }
    } catch (t: Throwable) {
        // The send and the outbox catch their own network and storage failures: this one is pintiv's own.
        NetFailSafe.report(t)
        FixAnswerResult.DROPPED
    }

    /**
     * Sends [scope]'s waiting answers, oldest first: each sent or refused is deleted; the first that must wait again
     * counts a try and stops the flush (the rest wait with it). Stops too when [current] turns false (another key,
     * host or a reset). Returns how many were sent.
     */
    fun flush(scope: String, current: () -> Boolean = { true }): Int {
        var sent = 0
        try {
            val o = outbox() ?: return 0
            for (item in o.items(scope).take(FixAnswerOutbox.MAX_ITEMS)) {
                if (!current()) return sent
                val image = if (item.imageBytes > 0) o.image(item) else null
                when (send(item.askId, item.answer, item.text, image)) {
                    FixSendOutcome.SENT -> {
                        o.delete(item.id)
                        sent++
                    }
                    FixSendOutcome.DROP -> o.delete(item.id)
                    // No connection: it waits, with no try counted (its 7 days still bound it).
                    FixSendOutcome.OFFLINE -> return sent
                    FixSendOutcome.RETRY -> {
                        o.tried(scope, item)
                        return sent
                    }
                }
            }
        } catch (t: Throwable) {
            // The sends and the outbox catch their own network and storage failures: this one is pintiv's own.
            NetFailSafe.report(t)
        }
        return sent
    }
}
