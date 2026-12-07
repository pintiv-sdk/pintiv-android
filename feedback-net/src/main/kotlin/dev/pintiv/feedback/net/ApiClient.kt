package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLEncoder
import java.util.UUID

/** The app and device facts a submission's `meta` lists. Read once, off the main thread. */
internal class DeviceInfo(
    val appVersion: String,
    val build: String,
    val osVersion: String,
    val deviceModel: String,
    val locale: String,
)

/** What every request carries. */
internal class Credentials(
    val projectKey: String,
    val installId: String,
    /** The host app's identity token (`Authorization: Bearer`), on submissions only. */
    val identityToken: String? = null,
    /** The end-user session (`X-Pintiv-Session`). */
    val sessionToken: String? = null,
)

/**
 * Builds the API's requests, exactly as the API's OpenAPI contract specifies them, and reads its answers. Pure: no I/O.
 */
internal class ApiClient(private val baseUrl: String) {

    /**
     * `GET /v1/sdk/config`, with the install status headers the spec defines for the native SDKs (`getSdkConfig`'s
     * `X-Pintiv-Platform`, `X-Pintiv-Sdk-Version` and `X-Pintiv-App-Id`), on this request only. [appId] is the host app's
     * application ID, left out when it doesn't fit the spec's format. Nothing about the device or the user.
     */
    fun config(c: Credentials, appId: String? = null): HttpRequest {
        val headers = common(c).toMutableMap()
        headers["Accept"] = JSON
        headers[HEADER_PLATFORM] = PLATFORM
        headers[HEADER_SDK_VERSION] = SDK_VERSION
        validAppId(appId)?.let { headers[HEADER_APP_ID] = it }
        return HttpRequest("GET", "$baseUrl/v1/sdk/config", headers)
    }

    fun submission(c: Credentials, idempotencyKey: String, content: DraftContent, device: DeviceInfo, boundary: String = newBoundary()): HttpRequest {
        val headers = common(c).toMutableMap()
        headers["Idempotency-Key"] = idempotencyKey
        headers["Accept"] = JSON
        c.identityToken?.let { headers["Authorization"] = "Bearer $it" }
        c.sessionToken?.let { headers["X-Pintiv-Session"] = it }
        val meta = meta(content, device).toString().toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        fun line(s: String) = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"meta\"")
        line("Content-Type: application/json; charset=utf-8")
        line("")
        out.write(meta)
        line("")
        content.screenshot?.let { shot ->
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"screenshot\"; filename=\"screenshot.jpg\"")
            line("Content-Type: image/jpeg")
            line("")
            out.write(shot.jpeg)
            line("")
        }
        line("--$boundary--")
        return HttpRequest("POST", "$baseUrl/v1/submissions", headers, out.toByteArray(), "multipart/form-data; boundary=$boundary")
    }

    fun emailStart(c: Credentials, email: String): HttpRequest =
        jsonPost(c, "/v1/auth/email/start", JSONObject().put("email", email))

    fun emailVerify(c: Credentials, email: String, code: String): HttpRequest =
        jsonPost(c, "/v1/auth/email/verify", JSONObject().put("email", email).put("code", code))

    fun exchange(c: Credentials, code: String, codeVerifier: String): HttpRequest =
        jsonPost(c, "/v1/auth/exchange", JSONObject().put("code", code).put("codeVerifier", codeVerifier))

    fun getSession(c: Credentials, sessionToken: String): HttpRequest =
        HttpRequest("GET", "$baseUrl/v1/auth/session", common(c) + mapOf("Accept" to JSON, "X-Pintiv-Session" to sessionToken))

    fun deleteSession(c: Credentials, sessionToken: String): HttpRequest =
        HttpRequest("DELETE", "$baseUrl/v1/auth/session", common(c) + mapOf("Accept" to JSON, "X-Pintiv-Session" to sessionToken))

    /** The URL the in-app browser opens (it sends no custom headers, so the key and install ID are query parameters). */
    fun googleStartUrl(c: Credentials, codeChallenge: String): String =
        "$baseUrl/v1/auth/google/start?projectKey=${enc(c.projectKey)}&installId=${enc(c.installId)}" +
            "&codeChallenge=${enc(codeChallenge)}&codeChallengeMethod=S256"

    private fun jsonPost(c: Credentials, path: String, body: JSONObject): HttpRequest = HttpRequest(
        "POST", "$baseUrl$path", common(c) + ("Accept" to JSON), body.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8",
    )

    private fun common(c: Credentials): Map<String, String> = mapOf(
        "X-Project-Key" to c.projectKey,
        "X-Install-Id" to c.installId,
        // On every request (the server reads it as the platform and version when the config's own headers are
        // missing). This replaces the platform's default User-Agent, which names the device.
        "User-Agent" to "pintiv-android/$SDK_VERSION",
    )

    companion object {
        const val JSON: String = "application/json"

        /**
         * The SDK's version, sent as `meta.sdkVersion`, in the User-Agent and as the config's `X-Pintiv-Sdk-Version`.
         * Matches `pintiv.version` in gradle.properties: the version every module is published at.
         */
        const val SDK_VERSION: String = "0.2.0"

        /** This SDK, as `meta.platform` and the config's `X-Pintiv-Platform` name it. */
        const val PLATFORM: String = "android"

        const val HEADER_PLATFORM: String = "X-Pintiv-Platform"
        const val HEADER_SDK_VERSION: String = "X-Pintiv-Sdk-Version"
        const val HEADER_APP_ID: String = "X-Pintiv-App-Id"

        /** The spec's `X-Pintiv-App-Id` format (`SdkAppId`). */
        private val APP_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,254}$")

        /**
         * A provider that calls [read] the first time it's asked (on the caller's thread: the executor, for the app ID)
         * and keeps the answer; null when [read] throws. Building it reads nothing.
         */
        fun readOnce(read: () -> String?): () -> String? {
            val cached = lazy {
                try {
                    read()
                } catch (_: Throwable) {
                    null
                }
            }
            return { cached.value }
        }

        /** [id] when it fits the spec's `X-Pintiv-App-Id` format, else null (the header is then left out). */
        fun validAppId(id: String?): String? = id?.takeIf { APP_ID.matches(it) }

        fun newBoundary(): String = "pintiv-" + UUID.randomUUID().toString().replace("-", "")

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        /** The `meta` part, as `SubmissionMeta`: every value clipped or dropped to fit the spec's limits. */
        fun meta(content: DraftContent, device: DeviceInfo): JSONObject {
            val meta = JSONObject()
            meta.put("comment", content.comment)
            meta.put("type", content.type?.wireName ?: JSONObject.NULL)
            meta.put("screenId", content.screenId?.takeIf { it.isNotEmpty() }?.let { clip(it, 200) } ?: JSONObject.NULL)
            meta.put("appVersion", clip(device.appVersion.ifEmpty { "unknown" }, 64))
            meta.put("build", clip(device.build.ifEmpty { "0" }, 64))
            meta.put("platform", PLATFORM)
            meta.put("osVersion", clip(device.osVersion.ifEmpty { "unknown" }, 64))
            meta.put("deviceModel", clip(device.deviceModel.ifEmpty { "unknown" }, 128))
            meta.put("sdkVersion", SDK_VERSION)
            meta.put("locale", device.locale.takeIf { LOCALE.matches(it) && it.length in 2..35 } ?: "und")
            content.contactEmail?.trim()?.takeIf { isPlausibleEmail(it) }?.let { meta.put("contactEmail", it) }
            // The person's choice about update emails, when they made one (signing in for updates is a yes).
            content.wantsUpdates?.let { meta.put("updates", it) }
            // The app's context (Pintiv.setContext), as it was when the draft was made.
            contextJson(content.context)?.let { meta.put("context", it) }
            val shot = content.screenshot
            if (shot != null) {
                val x = content.pinX
                val y = content.pinY
                if (x != null && y != null && x.isFinite() && y.isFinite()) {
                    meta.put(
                        "annotation",
                        JSONObject().put("type", "pin").put("x", round4(x)).put("y", round4(y)),
                    )
                }
                meta.put(
                    "capture",
                    JSONObject()
                        .put("width", shot.width)
                        .put("height", shot.height)
                        .put("orientation", if (shot.landscape) "landscape" else "portrait")
                        .put("scale", shot.scale.takeIf { it.isFinite() && it > 0 && it <= 10 } ?: 1.0)
                        .put(
                            "safeArea",
                            JSONObject()
                                .put("top", shot.safeAreaTop.coerceIn(0.0, 10_000.0).finiteOr(0.0))
                                .put("bottom", shot.safeAreaBottom.coerceIn(0.0, 10_000.0).finiteOr(0.0)),
                        )
                        .put("keyboardVisible", shot.keyboardVisible),
                )
            }
            return meta
        }

        /** The spec's `signIn.callbackScheme` pattern. */
        private val CALLBACK_SCHEME = Regex("^[a-z][a-z0-9+.-]{1,62}$")

        /**
         * `meta.context` as the spec keeps it: the first 20 entries whose key is 1 to 100 code points and whose value is
         * at most 100, with no NUL in either. Null when nothing is left.
         */
        fun contextJson(values: Map<String, String>): JSONObject? {
            val o = JSONObject()
            var n = 0
            for ((k, v) in values) {
                if (n >= MAX_CONTEXT_ENTRIES) break
                if (codePoints(k) !in 1..MAX_CONTEXT_CHARS || codePoints(v) > MAX_CONTEXT_CHARS) continue
                if (k.indexOf('\u0000') >= 0 || v.indexOf('\u0000') >= 0) continue
                o.put(k, v)
                n++
            }
            return if (n == 0) null else o
        }

        const val MAX_CONTEXT_ENTRIES: Int = 20
        const val MAX_CONTEXT_CHARS: Int = 100

        private val LOCALE = Regex("^[A-Za-z]{2,3}([_-][A-Za-z0-9]{1,8})*$")

        /** The spec's email limits (3 to 320 characters), and one `@` with something on both sides. */
        fun isPlausibleEmail(s: String): Boolean {
            if (s.length !in 3..320 || s.any { it.isWhitespace() }) return false
            val at = s.indexOf('@')
            return at > 0 && at == s.lastIndexOf('@') && at < s.length - 1
        }

        /** Clips to [max] Unicode code points, never splitting a surrogate pair. */
        fun clip(s: String, max: Int): String {
            if (s.codePointCount(0, s.length) <= max) return s
            return s.substring(0, s.offsetByCodePoints(0, max))
        }

        fun codePoints(s: String): Int = s.codePointCount(0, s.length)

        /** 0 to 1, at most four decimals. */
        fun round4(v: Double): BigDecimal =
            BigDecimal(v.coerceIn(0.0, 1.0)).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros()

        private fun Double.finiteOr(fallback: Double): Double = if (isFinite()) this else fallback

        // --- Answers ---

        /** The error's `code`, from the one error shape; null when the body isn't one. */
        fun errorCode(body: ByteArray): String? = try {
            JSONObject(String(body, Charsets.UTF_8)).optJSONObject("error")?.optString("code")?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }

        /** Reads `SdkConfig`; null when it's malformed. Unknown fields are ignored (a newer server). */
        fun parseConfig(body: ByteArray): SdkConfig? = try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val branding = o.getJSONObject("branding")
            val upload = o.getJSONObject("upload")
            val methods = o.getJSONObject("signIn").getJSONArray("methods").strings()
                .mapNotNull { SignInMethod.fromWire(it) }
                // No Apple on Android.
                .filter { it != SignInMethod.APPLE }
                .distinct()
            SdkConfig(
                enabled = o.getBoolean("enabled"),
                accentColor = branding.nullableString("accentColor")?.takeIf { Regex("^#[0-9A-Fa-f]{6}$").matches(it) },
                logoUrl = branding.nullableString("logoUrl")?.takeIf { it.startsWith("https://") && it.length <= 2048 },
                excludedScreenIds = o.getJSONArray("excludedScreenIds").strings().filter { it.length in 1..200 }.take(500).toSet(),
                uploadMaxBytes = upload.getLong("maxBytes"),
                uploadAllowedTypes = upload.getJSONArray("allowedTypes").strings().toSet(),
                signInMethods = methods,
                cacheSeconds = o.getInt("cacheSeconds").coerceIn(0, 86_400),
                callbackScheme = o.getJSONObject("signIn").nullableString("callbackScheme")?.takeIf { CALLBACK_SCHEME.matches(it) },
                // Tolerant on its own: a bad `entry` falls back to capture, never fails the whole config.
                entry = EntryParser.fromConfig(o),
                display = DisplayParser.fromConfig(o),
            )
        } catch (_: Throwable) {
            null
        }

        fun parseSubmissionId(body: ByteArray): String? = try {
            JSONObject(String(body, Charsets.UTF_8)).optString("id").takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }

        fun parseEmailCodeSent(body: ByteArray): EmailCodeSent = try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            EmailCodeSent(o.optInt("expiresInSeconds", 600), o.optInt("codeLength", 6))
        } catch (_: Throwable) {
            EmailCodeSent(600, 6)
        }

        private val SESSION_TOKEN = Regex("^pses_[A-Za-z0-9_-]{43}$")

        /** Reads `SessionCreated`; null when it's malformed (then no session is kept). */
        fun parseSessionCreated(body: ByteArray): StoredSession? = try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val token = o.getString("sessionToken")
            val customer = o.getJSONObject("customer")
            val method = SignInMethod.fromWire(customer.getString("method"))
            if (!SESSION_TOKEN.matches(token) || method == null) null else StoredSession(token, method, customer.nullableString("email"))
        } catch (_: Throwable) {
            null
        }

        private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { optString(it, "").takeIf { s -> s.isNotEmpty() } }

        private fun JSONObject.nullableString(name: String): String? = if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }
    }
}
