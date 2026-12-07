@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.net.DisplayParser
import dev.pintiv.feedback.net.SdkDisplay

/**
 * How the frozen screen looks in feedback mode. Display only: none of it is ever in
 * the screenshot that's sent (the overlay is drawn over the captured bitmap and is excluded from capture).
 *
 * [overlay] is the ARGB color drawn over the whole screenshot at [stage]; [border] whether the faded pintiv-blue border
 * shows.
 */
internal class DisplayLook(
    private val tintColor: Int?,
    private val legacyDim: Float?,
    private val legacyPinnedDim: Float?,
    val border: Boolean,
) {
    /** The color over the screenshot at [stage]: the tint in every stage, or the app's own dark dim as before. */
    fun overlay(stage: Stage): Int {
        tintColor?.let { return it }
        val dim = if (stage == Stage.PINNED) legacyPinnedDim ?: legacyDim ?: 0f else legacyDim ?: 0f
        return argb(dim, 0)
    }

    companion object {
        /** `screenshotDim`'s default: an app that passes another value set it itself. */
        const val DEFAULT_SCREENSHOT_DIM: Float = 0.32f

        /**
         * The look for [display] (the config's, or null before any) and the app's [theme]:
         * - the config's tint, when it sent a usable one: pintiv's primary at that opacity, in every stage;
         * - else the app's own `screenshotDim` (and `pinPlacedDim`), when it changed it from the default: the dark dim,
         *   as before round 2;
         * - else the default light tint, 6% of pintiv's primary.
         * The border follows the config (on by default).
         */
        fun of(display: SdkDisplay?, theme: PintivTheme): DisplayLook {
            val d = display ?: SdkDisplay.DEFAULTS
            val configTint = d.tint
            return when {
                configTint != null -> DisplayLook(argb(configTint, theme.primary), null, null, d.border)
                theme.screenshotDim != DEFAULT_SCREENSHOT_DIM -> DisplayLook(null, theme.screenshotDim, theme.pinPlacedDim, d.border)
                else -> DisplayLook(argb(DisplayParser.DEFAULT_TINT, theme.primary), null, null, d.border)
            }
        }

        private fun argb(alpha: Float, rgb: Int): Int = (Math.round(alpha.coerceIn(0f, 1f) * 255) shl 24) or (rgb and 0x00FFFFFF)
    }
}

/** A rectangle in pixels, for the layout rules (android.graphics.Rect isn't available in the JVM tests). */
internal data class PxRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun intersects(o: PxRect): Boolean = left < o.right && o.left < right && top < o.bottom && o.top < bottom
}

/**
 * Where feedback mode's × and "No screenshot" go (frame 6b, updated Dec 6 3:50 pm), with the status bar hidden: in the
 * status bar's strip, 8 dp from the top and 16 dp in from the sides, unless the display cutout is in the way of
 * either; then both drop to just below the cutout (8 dp under its lowest part). Pure, for the JVM tests.
 */
internal object ControlsLayout {
    /**
     * The visual top (pixels) of both controls. [cancel] and [noScreenshot] are their visual rectangles at the top
     * margin; [cutouts] the cutout's bounding rectangles, in the same coordinates.
     */
    fun top(density: Float, cancel: PxRect, noScreenshot: PxRect, cutouts: List<PxRect>): Int {
        val margin = Math.round(TOP_DP * density)
        val clash = cutouts.filter { it.intersects(cancel) || it.intersects(noScreenshot) }
        if (clash.isEmpty()) return margin
        return clash.maxOf { it.bottom } + margin
    }

    /**
     * Both controls' rectangles at the top margin, for a window [width] wide with [left]/[right] side insets: × at the
     * start (the left, or the right in a right-to-left layout), "No screenshot" at the end.
     */
    fun atTopMargin(density: Float, width: Int, left: Int, right: Int, noScreenshotWidth: Int, rtl: Boolean = false): Pair<PxRect, PxRect> {
        fun dp(v: Float) = Math.round(v * density)
        val top = dp(TOP_DP)
        val size = dp(CONTROL_DP)
        val side = dp(SIDE_DP)
        return if (!rtl) {
            PxRect(left + side, top, left + side + size, top + size) to
                PxRect(width - right - side - noScreenshotWidth, top, width - right - side, top + size)
        } else {
            PxRect(width - right - side - size, top, width - right - side, top + size) to
                PxRect(left + side, top, left + side + noScreenshotWidth, top + size)
        }
    }

    const val TOP_DP: Float = 8f
    const val SIDE_DP: Float = 16f
    const val CONTROL_DP: Float = 36f
}

/**
 * The magnifier's place while the pin is dragged (frame 7): a circle [DIAMETER_DP] across, centered [OFFSET_DP] above
 * the pin's tip; where that would leave the screen's top (inside [safeTop] plus a margin), it moves beside the finger
 * instead (to the side with room), and it always stays fully on screen. Pure, for the JVM tests.
 */
internal object MagnifierGeometry {
    const val DIAMETER_DP: Float = 104f
    const val OFFSET_DP: Float = 118f
    const val MARGIN_DP: Float = 8f
    const val ZOOM: Float = 1.6f

    /** The circle's center ([x, y], view pixels) for a tip at ([tipX], [tipY]) in a [width] × [height] view. */
    fun center(density: Float, tipX: Float, tipY: Float, width: Float, height: Float, safeTop: Float): Pair<Float, Float> {
        val r = DIAMETER_DP * density / 2f
        val offset = OFFSET_DP * density
        val margin = MARGIN_DP * density
        val minX = r + margin
        val maxX = (width - r - margin).coerceAtLeast(minX)
        val minY = safeTop + r + margin
        val maxY = (height - r - margin).coerceAtLeast(minY)
        val above = tipY - offset
        if (above >= minY) return tipX.coerceIn(minX, maxX) to above.coerceAtMost(maxY)
        // Near the top: beside the finger, on the side with room (the right first, the left when the right is short).
        val x = if (tipX + offset <= maxX) tipX + offset else tipX - offset
        return x.coerceIn(minX, maxX) to tipY.coerceIn(minY, maxY)
    }
}
