package dev.pintiv.feedback.core

import android.view.View

/**
 * A window's pan: when the keyboard opens over a focused field and the window can't be resized (no
 * `windowSoftInputMode` and no scroll container, or `adjustPan`), Android leaves the window where it is and draws its
 * whole view tree shifted up inside its surface, by an amount it keeps outside the view tree. What the window's
 * surface holds (what PixelCopy copies) is shifted; the view tree's own geometry (each view's left and top, and so
 * [MaskCollector.rectOf]) and a draw of the view tree into a canvas are not. Android's own
 * [View.getLocationInWindow] takes the pan away at the root, which is how it is read here.
 */
internal object WindowPan {
    /**
     * A pan read from the root's reported position: between [low] and [high] pixels (they differ by 1 at most: Android
     * rounds the position it reports, and its rounding of a negative position isn't the same on every version).
     */
    data class Pan(val low: Int, val high: Int) {
        val isZero: Boolean get() = low == 0 && high == 0
    }

    /** No pan: a window drawn from its view tree, or one Android didn't move. */
    val NONE: Pan = Pan(0, 0)

    /**
     * [root]'s pan, or null when it can't be known for certain: a sideways shift, a pan past the window's height (up
     * or down), or an error. A capture never guesses: null means no screenshot.
     */
    fun of(root: View): Pan? = try {
        // Not in a window: nothing pans it.
        if (!root.isAttachedToWindow) NONE else fromRoot(root)
    } catch (_: Throwable) {
        null
    }

    private fun fromRoot(root: View): Pan? {
        val loc = IntArray(2)
        root.getLocationInWindow(loc)
        val point = floatArrayOf(0f, 0f)
        val m = root.matrix
        if (!m.isIdentity) m.mapPoints(point)
        return fromLocation(root.left + point[0], root.top + point[1], loc[0], loc[1], root.height)
    }

    /**
     * The pan from where the view tree has the root's top-left corner ([x], [y]: its left and top plus its own
     * transform's offset) and where [View.getLocationInWindow] reports it ([reportedX], [reportedY]: the same less the
     * pan, rounded). Every whole pan that one of Android's roundings (to nearest, or adding a half and dropping the
     * fraction) turns into the reported position. Kept free of Android types for unit tests.
     */
    fun fromLocation(x: Float, y: Float, reportedX: Int, reportedY: Int, height: Int): Pan? {
        if (!x.isFinite() || !y.isFinite() || height <= 0) return null
        if (!rounds(x, reportedX)) return null
        var low = Int.MAX_VALUE
        var high = Int.MIN_VALUE
        val guess = Math.round(y) - reportedY
        for (pan in guess - 2..guess + 2) {
            if (rounds(y - pan, reportedY)) {
                low = minOf(low, pan)
                high = maxOf(high, pan)
            }
        }
        if (low > high || high - low > 1) return null
        // Android can also shift the window down (a focused field under the top inset): a negative pan.
        if (low < -height || high > height) return null
        return Pan(low, high)
    }

    /** Whether either of Android's roundings turns [value] into [reported]. */
    private fun rounds(value: Float, reported: Int): Boolean =
        Math.round(value) == reported || (value + 0.5f).toInt() == reported
}
