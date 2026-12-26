package dev.pintiv.feedback.ui

import dev.pintiv.feedback.PintivTheme

/**
 * What a pin's thread shows before its own copy is in, so it opens complete and nothing moves when the copy arrives.
 * Pure, for the JVM tests.
 */
internal object ThreadOpening {
    /** The server's preview: the comment's first this many code points, cut with no ellipsis. */
    const val MAX_PREVIEW: Int = InstantPins.MAX_PREVIEW

    /** At most this many code points (a last word that may be cut) are dropped to end on a whole word. */
    const val MAX_DROPPED: Int = 24

    const val ELLIPSIS: String = "…"

    /**
     * Whether [preview] may be a cut comment: as long as the server's cut (counted as sent, whitespace too), and not a
     * just-sent pin's own preview, which already ends in an ellipsis. A comment of exactly that length can't be told
     * from a cut one: it shows an ellipsis too, until its thread is in.
     */
    fun isCut(preview: String): Boolean =
        !preview.endsWith(ELLIPSIS) && preview.codePointCount(0, preview.length) >= MAX_PREVIEW

    /**
     * The comment's text while only the pins list's [preview] is there: the preview as it is when it's the whole
     * comment; a cut one without its last word when that word may be cut (up to [MAX_DROPPED] code points after the
     * last whitespace; a longer one is kept whole), without a space, comma or dash before the ellipsis, then an
     * ellipsis. So the thread never shows a word cut off, and the full text then takes its place, line for line.
     */
    fun firstText(preview: String): String {
        if (!isCut(preview) || preview.isEmpty()) return preview
        var text = preview
        // The last whitespace, when the word after it is short enough to be the one the server cut.
        var i = text.length
        var dropped = 0
        while (i > 0 && dropped <= MAX_DROPPED) {
            val c = text.codePointBefore(i)
            val at = i - Character.charCount(c)
            if (Character.isWhitespace(c)) {
                val kept = text.substring(0, at)
                if (kept.any { !it.isWhitespace() }) text = kept
                break
            }
            i = at
            dropped++
        }
        text = text.trimEnd { it.isWhitespace() || it in TRAILING }
        if (text.isEmpty()) text = preview
        return text + ELLIPSIS
    }

    /** Never right before the ellipsis. */
    private const val TRAILING = ",;:-\u2013\u2014"
}

/**
 * The upvote box's colors, readable in every state, theme and accent: its chevron and count at 4.5:1 or better
 * against its fill. Not upvoted: the card's surface, a thin outline, the secondary ink (the chevron) and the text ink
 * (the count). Upvoted on a light card: the accent's tonal container, outlined in the accent, the accent as ink made
 * readable on it. Upvoted on a dark card: white ink on the accent, the accent darkened (toward black) only as far as
 * white needs to read on it, outlined in the accent made to show on the card. As iOS's. Pure.
 */
internal class UpvoteLook(theme: PintivTheme, upvoted: Boolean) {
    private val surface = theme.surface or (0xFF shl 24)
    private val dark = BrandColors.luminance(surface) < 0.18

    /** Whether the box is filled with the accent itself (upvoted on a dark card). */
    val accentFilled: Boolean = upvoted && dark

    val fill: Int = when {
        !upvoted -> surface
        dark -> BrandColors.readable(theme.primary or (0xFF shl 24), listOf(BrandColors.WHITE), 4.5)
        else -> theme.primaryContainer or (0xFF shl 24)
    }

    /** The box's outline (its width is [outlineDp]). */
    val outline: Int = if (upvoted) accentOutline(theme) else theme.outlineVariant

    val outlineDp: Float = 1.5f

    val chevron: Int = when {
        accentFilled -> BrandColors.WHITE
        upvoted -> BrandColors.readable(BrandingEnvironment.accentText(theme), listOf(fill), 4.5)
        else -> BrandColors.readable(theme.onSurfaceVariant, listOf(fill), 4.5)
    }

    val count: Int = if (upvoted) chevron else BrandColors.readable(theme.onSurface, listOf(fill), 4.5)

    companion object {
        /**
         * The outline of what's on in the accent (the upvoted box, your own reaction): 3:1 or better against the card.
         * On a dark card, the accent moved toward white as little as needed; on a light one, the accent, or the dark
         * ink when a light accent barely shows on the card ([BrandColors.fillEdge]). Always opaque. Pure.
         */
        fun accentOutline(theme: PintivTheme): Int {
            val surface = theme.surface or (0xFF shl 24)
            return if (BrandColors.luminance(surface) < 0.18) {
                BrandColors.readable(theme.primary or (0xFF shl 24), listOf(surface), 3.0)
            } else {
                BrandColors.fillEdge(theme.primary, surface) ?: (theme.primary or (0xFF shl 24))
            }
        }
    }
}

/**
 * A reaction chip's colors under a message, readable in every theme and accent. Yours: the accent's tonal container,
 * its count in the container's ink (the accent made readable on it: 4.5:1 or better, as iOS's), outlined as the
 * upvoted box is ([UpvoteLook.accentOutline]: 3:1 or better against the card). Another's: the card's container color
 * and the text ink, with a thin neutral outline where the chip has one. Pure.
 */
internal class ReactionChipLook(theme: PintivTheme, mine: Boolean) {
    /** Opaque, as the contrast is measured (an app's own translucent color would let the card show through). */
    val fill: Int = (if (mine) theme.primaryContainer else theme.surfaceContainer) or (0xFF shl 24)

    /** The emoji's count (and the chip's text). */
    val count: Int = if (mine) BrandColors.readable(theme.onPrimaryContainer or (0xFF shl 24), listOf(fill), 4.5) else theme.onSurface

    /** The chip's outline: the accent's, shown on the card, for yours; the neutral one for another's. */
    val edge: Int = if (mine) UpvoteLook.accentOutline(theme) else theme.outlineVariant
}
