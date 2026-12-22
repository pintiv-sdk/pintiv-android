package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode

// App Review (code name `review-build` / `buildReview`): tester builds save each screen once per build,
// masked on the device, and which tap led to the next screen. The same contract as the iOS SDK's
// (the API's `SdkReviewBuild`, `postSdkReviewBuildScreen`, `postSdkReviewBuildTaps`).

/**
 * The config's `reviewBuild` (`SdkReviewBuild`): whether this build saves its screens ([capture]) and the server's caps.
 * Anything absent or not valid reads as [OFF].
 */
@PintivInternalApi
public class BuildReviewConfig(
    /** True only when the server said `capture: true` (a real JSON boolean) for this build. */
    public val capture: Boolean,
    /** The longest edge of a saved image, in pixels: 64 to 1,600 (1,600 when absent). */
    public val maxImageEdge: Int,
    /** The screens one build saves at most: 1 to 400 (400 when absent). */
    public val maxScreensPerBuild: Int,
    /** The screens the team asked this build's testers to open (screen keys), at most 100; empty unless [capture]. */
    public val openRequests: List<String>,
) {
    public companion object {
        /** The server's caps (`maxImageEdge`, `maxScreensPerBuild`, open requests served). */
        public const val MAX_IMAGE_EDGE: Int = 1_600
        public const val MAX_SCREENS_PER_BUILD: Int = 400
        public const val MAX_OPEN_REQUESTS: Int = 100

        @JvmField
        public val OFF: BuildReviewConfig = BuildReviewConfig(false, MAX_IMAGE_EDGE, MAX_SCREENS_PER_BUILD, emptyList())

        /** Reads `reviewBuild` from the config's JSON [o]; [OFF] when it's absent or not valid. Never throws. */
        internal fun fromConfig(o: JSONObject): BuildReviewConfig = try {
            val r = o.optJSONObject("reviewBuild")
            if (r == null || r.opt("capture") != true) {
                OFF
            } else {
                val edge = (r.opt("maxImageEdge") as? Number)?.toInt() ?: MAX_IMAGE_EDGE
                val screens = (r.opt("maxScreensPerBuild") as? Number)?.toInt() ?: MAX_SCREENS_PER_BUILD
                val asks = LinkedHashSet<String>()
                val list = r.optJSONArray("openRequests") ?: JSONArray()
                for (i in 0 until list.length()) {
                    if (asks.size >= MAX_OPEN_REQUESTS) break
                    val key = list.opt(i) as? String ?: continue
                    if (BuildReviewKey.isValid(key)) asks.add(key)
                }
                BuildReviewConfig(true, edge.coerceIn(64, MAX_IMAGE_EDGE), screens.coerceIn(1, MAX_SCREENS_PER_BUILD), asks.toList())
            }
        } catch (_: Throwable) {
            OFF
        }
    }
}

/** The host app's version (`versionName`) and build number (`versionCode`), as the API names a build. */
@PintivInternalApi
public class AppBuild internal constructor(public val version: String, public val buildNumber: String) {
    override fun equals(other: Any?): Boolean = other is AppBuild && other.version == version && other.buildNumber == buildNumber

    override fun hashCode(): Int = version.hashCode() * 31 + buildNumber.hashCode()

    override fun toString(): String = "AppBuild($version, $buildNumber)"

    public companion object {
        /** The spec's `X-Pintiv-App-Version` and `X-Pintiv-App-Build` (and `ReviewBuildRef`'s `version`, `buildNumber`). */
        private val TEXT = Regex("^[0-9A-Za-z][0-9A-Za-z._+() -]{0,63}$")

        @JvmStatic
        public fun isValid(s: String?): Boolean = s != null && TEXT.matches(s)

        /** Both values when each fits the spec's format, else null (no header is sent, and nothing is saved). */
        @JvmStatic
        public fun of(version: String?, buildNumber: String?): AppBuild? =
            if (isValid(version) && isValid(buildNumber)) AppBuild(version.orEmpty(), buildNumber.orEmpty()) else null
    }
}

/** A screen's key (`ReviewBuildScreenKey`): 1 to 200 characters, no control character. Never text read from the screen. */
@PintivInternalApi
public object BuildReviewKey {
    public const val MAX_LENGTH: Int = 200

    @JvmStatic
    public fun isValid(key: String?): Boolean =
        key != null && key.length in 1..MAX_LENGTH && key.none { it.code < 0x20 || it.code == 0x7f }

    /** [raw] without its control characters, cut to 200 characters (never in the middle of a surrogate pair); null when nothing is left. */
    @JvmStatic
    public fun clean(raw: String?): String? {
        if (raw == null) return null
        val kept = raw.filter { it.code >= 0x20 && it.code != 0x7f }
        var cut = if (kept.length > MAX_LENGTH) kept.substring(0, MAX_LENGTH) else kept
        if (cut.isNotEmpty() && Character.isHighSurrogate(cut[cut.length - 1])) cut = cut.substring(0, cut.length - 1)
        return cut.takeIf { it.isNotEmpty() }
    }
}

/** A build, as the capture routes name it (`ReviewBuildRef`): Android, its version, build number and channel. */
@PintivInternalApi
public class BuildReviewRef internal constructor(
    public val version: String,
    public val buildNumber: String,
    /** `debug` or `internal`: a tester build's [SdkBuild.wireName]. */
    public val channel: String,
) {
    public val platform: String get() = ApiClient.PLATFORM

    internal fun json(): JSONObject = JSONObject()
        .put("buildNumber", buildNumber)
        .put("channel", channel)
        .put("platform", platform)
        .put("version", version)

    override fun equals(other: Any?): Boolean =
        other is BuildReviewRef && other.version == version && other.buildNumber == buildNumber && other.channel == channel

    override fun hashCode(): Int = (version.hashCode() * 31 + buildNumber.hashCode()) * 31 + channel.hashCode()

    override fun toString(): String = "BuildReviewRef($channel)"

    public companion object {
        /** The ref of a tester [build] with a valid [app] build; null for a store build or without one. */
        @JvmStatic
        public fun of(build: SdkBuild, app: AppBuild?): BuildReviewRef? =
            if (!build.isTester || app == null) null else BuildReviewRef(app.version, app.buildNumber, build.wireName)

        internal fun fromJson(o: JSONObject?): BuildReviewRef? {
            if (o == null) return null
            val version = o.optString("version", "")
            val number = o.optString("buildNumber", "")
            val channel = o.optString("channel", "")
            if (!AppBuild.isValid(version) || !AppBuild.isValid(number)) return null
            if (channel != SdkBuild.DEBUG.wireName && channel != SdkBuild.INTERNAL.wireName) return null
            return BuildReviewRef(version, number, channel)
        }
    }
}

/** The area tapped (`ReviewBuildArea`): fractions of the screen from its top left, each 0 to 1. */
@PintivInternalApi
public class BuildReviewArea internal constructor(
    public val x: Double,
    public val y: Double,
    public val width: Double,
    public val height: Double,
) {
    /** Whether the spec takes it: finite, in 0 to 1, a width and height above 0, and inside the screen. */
    public val isValid: Boolean
        get() = listOf(x, y, width, height).all { it.isFinite() && it in 0.0..1.0 } && width > 0 && height > 0 &&
            x + width <= 1.0 && y + height <= 1.0

    internal fun json(): JSONObject = JSONObject()
        .put("height", BigDecimal(height).setScale(4, RoundingMode.DOWN))
        .put("width", BigDecimal(width).setScale(4, RoundingMode.DOWN))
        .put("x", BigDecimal(x).setScale(4, RoundingMode.DOWN))
        .put("y", BigDecimal(y).setScale(4, RoundingMode.DOWN))

    override fun equals(other: Any?): Boolean =
        other is BuildReviewArea && other.x == x && other.y == y && other.width == width && other.height == height

    override fun hashCode(): Int = java.util.Objects.hash(x, y, width, height)

    override fun toString(): String = "BuildReviewArea($x, $y, $width, $height)"

    public companion object {
        /** The smallest side kept, as a fraction of the screen (a 1-pixel tap target still shows). */
        public const val MIN_SIDE: Double = 0.01

        /**
         * The rectangle [left], [top], [right], [bottom] (pixels) as fractions of a screen [boundsWidth] by
         * [boundsHeight]: cut to the screen, each side at least [MIN_SIDE], kept inside, rounded down to 4 decimals.
         * Null when the screen has no size or the rectangle misses it.
         */
        @JvmStatic
        public fun fractions(left: Float, top: Float, right: Float, bottom: Float, boundsWidth: Int, boundsHeight: Int): BuildReviewArea? {
            if (boundsWidth <= 0 || boundsHeight <= 0) return null
            if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return null
            val l = left.coerceIn(0f, boundsWidth.toFloat())
            val t = top.coerceIn(0f, boundsHeight.toFloat())
            val r = right.coerceIn(0f, boundsWidth.toFloat())
            val b = bottom.coerceIn(0f, boundsHeight.toFloat())
            if (r < l || b < t) return null
            // A rectangle wholly off the screen (cut to nothing on both axes at an edge) is no tap.
            if (right < 0f || bottom < 0f || left > boundsWidth || top > boundsHeight) return null
            val w = ((r - l).toDouble() / boundsWidth).coerceIn(MIN_SIDE, 1.0)
            val h = ((b - t).toDouble() / boundsHeight).coerceIn(MIN_SIDE, 1.0)
            val x = (l.toDouble() / boundsWidth).coerceIn(0.0, 1.0 - w)
            val y = (t.toDouble() / boundsHeight).coerceIn(0.0, 1.0 - h)
            val area = BuildReviewArea(down4(x), down4(y), down4(w), down4(h))
            return area.takeIf { it.isValid }
        }

        private fun down4(v: Double): Double = BigDecimal(v).setScale(4, RoundingMode.DOWN).toDouble()
    }
}

/** A tap that led from one screen to [toScreenKey], in [area] of the screen it was on. */
@PintivInternalApi
public class BuildReviewTap(public val toScreenKey: String, public val area: BuildReviewArea) {
    internal fun json(): JSONObject = JSONObject().put("area", area.json()).put("toScreenKey", toScreenKey)
}

/** What a capture route answered, or why it failed. Never carries a screen key or an image. */
@PintivInternalApi
public sealed class BuildReviewResult {
    /** `POST …/screens`: `stored` (the image was saved), `exists` (the build has it) or `image_needed` (send it). */
    public class Screen(public val status: ScreenStatus) : BuildReviewResult()

    /** `POST …/taps`: how many were recorded. */
    public class Recorded(public val count: Int) : BuildReviewResult()

    /** A failure: [kind], the API's error [code] when it sent one, and `Retry-After` in seconds for a `429`. */
    public class Failed(
        public val kind: FailureKind,
        public val code: String? = null,
        public val retryAfterSeconds: Long? = null,
    ) : BuildReviewResult()

    public enum class ScreenStatus(public val wire: String) { STORED("stored"), EXISTS("exists"), IMAGE_NEEDED("image_needed") }

    public enum class FailureKind {
        /** No connection (or the network is off): kept for later. */
        OFFLINE,

        /** `401`: the key or identity token was refused. */
        UNAUTHORIZED,

        /** `403`: the app's setting, plan, archive or build check refused it (stop until the next config). */
        REFUSED,

        /** `409` `screen_not_saved`: taps from a screen the build hasn't stored. */
        SCREEN_NOT_SAVED,

        /** `413`: one of the server's limits (builds, screens, image size, taps per screen). */
        LIMIT,

        /** `429`, `408` or `5xx`: try again later. */
        RETRY_LATER,

        /** Anything else (a `400`, an answer not understood, a request that couldn't be made). */
        FAILED,
    }

    internal companion object {
        fun ofStatus(status: Int, body: ByteArray, retryAfter: String?): Failed {
            val code = ApiClient.errorCode(body)
            return when {
                status == 401 -> Failed(FailureKind.UNAUTHORIZED, code)
                status == 403 -> Failed(FailureKind.REFUSED, code)
                status == 409 && code == "screen_not_saved" -> Failed(FailureKind.SCREEN_NOT_SAVED, code)
                status == 413 -> Failed(FailureKind.LIMIT, code)
                status == 429 -> Failed(FailureKind.RETRY_LATER, code, retryAfter?.trim()?.toLongOrNull()?.takeIf { it >= 0 })
                status == 408 || status in 500..599 -> Failed(FailureKind.RETRY_LATER, code)
                else -> Failed(FailureKind.FAILED, code)
            }
        }

        fun parseScreen(body: ByteArray): BuildReviewResult = try {
            val s = JSONObject(String(body, Charsets.UTF_8)).optString("status")
            ScreenStatus.entries.firstOrNull { it.wire == s }?.let { Screen(it) } ?: Failed(FailureKind.FAILED)
        } catch (_: Throwable) {
            Failed(FailureKind.FAILED)
        }

        fun parseTaps(body: ByteArray): BuildReviewResult = try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val n = o.opt("recorded") as? Number
            if (n == null) Failed(FailureKind.FAILED) else Recorded(n.toInt().coerceIn(0, MAX_TAPS_PER_REQUEST))
        } catch (_: Throwable) {
            Failed(FailureKind.FAILED)
        }

        /** The taps one request carries at most (`ReviewBuildTaps.taps`). */
        const val MAX_TAPS_PER_REQUEST: Int = 20
    }
}

/** The capture routes' requests, exactly as the API's contract gives them. Pure. */
internal object BuildReviewRequests {
    /** The `meta` part's limit (`ReviewBuildScreenMeta`, 4 KB). */
    const val MAX_META_BYTES: Int = 4 * 1024

    /** The taps body's limit (16 KB). */
    const val MAX_TAPS_BYTES: Int = 16 * 1024

    /** The image's limit (the SDK upload cap, `SDK_UPLOAD_MAX_BYTES`'s default). */
    const val MAX_IMAGE_BYTES: Int = 5 * 1024 * 1024

    fun meta(ref: BuildReviewRef, screenKey: String): ByteArray =
        JSONObject().put("build", ref.json()).put("screenKey", screenKey).toString().toByteArray(Charsets.UTF_8)

    fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

    /** `POST /v1/sdk/review-build/screens`: the meta, and the masked JPEG when the server asked for it. Null when invalid. */
    fun screen(baseUrl: String, headers: Map<String, String>, ref: BuildReviewRef, screenKey: String, jpeg: ByteArray?, boundary: String): HttpRequest? {
        if (!BuildReviewKey.isValid(screenKey)) return null
        if (jpeg != null && (!isJpeg(jpeg) || jpeg.size > MAX_IMAGE_BYTES)) return null
        val meta = meta(ref, screenKey)
        if (meta.size > MAX_META_BYTES) return null
        val out = ByteArrayOutputStream(meta.size + (jpeg?.size ?: 0) + 512)
        fun line(s: String) = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"meta\"")
        line("Content-Type: application/json; charset=utf-8")
        line("")
        out.write(meta)
        line("")
        if (jpeg != null) {
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"image\"; filename=\"screen.jpg\"")
            line("Content-Type: image/jpeg")
            line("")
            out.write(jpeg)
            line("")
        }
        line("--$boundary--")
        return HttpRequest(
            "POST", "$baseUrl/v1/sdk/review-build/screens", headers, out.toByteArray(),
            "multipart/form-data; boundary=$boundary",
        )
    }

    /** `POST /v1/sdk/review-build/taps`: 1 to 20 taps from [fromScreenKey]. Null when invalid. */
    fun taps(baseUrl: String, headers: Map<String, String>, ref: BuildReviewRef, fromScreenKey: String, taps: List<BuildReviewTap>): HttpRequest? {
        if (!BuildReviewKey.isValid(fromScreenKey)) return null
        val kept = taps.filter { BuildReviewKey.isValid(it.toScreenKey) && it.area.isValid }
        if (kept.isEmpty() || kept.size > BuildReviewResult.MAX_TAPS_PER_REQUEST) return null
        val list = JSONArray()
        for (t in kept) list.put(t.json())
        val body = JSONObject().put("build", ref.json()).put("fromScreenKey", fromScreenKey).put("taps", list)
            .toString().toByteArray(Charsets.UTF_8)
        if (body.size > MAX_TAPS_BYTES) return null
        return HttpRequest("POST", "$baseUrl/v1/sdk/review-build/taps", headers, body, "application/json; charset=utf-8")
    }
}
