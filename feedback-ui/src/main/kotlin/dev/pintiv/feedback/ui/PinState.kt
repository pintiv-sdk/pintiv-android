package dev.pintiv.feedback.ui

/**
 * The pin on a screenshot of [width] × [height] image pixels: none or one, kept inside the image. Pure, so it runs
 * in plain JVM unit tests.
 */
internal class PinState(val width: Int, val height: Int) {
    var pin: ImagePoint? = null
        private set

    val hasPin: Boolean get() = pin != null

    /** Places the pin at [p], or moves it there when there is one. Points outside the image are clamped to it. */
    fun place(p: ImagePoint) {
        pin = clampToImage(p)
    }

    /** Moves the pin by ([dx], [dy]) image pixels, kept inside the image. False when there's no pin. */
    fun moveBy(dx: Float, dy: Float): Boolean {
        val p = pin ?: return false
        pin = clampToImage(ImagePoint(p.x + dx, p.y + dy))
        return true
    }

    /** Moves the pin by a fraction of the image's size on each axis (the accessibility actions' steps). */
    fun step(fx: Float, fy: Float): Boolean = moveBy(fx * width, fy * height)

    /** Removes the pin. False when there was none. */
    fun remove(): Boolean {
        val had = pin != null
        pin = null
        return had
    }

    fun normalized(): NormalizedPoint? = pin?.let { OverlayGeometry.normalize(it, width, height) }

    private fun clampToImage(p: ImagePoint): ImagePoint {
        val x = if (p.x.isFinite()) p.x.coerceIn(0f, width.toFloat()) else width / 2f
        val y = if (p.y.isFinite()) p.y.coerceIn(0f, height.toFloat()) else height / 2f
        return ImagePoint(x, y)
    }

    companion object {
        /** One accessibility step: 2% of the image. */
        const val STEP: Float = 0.02f
    }
}
