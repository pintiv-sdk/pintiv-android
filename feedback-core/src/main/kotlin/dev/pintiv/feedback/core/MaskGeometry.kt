@file:OptIn(PintivDebugApi::class)

package dev.pintiv.feedback.core

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The coordinate and mask math of a capture, kept free of Android types so it runs in plain JVM unit tests.
 *
 * Coordinate spaces, all in physical pixels (density is already applied by the view system):
 * - view-local: (0, 0) is the view's top-left corner, before its own transform;
 * - window: (0, 0) is the top-left corner of the window's root view;
 * - screen: (0, 0) is the top-left corner of the display;
 * - canvas: (0, 0) is the top-left corner of the captured area (the activity's window on screen);
 * - output: the downscaled bitmap's pixels.
 */
internal data class PxRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val isEmpty: Boolean get() = !(right > left && bottom > top)

    fun offset(dx: Float, dy: Float): PxRect = PxRect(left + dx, top + dy, right + dx, bottom + dy)

    fun intersect(other: PxRect): PxRect? {
        val r = PxRect(max(left, other.left), max(top, other.top), min(right, other.right), min(bottom, other.bottom))
        return if (r.isEmpty) null else r
    }
}

/**
 * One mask a walk of a window found: its box in window pixels, and what it covers ([key]: the view itself, or a Compose
 * node's host view and id; null when its source gives no identity).
 */
internal class WalkMask(val rect: PxRect, val key: Any?)

/** Debug only: an integer rectangle in output pixels: [left, right) × [top, bottom). */
@PintivDebugApi
public data class MaskRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** A view's own transform (View.translationX/Y, scaleX/Y, rotation, pivotX/Y). */
internal data class ViewTransform(
    val translationX: Float = 0f,
    val translationY: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotationDegrees: Float = 0f,
    val pivotX: Float = 0f,
    val pivotY: Float = 0f,
    /** rotationX or rotationY is set: a perspective transform this math doesn't model. */
    val has3d: Boolean = false,
) {
    /** The bounding box of [r] after the transform, in the same view's pre-offset space. */
    fun mapBounds(r: PxRect): PxRect {
        val rad = Math.toRadians(rotationDegrees.toDouble())
        val c = cos(rad)
        val s = sin(rad)
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        val xs = floatArrayOf(r.left, r.right)
        val ys = floatArrayOf(r.top, r.bottom)
        for (x in xs) for (y in ys) {
            // Android's order: scale and rotate about the pivot, then translate.
            val sx = (x - pivotX) * scaleX
            val sy = (y - pivotY) * scaleY
            val rx = sx * c - sy * s + pivotX + translationX
            val ry = sx * s + sy * c + pivotY + translationY
            minX = min(minX, rx); minY = min(minY, ry); maxX = max(maxX, rx); maxY = max(maxY, ry)
        }
        return PxRect(minX.toFloat(), minY.toFloat(), maxX.toFloat(), maxY.toFloat())
    }
}

/** One level of the view tree, from a masked view up to its window's root. */
internal data class ViewFrame(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    /** This view's scroll, which moves its children. */
    val scrollX: Int = 0,
    val scrollY: Int = 0,
    /** Whether this view clips each of its children to the child's own bounds (ViewGroup.clipChildren; true for plain views). */
    val clipChildren: Boolean = true,
    /** Null when the view has no transform. */
    val transform: ViewTransform? = null,
    /** The view clips what it draws to its own bounds, whatever its parent does (a box inside a web view). */
    val clipToBounds: Boolean = false,
)

internal object MaskGeometry {
    /** The default cap on the output's long edge, in pixels. */
    const val MAX_LONG_EDGE: Int = 1600

    /**
     * The rectangle a view covers in its window's coordinates, or null when it covers nothing visible.
     *
     * [chain] starts at the view and ends at the window's root view. As Android draws: a view is clipped to its own
     * bounds when its parent clips its children (`ViewGroup.clipChildren` clips each child to the child's own bounds,
     * never the children to the group's bounds), or when it always clips itself ([ViewFrame.clipToBounds]); the
     * root is clipped to the window. A group that doesn't clip its children lets its own children draw outside it,
     * and so does the group above it. A 3D transform anywhere in the chain fails closed: the whole window is returned.
     * Padding clips aren't applied: a mask that is too large is safe.
     */
    fun rectInWindow(chain: List<ViewFrame>): PxRect? {
        if (chain.isEmpty()) return null
        val root = chain.last()
        val rootBounds = PxRect(0f, 0f, root.width.toFloat(), root.height.toFloat())
        if (chain.any { it.transform?.has3d == true }) return if (rootBounds.isEmpty) null else rootBounds
        val first = chain.first()
        var r = PxRect(0f, 0f, first.width.toFloat(), first.height.toFloat())
        if (r.isEmpty) return null
        for (i in 0 until chain.size - 1) {
            val v = chain[i]
            val p = chain[i + 1]
            // Clipped to its own bounds (in its own pixels, before its transform), when its parent clips children.
            if (p.clipChildren || v.clipToBounds) {
                r = r.intersect(PxRect(0f, 0f, v.width.toFloat(), v.height.toFloat())) ?: return null
            }
            v.transform?.let { r = it.mapBounds(r) }
            // Into the parent's content coordinates, then the parent's own (its scroll moves its children).
            r = r.offset((v.left - p.scrollX).toFloat(), (v.top - p.scrollY).toFloat())
        }
        root.transform?.let { r = it.mapBounds(r) }
        return r.intersect(rootBounds)
    }

    /**
     * A window's mask, in window pixels, where it lands in a copy of the window's surface: Android draws a panned
     * window ([WindowPan]) shifted up inside its surface by between [panLow] and [panHigh] pixels (the pan as read,
     * which Android rounds), so the mask moves up and covers every position in that range. With no pan (0, 0) it is
     * unchanged; a window drawn from its view tree has none.
     */
    fun shiftForPan(r: PxRect, panLow: Int, panHigh: Int): PxRect =
        PxRect(r.left, r.top - maxOf(panLow, panHigh), r.right, r.bottom - minOf(panLow, panHigh))

    /** The output size for a canvas, with the long edge capped at [maxLongEdge] and never upscaled. */
    fun outputSize(canvasWidth: Int, canvasHeight: Int, maxLongEdge: Int = MAX_LONG_EDGE): Pair<Int, Int> {
        require(canvasWidth > 0 && canvasHeight > 0 && maxLongEdge > 0)
        val long = max(canvasWidth, canvasHeight)
        if (long <= maxLongEdge) return canvasWidth to canvasHeight
        val s = maxLongEdge.toDouble() / long
        val w = max(1, (canvasWidth * s).roundToInt())
        val h = max(1, (canvasHeight * s).roundToInt())
        return min(w, maxLongEdge) to min(h, maxLongEdge)
    }

    /**
     * Maps a rectangle in a window's coordinates to output pixels, rounding outward so a mask never shrinks,
     * clipped to the output. Null when nothing of it is on the output.
     *
     * @param windowX the window's left edge on screen
     * @param windowY the window's top edge on screen
     * @param canvasX the captured area's left edge on screen
     * @param canvasY the captured area's top edge on screen
     */
    fun windowRectToOutput(
        r: PxRect,
        windowX: Int,
        windowY: Int,
        canvasX: Int,
        canvasY: Int,
        canvasWidth: Int,
        canvasHeight: Int,
        outWidth: Int,
        outHeight: Int,
    ): MaskRect? {
        if (r.isEmpty || canvasWidth <= 0 || canvasHeight <= 0) return null
        val sx = outWidth.toDouble() / canvasWidth
        val sy = outHeight.toDouble() / canvasHeight
        val dx = (windowX - canvasX).toDouble()
        val dy = (windowY - canvasY).toDouble()
        // A tiny epsilon keeps exact integers from being pushed out by floating-point noise.
        val eps = 1e-6
        val left = floor((r.left + dx) * sx + eps).toInt().coerceIn(0, outWidth)
        val top = floor((r.top + dy) * sy + eps).toInt().coerceIn(0, outHeight)
        val right = ceil((r.right + dx) * sx - eps).toInt().coerceIn(0, outWidth)
        val bottom = ceil((r.bottom + dy) * sy - eps).toInt().coerceIn(0, outHeight)
        if (right <= left || bottom <= top) return null
        return MaskRect(left, top, right, bottom)
    }

    /** A rectangle in a window's coordinates, in output pixels (not rounded, not clipped). */
    fun windowRectToOutputF(
        r: PxRect,
        windowX: Int,
        windowY: Int,
        canvasX: Int,
        canvasY: Int,
        canvasWidth: Int,
        canvasHeight: Int,
        outWidth: Int,
        outHeight: Int,
    ): PxRect {
        val sx = outWidth.toFloat() / canvasWidth
        val sy = outHeight.toFloat() / canvasHeight
        val dx = (windowX - canvasX).toFloat()
        val dy = (windowY - canvasY).toFloat()
        return PxRect((r.left + dx) * sx, (r.top + dy) * sy, (r.right + dx) * sx, (r.bottom + dy) * sy)
    }

    /**
     * The size to read a TextureView's frame at (a main-thread readback on the view-draw path): its size at output
     * scale, but at most a quarter of the output's pixels, so the readback's cost is bounded. The frame is drawn
     * back at the view's full size.
     */
    fun textureReadSize(viewWidth: Int, viewHeight: Int, canvasWidth: Int, canvasHeight: Int, outWidth: Int, outHeight: Int): Pair<Int, Int> {
        var w = max(1, (viewWidth.toDouble() * outWidth / canvasWidth).roundToInt())
        var h = max(1, (viewHeight.toDouble() * outHeight / canvasHeight).roundToInt())
        val budget = outWidth.toLong() * outHeight / 4
        if (w.toLong() * h > budget) {
            val k = Math.sqrt(budget.toDouble() / (w.toLong() * h))
            w = max(1, (w * k).toInt())
            h = max(1, (h * k).toInt())
        }
        return w to h
    }

    /**
     * Whether two walks of one window found the same masks in the same places: the screen held still between them.
     * Masks are matched by what they cover ([WalkMask.key]: the view, or the Compose node), whatever order each walk
     * found them in; masks with no key (a source that gives none) in order. A capture is trusted only when its walks
     * before and after the copy are the same: while anything moves, the copy may hold an older frame than either walk
     * (a list that flung), so no box drawn from the walks is sure to cover it.
     */
    fun sameWalks(first: List<WalkMask>, second: List<WalkMask>): Boolean {
        if (first.size != second.size) return false
        if (first.filter { it.key == null }.map { it.rect } != second.filter { it.key == null }.map { it.rect }) return false
        val before = byKey(first)
        val after = byKey(second)
        if (before.size != after.size) return false
        for ((key, a) in before) {
            val b = after[key] ?: return false
            if (a.map { it.rect } != b.map { it.rect }) return false
        }
        return true
    }

    private fun byKey(masks: List<WalkMask>): LinkedHashMap<Any, ArrayList<WalkMask>> {
        val map = LinkedHashMap<Any, ArrayList<WalkMask>>()
        for (m in masks) {
            val k = m.key ?: continue
            map.getOrPut(k) { ArrayList(1) }.add(m)
        }
        return map
    }

    /**
     * The surface insets of a window copied at its natural size: half the extra size on each axis, when the copy is
     * the root's size plus the same even margin on every side. Null otherwise (a scaled buffer or uneven insets).
     */
    fun symmetricInsets(copyWidth: Int, copyHeight: Int, rootWidth: Int, rootHeight: Int): Pair<Int, Int>? {
        val dx = copyWidth - rootWidth
        val dy = copyHeight - rootHeight
        if (dx < 0 || dy < 0 || dx % 2 != 0 || dy % 2 != 0 || dx != dy) return null
        return dx / 2 to dy / 2
    }

    /** Where a window's bitmap goes on the output, in output pixels (not rounded). */
    fun windowDestination(
        windowX: Int,
        windowY: Int,
        windowWidth: Int,
        windowHeight: Int,
        canvasX: Int,
        canvasY: Int,
        canvasWidth: Int,
        canvasHeight: Int,
        outWidth: Int,
        outHeight: Int,
    ): PxRect {
        val sx = outWidth.toFloat() / canvasWidth
        val sy = outHeight.toFloat() / canvasHeight
        val l = (windowX - canvasX) * sx
        val t = (windowY - canvasY) * sy
        return PxRect(l, t, l + windowWidth * sx, t + windowHeight * sy)
    }
}
