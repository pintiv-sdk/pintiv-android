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
@OptIn(PintivInternalApi::class)
internal class ApiClient(
    private val baseUrl: String,
    build: SdkBuild = SdkBuild.STORE,
    /** The wrapper this app runs under, read for each request (it may be set after the client is made). */
    private val wrapper: () -> PintivWrapper? = { PintivWrapper.current },
) {
    /**
     * What kind of build is calling (`X-Pintiv-Build`), read for each request: `configure` again with another
     * `PintivBuild` changes it from then on, with the same key and server.
     */
    @Volatile
    var build: SdkBuild = build

    /**
     * `GET /v1/sdk/config`, with the install status headers the spec defines for the native SDKs (`getSdkConfig`'s
     * `X-Pintiv-Platform`, `X-Pintiv-Sdk-Version` and `X-Pintiv-App-Id`), on this request only. [appId] is the host app's
     * application ID, left out when it doesn't fit the spec's format. Nothing about the device or the user.
     */
    fun config(
        c: Credentials,
        appId: String? = null,
        hints: ConfigHints? = null,
        app: AppBuild? = null,
        ifNoneMatch: String? = null,
    ): HttpRequest {
        val headers = common(c).toMutableMap()
        headers["Accept"] = JSON
        installHeaders(headers)
        // The ETag the config in use came with: the API answers 304 (no body) when nothing changed.
        validETag(ifNoneMatch)?.let { headers["If-None-Match"] = it }
        validAppId(appId)?.let { headers[HEADER_APP_ID] = it }
        // App Review: the build's version and number, so the server can answer whether this tester build saves its
        // screens (`reviewBuild.capture`). Both or neither (each must fit the spec's format).
        app?.let {
            headers[HEADER_APP_VERSION] = it.version
            headers[HEADER_APP_BUILD] = it.buildNumber
        }
        // "Is this fixed for you?": the server finds the caller's due ask by the identity token or the
        // session, as the feedback routes do, and by the app's version (above). The identity token also lets the
        // answer say whether the person's update emails are covered by the app (`updates`). Only when there are any.
        c.identityToken?.let { headers["Authorization"] = "Bearer $it" }
        c.sessionToken?.let { headers["X-Pintiv-Session"] = it }
        // An open from a named Send feedback button: its name, and the screen it was on (only with a valid name).
        hints?.placement?.takeIf { ButtonsParser.isValidPlacement(it) }?.let { placement ->
            headers[HEADER_PLACEMENT] = placement
            encodedScreen(hints.screen)?.let { headers[HEADER_SCREEN] = it }
        }
        // Dropped after ConfigBounds.TIMEOUT_MILLIS (NetCore's timer); the socket's own timeouts free its thread.
        return HttpRequest("GET", "$baseUrl/v1/sdk/config", headers, timeoutMillis = ConfigBounds.TIMEOUT_MILLIS.toInt())
    }

    /**
     * `GET /v1/sdk/config/changes?since=<configVersion>`: the change signal's long poll, with the config request's
     * project key and install ID (and the headers every request carries), never the identity token or the session. Read for up to
     * [CONFIG_CHANGES_TIMEOUT_MILLIS] (the server holds it about 25 seconds); its connection is kept for the next one
     * ([HttpRequest.keepAlive]), and [cancel] ends it from another thread (the app going to the background).
     */
    fun configChanges(c: Credentials, since: String, cancel: CancelHandle?): HttpRequest {
        val headers = common(c).toMutableMap()
        headers["Accept"] = JSON
        return HttpRequest(
            "GET", "$baseUrl/v1/sdk/config/changes?since=${URLEncoder.encode(since, "UTF-8")}", headers,
            maxResponseBytes = 4 * 1024,
            timeoutMillis = CONFIG_CHANGES_TIMEOUT_MILLIS,
            connectTimeoutMillis = UrlConnectionTransport.TIMEOUT_MILLIS,
            keepAlive = true,
            cancel = cancel,
        )
    }

    /**
     * `POST /v1/sdk/events`: a batch of the SDK's usage events ([body], `{"events": [...]}`), with the config request's
     * headers (the install status headers included). Never the identity token or the session.
     */
    fun sdkEvents(c: Credentials, body: ByteArray, appId: String? = null): HttpRequest {
        val headers = common(c).toMutableMap()
        headers["Accept"] = JSON
        installHeaders(headers)
        validAppId(appId)?.let { headers[HEADER_APP_ID] = it }
        return HttpRequest(
            "POST", "$baseUrl/v1/sdk/events", headers, body, "application/json; charset=utf-8",
            timeoutMillis = UsageUploader.TIMEOUT_MILLIS,
        )
    }

    /**
     * `POST /v1/sdk/stuck-signals`: one day's Where users may get stuck counts ([body], an `SdkStuckSignalBatch`), with
     * the usage events' headers. A 10-second bound: past it the batch is dropped (it may have been stored).
     */
    fun stuckSignals(c: Credentials, body: ByteArray, appId: String? = null): HttpRequest {
        val headers = common(c).toMutableMap()
        headers["Accept"] = JSON
        // The usage events' install headers, the wrapper's under a wrapper.
        installHeaders(headers)
        validAppId(appId)?.let { headers[HEADER_APP_ID] = it }
        return HttpRequest(
            "POST", "$baseUrl/v1/sdk/stuck-signals", headers, body, "application/json; charset=utf-8",
            timeoutMillis = STUCK_TIMEOUT_MILLIS,
            // At most once: a batch has no ID, so the platform's stack must never resend it on its own.
            noResend = true,
        )
    }

    fun submission(c: Credentials, idempotencyKey: String, content: DraftContent, device: DeviceInfo, boundary: String = newBoundary()): HttpRequest =
        submission(c, idempotencyKey, submissionMeta(content, device), content.screenshot?.jpeg, boundary, content.images)

    /** The submission's `meta` part, as sent: a saved report resends exactly these bytes. */
    fun submissionMeta(content: DraftContent, device: DeviceInfo): ByteArray =
        meta(content, device, wrapper()).toString().toByteArray(Charsets.UTF_8)

    /**
     * `POST /v1/submissions` with [meta] as given and the masked [jpeg] (none: text only), and up to
     * [MAX_IMAGES] [images] as repeated `image` parts, in order.
     */
    fun submission(
        c: Credentials,
        idempotencyKey: String,
        meta: ByteArray,
        jpeg: ByteArray?,
        boundary: String = newBoundary(),
        images: List<ByteArray> = emptyList(),
    ): HttpRequest {
        val headers = common(c).toMutableMap()
        headers["Idempotency-Key"] = idempotencyKey
        headers["Accept"] = JSON
        c.identityToken?.let { headers["Authorization"] = "Bearer $it" }
        c.sessionToken?.let { headers["X-Pintiv-Session"] = it }
        val out = ByteArrayOutputStream()
        fun line(s: String) = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"meta\"")
        line("Content-Type: application/json; charset=utf-8")
        line("")
        out.write(meta)
        line("")
        jpeg?.takeIf { it.isNotEmpty() }?.let { bytes ->
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"screenshot\"; filename=\"screenshot.jpg\"")
            line("Content-Type: image/jpeg")
            line("")
            out.write(bytes)
            line("")
        }
        images.filter { it.size in 1..MAX_IMAGE_BYTES }.take(MAX_IMAGES).forEachIndexed { i, bytes ->
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"image\"; filename=\"image-${i + 1}.jpg\"")
            line("Content-Type: image/jpeg")
            line("")
            out.write(bytes)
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

    // --- Pins, threads, replies, upvotes ---

    /**
     * `GET /v1/sdk/pins`, with [query]'s screen, scope and filters as query parameters; null when the screen is empty.
     * Answers up to [MAX_PINS_RESPONSE_BYTES].
     */
    fun pins(c: Credentials, query: PinsQuery): HttpRequest? {
        val q = PinsParser.pinsQuery(query) ?: return null
        return HttpRequest("GET", "$baseUrl/v1/sdk/pins?$q", sdkHeaders(c), maxResponseBytes = MAX_PINS_RESPONSE_BYTES)
    }

    /**
     * `GET /v1/sdk/feedback/{id}/thread`. [id] must be UUID-shaped (checked by the caller with [PinsParser.isUuid]).
     * A thread holds up to 201 texts of 5,000 characters: its answer may be up to [MAX_THREAD_RESPONSE_BYTES].
     */
    fun thread(c: Credentials, id: String): HttpRequest =
        HttpRequest("GET", feedbackUrl(id, "thread"), sdkHeaders(c), maxResponseBytes = MAX_THREAD_RESPONSE_BYTES)

    /** `POST /v1/sdk/feedback/{id}/replies` with `{"text": ...}` (checked by the caller with [PinsParser.isValidReply]). */
    fun reply(c: Credentials, id: String, text: String): HttpRequest = HttpRequest(
        "POST", feedbackUrl(id, "replies"), sdkHeaders(c),
        JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8",
    )

    /** `PUT` (add) or `DELETE` (remove) `/v1/sdk/feedback/{id}/upvote`, with no body. */
    fun upvote(c: Credentials, id: String, upvoted: Boolean): HttpRequest =
        HttpRequest(if (upvoted) "PUT" else "DELETE", feedbackUrl(id, "upvote"), sdkHeaders(c))

    /** `PUT` (add, [on]) or `DELETE` (remove) `/v1/sdk/feedback/{id}/reactions/{reaction}`, with no body. */
    fun reaction(c: Credentials, id: String, key: ReactionKey, on: Boolean): HttpRequest =
        HttpRequest(if (on) "PUT" else "DELETE", feedbackUrl(id, "reactions/${key.wire}"), sdkHeaders(c))

    /**
     * `PUT`/`DELETE` any one [emoji] (percent-encoded) on the feedback [id] ([replyId] null) or one of its replies, with
     * `from` on an added one. Null for a bad ID or emoji.
     */
    fun emojiReaction(c: Credentials, id: String, replyId: String?, emoji: String, on: Boolean, from: String?): HttpRequest? =
        ReviewPinsRequests.reaction(baseUrl, sdkHeaders(c), id, replyId, emoji, on, null, from)

    /**
     * `POST /v1/sdk/fix-asks/{id}/shown`, no body: the ask was put in front of the person. The answer's
     * headers: the SDK routes' and the app's version. Null when [askId] isn't a UUID.
     */
    fun fixAskShown(c: Credentials, askId: String, appVersion: String?): HttpRequest? {
        val url = FixAskRequests.shownUrl(baseUrl, askId) ?: return null
        return HttpRequest("POST", url, fixAskHeaders(c, appVersion))
    }

    /**
     * `POST /v1/sdk/fix-asks/{id}/answer`: JSON `{answer, text?}`, or, for a still-happening answer
     * with the masked screen [jpeg], `multipart/form-data` (`answer`, `text`, `image`). The text and the image go with
     * `still_happening` only. Null when [askId] isn't a UUID. The body is never logged.
     */
    fun fixAskAnswer(
        c: Credentials,
        askId: String,
        answer: FixAnswer,
        text: String?,
        jpeg: ByteArray?,
        appVersion: String?,
        boundary: String = newBoundary(),
    ): HttpRequest? {
        val url = FixAskRequests.answerUrl(baseUrl, askId) ?: return null
        val headers = fixAskHeaders(c, appVersion)
        val image = FixAskRequests.image(answer, jpeg)
        return if (image != null) {
            HttpRequest("POST", url, headers, FixAskRequests.multipart(text, image, boundary), "multipart/form-data; boundary=$boundary")
        } else {
            HttpRequest("POST", url, headers, FixAskRequests.json(answer, text), "application/json; charset=utf-8")
        }
    }

    /** The fix-ask routes' headers: the SDK routes' (identity token and session), and `X-Pintiv-App-Version` when valid. */
    /**
     * The ask's thumbnail (`GET /v1/sdk/fix-asks/{id}/thumbnail?token=…`): [url] as the config gave it,
     * only on this API's own server and only this ask's own route; else null. With no credentials: no project key,
     * install ID, identity token or session (the signed link needs none), only `Accept` and pintiv's `User-Agent` (which
     * replaces the platform's, which names the device). Never from or into a cache, no redirect (the transport's
     * rules), at most [MAX_THUMBNAIL_BYTES].
     */
    fun fixAskThumbnail(askId: String, url: String): HttpRequest? {
        if (!PinsParser.isUuid(askId) || !FeedbackParser.isApiUrl(url, baseUrl)) return null
        if (!FixAskParser.isOwnThumbnailLink(url, askId)) return null
        val headers = mapOf(
            "Accept" to "image/jpeg, image/png, image/webp",
            "User-Agent" to userAgent(wrapper()),
        )
        return HttpRequest("GET", url, headers, maxResponseBytes = MAX_THUMBNAIL_BYTES, timeoutMillis = FIX_ASK_THUMBNAIL_TIMEOUT_MILLIS)
    }

    private fun fixAskHeaders(c: Credentials, appVersion: String?): Map<String, String> {
        val headers = sdkHeaders(c).toMutableMap()
        appVersion?.takeIf { AppBuild.isValid(it) }?.let { headers[HEADER_APP_VERSION] = it }
        return headers
    }

    /** `GET /v1/sdk/review-build/pins` (App Review): the team's review pins on [screen] of the build [app]. */
    fun reviewPins(c: Credentials, screen: String, app: AppBuild): HttpRequest? = ReviewPinsRequests.pins(baseUrl, sdkHeaders(c), screen, app)

    /** `POST /v1/sdk/feedback/{id}/replies` on a review pin, with the build's headers. */
    fun reviewPinReply(c: Credentials, pinId: String, text: String, app: AppBuild): HttpRequest? =
        ReviewPinsRequests.reply(baseUrl, sdkHeaders(c), pinId, text, app)

    /** `PUT`/`DELETE` a reaction on a review pin or one of its replies, with the build's headers. */
    fun reviewPinReaction(c: Credentials, pinId: String, replyId: String?, emoji: String, on: Boolean, app: AppBuild): HttpRequest? =
        ReviewPinsRequests.reaction(baseUrl, sdkHeaders(c), pinId, replyId, emoji, on, app)

    /** `POST /v1/sdk/similar` with `{screen, text}`; null when either is empty. The body is never logged. */
    fun similar(c: Credentials, screen: String?, text: String?): HttpRequest? {
        val body = FeedbackParser.similarBody(screen, text) ?: return null
        return HttpRequest("POST", "$baseUrl/v1/sdk/similar", sdkHeaders(c), body.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")
    }

    /**
     * `GET /v1/sdk/me/feedback`: up to 100 items (with thumbnail links), up to [MAX_MY_FEEDBACK_RESPONSE_BYTES]. With
     * [archived], `?archived=true`: only what the caller archived, with `archivedAt` and `listUntil`.
     */
    fun myFeedback(c: Credentials, archived: Boolean = false): HttpRequest = HttpRequest(
        "GET", "$baseUrl/v1/sdk/me/feedback" + if (archived) "?archived=true" else "", sdkHeaders(c),
        maxResponseBytes = MAX_MY_FEEDBACK_RESPONSE_BYTES,
    )

    /**
     * `POST` (archive, [on]) or `DELETE` (restore) `/v1/sdk/me/feedback/{id}/archive?from=…`, no body:
     * the caller's own feedback, hidden for them only. [from] is `menu`, `toast` or `my_feedback` (anything else isn't sent).
     */
    fun archive(c: Credentials, id: String, on: Boolean, from: String?): HttpRequest {
        require(PinsParser.isUuid(id)) { "not a feedback ID" }
        val q = from?.takeIf { it in ARCHIVE_FROM }?.let { "?from=$it" } ?: ""
        return HttpRequest(if (on) "POST" else "DELETE", "$baseUrl/v1/sdk/me/feedback/${id.lowercase(java.util.Locale.ROOT)}/archive$q", sdkHeaders(c))
    }

    /** `DELETE /v1/sdk/feedback/{id}`: the caller's own feedback, for everyone (the web SDK's `deleteFeedback`). */
    fun deleteFeedback(c: Credentials, id: String): HttpRequest {
        require(PinsParser.isUuid(id)) { "not a feedback ID" }
        return HttpRequest("DELETE", "$baseUrl/v1/sdk/feedback/${id.lowercase(java.util.Locale.ROOT)}", sdkHeaders(c))
    }

    /**
     * `PATCH /v1/sdk/feedback/{id}` with `{"text": ...}`: the caller's own comment, edited (the web SDK's `editFeedback`).
     * The text is checked by the caller with [PinsParser.isValidComment]; never logged.
     */
    fun editFeedback(c: Credentials, id: String, text: String): HttpRequest {
        require(PinsParser.isUuid(id)) { "not a feedback ID" }
        return HttpRequest(
            "PATCH", "$baseUrl/v1/sdk/feedback/${id.lowercase(java.util.Locale.ROOT)}", sdkHeaders(c),
            JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8",
        )
    }

    /** `DELETE /v1/sdk/feedback/{id}/replies/{replyId}`: the caller's own reply (the web SDK's `deleteReply`). */
    fun deleteReply(c: Credentials, id: String, replyId: String): HttpRequest {
        require(PinsParser.isUuid(replyId)) { "not a reply ID" }
        return HttpRequest("DELETE", feedbackUrl(id, "replies/${replyId.lowercase(java.util.Locale.ROOT)}"), sdkHeaders(c))
    }

    /** `POST /v1/sdk/me/feedback/{id}/seen`, no body. */
    fun seen(c: Credentials, id: String): HttpRequest {
        require(PinsParser.isUuid(id)) { "not a feedback ID" }
        return HttpRequest("POST", "$baseUrl/v1/sdk/me/feedback/${id.lowercase(java.util.Locale.ROOT)}/seen", sdkHeaders(c))
    }

    /**
     * A My feedback thumbnail: `GET` [url], which must be on this API's own server (checked here too); no redirects
     * (the transport never follows one), at most [MAX_THUMBNAIL_BYTES].
     */
    /** An image on your own comment or reply (`GET /v1/sdk/me/images/{id}?token=…`): the API's own host only, at most 2 MB. */
    fun ownImage(c: Credentials, url: String): HttpRequest? {
        if (!FeedbackParser.isApiUrl(url, baseUrl)) return null
        val headers = sdkHeaders(c).toMutableMap()
        headers["Accept"] = "image/jpeg, image/png, image/webp"
        return HttpRequest("GET", url, headers, maxResponseBytes = MAX_IMAGE_BYTES)
    }

    fun thumbnail(c: Credentials, url: String): HttpRequest? {
        if (!FeedbackParser.isApiUrl(url, baseUrl)) return null
        val headers = sdkHeaders(c).toMutableMap()
        headers["Accept"] = "image/jpeg, image/png, image/webp"
        return HttpRequest("GET", url, headers, maxResponseBytes = MAX_THUMBNAIL_BYTES)
    }

    val apiBase: String get() = baseUrl

    private fun feedbackUrl(id: String, route: String): String {
        require(PinsParser.isUuid(id)) { "not a feedback ID" }
        return "$baseUrl/v1/sdk/feedback/${id.lowercase(java.util.Locale.ROOT)}/$route"
    }

    /** The SDK routes' headers: the common ones, JSON, and the identity token and session when there are. */
    private fun sdkHeaders(c: Credentials): Map<String, String> {
        val headers = common(c).toMutableMap()
        headers["Accept"] = JSON
        c.identityToken?.let { headers["Authorization"] = "Bearer $it" }
        c.sessionToken?.let { headers["X-Pintiv-Session"] = it }
        return headers
    }

    /** App Review's two capture routes' headers: the common ones, JSON, and the identity token when there is one. */
    private fun reviewHeaders(c: Credentials): Map<String, String> {
        val headers = common(c).toMutableMap()
        headers["Accept"] = JSON
        c.identityToken?.let { headers["Authorization"] = "Bearer $it" }
        return headers
    }

    /** `POST /v1/sdk/review-build/screens` (App Review): [jpeg] null asks first whether the build has the screen. */
    fun reviewBuildScreen(c: Credentials, ref: BuildReviewRef, screenKey: String, jpeg: ByteArray?, boundary: String = newBoundary()): HttpRequest? =
        BuildReviewRequests.screen(baseUrl, reviewHeaders(c), ref, screenKey, jpeg, boundary)

    /** `POST /v1/sdk/review-build/taps` (App Review): up to 20 taps from [fromScreenKey]. */
    fun reviewBuildTaps(c: Credentials, ref: BuildReviewRef, fromScreenKey: String, taps: List<BuildReviewTap>): HttpRequest? =
        BuildReviewRequests.taps(baseUrl, reviewHeaders(c), ref, fromScreenKey, taps)

    private fun jsonPost(c: Credentials, path: String, body: JSONObject): HttpRequest = HttpRequest(
        "POST", "$baseUrl$path", common(c) + ("Accept" to JSON), body.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8",
    )

    /**
     * The install report's headers (the config, the events and the stuck-signal batches only): this SDK and its version,
     * or, under a wrapper ([PintivWrapper.current]), the wrapper's key and version, with this SDK's own version and its
     * OS (the spec's "Wrappers"). A native app sends exactly what it sent before.
     */
    private fun installHeaders(headers: MutableMap<String, String>) {
        val wrapper = wrapper()
        if (wrapper == null) {
            headers[HEADER_PLATFORM] = PLATFORM
            headers[HEADER_SDK_VERSION] = SDK_VERSION
        } else {
            headers[HEADER_PLATFORM] = wrapper.platform
            headers[HEADER_SDK_VERSION] = wrapper.version
            headers[HEADER_NATIVE_SDK_VERSION] = SDK_VERSION
            headers[HEADER_OS] = PintivWrapper.OS
        }
    }

    private fun common(c: Credentials): Map<String, String> = mapOf(
        "X-Project-Key" to c.projectKey,
        "X-Install-Id" to c.installId,
        // On every request (the server reads it as the platform and version when the config's own headers are
        // missing). This replaces the platform's default User-Agent, which names the device. Under a wrapper it names
        // the wrapper first (`pintiv-kmp/0.1.0 pintiv-android/0.6.0`).
        "User-Agent" to userAgent(wrapper()),
        // What kind of build is calling (debug, internal or store): the server's tester check, on every request.
        HEADER_BUILD to build.wireName,
    )

    companion object {
        const val JSON: String = "application/json"

        /** The change signal's read timeout: the server answers within about 25 seconds. */
        const val CONFIG_CHANGES_TIMEOUT_MILLIS: Int = 60_000

        /** Where users may get stuck's request bound (connect and read, each). */
        const val STUCK_TIMEOUT_MILLIS: Int = 10_000

        /** The archive routes' `from` (the spec's `SdkArchiveFrom`; `toast`: Undo on the snackbar). */
        val ARCHIVE_FROM: Set<String> = setOf("menu", "toast", "my_feedback")

        /**
         * The SDK's version, sent as `meta.sdkVersion`, in the User-Agent and as the config's `X-Pintiv-Sdk-Version`.
         * Matches `pintiv.version` in gradle.properties: the version every module is published at.
         */
        const val SDK_VERSION: String = "0.6.0"

        /** This SDK, as `meta.platform` and the config's `X-Pintiv-Platform` name it. */
        const val PLATFORM: String = "android"

        const val HEADER_PLATFORM: String = "X-Pintiv-Platform"
        const val HEADER_SDK_VERSION: String = "X-Pintiv-Sdk-Version"

        /** A wrapper's only: this SDK's own version, and its OS (the spec's `SdkNativeVersion` and `SdkOs`). */
        const val HEADER_NATIVE_SDK_VERSION: String = "X-Pintiv-Native-Sdk-Version"
        const val HEADER_OS: String = "X-Pintiv-Os"

        /** The `User-Agent`: `pintiv-android/<version>`, or the wrapper's product first. */
        fun userAgent(wrapper: PintivWrapper?): String = wrapper?.userAgent(SDK_VERSION) ?: "pintiv-android/$SDK_VERSION"
        const val HEADER_APP_ID: String = "X-Pintiv-App-Id"
        const val HEADER_BUILD: String = "X-Pintiv-Build"
        const val HEADER_APP_VERSION: String = "X-Pintiv-App-Version"
        const val HEADER_APP_BUILD: String = "X-Pintiv-App-Build"
        const val HEADER_PLACEMENT: String = "X-Pintiv-Placement"
        const val HEADER_SCREEN: String = "X-Pintiv-Screen"

        /** The spec's `X-Pintiv-Screen` length, decoded (`setScreen`'s, as `meta.screenId`). */
        const val MAX_SCREEN_LENGTH: Int = 200

        /**
         * [screen] as `X-Pintiv-Screen` sends it: percent-encoded as UTF-8 the way `encodeURIComponent` does (`%` too).
         * Null (the header is left out) when it's empty, longer than [MAX_SCREEN_LENGTH] characters, not well-formed
         * UTF-16, or holds a control character or a bidi or zero-width format character (the server would ignore it).
         */
        fun encodedScreen(screen: String?): String? {
            if (screen.isNullOrEmpty() || screen.length > MAX_SCREEN_LENGTH) return null
            val out = StringBuilder(screen.length * 3)
            var i = 0
            while (i < screen.length) {
                val cp = screen.codePointAt(i)
                // A lone surrogate isn't text: encodeURIComponent throws on it, so nothing is sent.
                if (cp in 0xD800..0xDFFF) return null
                if (Character.isISOControl(cp) || isFormatRefused(cp)) return null
                if (cp < 0x80 && isUnreserved(cp.toChar())) {
                    out.append(cp.toChar())
                } else {
                    for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) {
                        out.append('%').append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
                    }
                }
                i += Character.charCount(cp)
            }
            return out.toString()
        }

        private const val HEX = "0123456789ABCDEF"

        /** What `encodeURIComponent` leaves as it is. */
        private fun isUnreserved(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-_.!~*'()"

        /** The bidi and zero-width format characters the spec refuses in `X-Pintiv-Screen`. */
        private fun isFormatRefused(cp: Int): Boolean =
            cp in 0x200B..0x200F || cp in 0x202A..0x202E || cp in 0x2066..0x2069 || cp == 0xFEFF

        /** The pins answer's cap: 50 pins of a 140-character preview, with room for escapes. */
        const val MAX_PINS_RESPONSE_BYTES: Int = 256 * 1024

        /** My feedback's cap, as iOS's: 100 items of a 140-character preview and a 2,048-character link, with room. */
        const val MAX_MY_FEEDBACK_RESPONSE_BYTES: Int = 1024 * 1024

        /** A My feedback thumbnail's cap (a JPEG at most 320 pixels wide). */
        const val MAX_THUMBNAIL_BYTES: Int = 256 * 1024

        /** The ask's thumbnail's connect and read bounds, each (it shares the answers' thread: it never holds one up long). */
        const val FIX_ASK_THUMBNAIL_TIMEOUT_MILLIS: Int = 10_000

        /**
         * The thread answer's cap: a comment and 200 replies of up to 5,000 code points each, at up to 4 bytes each in
         * UTF-8 (about 4 MB), with room for the JSON around them.
         */
        const val MAX_THREAD_RESPONSE_BYTES: Int = 5 * 1024 * 1024

        /** Images on a comment (`POST /v1/submissions`'s `image` parts): at most 3, each at most 2 MB. */
        const val MAX_IMAGES: Int = 3
        const val MAX_IMAGE_BYTES: Int = 2_097_152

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
        fun meta(content: DraftContent, device: DeviceInfo, wrapper: PintivWrapper? = null): JSONObject {
            val meta = JSONObject()
            meta.put("comment", content.comment)
            meta.put("type", content.type?.wireName ?: JSONObject.NULL)
            meta.put("screenId", content.screenId?.takeIf { it.isNotEmpty() }?.let { clip(it, 200) } ?: JSONObject.NULL)
            meta.put("appVersion", clip(device.appVersion.ifEmpty { "unknown" }, 64))
            meta.put("build", clip(device.build.ifEmpty { "0" }, 64))
            meta.put("platform", PLATFORM)
            meta.put("osVersion", clip(device.osVersion.ifEmpty { "unknown" }, 64))
            meta.put("deviceModel", clip(device.deviceModel.ifEmpty { "unknown" }, 128))
            // Under a wrapper, the wrapper's version (the spec's `SubmissionMeta`); `platform` stays the OS.
            meta.put("sdkVersion", wrapper?.version ?: SDK_VERSION)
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
                    // The pin's anchor: only with the pin, at most 1,024 bytes; one that can't be read is left out.
                    content.anchorJson?.let { a ->
                        if (a.toByteArray(Charsets.UTF_8).size <= MAX_ANCHOR_BYTES) {
                            try {
                                meta.put("anchor", JSONObject(a))
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
                // The marks drawn on it (arrows, boxes, strokes); hidden areas are already in its pixels.
                Annotations.json(content.annotations)?.let { meta.put("annotations", it) }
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
                // The level the screenshot was masked at: product analytics only, never stored. Only a value the API
                // knows (it answers 400 to any other).
                shot.screenshotHiding?.takeIf { it in ScreenshotHidingValue.ALL }?.let { meta.put("screenshotHiding", it) }
            }
            return meta
        }

        /** `PinAnchor`: at most 1,024 bytes as JSON. */
        const val MAX_ANCHOR_BYTES: Int = 1024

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
                accentColor = BrandingThemeValue.color(branding.opt("accentColor")),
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
                // Tolerant on their own too: a bad `features` is every feature off, bad statuses are skipped.
                features = PinsParser.features(o),
                statuses = PinsParser.statuses(o),
                // "Powered by pintiv": shown unless the server says false (absent is true).
                poweredBy = branding.opt("poweredBy") != false,
                // The intro tour's switches: optional, tolerant on their own (a bad `tour` is the defaults).
                tour = TourParser.fromConfig(o),
                // Tolerant on its own: absent or not valid is null, and `entry` decides as before.
                buttons = ButtonsParser.fromConfig(o),
                // Screenshot privacy: absent or unknown is `standard`, never a failed config.
                screenshotHiding = ScreenshotHidingValue.parse(o.opt("screenshotHiding")),
                // Appearance and branding: each field falls back on its own (`auto`, or no color: pintiv's blue).
                theme = BrandingThemeValue.parse(branding.opt("theme")),
                accentColorDark = BrandingThemeValue.color(branding.opt("accentColorDark")),
                // Where users may get stuck: only a JSON `true` turns it on.
                stuckSignals = o.opt("stuckSignals") == true,
                // App Review: tolerant on its own (absent or not valid is capture off, never a failed config).
                reviewBuild = BuildReviewConfig.fromConfig(o),
                // Sample feedback: each tolerant on its own (absent or not valid: no name, and no samples).
                appName = (o.opt("appName") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 },
                sandboxSamples = o.opt("sandboxSamples") == true,
                // "Is this fixed for you?": tolerant on its own (absent or not valid is no ask, never a failed config).
                fixAsk = FixAskParser.fromConfig(o),
                // The change signal: each tolerant on its own (absent or not valid: no version, no waiting).
                configVersion = (o.opt("configVersion") as? String)?.takeIf { CONFIG_VERSION.matches(it) },
                configChangesEnabled = (o.opt("configChanges") as? JSONObject)?.opt("enabled") == true,
            )
        } catch (_: Throwable) {
            null
        }

        /** The config version's shape (`SdkConfig.configVersion`): ASCII digits only. */
        val CONFIG_VERSION: Regex = Regex("^[0-9]{1,18}\\.[0-9]{1,18}$")

        /** The longest config `ETag` kept and sent back. */
        const val MAX_ETAG_LENGTH: Int = 256

        /**
         * A config answer's `ETag` worth sending back as `If-None-Match`: non-empty printable ASCII (space included), at
         * most [MAX_ETAG_LENGTH] characters; null for anything else.
         */
        fun validETag(value: String?): String? {
            if (value == null || value.isEmpty() || value.length > MAX_ETAG_LENGTH) return null
            return value.takeIf { v -> v.all { it.code in 0x20..0x7E } }
        }

        /**
         * Reads `SdkConfigChanges`: `enabled` and `changed`, both JSON booleans; null when the body is anything else.
         */
        fun parseConfigChanges(body: ByteArray): ConfigChangesAnswer? = try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val enabled = o.opt("enabled")
            val changed = o.opt("changed")
            if (enabled is Boolean && changed is Boolean) ConfigChangesAnswer(enabled, changed) else null
        } catch (_: Throwable) {
            null
        }

        /**
         * Reads the config's `updates` (`SdkAppUpdates`): the email the app's identity sends update emails to, or null
         * when it's absent or anything else (another `via`, an email that isn't 3 to 320 code points with an `@`, or
         * one with spaces or control characters). Never logged.
         */
        fun parseAppUpdatesEmail(body: ByteArray): String? = try {
            appUpdatesEmail(JSONObject(String(body, Charsets.UTF_8)).opt("updates"))
        } catch (_: Throwable) {
            null
        }

        fun appUpdatesEmail(v: Any?): String? {
            val o = v as? JSONObject ?: return null
            if (o.opt("via") != "app") return null
            val email = o.opt("email") as? String ?: return null
            if (codePoints(email) !in 3..320 || email.indexOf('@') < 0) return null
            var i = 0
            while (i < email.length) {
                val cp = email.codePointAt(i)
                if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp) ||
                    Character.getType(cp) == Character.FORMAT.toInt()
                ) {
                    return null
                }
                i += Character.charCount(cp)
            }
            return email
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
