package dev.pintiv.feedback.net

import org.json.JSONObject

/**
 * The config's `tour` (optional in the API contract): which of the SDK's intro tour tips may
 * show. Read leniently: a missing or malformed field takes its default (the same rules as the iOS SDK's `TourConfig`).
 */
@PintivInternalApi
public class SdkTourConfig internal constructor(
    /** The pin-mode tips (where to tap, adjust before sending, after the first send). True when absent. */
    public val tips: Boolean = true,
    /** The where-to-find tips (where to find feedback in the app). True when absent. */
    public val whereToFind: Boolean = true,
    /**
     * The unanchored where-to-find tip's words for where the app's Send feedback is ("Profile › Send feedback"): null
     * when absent, empty or blank; trimmed, without control characters, at most [TourParser.MAX_TEXT_LENGTH] code
     * points.
     */
    public val whereToFindText: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is SdkTourConfig && other.tips == tips && other.whereToFind == whereToFind && other.whereToFindText == whereToFindText

    override fun hashCode(): Int = ((if (tips) 1 else 0) * 31 + (if (whereToFind) 1 else 0)) * 31 + (whereToFindText?.hashCode() ?: 0)

    // Never the text: it's the project's, but logs carry kinds and counts only.
    override fun toString(): String = "SdkTourConfig(tips=$tips, whereToFind=$whereToFind, hasText=${whereToFindText != null})"

    public companion object {
        /** The defaults: every tip on, no text. */
        @JvmField
        public val DEFAULTS: SdkTourConfig = SdkTourConfig()
    }
}

/** Reads the config's `tour`, field by field. Pure, for the JVM tests. */
@PintivInternalApi
public object TourParser {
    /** The longest `whereToFindText` kept (Unicode code points), as on iOS. */
    public const val MAX_TEXT_LENGTH: Int = 120

    /** The config's `tour`; [SdkTourConfig.DEFAULTS] when it's absent or not an object. */
    @JvmStatic
    public fun fromConfig(config: JSONObject?): SdkTourConfig = try {
        parse(config?.opt("tour"))
    } catch (_: Throwable) {
        SdkTourConfig.DEFAULTS
    }

    /** `tour`: each key on its own (a boolean only for the switches, a string only for the text). */
    @JvmStatic
    public fun parse(value: Any?): SdkTourConfig = try {
        val o = value as? JSONObject
        if (o == null) {
            SdkTourConfig.DEFAULTS
        } else {
            SdkTourConfig(
                tips = o.opt("tips") as? Boolean ?: true,
                whereToFind = o.opt("whereToFind") as? Boolean ?: true,
                whereToFindText = cleanText(o.opt("whereToFindText") as? String),
            )
        }
    } catch (_: Throwable) {
        SdkTourConfig.DEFAULTS
    }

    /** The text trimmed, without control characters, cut to [MAX_TEXT_LENGTH] code points; null when nothing is left. */
    @JvmStatic
    public fun cleanText(text: String?): String? {
        if (text == null) return null
        val kept = StringBuilder(minOf(text.length, MAX_TEXT_LENGTH * 2))
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!Character.isISOControl(cp)) kept.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        val trimmed = kept.toString().trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.codePointCount(0, trimmed.length) <= MAX_TEXT_LENGTH) return trimmed
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_TEXT_LENGTH)).trim()
    }
}
