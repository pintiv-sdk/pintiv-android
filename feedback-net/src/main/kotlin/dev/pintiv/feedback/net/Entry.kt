package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * What `Pintiv.open()` does, from the config's `entry`: straight to feedback mode ([Mode.CAPTURE],
 * today's behavior), or a chooser of [options] first ([Mode.CHOOSE]). Read tolerantly by [EntryParser]: anything it
 * can't use falls back to [CAPTURE], so a newer or broken server never stops feedback from opening.
 */
@PintivInternalApi
public class SdkEntry internal constructor(
    public val mode: Mode,
    /** 1 to [EntryParser.MAX_OPTIONS] valid options in [Mode.CHOOSE]; empty in [Mode.CAPTURE]. */
    public val options: List<EntryOption>,
    /** The server's sheet title, or null for the SDK's default text. */
    public val title: String? = null,
    /** The server's sheet subtitle, or null for the SDK's default text. */
    public val subtitle: String? = null,
) {
    public enum class Mode { CAPTURE, CHOOSE }

    override fun toString(): String = "SdkEntry($mode, ${options.size} options)"

    public companion object {
        /** Today's behavior: `open()` goes straight to feedback mode on the current screen. */
        @JvmField
        public val CAPTURE: SdkEntry = SdkEntry(Mode.CAPTURE, emptyList())
    }
}

/** One of the chooser's options. [title] and [subtitle] are the server's text, or null for the SDK's default. */
@PintivInternalApi
public sealed class EntryOption {
    public abstract val title: String?
    public abstract val subtitle: String?

    /** Feedback mode: on the current screen ([Behavior.THIS_SCREEN]), or after the person picks one ([Behavior.PICK_SCREEN]). */
    public class Capture internal constructor(
        public val behavior: Behavior,
        override val title: String? = null,
        override val subtitle: String? = null,
    ) : EntryOption() {
        public enum class Behavior { PICK_SCREEN, THIS_SCREEN }

        override fun toString(): String = "Capture($behavior)"
    }

    /** A web page (the ideas board), opened in a Custom Tab. [url] passed [EntryParser.isValidLink]. */
    public class Link internal constructor(
        public val url: String,
        public val icon: Icon,
        override val title: String? = null,
        override val subtitle: String? = null,
    ) : EntryOption() {
        public enum class Icon { IDEAS }

        // Never the URL: it's the project's, but logs carry kinds and counts only.
        override fun toString(): String = "Link($icon)"
    }
}

/** Reads the config's `entry`. Pure (org.json and java.net only), for the JVM tests. Never throws. */
@PintivInternalApi
public object EntryParser {
    /** The most options the chooser shows; later valid ones are dropped. */
    public const val MAX_OPTIONS: Int = 4

    /** A link's URL is at most this long (inclusive, as the server and iOS check it). */
    public const val MAX_URL_LENGTH: Int = 2048

    /** Longer server text is ignored (the default text shows instead). */
    public const val MAX_TITLE_LENGTH: Int = 120
    public const val MAX_SUBTITLE_LENGTH: Int = 240

    /** Reads `entry` from the config's object; absent, malformed or empty gives [SdkEntry.CAPTURE]. */
    @JvmStatic
    public fun fromConfig(config: JSONObject?): SdkEntry = try {
        if (config == null || !config.has("entry") || config.isNull("entry")) SdkEntry.CAPTURE else parse(config.opt("entry"))
    } catch (_: Throwable) {
        SdkEntry.CAPTURE
    }

    /** Reads an `entry` value given as JSON text (the debug fake network's). Malformed gives [SdkEntry.CAPTURE]. */
    @JvmStatic
    public fun fromJson(json: String?): SdkEntry = try {
        if (json.isNullOrBlank()) SdkEntry.CAPTURE else parse(JSONObject(json))
    } catch (_: Throwable) {
        SdkEntry.CAPTURE
    }

    /** Reads an `entry` value (anything JSON): only an object in `choose` mode with a valid option chooses. */
    @JvmStatic
    public fun parse(value: Any?): SdkEntry = try {
        val o = value as? JSONObject
        if (o == null || o.opt("mode") != "choose") {
            SdkEntry.CAPTURE
        } else {
            val raw = o.opt("options") as? JSONArray
            val options = ArrayList<EntryOption>(MAX_OPTIONS)
            if (raw != null) {
                var i = 0
                // Bounded: the config answer is capped at 64 KB, and the loop stops at the cap.
                while (i < raw.length() && options.size < MAX_OPTIONS) {
                    option(raw.opt(i))?.let { options.add(it) }
                    i++
                }
            }
            if (options.isEmpty()) SdkEntry.CAPTURE else SdkEntry(SdkEntry.Mode.CHOOSE, options, text(o, "title", MAX_TITLE_LENGTH), text(o, "subtitle", MAX_SUBTITLE_LENGTH))
        }
    } catch (_: Throwable) {
        SdkEntry.CAPTURE
    }

    private fun option(value: Any?): EntryOption? {
        val o = value as? JSONObject ?: return null
        val title = text(o, "title", MAX_TITLE_LENGTH)
        val subtitle = text(o, "subtitle", MAX_SUBTITLE_LENGTH)
        return when (o.opt("kind")) {
            "capture" -> when (o.opt("behavior")) {
                "pick_screen" -> EntryOption.Capture(EntryOption.Capture.Behavior.PICK_SCREEN, title, subtitle)
                "this_screen" -> EntryOption.Capture(EntryOption.Capture.Behavior.THIS_SCREEN, title, subtitle)
                else -> null
            }
            "link" -> {
                val url = o.opt("url") as? String
                val icon = when (o.opt("icon")) {
                    "ideas" -> EntryOption.Link.Icon.IDEAS
                    else -> null
                }
                if (url != null && icon != null && isValidLink(url)) EntryOption.Link(url, icon, title, subtitle) else null
            }
            else -> null
        }
    }

    /** A string field, trimmed; null when absent, not a string, blank or longer than [max] characters. */
    private fun text(o: JSONObject, name: String, max: Int): String? {
        val s = (o.opt(name) as? String)?.trim() ?: return null
        if (s.isEmpty() || s.length > max) return null
        // Control characters (a line break included) would break the layout: the default text shows instead.
        if (s.any { it.isISOControl() }) return null
        return s
    }

    /**
     * Whether [url] may be opened: `https` (lowercase), at most [MAX_URL_LENGTH] characters, with a host, no credentials (no
     * user info), and no whitespace or control characters. Parsed strictly (RFC 3986), so anything ambiguous is refused.
     */
    @JvmStatic
    public fun isValidLink(url: String): Boolean = try {
        if (url.length > MAX_URL_LENGTH || url.any { it.isWhitespace() || it.isISOControl() }) {
            false
        } else {
            val u = URI(url)
            val host = u.host
            // Exactly "https": Android matches intent schemes case-sensitively, so "HTTPS://" would reach no browser (or
            // only an app that claims that spelling).
            u.isAbsolute && !u.isOpaque && u.scheme == "https" &&
                host != null && host.isNotEmpty() && u.rawUserInfo == null &&
                // A user-info part java.net.URI didn't split out (a server-based authority it couldn't parse).
                u.rawAuthority?.contains('@') != true
        }
    } catch (_: Throwable) {
        false
    }
}

/**
 * How feedback mode looks, from the config's `display`: the tint over the frozen screen and
 * whether the faded pintiv-blue border shows. Read by [DisplayParser]; [tint] is null when the server sent no usable one
 * (then the app's own `screenshotDim`, or the SDK's default tint, applies).
 */
@PintivInternalApi
public class SdkDisplay internal constructor(
    /** 0 to [DisplayParser.MAX_TINT], or null when absent or invalid. */
    public val tint: Float?,
    /** Whether the border shows; true when absent or invalid. */
    public val border: Boolean,
) {
    override fun toString(): String = "SdkDisplay(tint=$tint, border=$border)"

    public companion object {
        /** No `display` (or nothing usable in it): the SDK's own defaults. */
        @JvmField
        public val DEFAULTS: SdkDisplay = SdkDisplay(null, true)
    }
}

/** Reads the config's `display`, field by field: what's invalid falls back to the default. Pure, for the JVM tests. */
@PintivInternalApi
public object DisplayParser {
    /** The highest tint the server may send (the spec's maximum). */
    public const val MAX_TINT: Float = 0.5f

    /** The tint feedback mode uses when neither the config nor the app sets one. */
    public const val DEFAULT_TINT: Float = 0.06f

    @JvmStatic
    public fun fromConfig(config: JSONObject?): SdkDisplay = try {
        parse(config?.opt("display"))
    } catch (_: Throwable) {
        SdkDisplay.DEFAULTS
    }

    @JvmStatic
    public fun parse(value: Any?): SdkDisplay = try {
        val o = value as? JSONObject
        if (o == null) {
            SdkDisplay.DEFAULTS
        } else {
            val rawTint = o.opt("tint")
            // A JSON number only (not a string, not a boolean), finite and within 0 to 0.5.
            val tint = (rawTint as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 && it <= MAX_TINT }?.toFloat()
            val border = o.opt("border") as? Boolean ?: true
            SdkDisplay(tint, border)
        }
    } catch (_: Throwable) {
        SdkDisplay.DEFAULTS
    }
}
