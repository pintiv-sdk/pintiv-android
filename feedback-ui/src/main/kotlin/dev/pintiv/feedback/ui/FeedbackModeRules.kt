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

/** pinHere's spread (part E): from the button's centre to the farthest corner. Pure, for the JVM tests. */
internal object SpreadGeometry {
    const val SPREAD_MILLIS: Long = 300

    /** The radius that covers the whole [w] × [h] window from ([cx], [cy]). */
    fun endRadius(cx: Float, cy: Float, w: Float, h: Float): Float {
        val dx = maxOf(cx, w - cx)
        val dy = maxOf(cy, h - cy)
        return Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }
}

/**
 * Where pinHere(from)'s prompt goes (part E, frames 112:4506 and 112:4517): under the button when its centre is in the
 * window's top half, above it in the bottom half, aligned to the button's side (its start edge at the button's left in
 * the left half, its end edge at the button's right in the right half), inside the insets and 8 dp clear of the strip;
 * its pointer at the button's centre. Pure, for the JVM tests. All in view pixels.
 */
internal object PromptPlacement {
    class Result(val left: Float, val top: Float, val pointerX: Float, val pointerUp: Boolean)

    fun place(
        buttonCx: Float,
        buttonTop: Float,
        buttonBottom: Float,
        promptW: Float,
        promptH: Float,
        width: Float,
        height: Float,
        safeLeft: Float,
        safeTop: Float,
        safeRight: Float,
        safeBottom: Float,
        stripBottom: Float,
        density: Float,
    ): Result {
        val margin = 16f * density
        val gap = 8f * density + 8f * density // the pointer's 8 dp and 8 dp of air
        val buttonCy = (buttonTop + buttonBottom) / 2f
        val below = buttonCy < height / 2f
        val minLeft = safeLeft + margin
        val maxLeft = (width - safeRight - margin - promptW).coerceAtLeast(minLeft)
        val left = if (buttonCx < width / 2f) {
            (buttonCx - 24f * density).coerceIn(minLeft, maxLeft)
        } else {
            (buttonCx + 24f * density - promptW).coerceIn(minLeft, maxLeft)
        }
        val minTop = maxOf(safeTop + 8f * density, stripBottom + 8f * density)
        val maxTop = (height - safeBottom - margin - promptH).coerceAtLeast(minTop)
        val top = if (below) (buttonBottom + gap).coerceIn(minTop, maxTop) else (buttonTop - gap - promptH).coerceIn(minTop, maxTop)
        val pointerX = buttonCx.coerceIn(left + 12f * density, (left + promptW - 12f * density).coerceAtLeast(left + 12f * density))
        return Result(left, top, pointerX, pointerUp = below)
    }
}

/** pinHere(from)'s prompt pointer: a triangle pointing up at the button (prompt below it) or down (prompt above). */
@android.annotation.SuppressLint("ViewConstructor")
internal class PromptPointerView(context: android.content.Context, color: Int) : android.view.View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val path = android.graphics.Path()

    var up: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        path.reset()
        if (up) {
            path.moveTo(0f, h); path.lineTo(w, h); path.lineTo(w / 2f, 0f)
        } else {
            path.moveTo(0f, 0f); path.lineTo(w, 0f); path.lineTo(w / 2f, h)
        }
        path.close()
        canvas.drawPath(path, paint)
    }
}
