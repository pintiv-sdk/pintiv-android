package dev.pintiv.feedback.net

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Where users may get stuck: the API's rules for what a batch may hold (`POST /v1/sdk/stuck-signals`, its
 * `SdkStuckSignalBatch`, and the server's own checks), checked on the device first. A batch with one refused field
 * is refused whole (`400 free_text_refused`), so a screen, element or version that would be refused is never counted
 * under that name: a screen is skipped, an element falls back to its class (or none), a version is left out.
 *
 * Pure functions on strings: no Android API, any thread.
 */
@PintivInternalApi
public object StuckSignalRules {
    /** A screen's name: 1 to this many code points (the server's `MAX_STUCK_SCREEN_CHARS`). */
    public const val MAX_SCREEN_CHARS: Int = 200

    /** The most words (space-separated) in a screen name. */
    public const val MAX_SCREEN_WORDS: Int = 6

    /** An element ID: 1 to this many characters (`StuckSignalElementId`). */
    public const val MAX_ELEMENT_CHARS: Int = 256

    /** The most `/`-separated segments in an element ID (as a pin's anchor path). */
    public const val MAX_ELEMENT_SEGMENTS: Int = 24

    private val SCREEN_CHARS = Regex("^[\\p{L}\\p{M}\\p{N}_.\\-/&()'’+, ]+$")
    private val ROUTE_PARAM = Regex("(^|/):(?=[A-Za-z_])")
    private val SPLIT_NUMBER = Regex("\\p{Nd}(?:[ _.,+()\\-/]*\\p{Nd}){4,}")
    private val PAGE_EXTENSION = Regex("\\.(html?|php|aspx?|jsp|md)$", RegexOption.IGNORE_CASE)
    private val HEXISH = Regex("^[0-9a-fA-F-]{8,}$")
    private val WEB = Regex("^www\\.|\\.(com|net|org|io|app|dev|co|me)$", RegexOption.IGNORE_CASE)
    private val LOWER_DOT_LOWER = Regex("\\p{Ll}\\.\\p{Ll}")
    private val CONTENT_TEXT = Regex("\\s|@|[0-9]{7,}|[^A-Za-z0-9_.:\\[\\]/-]")
    private val ANCHOR_SEGMENT = Regex("^[A-Za-z_][A-Za-z0-9_.:-]{0,63}(\\[[0-9]{1,4}])?$")
    private val VERSION_TEXT = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$")

    // --- Screens ---

    /**
     * Whether [screen] would be stored as a screen's name (`screenProblem` on the server): letters, digits, single
     * spaces and `’ ' _ . - / & ( ) + ,` only (a `:` only to start a route parameter), no space at either end or two in
     * a row, at most 6 words, no 5 or more digits with only spaces or punctuation between them, and no part (between
     * spaces and `/`) that looks like data.
     */
    public fun isValidScreen(screen: String): Boolean {
        if (screen.indexOf('\u0000') >= 0 || !isWellFormed(screen)) return false
        val chars = screen.codePointCount(0, screen.length)
        if (chars < 1 || chars > MAX_SCREEN_CHARS) return false
        val plain = screen.replace(ROUTE_PARAM, "$1")
        if (!SCREEN_CHARS.matches(plain)) return false
        if (plain.trim() != plain || plain.contains("  ")) return false
        if (plain.split(' ').size > MAX_SCREEN_WORDS) return false
        if (SPLIT_NUMBER.containsMatchIn(plain)) return false
        return plain.split(' ', '/').none { looksLikeData(it) }
    }

    /** No lone surrogate (JavaScript's `isWellFormed`). */
    private fun isWellFormed(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return false
                i += 2
                continue
            }
            if (Character.isLowSurrogate(c)) return false
            i++
        }
        return true
    }

    /** Whether one part of a screen name looks like data (`tokenLooksLikeData` on the server). */
    public fun looksLikeData(token: String): Boolean {
        if (HEXISH.matches(token) && token.count { it in '0'..'9' } >= 2) return true
        if (letterDigitSwitches(token) >= 3) return true
        if (WEB.containsMatchIn(token)) return true
        return LOWER_DOT_LOWER.containsMatchIn(token) && !PAGE_EXTENSION.containsMatchIn(token)
    }

    /** How many times a part switches between a letter and a digit (`k3J9x` → 4), by code point. */
    public fun letterDigitSwitches(token: String): Int {
        var switches = 0
        var last = 0
        var i = 0
        while (i < token.length) {
            val cp = token.codePointAt(i)
            i += Character.charCount(cp)
            val kind = when {
                Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt() -> 1
                Character.isLetter(cp) -> 2
                else -> 0
            }
            if (kind == 0) continue
            if (last != 0 && kind != last) switches++
            last = kind
        }
        return switches
    }

    // --- Elements ---

    /**
     * Whether [id] would be stored as an element (`anchorPathProblem` and `StuckSignalElementId`): an identifier or a
     * `/`-separated path of them, each segment a letter or `_`, then up to 63 of `A-Z a-z 0-9 _ . : -`, with an optional
     * `[index]` of 1 to 4 digits; at most 24 segments and 256 characters; no 7 digits in a row.
     */
    public fun isValidElement(id: String): Boolean {
        if (id.isEmpty() || id.length > MAX_ELEMENT_CHARS) return false
        if (CONTENT_TEXT.containsMatchIn(id)) return false
        val segments = id.split('/')
        if (segments.size > MAX_ELEMENT_SEGMENTS) return false
        return segments.all { ANCHOR_SEGMENT.matches(it) }
    }

    /**
     * An element's ID from what the SDK knows of the tapped view: its resource entry name (as Android pins name their
     * target, so the dashboard can match the counts to feedback pinned on it), else its class name; null when neither
     * is a valid element (counted on the screen only). Never text the view shows, and never its content description:
     * that is words TalkBack reads (a contact's name on an avatar, a handle), which no rule tells apart from a key.
     */
    public fun elementId(resourceName: String?, className: String?): String? {
        if (!resourceName.isNullOrEmpty() && isValidElement(resourceName)) return resourceName
        val name = className?.substringBefore('<')?.substringAfterLast('.')?.substringAfterLast('$')
        return name?.takeIf { it.isNotEmpty() && isValidElement(it) }
    }

    // --- Versions and days ---

    /**
     * The app's version or build as a batch sends it (`StuckSignalAppVersion`): null when absent or not a version
     * string (`^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$`).
     */
    public fun versionText(value: String?): String? {
        val v = value?.trim() ?: return null
        return v.takeIf { VERSION_TEXT.matches(it) }
    }

    /** The UTC day of [epochMillis], `YYYY-MM-DD`. */
    public fun utcDay(epochMillis: Long): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.ROOT)
        c.timeInMillis = epochMillis
        return String.format(Locale.ROOT, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    /** How many whole days [day] is before [today] (both `YYYY-MM-DD`, UTC); null when one isn't a day. */
    public fun daysBetween(day: String, today: String): Int? {
        val a = epochDay(day) ?: return null
        val b = epochDay(today) ?: return null
        return (b - a).toInt()
    }

    private fun epochDay(day: String): Long? {
        if (day.length != 10 || day[4] != '-' || day[7] != '-') return null
        val y = day.substring(0, 4).toIntOrNull() ?: return null
        val m = day.substring(5, 7).toIntOrNull() ?: return null
        val d = day.substring(8, 10).toIntOrNull() ?: return null
        if (m !in 1..12 || d !in 1..31) return null
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.ROOT)
        c.isLenient = false
        c.clear()
        return try {
            c.set(y, m - 1, d)
            c.timeInMillis / 86_400_000L
        } catch (_: Throwable) {
            null
        }
    }
}
