package dev.pintiv.feedback.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.floor

/** Decodes and encodes JPEGs as ARGB pixel arrays: Android's in the SDK, javax.imageio's in JVM tests. */
internal interface ImageCodec {
    /** The image's pixels, or null when it can't be decoded. */
    fun decode(jpeg: ByteArray): Pixels?

    /** A JPEG of [pixels], or null when encoding fails. */
    fun encode(pixels: Pixels, quality: Int): ByteArray?
}

/** ARGB pixels, row by row. */
internal class Pixels(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width > 0 && height > 0 && argb.size == width * height)
    }
}

/**
 * Paints the person's masks into the screenshot before it is sent: the boxes become solid black pixels in a new JPEG,
 * never metadata the server or the team could undo. Runs off the main thread, in memory only.
 */
internal object ScreenshotFinalizer {
    const val MASK_COLOR: Int = 0xFF000000.toInt()
    const val JPEG_QUALITY: Int = 80

    /**
     * The JPEG to upload: [jpeg] itself when there are no masks, else a new JPEG with every mask painted black.
     * Null when it can't be made (the send then fails and can be retried; the unmasked image is never sent instead).
     */
    fun finalize(jpeg: ByteArray, masks: List<NormalizedRect>, codec: ImageCodec): ByteArray? {
        if (masks.isEmpty()) return jpeg
        val px = try {
            codec.decode(jpeg)
        } catch (_: Throwable) {
            null
        } ?: return null
        paint(px, masks)
        return try {
            codec.encode(px, JPEG_QUALITY)
        } catch (_: Throwable) {
            null
        }
    }

    /** Paints each mask black, covering every pixel the box touches. */
    fun paint(px: Pixels, masks: List<NormalizedRect>) {
        for (m in masks) {
            val r = pixelBox(m, px.width, px.height) ?: continue
            for (y in r[1] until r[3]) {
                val row = y * px.width
                java.util.Arrays.fill(px.argb, row + r[0], row + r[2], MASK_COLOR)
            }
        }
    }

    /**
     * The pixels a normalized box covers, rounded outward ([left, top, right, bottom), right and bottom exclusive),
     * kept inside the image; null when it covers none.
     */
    fun pixelBox(m: NormalizedRect, w: Int, h: Int): IntArray? {
        if (!(m.left.isFinite() && m.top.isFinite() && m.right.isFinite() && m.bottom.isFinite())) return null
        // Float noise (0.6f × 10 = 6.0000002) shouldn't grow the box by a pixel: edges within 1/1000 px snap.
        val e = 1e-3
        val l = floor(m.left.toDouble() * w + e).toInt().coerceIn(0, w)
        val t = floor(m.top.toDouble() * h + e).toInt().coerceIn(0, h)
        val r = ceil(m.right.toDouble() * w - e).toInt().coerceIn(0, w)
        val b = ceil(m.bottom.toDouble() * h - e).toInt().coerceIn(0, h)
        return if (r > l && b > t) intArrayOf(l, t, r, b) else null
    }
}

/** Android's codec: BitmapFactory and Bitmap.compress, in memory. */
internal object AndroidImageCodec : ImageCodec {
    override fun decode(jpeg: ByteArray): Pixels? {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        return try {
            val w = bmp.width
            val h = bmp.height
            val argb = IntArray(w * h)
            bmp.getPixels(argb, 0, w, 0, 0, w, h)
            Pixels(w, h, argb)
        } finally {
            bmp.recycle()
        }
    }

    override fun encode(pixels: Pixels, quality: Int): ByteArray? {
        val bmp = Bitmap.createBitmap(pixels.argb, pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        return try {
            val out = ByteArrayOutputStream(256 * 1024)
            if (bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) out.toByteArray() else null
        } finally {
            bmp.recycle()
        }
    }
}
