package dev.pintiv.feedback.net

/** Why a network call failed. Carries the API's error code and HTTP status, never the request's content. */
@PintivInternalApi
public class PintivError internal constructor(
    public val kind: Kind,
    /** The API's `error.code` (snake_case), when the server sent one. */
    public val code: String? = null,
    /** The HTTP status, when the server answered. */
    public val httpStatus: Int? = null,
) {
    public enum class Kind {
        /** No connection, a timeout, or an unreadable answer. */
        NETWORK,

        /** Feedback is off for the project (the remote off switch, or `403`). */
        DISABLED,

        /**
         * The in-app feature the route needs (pins, threads, replies, upvotes) is off for this caller (`403`
         * `feature_off`). Unlike [DISABLED], it never turns the remote off switch on.
         */
        FEATURE_OFF,

        /** No such feedback for this caller (`404` on the pins, thread, reply and upvote routes), or an ID that isn't one. */
        NOT_FOUND,

        /** The request failed validation (`400`, `415`), or the draft isn't ready to send. */
        INVALID_REQUEST,

        /** The project key or identity token was refused (`401`). */
        UNAUTHORIZED,

        /** The sign-in session was refused (`401` `invalid_session`): it has been cleared. */
        INVALID_SESSION,

        /** A wrong, expired or spent sign-in code (`400` `invalid_code`). */
        INVALID_CODE,

        /** The project doesn't offer that sign-in method (`404`). */
        METHOD_UNAVAILABLE,

        /** The screenshot or request is too large (`413`, or over the config's upload limit). */
        TOO_LARGE,

        /** The idempotency key was used for another submission (`409`). */
        CONFLICT,

        /** Too many requests (`429`), after the retries. */
        RATE_LIMITED,

        /** The server failed (`5xx`), after the retries. */
        SERVER,

        /** The user cancelled the sign-in, or it was replaced or timed out. */
        CANCELLED,

        /** The draft expired (24 hours) or was discarded. */
        EXPIRED,

        /** pintiv isn't configured. */
        NOT_CONFIGURED,

        /** Any other failure. */
        UNKNOWN,

        /**
         * Not a failure: the send found no connection (no answer, or `408`, `429` or `5xx` once the retries were spent)
         * and the report was saved on the device, to send itself when the connection is back.
         */
        SAVED_OFFLINE,
    }

    override fun toString(): String = "PintivError($kind, code=$code, status=$httpStatus)"

    internal companion object {
        /** The `403` code of a feature that is off for this caller: never the remote off switch. */
        const val FEATURE_OFF_CODE: String = "feature_off"

        fun network(): PintivError = PintivError(Kind.NETWORK)

        /** Whether a refused request turns the remote off switch on: a `403`, except `feature_off`. */
        fun turnsFeedbackOff(status: Int, code: String?): Boolean = status == 403 && code != FEATURE_OFF_CODE

        /** Maps an HTTP error status and the API's error code. */
        fun fromHttp(status: Int, code: String?): PintivError {
            val kind = when {
                status == 400 && code == "invalid_code" -> Kind.INVALID_CODE
                status == 400 || status == 415 -> Kind.INVALID_REQUEST
                status == 401 && code == "invalid_session" -> Kind.INVALID_SESSION
                status == 401 -> Kind.UNAUTHORIZED
                status == 403 && code == FEATURE_OFF_CODE -> Kind.FEATURE_OFF
                status == 403 -> Kind.DISABLED
                status == 404 && code == "signin_method_unavailable" -> Kind.METHOD_UNAVAILABLE
                status == 404 && code == "not_found" -> Kind.NOT_FOUND
                status == 409 -> Kind.CONFLICT
                status == 413 -> Kind.TOO_LARGE
                status == 429 -> Kind.RATE_LIMITED
                status in 500..599 -> Kind.SERVER
                else -> Kind.UNKNOWN
            }
            return PintivError(kind, code, status)
        }
    }
}

/** A call's result, delivered on the main thread. */
@PintivInternalApi
public sealed class PintivResult<out T> {
    public class Success<out T> internal constructor(public val value: T) : PintivResult<T>()
    public class Failure internal constructor(public val error: PintivError) : PintivResult<Nothing>()
}

/** Receives a [PintivResult] on the main thread. */
@PintivInternalApi
public fun interface PintivCallback<in T> {
    public fun onResult(result: PintivResult<T>)
}

/** The networking module's events (counts only: a kind, never content). Delivered on the main thread. */
@PintivInternalApi
public enum class NetEvent {
    SUBMITTED,
    SUBMIT_FAILED,
    RETRIED,
    SIGN_IN_STARTED,
    SIGN_IN_COMPLETED,
    SIGN_IN_FAILED,

    /**
     * A submission's identity token was refused (expired or not valid, `401`). The report is kept on the device when it
     * can be, and sends once the app gives a new token for the same person. Counted as a failed submit.
     */
    SUBMIT_FAILED_IDENTITY,
}

/** The sign-in methods `GET /v1/sdk/config` may offer. */
@PintivInternalApi
public enum class SignInMethod(public val wireName: String) {
    EMAIL("email"),
    GOOGLE("google"),
    APPLE("apple"),
    ;

    internal companion object {
        fun fromWire(name: String?): SignInMethod? = entries.firstOrNull { it.wireName == name }
    }
}

/** The project's SDK configuration (`GET /v1/sdk/config`). */
@PintivInternalApi
public class SdkConfig internal constructor(
    /** False: the remote off switch. The SDK hides its entry points and sends nothing. */
    public val enabled: Boolean,
    /** `branding.accentColor`: the light theme's accent, `#RRGGBB`, or null for the SDK's default (pintiv's blue). */
    public val accentColor: String?,
    /** An HTTPS URL, or null. */
    public val logoUrl: String?,
    /** Screens where the SDK must not capture, added to the app's own list. */
    public val excludedScreenIds: Set<String>,
    public val uploadMaxBytes: Long,
    public val uploadAllowedTypes: Set<String>,
    /** The sign-in methods to offer, in order (`signIn.methods`). Android never offers Apple. */
    public val signInMethods: List<SignInMethod>,
    public val cacheSeconds: Int,
    /**
     * The scheme of the project's return URL (`signIn.callbackScheme`), lowercase, or null when the project has none.
     * Google sign-in is offered only with one, and only when the host app routes it to [PintivAuthRedirectActivity].
     */
    public val callbackScheme: String? = null,
    /** What `open()` does (`entry`): [SdkEntry.CAPTURE] when the server sent none, or nothing usable. */
    public val entry: SdkEntry = SdkEntry.CAPTURE,
    /** How feedback mode looks (`display`): [SdkDisplay.DEFAULTS] when the server sent none, or nothing usable. */
    public val display: SdkDisplay = SdkDisplay.DEFAULTS,
    /** Each in-app feature's level (`features`): [SdkFeatures.ALL_OFF] when the server sent none, or nothing usable. */
    public val features: SdkFeatures = SdkFeatures.ALL_OFF,
    /** The statuses the app's users may see (`statuses`), in order: at most 12, empty when the server sent none. */
    public val statuses: List<SdkStatus> = emptyList(),
    /** `branding.poweredBy`: whether the feedback UI shows "Powered by pintiv" (true when absent). */
    public val poweredBy: Boolean = true,
    /** The intro tour's switches (`tour`, optional): [SdkTourConfig.DEFAULTS] when absent. */
    public val tour: SdkTourConfig = SdkTourConfig.DEFAULTS,
    /**
     * What the Send feedback buttons do (`buttons`): null when the server sent none, or nothing valid (an older server):
     * [entry] decides then.
     */
    public val buttons: SdkButtons? = null,
    /**
     * Screenshot privacy (`screenshotHiding`, App settings › Privacy): `standard`, `secure_fields_only` or `none`, as
     * [ScreenshotHidingValue] reads it; `standard` when absent or unknown.
     */
    public val screenshotHiding: String = ScreenshotHidingValue.STANDARD,
    /**
     * `branding.theme`: [BrandingThemeValue.LIGHT] or [BrandingThemeValue.DARK] forces pintiv's own UI into that
     * mode; [BrandingThemeValue.AUTO] (also an absent or unknown value) follows the app.
     */
    public val theme: String = BrandingThemeValue.AUTO,
    /**
     * `branding.accentColorDark`: the dark theme's accent, `#RRGGBB`, or null for the SDK's default (pintiv's
     * blue). Never falls back on [accentColor]: the spec gives each theme its own.
     */
    public val accentColorDark: String? = null,
    /**
     * `stuckSignals`: whether the SDK counts and sends Where users may get stuck. False when absent
     * or not a boolean: an answer without it turns counting off.
     */
    public val stuckSignals: Boolean = false,
    /**
     * App Review (`reviewBuild`, optional): whether this tester build saves its screens, and the server's caps.
     * [BuildReviewConfig.OFF] when absent or not valid.
     */
    public val reviewBuild: BuildReviewConfig = BuildReviewConfig.OFF,
    /**
     * `appName`: the app's name as the team gave it in pintiv (1 to 200 characters), or null. Sample feedback's replies
     * are signed with it.
     */
    public val appName: String? = null,
    /**
     * `sandboxSamples`: pin mode shows Sample feedback (a sandbox key, feedback on, and no test feedback yet). False
     * when absent. The SDK also checks the key itself: a key that isn't a sandbox key never shows them.
     */
    public val sandboxSamples: Boolean = false,
    /**
     * `fixAsk`: "Is this fixed for you?" for one of the caller's own reports, due now; null when none
     * is (absent, or not valid).
     */
    public val fixAsk: SdkFixAsk? = null,
    /**
     * `configVersion`: the app's config version (`"<digits>.<digits>"`), moved by every save that changes this config.
     * Opaque: compared for equality only, and sent as `since` to the change signal. Null when absent or not valid.
     */
    public val configVersion: String? = null,
    /**
     * `configChanges.enabled`: whether the SDK may wait on the change signal (`GET /v1/sdk/config/changes`). True only
     * when `configChanges` is an object whose `enabled` is JSON `true`; false when absent (an older server).
     */
    public val configChangesEnabled: Boolean = false,
)

/** The API's `BrandingTheme` values (`GET /v1/sdk/config`'s `branding.theme`). */
@PintivInternalApi
public object BrandingThemeValue {
    public const val LIGHT: String = "light"
    public const val DARK: String = "dark"
    public const val AUTO: String = "auto"

    /** [LIGHT] or [DARK] as sent; [AUTO] for anything else (missing, null, another type or case). */
    @JvmStatic
    public fun parse(value: Any?): String = if (value == LIGHT || value == DARK) value as String else AUTO

    /** A `#RRGGBB` color as sent; null for anything else (missing, null, another type or shape). */
    @JvmStatic
    public fun color(value: Any?): String? = (value as? String)?.takeIf { HEX.matches(it) }

    private val HEX = Regex("^#[0-9A-Fa-f]{6}$")
}

/**
 * The API's `ScreenshotHiding` values: `GET /v1/sdk/config`'s `screenshotHiding`, and `meta.screenshotHiding` on a
 * submission (counted in pintiv's product analytics as `submission_received.screenshot_hiding`, never stored).
 */
@PintivInternalApi
public object ScreenshotHidingValue {
    public const val STANDARD: String = "standard"
    public const val SECURE_FIELDS_ONLY: String = "secure_fields_only"
    public const val NONE: String = "none"
    public val ALL: List<String> = listOf(STANDARD, SECURE_FIELDS_ONLY, NONE)

    /** The value as sent when it is one of [ALL]; [STANDARD] for anything else (missing, null, another type or case). */
    @JvmStatic
    public fun parse(value: Any?): String = if (value is String && value in ALL) value else STANDARD
}

/** The kind of feedback the user picked. */
@PintivInternalApi
public enum class FeedbackType(public val wireName: String) {
    IDEA("idea"),
    PROBLEM("problem"),
}

/** Who signed in: the method and the verified email (null when the provider gave none). */
@PintivInternalApi
public class SignedInCustomer internal constructor(
    public val method: SignInMethod,
    public val email: String?,
)

/** `POST /v1/auth/email/start`'s answer. */
@PintivInternalApi
public class EmailCodeSent internal constructor(
    public val expiresInSeconds: Int,
    public val codeLength: Int,
)
