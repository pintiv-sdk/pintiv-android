package dev.pintiv.feedback.core

import android.annotation.TargetApi
import android.os.Build
import android.view.View

/**
 * What capture hides: the project's Screenshot privacy (App settings › Privacy in pintiv's dashboard; the API's
 * `ScreenshotHiding`). pintiv's feedback flow sets it from the config it already fetches; the public
 * [PintivCapture.capture] always uses [STANDARD].
 *
 * - [STANDARD] (the default): sensitive fields ([SensitiveFields]), the views the app marks private
 *   (`pintivMasked = true`, `Modifier.pintivMask()`), web views (unless opted out) and views pintiv can't see into
 *   (Flutter, Compose without `feedback-compose`).
 * - [SECURE_FIELDS_ONLY]: the same without the app's own marks.
 * - [NONE]: password and one-time-code fields only ([SensitiveFields.isAlwaysCovered]; in Compose, through
 *   [PintivHidingMaskSource]), which every level covers; nothing else. No level bypasses `FLAG_SECURE`: capture is
 *   still skipped there.
 *
 * A view a wrapper SDK answers for ([PintivContentHook]: a Capacitor app's web view) follows the hook's levels, as the
 * iOS SDK's does: its `SECURE` masks (passwords, one-time codes, fields it can't tell apart) at every level, [NONE]
 * included, and, without a usable answer, the whole view at every level (its secure fields can't be found then).
 */
@PintivCaptureInternalApi
public enum class ScreenshotHiding(
    /** The API's value (`standard`, `secure_fields_only`, `none`). */
    public val wire: String,
) {
    STANDARD("standard"),
    SECURE_FIELDS_ONLY("secure_fields_only"),
    NONE("none"),
    ;

    public companion object {
        /** The level for a value the API sent: anything missing or unknown (another type, another case) is [STANDARD]. */
        @JvmStatic
        public fun fromWire(value: Any?): ScreenshotHiding = entries.firstOrNull { it.wire == value } ?: STANDARD
    }
}

/**
 * A [PintivViewMaskSource] that follows the hiding level: pintiv's Compose source. It is asked at every level; at
 * [ScreenshotHiding.NONE] it is the only kind of source asked. Apps don't implement this.
 */
@PintivCaptureInternalApi
public interface PintivHidingMaskSource : PintivViewMaskSource {
    /**
     * As [collect], for [hiding]: at [ScreenshotHiding.SECURE_FIELDS_ONLY] only sensitive fields, never the app's own
     * marks; at [ScreenshotHiding.NONE] only password and one-time-code fields. Called on the main thread. Return
     * false when the masks couldn't be read: the whole view is masked then, at every level.
     */
    public fun collect(view: View, sink: PintivViewMaskSource.MaskSink, hiding: ScreenshotHiding): Boolean
}

/**
 * A mask sink that also takes what each mask covers, for pintiv's own sources. The capture walks a window twice (before
 * and after its copy) and matches the two walks' masks by [key], so a list that moved a few pixels between them still
 * matches. The plain [add] gives no key: such masks are matched in order. Pintiv passes this sink to its sources; apps
 * don't implement it.
 */
@PintivCaptureInternalApi
public interface PintivKeyedMaskSink : PintivViewMaskSource.MaskSink {
    /** One mask, in window pixels, of the content [key] names (stable for that content, such as a Compose node's id). */
    public fun add(key: Long, left: Float, top: Float, right: Float, bottom: Float)
}

/**
 * A mask sink that also takes masks in the source's view's own pixels (from its top-left corner), for pintiv's Compose
 * source: the capture places them through the view tree, as it places views, so they follow the view's ancestors'
 * scroll, transforms and clips, and the window's pan, exactly as views do. A source should prefer [addInView] when
 * the sink is one.
 */
@PintivCaptureInternalApi
public interface PintivLocalMaskSink : PintivKeyedMaskSink {
    /** One mask, in the view's own pixels, of the content [key] names. */
    public fun addInView(key: Long, left: Float, top: Float, right: Float, bottom: Float)
}

/**
 * Whether these autofill hints name a password, a one-time code, or a payment card's number, security code or expiry
 * date ([SensitiveFields.HINTS], compared without case; at most 16 hints of 64 characters are read). For pintiv's
 * Compose masks, which read a field's content type as hints.
 */
@PintivCaptureInternalApi
public fun isSensitiveAutofillHints(hints: Array<out String?>): Boolean = SensitiveFields.isSensitiveHints(hints)

/**
 * Whether these autofill hints name a password or a one-time code ([SensitiveFields.ALWAYS_HINTS], read as
 * [isSensitiveAutofillHints] reads them): the fields covered at every level, [ScreenshotHiding.NONE] included. For
 * pintiv's Compose masks.
 */
@PintivCaptureInternalApi
public fun isPasswordOrOneTimeCodeAutofillHints(hints: Array<out String?>): Boolean =
    SensitiveFields.isAlwaysCoveredHints(hints)

/**
 * The fields pintiv hides at [ScreenshotHiding.STANDARD] and [ScreenshotHiding.SECURE_FIELDS_ONLY], whatever the app
 * marks: text fields whose input type is a password variation (text, number, web or visible password, so a password
 * shown in clear by its toggle stays hidden) or that draw as a password, and any view whose autofill hints name a
 * password, a one-time code, or a payment card's number, security code or expiry date.
 *
 * Password and one-time-code fields ([isAlwaysCovered]: the password input types and transformations, and the
 * password and one-time-code hints) are hidden at [ScreenshotHiding.NONE] too: at every level. Card fields aren't, at
 * [ScreenshotHiding.NONE].
 */
internal object SensitiveFields {
    /** Password hints, compared without case. */
    val PASSWORD_HINTS: Set<String> = setOf("password", "newpassword", "current-password", "new-password", "wifipassword")

    /** One-time-code hints, compared without case. */
    val ONE_TIME_CODE_HINTS: Set<String> = setOf("smsotpcode", "emailotpcode", "2faappotpcode", "one-time-code", "otpcode")

    /** Payment-card hints (the number, the security code and the expiry date), compared without case. */
    val CARD_HINTS: Set<String> = setOf(
        "creditcardnumber", "cc-number",
        "creditcardsecuritycode", "cc-csc",
        "creditcardexpirationdate", "creditcardexpirationmonth", "creditcardexpirationyear", "creditcardexpirationday",
        "cc-exp", "cc-exp-month", "cc-exp-year",
    )

    /** The hints covered at every level, [ScreenshotHiding.NONE] included: passwords and one-time codes. */
    val ALWAYS_HINTS: Set<String> = PASSWORD_HINTS + ONE_TIME_CODE_HINTS

    /**
     * The autofill hints that make a view sensitive, compared without case: the framework's and AndroidX's
     * (`View.AUTOFILL_HINT_*`, `androidx.autofill.HintConstants`) and the web's `autocomplete` tokens some apps use.
     */
    val HINTS: Set<String> = ALWAYS_HINTS + CARD_HINTS

    /** At most this many hints are read from one view (a view's hints are the app's; this bounds the work). */
    private const val MAX_HINTS = 16

    fun isSensitive(v: View): Boolean = MaskCollector.isPasswordField(v) || hasHintIn(v, HINTS)

    /** Whether [v] is a password or one-time-code field: covered at every level, [ScreenshotHiding.NONE] included. */
    fun isAlwaysCovered(v: View): Boolean = MaskCollector.isPasswordField(v) || hasHintIn(v, ALWAYS_HINTS)

    /** Whether [v]'s autofill hints hold one of [known]. Hints exist from Android 8 (API 26); before it a view has none. */
    private fun hasHintIn(v: View, known: Set<String>): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        val hints = try {
            Api26.hints(v)
        } catch (_: Throwable) {
            null
        } ?: return false
        return hintsIn(hints, known)
    }

    fun isSensitiveHints(hints: Array<out String?>): Boolean = hintsIn(hints, HINTS)

    fun isAlwaysCoveredHints(hints: Array<out String?>): Boolean = hintsIn(hints, ALWAYS_HINTS)

    private fun hintsIn(hints: Array<out String?>, known: Set<String>): Boolean {
        var n = 0
        for (h in hints) {
            if (++n > MAX_HINTS) break
            if (h != null && h.length <= 64 && normalized(h.lowercase(java.util.Locale.ROOT)) in known) return true
        }
        return false
    }

    /**
     * A hint as it's compared: AndroidX's per-box one-time-code hints (`smsOTPCode1` to `smsOTPCode8`, one per digit's
     * box: `HintConstants.generateSmsOtpHintForCharacterPosition`) count as `smsOTPCode`.
     */
    internal fun normalized(lowercase: String): String =
        if (lowercase.startsWith(SMS_OTP) && lowercase.length > SMS_OTP.length && lowercase.length <= SMS_OTP.length + 2 &&
            lowercase.substring(SMS_OTP.length).all { it in '0'..'9' }
        ) {
            SMS_OTP
        } else {
            lowercase
        }

    private const val SMS_OTP = "smsotpcode"

    @TargetApi(26)
    private object Api26 {
        fun hints(v: View): Array<String>? = v.autofillHints
    }
}
