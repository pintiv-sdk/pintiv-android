package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.net.URI
import java.util.Locale

// Drawing marks (`meta.annotations`), similar feedback (`POST /v1/sdk/similar`) and My feedback
// (`GET /v1/sdk/me/feedback`, `POST .../seen`). Pure: no I/O.

/** A mark's kind on the wire (`AnnotationMark.kind`). "Hide" is never one: it's burned into the pixels. */
@PintivInternalApi
public enum class AnnotationKind(public val wireName: String) {
    ARROW("arrow"),
    BOX("box"),
    PEN("pen"),
    HIGHLIGHT("highlight"),
    ;

    /** Arrow and box are exactly two points. */
    public val isTwoPoint: Boolean get() = this == ARROW || this == BOX
}

/** A mark's color (`AnnotationMark.color`). */
@PintivInternalApi
public enum class AnnotationColor(public val wireName: String) {
    RED("red"),
    YELLOW("yellow"),
    BLUE("blue"),
    WHITE("white"),
}

/** One mark drawn on the screenshot: points 0 to 1 across and down it, as `[x, y]` pairs ([xs] and [ys]). */
@PintivInternalApi
public class AnnotationMark(
    public val kind: AnnotationKind,
    public val color: AnnotationColor,
    public val xs: DoubleArray,
    public val ys: DoubleArray,
) {
    public val size: Int get() = minOf(xs.size, ys.size)

    override fun equals(other: Any?): Boolean = other is AnnotationMark && other.kind == kind && other.color == color &&
        other.xs.contentEquals(xs) && other.ys.contentEquals(ys)

    override fun hashCode(): Int = (kind.hashCode() * 31 + color.hashCode()) * 31 + xs.contentHashCode() * 17 + ys.contentHashCode()

    override fun toString(): String = "AnnotationMark($kind, $color, $size points)"
}

/**
 * The marks as the spec takes them: at most [MAX_MARKS] marks and [MAX_POINTS] points in all; arrows and boxes exactly
 * two points (the first and the last), strokes at least two; every point clamped to 0..1 (non-finite ones dropped).
 * Strokes over the budget are thinned evenly, each keeping its ends.
 */
internal object Annotations {
    const val MAX_MARKS: Int = 64
    const val MAX_POINTS: Int = 2_000

    fun sendable(marks: List<AnnotationMark>): List<AnnotationMark> {
        val kept = ArrayList<AnnotationMark>()
        for (m in marks) {
            if (kept.size >= MAX_MARKS) break
            val xs = ArrayList<Double>()
            val ys = ArrayList<Double>()
            for (i in 0 until m.size) {
                val x = m.xs[i]
                val y = m.ys[i]
                if (!x.isFinite() || !y.isFinite()) continue
                xs.add(x.coerceIn(0.0, 1.0))
                ys.add(y.coerceIn(0.0, 1.0))
            }
            if (xs.size < 2) continue
            if (m.kind.isTwoPoint) {
                kept.add(AnnotationMark(m.kind, m.color, doubleArrayOf(xs.first(), xs.last()), doubleArrayOf(ys.first(), ys.last())))
            } else {
                val (tx, ty) = evenly(xs.toDoubleArray(), ys.toDoubleArray(), MAX_POINTS)
                kept.add(AnnotationMark(m.kind, m.color, tx, ty))
            }
        }
        val total = kept.sumOf { it.size }
        if (total <= MAX_POINTS) return kept
        // Over the budget: each stroke keeps 2 points and a share of what's left, in proportion to its own points.
        val spare = MAX_POINTS - kept.size * 2
        val extra = kept.filter { !it.kind.isTwoPoint }.sumOf { it.size - 2 }
        if (spare < 0 || extra <= 0) return kept
        return kept.map { m ->
            if (m.kind.isTwoPoint) {
                m
            } else {
                val share = 2 + ((m.size - 2).toLong() * spare / extra).toInt()
                if (share >= m.size) m else evenly(m.xs, m.ys, share).let { (x, y) -> AnnotationMark(m.kind, m.color, x, y) }
            }
        }
    }

    /** At most [count] (at least 2) points, evenly spaced, the first and the last kept. */
    fun evenly(xs: DoubleArray, ys: DoubleArray, count: Int): Pair<DoubleArray, DoubleArray> {
        val n = minOf(xs.size, ys.size)
        val c = maxOf(2, count)
        if (n <= c) return xs.copyOf(n) to ys.copyOf(n)
        val step = (n - 1).toDouble() / (c - 1)
        val ox = DoubleArray(c)
        val oy = DoubleArray(c)
        for (slot in 0 until c - 1) {
            val i = minOf(n - 1, Math.round(slot * step).toInt())
            ox[slot] = xs[i]
            oy[slot] = ys[i]
        }
        ox[c - 1] = xs[n - 1]
        oy[c - 1] = ys[n - 1]
        return ox to oy
    }

    /** `meta.annotations`, or null when nothing is left to send. */
    fun json(marks: List<AnnotationMark>): JSONArray? {
        val list = sendable(marks)
        if (list.isEmpty()) return null
        val a = JSONArray()
        for (m in list) {
            val points = JSONArray()
            for (i in 0 until m.size) points.put(JSONArray().put(round4(m.xs[i])).put(round4(m.ys[i])))
            a.put(JSONObject().put("kind", m.kind.wireName).put("color", m.color.wireName).put("points", points))
        }
        return a
    }

    private fun round4(v: Double): BigDecimal = ApiClient.round4(v)
}

/** Feedback like the draft being written (`SdkSimilarItem`). No author, no screenshot. */
@PintivInternalApi
public class SimilarItem internal constructor(
    public val id: String,
    /** The comment's first 140 characters. */
    public val preview: String,
    public val statusId: String?,
    public val upvotes: Int,
    public val upvoted: Boolean,
) {
    override fun toString(): String = "SimilarItem($id, $upvotes upvotes)"
}

/** One of the caller's own pieces of feedback (`SdkMyFeedbackItem`), with the optional fields a newer server sends. */
@PintivInternalApi
public class MyFeedbackItem internal constructor(
    public val id: String,
    public val preview: String,
    public val statusId: String?,
    /** The version the fix shipped in, or null. */
    public val shippedVersion: String?,
    public val teamReplies: Int,
    public val hasNewReply: Boolean,
    /** ISO 8601, as the server sent it ("" when missing). */
    public val createdAt: String,
    /** The person's own screenshot's thumbnail: only a link on the API's own server is kept. */
    public val thumbnailUrl: String? = null,
    /** Upvotes, or null from an older server. */
    public val upvoteCount: Int? = null,
    /** New team replies since last seen, or null from an older server. */
    public val newReplyCount: Int? = null,
    /** When it was marked fixed, ISO 8601, or null. */
    public val fixedAt: String? = null,
    /** When the caller archived it, ISO 8601: only on `?archived=true`'s items. */
    public val archivedAt: String? = null,
    /** Until when it stays on the caller's archived list, ISO 8601: only on `?archived=true`'s items. */
    public val listUntil: String? = null,
) {
    override fun toString(): String = "MyFeedbackItem($id, replies=$teamReplies, new=$hasNewReply)"
}

internal object FeedbackParser {
    const val MAX_SIMILAR: Int = 3
    const val MAX_MY_FEEDBACK: Int = 100
    const val MAX_SCREEN_CHARS: Int = 200
    const val MAX_SIMILAR_TEXT: Int = 5_000
    const val MAX_PREVIEW: Int = 140
    const val MAX_URL: Int = 2_048

    /** `SdkSimilarRequest`'s body; null when the screen or text is empty (nothing is sent then). */
    fun similarBody(screen: String?, text: String?): JSONObject? {
        val s = screen?.let { ApiClient.clip(it, MAX_SCREEN_CHARS) }?.takeIf { it.isNotEmpty() && it.indexOf('\u0000') < 0 } ?: return null
        val t = text?.let { ApiClient.clip(it, MAX_SIMILAR_TEXT) }?.takeIf { it.isNotBlank() } ?: return null
        return JSONObject().put("screen", s).put("text", t)
    }

    fun similar(body: ByteArray): List<SimilarItem>? = try {
        val a = JSONObject(String(body, Charsets.UTF_8)).optJSONArray("items")
        val out = ArrayList<SimilarItem>()
        if (a != null) {
            for (i in 0 until a.length()) {
                if (out.size >= MAX_SIMILAR) break
                val o = a.optJSONObject(i) ?: continue
                val id = (o.opt("id") as? String)?.takeIf { PinsParser.isUuid(it) } ?: continue
                val preview = (o.opt("preview") as? String)?.let { ApiClient.clip(it, MAX_PREVIEW) } ?: continue
                out.add(SimilarItem(id, preview, statusId(o.opt("statusId")), count(o.opt("upvotes")), o.opt("upvoted") == true))
            }
        }
        out
    } catch (_: Throwable) {
        null
    }

    /** Reads `SdkMyFeedbackList`; [apiBase] decides which thumbnail links are kept (the API's own server only). */
    fun myFeedback(body: ByteArray, apiBase: String?): List<MyFeedbackItem>? = try {
        val a = JSONObject(String(body, Charsets.UTF_8)).optJSONArray("items")
        val out = ArrayList<MyFeedbackItem>()
        if (a != null) {
            for (i in 0 until a.length()) {
                if (out.size >= MAX_MY_FEEDBACK) break
                val o = a.optJSONObject(i) ?: continue
                val id = (o.opt("id") as? String)?.takeIf { PinsParser.isUuid(it) } ?: continue
                val preview = (o.opt("preview") as? String)?.let { ApiClient.clip(it, MAX_PREVIEW) } ?: ""
                out.add(
                    MyFeedbackItem(
                        id = id,
                        preview = preview,
                        statusId = statusId(o.opt("statusId")),
                        shippedVersion = (o.opt("shippedVersion") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { ApiClient.clip(it, 64) },
                        teamReplies = count(o.opt("teamReplies")),
                        hasNewReply = o.opt("hasNewReply") == true,
                        createdAt = (o.opt("createdAt") as? String)?.let { ApiClient.clip(it, 64) } ?: "",
                        thumbnailUrl = (o.opt("thumbnailUrl") as? String)?.takeIf { isApiUrl(it, apiBase) },
                        upvoteCount = optCount(o.opt("upvoteCount")),
                        newReplyCount = optCount(o.opt("newReplyCount")),
                        fixedAt = (o.opt("fixedAt") as? String)?.let { ApiClient.clip(it, 64) },
                        archivedAt = (o.opt("archivedAt") as? String)?.let { ApiClient.clip(it, 64) },
                        listUntil = (o.opt("listUntil") as? String)?.let { ApiClient.clip(it, 64) },
                    ),
                )
            }
        }
        out
    } catch (_: Throwable) {
        null
    }

    /** Whether [url] is an `https` link (or the debug server's own `http`) on the same server as [apiBase]. */
    fun isApiUrl(url: String, apiBase: String?): Boolean {
        if (apiBase == null || url.length > MAX_URL) return false
        return try {
            val u = URI(url)
            val b = URI(apiBase)
            val scheme = u.scheme?.lowercase(Locale.ROOT)
            scheme != null && scheme == b.scheme?.lowercase(Locale.ROOT) && u.userInfo == null &&
                u.host != null && u.host.equals(b.host, ignoreCase = true) && port(u) == port(b)
        } catch (_: Throwable) {
            false
        }
    }

    private fun port(u: URI): Int = if (u.port != -1) u.port else if (u.scheme.equals("https", true)) 443 else 80

    private fun statusId(v: Any?): String? = (v as? String)?.takeIf { PinsParser.isUuid(it) }

    private fun count(v: Any?): Int = optCount(v) ?: 0

    private fun optCount(v: Any?): Int? {
        val d = (v as? Number)?.toDouble() ?: return null
        if (!d.isFinite() || d != Math.floor(d) || d < 0) return null
        return if (d > Int.MAX_VALUE) Int.MAX_VALUE else d.toInt()
    }
}
