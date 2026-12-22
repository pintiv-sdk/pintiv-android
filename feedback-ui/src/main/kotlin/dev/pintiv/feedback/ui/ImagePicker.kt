package dev.pintiv.feedback.ui

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import java.io.ByteArrayOutputStream

/**
 * Images on a comment, up to 3. The system Photo Picker, as AndroidX's `PickVisualMedia` picks it
 * (pintiv's UI has no AndroidX): `MediaStore.ACTION_PICK_IMAGES` where the platform has it (Android 13+, and 11–12
 * with the SDK extension), the Play services backport where it's installed (Android 7–12), else the system document
 * picker for images. None needs a storage permission. Each image is shrunk and re-encoded as a JPEG on the SDK's
 * background thread, which drops every metadata block (EXIF, GPS, XMP, ICC), before it's kept in memory or sent.
 */
internal object ImagePicker {
    /** The answer for the one pick under way: the JPEGs made (possibly none), on the main thread. */
    @Volatile
    private var pending: ((List<PickedImage>) -> Unit)? = null

    @Volatile
    private var pendingMax: Int = 0

    /** Opens the picker over [activity] for up to [max] images (1 to 3). False (nothing happens) when it can't. */
    fun launch(activity: Activity, max: Int, done: (List<PickedImage>) -> Unit): Boolean {
        if (max <= 0 || pending != null) return false
        return try {
            pending = done
            pendingMax = max.coerceAtMost(ImageRules.MAX_IMAGES)
            activity.startActivity(Intent(activity, PintivImagePickerActivity::class.java).putExtra(PintivImagePickerActivity.EXTRA_MAX, pendingMax))
            true
        } catch (t: Throwable) {
            UiLog.w("image picker failed: ${t.javaClass.simpleName}")
            pending = null
            false
        }
    }

    /** The picker intent for up to [max] images: the Photo Picker when there is one, else the document picker. */
    fun pickIntent(activity: Activity, max: Int): Intent {
        if (photoPickerAvailable()) {
            return Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                type = "image/*"
                if (max > 1) putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, max)
            }
        }
        // The Play services backport (Android 7 to 12), as AndroidX picks it, when the device has it.
        val gms = Intent(GMS_ACTION_PICK_IMAGES).apply {
            type = "image/*"
            if (max > 1) putExtra(GMS_EXTRA_PICK_IMAGES_MAX, max)
        }
        @Suppress("DEPRECATION")
        val resolved = try {
            activity.packageManager.resolveActivity(gms, 0)
        } catch (_: Throwable) {
            null
        }
        if (resolved != null) return gms
        return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, max > 1)
        }
    }

    private fun photoPickerAvailable(): Boolean = when {
        Build.VERSION.SDK_INT >= 33 -> true
        Build.VERSION.SDK_INT >= 30 -> try {
            android.os.ext.SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2
        } catch (_: Throwable) {
            false
        }
        else -> false
    }

    /**
     * The picker's answer: the URIs (at most [pendingMax]) are read and shrunk off the main thread, then [finished]
     * runs on the main thread. The holder activity waits for it: the picker's read grant ends with that activity.
     */
    fun deliver(resolver: ContentResolver?, uris: List<Uri>, finished: () -> Unit = {}) {
        val done = pending ?: return finished()
        pending = null
        val max = pendingMax
        val chosen = uris.distinct().take(max)
        UiLog.d("images picked: ${chosen.size} of ${uris.size} (max $max)")
        if (resolver == null || chosen.isEmpty()) {
            FeedbackFlow.onMain(Runnable { finished(); done(emptyList()) })
            return
        }
        val posted = FeedbackFlow.offMainPosted(Runnable {
            val out = ArrayList<PickedImage>()
            for (uri in chosen) {
                val img = try {
                    shrink(resolver, uri)
                } catch (t: Throwable) {
                    // A file that can't be read or decoded is left out (logged by kind only, never its name).
                    UiLog.d("image left out: ${t.javaClass.simpleName}")
                    null
                }
                if (img != null) out.add(img)
            }
            UiLog.d("images ready: ${out.size}")
            FeedbackFlow.onMain(Runnable { finished(); done(out) })
        })
        if (!posted) FeedbackFlow.onMain(Runnable { finished(); done(emptyList()) })
    }

    /** The pick ended with nothing (back, an error). */
    fun cancel() = deliver(null, emptyList())

    /**
     * Background thread. Reads the image's size, decodes it straight to at most [ImageRules.MAX_LONG_SIDE] pixels on
     * its long side (16-bit color: a third of the memory of the full image at most), turns it upright from its EXIF
     * orientation, and encodes a new JPEG (no metadata), under [ImageRules.MAX_BYTES]. Null when it can't.
     */
    private fun shrink(resolver: ContentResolver, uri: Uri): PickedImage? = shrink { resolver.openInputStream(uri) }

    /** [shrink] of an image's encoded bytes (the device tests' images: the same path as a picked one). */
    fun shrinkBytes(bytes: ByteArray): PickedImage? = try {
        shrink { java.io.ByteArrayInputStream(bytes) }
    } catch (t: Throwable) {
        UiLog.d("image left out: ${t.javaClass.simpleName}")
        null
    }

    private fun shrink(open: () -> java.io.InputStream?): PickedImage? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // With inJustDecodeBounds the decoder returns no bitmap, only the size (in bounds).
        val stream = open() ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        val plan = ImageRules.plan(bounds.outWidth, bounds.outHeight) ?: return null
        val rotation = try {
            open()?.use { s ->
                ImageRules.rotationFor(android.media.ExifInterface(s).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1))
            } ?: 0
        } catch (_: Throwable) {
            0
        }
        // One buffer at the decoded size: a power-of-two sample only (no decoder scaling, which needs a second).
        val opts = BitmapFactory.Options().apply {
            inSampleSize = plan.sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
            inScaled = false
        }
        var bmp = open()?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        try {
            if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                val turned = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (turned !== bmp) bmp.recycle()
                bmp = turned
            }
            var quality = ImageRules.FIRST_QUALITY
            var bytes: ByteArray
            do {
                val out = ByteArrayOutputStream(ImageRules.encodeBufferHint(bmp.width, bmp.height))
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                bytes = out.toByteArray()
                quality -= 15
            } while (bytes.size > ImageRules.MAX_BYTES && quality >= ImageRules.LAST_QUALITY)
            if (bytes.size > ImageRules.MAX_BYTES) return null
            val (tw, th) = ImageRules.thumbSize(bmp.width, bmp.height)
            // At the thumbnail's own size, createScaledBitmap hands back the same bitmap, which is recycled below:
            // the thumbnail is then a copy, never the bitmap that goes.
            val thumb = if (ImageRules.thumbIsSameSize(bmp.width, bmp.height)) {
                bmp.copy(bmp.config ?: Bitmap.Config.RGB_565, false)
            } else {
                Bitmap.createScaledBitmap(bmp, tw, th, true)
            }
            return PickedImage(bytes, thumb?.takeIf { it !== bmp })
        } finally {
            bmp.recycle()
        }
    }

    private const val GMS_ACTION_PICK_IMAGES = "com.google.android.gms.provider.action.PICK_IMAGES"
    private const val GMS_EXTRA_PICK_IMAGES_MAX = "com.google.android.gms.provider.extra.PICK_IMAGES_MAX"
}

/** An image the person added: the JPEG that's sent, and a small thumbnail for the dock. Memory only. */
internal class PickedImage(val jpeg: ByteArray, val thumbnail: Bitmap?)

/** The images' numbers: how many, how big, how shrunk. Pure, for the JVM unit tests. */
internal object ImageRules {
    const val MAX_IMAGES: Int = 3
    const val MAX_LONG_SIDE: Int = 1280
    const val MAX_BYTES: Int = 2_097_152
    const val FIRST_QUALITY: Int = 85
    const val LAST_QUALITY: Int = 40
    const val THUMB_LONG_SIDE: Int = 160

    /** Refused as the server refuses them: over 16,384 pixels a side or 16 megapixels. */
    const val MAX_SIDE: Int = 16_384
    const val MAX_PIXELS: Long = 16_000_000

    class Plan(val sampleSize: Int)

    /**
     * How to decode a [w] × [h] image to at most [MAX_LONG_SIDE] on its long side in one buffer: the smallest
     * power-of-two sample that gets it there (so the long side lands between half of it and it). Null for an image
     * that can't be read or is over the server's limits.
     */
    fun plan(w: Int, h: Int): Plan? {
        if (w <= 0 || h <= 0 || w > MAX_SIDE || h > MAX_SIDE || w.toLong() * h > MAX_PIXELS) return null
        val long = maxOf(w, h)
        var sample = 1
        while (ceilDiv(long, sample) > MAX_LONG_SIDE) sample *= 2
        return Plan(sample)
    }

    private fun ceilDiv(a: Int, b: Int): Int = (a + b - 1) / b

    /** The long side [plan] decodes to (the decoder rounds a sampled side up). */
    fun decodedLongSide(w: Int, h: Int): Int? {
        val p = plan(w, h) ?: return null
        return ceilDiv(maxOf(w, h), p.sampleSize)
    }

    /** The decoded bitmap's bytes at most (16-bit color; an image with transparency decodes at 32-bit). */
    fun decodedBytes(w: Int, h: Int, alpha: Boolean): Long? {
        val p = plan(w, h) ?: return null
        return ceilDiv(w, p.sampleSize).toLong() * ceilDiv(h, p.sampleSize) * (if (alpha) 4 else 2)
    }

    /** A first size for the JPEG's buffer (about a quarter of the pixels), so it rarely grows and copies. */
    fun encodeBufferHint(w: Int, h: Int): Int = (w.toLong() * h / 4).coerceIn(32_768L, MAX_BYTES.toLong()).toInt()

    /** Whether the thumbnail would be the image's own size (then it must be a copy, not the image itself). */
    fun thumbIsSameSize(w: Int, h: Int): Boolean = thumbSize(w, h) == (w to h)

    /** EXIF orientation to degrees clockwise (mirrored orientations as their rotation; mirroring is rare and harmless). */
    fun rotationFor(orientation: Int): Int = when (orientation) {
        6, 5 -> 90
        3, 4 -> 180
        8, 7 -> 270
        else -> 0
    }

    fun thumbSize(w: Int, h: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 1 to 1
        val s = THUMB_LONG_SIDE.toFloat() / maxOf(w, h)
        return maxOf(1, Math.round(w * s)) to maxOf(1, Math.round(h * s))
    }

    /** How many more may be picked with [have] already added. */
    fun remaining(have: Int): Int = (MAX_IMAGES - have).coerceAtLeast(0)
}

/**
 * Holds the system picker: a translucent, pintiv-only activity that starts it and hands the answer to [ImagePicker].
 * It never shows anything itself, and it's pintiv's own (the flow over the app stays while it's in front).
 */
internal class PintivImagePickerActivity : Activity() {
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The super calls stay outside the guards: the system requires them.
        safely("image picker open") {
            launched = savedInstanceState?.getBoolean(STATE_LAUNCHED, false) ?: false
            if (launched) return@safely
            try {
                launched = true
                @Suppress("DEPRECATION")
                startActivityForResult(ImagePicker.pickIntent(this, pendingMaxOr3()), REQUEST)
            } catch (t: Throwable) {
                UiLog.w("no image picker: ${t.javaClass.simpleName}")
                ImagePicker.cancel()
                finish()
            }
        }
    }

    private fun pendingMaxOr3(): Int = intent?.getIntExtra(EXTRA_MAX, 0)?.takeIf { it > 0 } ?: ImageRules.MAX_IMAGES

    override fun onDestroy() {
        super.onDestroy()
        // Gone for good without an answer (the system finished it): the pick ends with nothing, so another can start.
        safely("image picker destroy") { if (isFinishing) ImagePicker.cancel() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        safely("image picker state") { outState.putBoolean(STATE_LAUNCHED, launched) }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        try {
            UiLog.d("image picker answered: ${if (resultCode == RESULT_OK) "ok" else "cancelled"}")
            val uris = ArrayList<Uri>()
            if (resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
                } else {
                    data.data?.let { uris.add(it) }
                }
            }
            // Read while this activity lives (the grant to the chosen images ends with it), then it goes.
            ImagePicker.deliver(contentResolver, uris) { close() }
        } catch (t: Throwable) {
            failed("image picker answer", t)
            ImagePicker.cancel()
            close()
        }
    }

    private fun close() {
        if (isFinishing) return
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    internal companion object {
        const val REQUEST = 0x7069
        const val STATE_LAUNCHED = "pintiv.launched"
        const val EXTRA_MAX = "pintiv.max"
    }
}
