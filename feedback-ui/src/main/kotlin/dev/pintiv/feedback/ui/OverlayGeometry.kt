package dev.pintiv.feedback.ui

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * The overlay's coordinate math, free of Android types so it runs in plain JVM unit tests.
 *
 * Spaces, all in physical pixels:
 * - image: the masked screenshot's own pixels, (0, 0) at its top-left corner;
 * - view: the overlay's root view, (0, 0) at its top-left corner (the overlay window covers the whole screen,
 *   under the system bars and display cutouts);
 * - normalized: image pixels divided by the image's size, 0 to 1, rounded to four decimals.
 */
internal data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val isEmpty: Boolean get() = !(right > left && bottom > top)
    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom
}

/** A uniform scale and a translation: view = image × [scale] + ([tx], [ty]). No rotation. */
internal data class Transform(val scale: Float, val tx: Float, val ty: Float) {
    fun toViewX(ix: Float): Float = ix * scale + tx
    fun toViewY(iy: Float): Float = iy * scale + ty
    fun toImageX(vx: Float): Float = (vx - tx) / scale
    fun toImageY(vy: Float): Float = (vy - ty) / scale

    /** The same transform moved down by [dy] view pixels (the sheet shift, negative to move up). */
    fun shiftedY(dy: Float): Transform = Transform(scale, tx, ty + dy)

    /** Where an image of [w] × [h] pixels lands in the view. */
    fun imageBox(w: Int, h: Int): Box = Box(tx, ty, tx + w * scale, ty + h * scale)
}

/** A point in image pixels. */
internal data class ImagePoint(val x: Float, val y: Float)

/** A point normalized to the image, 0 to 1 on each axis, rounded to four decimals. */
internal data class NormalizedPoint(val x: Double, val y: Double)

internal object OverlayGeometry {
    const val MIN_ZOOM: Float = 1f
    const val MAX_ZOOM: Float = 5f

    /** View pixels outside the image that still count as on it (see [viewToImage]). */
    const val EDGE_SLOP: Float = 2f

    /** The largest uniform scale that fits [w] × [h] inside [box], centered. */
    fun fitCenter(w: Int, h: Int, box: Box): Transform {
        require(w > 0 && h > 0 && !box.isEmpty)
        val s = min(box.width / w, box.height / h)
        return Transform(s, box.left + (box.width - w * s) / 2f, box.top + (box.height - h * s) / 2f)
    }

    /**
     * The resting transform: the screenshot drawn exactly where the activity's window was ([canvas], in view
     * pixels), so the frozen screen lines up with the live one. Falls back to fitting the whole [view] when the
     * window's box isn't usable (after a rotation or resize, or when it lies mostly outside the view).
     */
    fun baseTransform(w: Int, h: Int, canvas: Box?, view: Box): Transform {
        if (canvas != null && !canvas.isEmpty) {
            val inside = Box(max(canvas.left, view.left), max(canvas.top, view.top), min(canvas.right, view.right), min(canvas.bottom, view.bottom))
            val sameAspect = kotlin.math.abs(canvas.width / canvas.height - w.toFloat() / h) < 0.02f
            if (!inside.isEmpty && inside.width >= canvas.width * 0.9f && inside.height >= canvas.height * 0.9f && sameAspect) {
                return fitCenter(w, h, canvas)
            }
        }
        return fitCenter(w, h, view)
    }

    /**
     * Zooms [t] by [factor] about the view point ([fx], [fy]), keeping the zoom between [MIN_ZOOM] and [MAX_ZOOM]
     * times [base], then keeps the image over the base box ([clamp]).
     */
    fun zoom(t: Transform, base: Transform, factor: Float, fx: Float, fy: Float, w: Int, h: Int): Transform {
        if (!factor.isFinite() || factor <= 0f) return t
        val target = (t.scale * factor).coerceIn(base.scale * MIN_ZOOM, base.scale * MAX_ZOOM)
        val f = target / t.scale
        return clamp(Transform(target, fx - (fx - t.tx) * f, fy - (fy - t.ty) * f), base, w, h)
    }

    /** Moves [t] by ([dx], [dy]) view pixels, then [clamp]s it. */
    fun pan(t: Transform, base: Transform, dx: Float, dy: Float, w: Int, h: Int): Transform =
        clamp(Transform(t.scale, t.tx + dx, t.ty + dy), base, w, h)

    /**
     * Keeps a zoomed image covering the box it rests in (no empty margin opens on a side), and a transform at the
     * base scale exactly at the base.
     */
    fun clamp(t: Transform, base: Transform, w: Int, h: Int): Transform {
        val scale = t.scale.coerceIn(base.scale * MIN_ZOOM, base.scale * MAX_ZOOM)
        val b = base.imageBox(w, h)
        val cw = w * scale
        val ch = h * scale
        return Transform(scale, between(t.tx, b.right - cw, b.left), between(t.ty, b.bottom - ch, b.top))
    }

    /**
     * [v] kept between [a] and [b], in either order. At the base zoom the two bounds are equal in exact arithmetic but
     * float rounding can swap them, and `coerceIn` would throw on the inverted range.
     */
    fun between(v: Float, a: Float, b: Float): Float {
        val lo = min(a, b)
        val hi = max(a, b)
        if (!v.isFinite()) return lo
        return if (v < lo) lo else if (v > hi) hi else v
    }

    /** The zoom and pan of [t] relative to [base], so they survive a new base (a resize). */
    fun relative(t: Transform, base: Transform, w: Int, h: Int): Relative {
        val b = base.imageBox(w, h)
        return Relative(t.scale / base.scale, (t.tx - b.left) / b.width, (t.ty - b.top) / b.height)
    }

    /** [r] applied to a new [base]. */
    fun fromRelative(r: Relative, base: Transform, w: Int, h: Int): Transform {
        val b = base.imageBox(w, h)
        return clamp(Transform(base.scale * r.zoom, b.left + r.panX * b.width, b.top + r.panY * b.height), base, w, h)
    }

    data class Relative(val zoom: Float, val panX: Float, val panY: Float) {
        companion object {
            val NONE: Relative = Relative(1f, 0f, 0f)
        }
    }

    /**
     * The image point under the view point ([vx], [vy]), given the content transform [t] and the sheet [shift];
     * null when it's outside the image.
     */
    fun viewToImage(vx: Float, vy: Float, t: Transform, shift: Float, w: Int, h: Int): ImagePoint? {
        val s = t.shiftedY(shift)
        val ix = s.toImageX(vx)
        val iy = s.toImageY(vy)
        if (!ix.isFinite() || !iy.isFinite()) return null
        // The image's size was rounded to whole pixels, so its box may fall short of the screen's edge by a fraction
        // of a pixel: a tap within EDGE_SLOP view pixels of the image counts, clamped onto it.
        val slop = EDGE_SLOP / t.scale
        if (ix < -slop || iy < -slop || ix > w + slop || iy > h + slop) return null
        return ImagePoint(ix.coerceIn(0f, w.toFloat()), iy.coerceIn(0f, h.toFloat()))
    }

    /** Where image point [p] is in the view. */
    fun imageToView(p: ImagePoint, t: Transform, shift: Float): Pair<Float, Float> {
        val s = t.shiftedY(shift)
        return s.toViewX(p.x) to s.toViewY(p.y)
    }

    /** [p] as 0–1 fractions of the image, rounded to four decimals, clamped to the image. */
    fun normalize(p: ImagePoint, w: Int, h: Int): NormalizedPoint =
        NormalizedPoint(round4((p.x / w).toDouble()), round4((p.y / h).toDouble()))

    fun round4(v: Double): Double {
        if (!v.isFinite()) return 0.0
        return (v.coerceIn(0.0, 1.0) * 10_000).roundToLong() / 10_000.0
    }

    /**
     * How far to move the image up (a negative number, or 0) so a pin whose tip is at [tipY] (view pixels, before any
     * shift) stays visible above the sheet: its tip at least [margin] above [visibleBottom] (the sheet's top edge),
     * and its head ([pinHeight] tall) below [visibleTop] (the top of the safe area) when both can't hold.
     */
    fun sheetShift(tipY: Float, pinHeight: Float, visibleTop: Float, visibleBottom: Float, margin: Float): Float {
        var shift = min(0f, visibleBottom - margin - tipY)
        val lowest = visibleTop + pinHeight - tipY
        if (shift < lowest) shift = min(0f, lowest)
        return shift
    }

    /**
     * Whether the view point ([x], [y]) touches the pin whose tip is at ([tipX], [tipY]): the pin's own box
     * ([pinWidth] × [pinHeight], the tip at its bottom center), grown to at least [minTouch] on each axis.
     */
    fun hitsPin(x: Float, y: Float, tipX: Float, tipY: Float, pinWidth: Float, pinHeight: Float, minTouch: Float): Boolean {
        val w = max(pinWidth, minTouch)
        val h = max(pinHeight, minTouch)
        val cy = tipY - pinHeight / 2f
        return x >= tipX - w / 2f && x <= tipX + w / 2f && y >= cy - h / 2f && y <= cy + h / 2f
    }
}
