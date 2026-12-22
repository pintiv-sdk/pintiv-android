@file:OptIn(PintivDebugApi::class, PintivCaptureInternalApi::class)

package dev.pintiv.feedback.core

import android.annotation.TargetApi
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Captures the app's visible windows as one masked JPEG.
 *
 * Call [capture] on the main thread; the result comes back on the main thread. The main thread only finds the
 * windows, walks their view trees for masks and starts the copies (and, on the view-draw path, draws). Compositing,
 * masking, scaling and encoding run on pintiv's background thread. Nothing is written to disk. Every failure comes
 * back as [CaptureResult.Unavailable]; nothing is thrown into the app.
 */
public object PintivCapture {
    private val busy = AtomicBoolean(false)
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var workerHandler: Handler? = null

    /** The background thread starts on the first capture, never at app launch. */
    private fun worker(): Handler = workerHandler ?: synchronized(this) {
        workerHandler ?: HandlerThread("pintiv-capture", Process.THREAD_PRIORITY_BACKGROUND).let { t ->
            t.start()
            Handler(t.looper).also { workerHandler = it }
        }
    }

    /** Captures [activity]'s screen with [options] and calls [callback] on the main thread. */
    @JvmStatic
    @JvmOverloads
    public fun capture(activity: Activity, options: CaptureOptions = CaptureOptions(), callback: CaptureCallback) {
        var claimed = false
        try {
            PintivFailSafe.checkFault("capture entry")
            PintivLog.init(activity.applicationInfo)
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { PintivFailSafe.host { callback.onResult(CaptureResult.Unavailable(UnavailableReason.NOT_MAIN_THREAD)) } }
                return
            }
            // After an error of pintiv's own (the fail-safe tripped), nothing is captured until the process restarts: a
            // mask that failed to apply must never let content through.
            if (!PintivSettings.isCaptureEnabled || PintivFailSafe.isTripped) {
                mainHandler.post { PintivFailSafe.host { callback.onResult(CaptureResult.Unavailable(UnavailableReason.DISABLED)) } }
                return
            }
            if (!busy.compareAndSet(false, true)) {
                mainHandler.post { PintivFailSafe.host { callback.onResult(CaptureResult.Unavailable(UnavailableReason.BUSY)) } }
                return
            }
            claimed = true
            Session(activity, options, callback).start()
        } catch (t: Throwable) {
            // Session.start() reports its own failures; this is for anything before it (reported too, unless memory ran out).
            try {
                if (claimed) busy.set(false)
                mainHandler.post { PintivFailSafe.host { callback.onResult(CaptureResult.Unavailable(UnavailableReason.ERROR)) } }
            } catch (_: Throwable) {
            }
            if (t !is OutOfMemoryError) {
                try {
                    PintivFailSafe.caught(PintivFailSafe.Part.CAPTURE, t, "capture entry")
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** True while a capture runs. */
    @JvmStatic
    public val isCapturing: Boolean get() = busy.get()

    private class Shot(val window: CapturedWindow, val method: WindowMethod) {
        @Volatile
        var bitmap: Bitmap? = null

        /** Masks in window pixels, collected before and after the copy. */
        val masks = ArrayList<PxRect>()

        @Volatile
        var copyPending = false

        /** When the copy includes the window's surface insets: where the window's content starts in [bitmap]. */
        @Volatile
        var insetX = -1

        /** The natural copy's size in screen pixels (before it was scaled to output). */
        @Volatile
        var naturalWidth = 0

        @Volatile
        var naturalHeight = 0

        @Volatile
        var insetY = -1

        /** SurfaceViews in this window (video, maps, GL), copied separately and drawn under the window. */
        val surfaces = ArrayList<SurfaceShot>()

        /** TextureViews in this window, drawn over a view-drawn window (a software canvas leaves them blank). */
        var textureViews: List<TextureView> = emptyList()
    }

    /** One SurfaceView: where it is in its window, and its copy. */
    private class SurfaceShot(val view: SurfaceView, val frame: PxRect, val clip: PxRect) {
        @Volatile
        var bitmap: Bitmap? = null

        @Volatile
        var copied = false

        @Volatile
        var copyPending = false
    }

    private class Session(
        private val activity: Activity,
        private val options: CaptureOptions,
        private val callback: CaptureCallback,
    ) {
        private val startNs = SystemClock.elapsedRealtimeNanos()
        private var mainNs = 0L
        private val done = AtomicBoolean(false)
        private val pending = AtomicInteger(0)
        private var shots: List<Shot> = emptyList()
        private var canvasX = 0
        private var canvasY = 0
        private var canvasW = 0
        private var canvasH = 0
        private var outW = 0
        private var outH = 0
        private var liveBitmapBytes = 0L

        @Volatile
        private var peakBitmapBytes = 0L
        private val sources = ComposeMasks.sources()
        private val timeout = PintivFailSafe.runnable(PintivFailSafe.Part.CAPTURE, "capture timeout", Runnable { fail(UnavailableReason.TIMEOUT) })

        private inline fun <T> onMain(block: () -> T): T {
            val t0 = SystemClock.elapsedRealtimeNanos()
            try {
                return block()
            } finally {
                mainNs += SystemClock.elapsedRealtimeNanos() - t0
            }
        }

        fun start() {
            try {
                onMain { begin() }
            } catch (_: OutOfMemoryError) {
                fail(UnavailableReason.ERROR)
            } catch (t: Throwable) {
                failed("capture start", t)
            }
        }

        private fun begin() {
            val found = WindowFinder.find(activity)
            val windows = found.windows
            if (found.reflectionFailed) PintivLog.d("window list unavailable; activity window only")
            if (windows.isEmpty()) return fail(UnavailableReason.NO_WINDOW)
            if (windows.any { it.isSecure }) return fail(UnavailableReason.SECURE_WINDOW)
            val base = windows.firstOrNull { it.isActivityWindow } ?: return fail(UnavailableReason.NO_WINDOW)
            canvasX = base.screenX
            canvasY = base.screenY
            if (windows.size > MAX_WINDOWS) return fail(UnavailableReason.ERROR) // bounded work; fails closed
            canvasW = base.width
            canvasH = base.height
            // Never above 1,600 px, whatever the options say.
            val size = MaskGeometry.outputSize(canvasW, canvasH, options.maxLongEdge.coerceIn(1, MaskGeometry.MAX_LONG_EDGE))
            outW = size.first
            outH = size.second

            val path = resolvePath(options.path)
            shots = windows.map { w ->
                val method = when (path) {
                    CapturePath.PIXEL_COPY_ALL -> WindowMethod.PIXEL_COPY_VIEW
                    CapturePath.PIXEL_COPY_ACTIVITY ->
                        if (w.isActivityWindow) WindowMethod.PIXEL_COPY_WINDOW else WindowMethod.VIEW_DRAW
                    else -> WindowMethod.VIEW_DRAW
                }
                Shot(w, method)
            }

            val collector = MaskCollector(sources, options.hiding)
            val loc = IntArray(2)
            var surfaceCount = 0
            var textureFrames = 0
            for (s in shots) {
                val scan = collector.collect(s.window.root) ?: return fail(UnavailableReason.MASKING_FAILED)
                s.masks.addAll(scan.masks)
                // At most one TextureView frame per capture (a main-thread readback on the view-draw path).
                if (textureFrames < MAX_TEXTURE_FRAMES && scan.textureViews.isNotEmpty()) {
                    s.textureViews = scan.textureViews.take(MAX_TEXTURE_FRAMES - textureFrames)
                    textureFrames += s.textureViews.size
                }
                for (sv in scan.surfaceViews) {
                    if (surfaceCount >= MAX_SURFACES) {
                        PintivLog.d("surface cap reached; extra surfaces left black")
                        break
                    }
                    val clip = MaskCollector.rectOf(sv) ?: continue
                    sv.getLocationInWindow(loc)
                    val frame = PxRect(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + sv.width).toFloat(), (loc[1] + sv.height).toFloat())
                    s.surfaces.add(SurfaceShot(sv, frame, clip))
                    surfaceCount++
                }
            }

            worker().postDelayed(timeout, options.timeoutMillis.coerceAtLeast(1))

            val asyncCopies = shots.count { it.method != WindowMethod.VIEW_DRAW } + surfaceCount
            pending.set(asyncCopies + 1) // +1 until every copy has been started
            for (s in shots) {
                for (sf in s.surfaces) startSurfaceCopy(sf)
                if (done.get()) return
                val w = s.window
                val bw = maxOf(1, Math.round(w.width.toFloat() * outW / canvasW))
                val bh = maxOf(1, Math.round(w.height.toFloat() * outH / canvasH))
                if (s.method == WindowMethod.PIXEL_COPY_VIEW && Build.VERSION.SDK_INT < 34) return fail(UnavailableReason.COPY_FAILED)
                if (s.method == WindowMethod.PIXEL_COPY_WINDOW && Build.VERSION.SDK_INT < 26) return fail(UnavailableReason.COPY_FAILED)
                if (s.method == WindowMethod.PIXEL_COPY_VIEW && !w.isActivityWindow) {
                    // Dialogs and pop-ups: copy the whole surface, with its insets, so their shadows come through.
                    s.copyPending = true
                    Api34.copyViewWithInsets(w.root, worker()) { copy -> onNaturalCopy(s, copy) }
                    continue
                }
                val bmp = allocate(bw, bh) ?: return fail(UnavailableReason.ERROR)
                s.bitmap = bmp
                when (s.method) {
                    WindowMethod.VIEW_DRAW -> {
                        // Owned by the main thread while it draws: a timeout's release() must not recycle it meanwhile.
                        s.copyPending = true
                        val drawn = drawViewTree(s, bmp)
                        s.copyPending = false
                        if (!drawn) return fail(UnavailableReason.COPY_FAILED)
                        if (done.get()) return
                    }
                    WindowMethod.PIXEL_COPY_WINDOW -> {
                        s.copyPending = true
                        val window = activity.window ?: return fail(UnavailableReason.COPY_FAILED)
                        Api26.copyWindow(window, bmp, worker()) { ok -> onCopied(s, ok) }
                    }
                    WindowMethod.PIXEL_COPY_VIEW -> {
                        s.copyPending = true
                        Api34.copyView(w.root, bmp, worker()) { ok -> onCopied(s, ok) }
                    }
                }
            }
            copyFinished() // releases the +1
        }

        /** Main thread: starts one SurfaceView's copy. Never fails the capture: a surface that can't be copied stays black. */
        private fun startSurfaceCopy(sf: SurfaceShot) {
            val bw = maxOf(1, Math.round(sf.view.width.toFloat() * outW / canvasW))
            val bh = maxOf(1, Math.round(sf.view.height.toFloat() * outH / canvasH))
            val valid = try {
                sf.view.holder.surface?.isValid == true
            } catch (_: Throwable) {
                false
            }
            val bmp = if (valid) allocate(bw, bh) else null
            if (bmp == null) {
                copyFinished()
                return
            }
            sf.bitmap = bmp
            sf.copyPending = true
            Api24.copySurface(sf.view, bmp, worker()) { ok ->
                safely {
                    sf.copyPending = false
                    sf.copied = ok
                    if (!ok) PintivLog.d("surface copy failed; left black")
                    copyFinished()
                }
            }
        }

        private fun resolvePath(p: CapturePath): CapturePath = when {
            p == CapturePath.AUTO -> when {
                Build.VERSION.SDK_INT >= 34 -> CapturePath.PIXEL_COPY_ALL
                Build.VERSION.SDK_INT >= 26 -> CapturePath.PIXEL_COPY_ACTIVITY
                else -> CapturePath.VIEW_DRAW
            }
            p == CapturePath.PIXEL_COPY_ALL && Build.VERSION.SDK_INT < 34 -> resolvePath(CapturePath.AUTO)
            p == CapturePath.PIXEL_COPY_ACTIVITY && Build.VERSION.SDK_INT < 26 -> CapturePath.VIEW_DRAW
            else -> p
        }

        private fun allocate(w: Int, h: Int): Bitmap? = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { trackAlloc(it.allocationByteCount.toLong()) }
        } catch (_: Throwable) {
            null
        }

        @Synchronized
        private fun trackAlloc(bytes: Long) {
            liveBitmapBytes += bytes
            if (liveBitmapBytes > peakBitmapBytes) peakBitmapBytes = liveBitmapBytes
        }

        /** Main thread: draws the window's view tree, scaled, into a software bitmap. */
        private fun drawViewTree(s: Shot, bmp: Bitmap): Boolean = try {
            val c = Canvas(bmp)
            c.scale(bmp.width.toFloat() / s.window.width, bmp.height.toFloat() / s.window.height)
            s.window.root.draw(c)
            for (tv in s.textureViews) drawTexture(c, s, tv)
            true
        } catch (_: Throwable) {
            PintivLog.d("view draw failed")
            false
        }

        /** Main thread: a software canvas leaves a TextureView blank, so its current frame is drawn over it. */
        private fun drawTexture(c: Canvas, s: Shot, tv: TextureView) {
            var frame: Bitmap? = null
            try {
                // A frame the user can't see (hidden or transparent) isn't drawn; covering views are a known gap.
                if (!tv.isAvailable || done.get() || !tv.isShown || tv.alpha <= 0f) return
                val clip = MaskCollector.rectOf(tv) ?: return
                val (bw, bh) = MaskGeometry.textureReadSize(tv.width, tv.height, canvasW, canvasH, outW, outH)
                frame = tv.getBitmap(bw, bh) ?: return
                trackAlloc(frame.allocationByteCount.toLong())
                val loc = IntArray(2)
                tv.getLocationInWindow(loc)
                c.save()
                c.clipRect(clip.left, clip.top, clip.right, clip.bottom)
                c.drawBitmap(frame, null, RectF(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + tv.width).toFloat(), (loc[1] + tv.height).toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
                c.restore()
            } catch (_: Throwable) {
                PintivLog.d("texture frame unavailable; left blank")
            } finally {
                frame?.let { recycle(it) }
            }
        }

        /**
         * Worker thread: a dialog's or pop-up's surface, at full size with its insets (the shadow margin, the same on
         * every side). The insets are half the extra size; the window's content starts there.
         */
        private fun onNaturalCopy(s: Shot, copy: Bitmap?) = safely {
            if (copy == null || done.get()) {
                copy?.recycle()
                return@safely onCopied(s, false)
            }
            val w = s.window
            trackAlloc(copy.allocationByteCount.toLong())
            s.naturalWidth = copy.width
            s.naturalHeight = copy.height
            // Equal insets on every side (the shadow margin); anything else (a scaled buffer, manual insets) is drawn
            // into the window's own bounds instead.
            val insets = MaskGeometry.symmetricInsets(copy.width, copy.height, w.width, w.height)
            s.insetX = insets?.first ?: -1
            s.insetY = insets?.second ?: -1
            // Down to output scale at once (this also turns a hardware bitmap into a software one), and drop the
            // full-size copy, so a capture never holds more than one full-size window copy.
            val sw = maxOf(1, Math.round(copy.width.toFloat() * outW / canvasW))
            val sh = maxOf(1, Math.round(copy.height.toFloat() * outH / canvasH))
            val scaled = allocate(sw, sh)
            if (scaled == null) {
                copy.recycle()
                return@safely onCopied(s, false)
            }
            Canvas(scaled).drawBitmap(copy, null, RectF(0f, 0f, sw.toFloat(), sh.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
            recycle(copy)
            s.bitmap = scaled
            onCopied(s, true)
        }

        /** Runs a worker-thread callback; anything it throws ends the capture instead of reaching the app. */
        private inline fun safely(block: () -> Unit) {
            try {
                block()
            } catch (_: OutOfMemoryError) {
                fail(UnavailableReason.ERROR)
            } catch (t: Throwable) {
                failed("capture step", t)
            }
        }

        /**
         * An error of pintiv's own in the capture: the capture ends ([UnavailableReason.ERROR]) and the fail-safe is told
         * (reported, feedback off until the process restarts). Running out of memory only ends the capture.
         */
        private fun failed(site: String, t: Throwable) {
            fail(UnavailableReason.ERROR)
            try {
                PintivFailSafe.caught(PintivFailSafe.Part.CAPTURE, t, site)
            } catch (_: Throwable) {
            }
        }

        /** Worker thread. */
        private fun onCopied(s: Shot, ok: Boolean) = safely {
            s.copyPending = false
            if (!ok) {
                PintivLog.d("pixel copy failed")
                fail(UnavailableReason.COPY_FAILED)
                return@safely
            }
            copyFinished()
        }

        private fun copyFinished() {
            if (pending.decrementAndGet() != 0 || done.get()) return
            // Collect the masks again on the main thread, in case the screen moved between the walk and the copy.
            mainHandler.post {
                try {
                    if (done.get()) return@post
                    onMain {
                        if (shots.any { it.window.isSecure || !it.window.root.isAttachedToWindow }) {
                            return@onMain fail(UnavailableReason.SECURE_WINDOW.takeIf { shots.any { s -> s.window.isSecure } } ?: UnavailableReason.COPY_FAILED)
                        }
                        val collector = MaskCollector(sources, options.hiding)
                        for (s in shots) {
                            val again = collector.collect(s.window.root) ?: return@onMain fail(UnavailableReason.MASKING_FAILED)
                            // The copy may hold any frame between the two walks: each mask spans both positions, and
                            // a different set of masks fails closed.
                            val merged = MaskGeometry.mergeWalks(s.masks, again.masks)
                                ?: return@onMain fail(UnavailableReason.MASKING_FAILED)
                            s.masks.clear()
                            s.masks.addAll(merged)
                        }
                        worker().post { compose() }
                    }
                } catch (_: OutOfMemoryError) {
                    fail(UnavailableReason.ERROR)
                } catch (t: Throwable) {
                    failed("capture masks", t)
                }
            }
        }

        /** Worker thread: composite back to front, painting each window's masks before the next window. */
        private fun compose() {
            if (done.get()) return
            var out: Bitmap? = null
            try {
                val output = allocate(outW, outH) ?: return fail(UnavailableReason.ERROR)
                out = output
                val canvas = Canvas(output)
                canvas.drawColor(Color.BLACK)
                val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
                val surfacePaint = Paint(Paint.FILTER_BITMAP_FLAG)
                val maskPaint = Paint().apply {
                    color = MASK_COLOR
                    style = Paint.Style.FILL
                    isAntiAlias = false
                }
                val painted = ArrayList<MaskRect>()
                // The window manager shows one dim layer, behind the topmost window that asks for it.
                val dimIndex = shots.indexOfLast { it.window.dimBehind > 0f }
                for ((index, s) in shots.withIndex()) {
                    val w = s.window
                    val bmp = s.bitmap ?: return fail(UnavailableReason.COPY_FAILED)
                    if (index == dimIndex) canvas.drawColor(Color.argb(Math.round(w.dimBehind * 255), 0, 0, 0))
                    // SurfaceViews sit under their window, which leaves a transparent hole over them.
                    for (sf in s.surfaces) {
                        val sb = sf.bitmap
                        if (sf.copied && sb != null && !sb.isRecycled) {
                            val clip = MaskGeometry.windowRectToOutputF(sf.clip, w.screenX, w.screenY, canvasX, canvasY, canvasW, canvasH, outW, outH)
                            val dst = MaskGeometry.windowRectToOutputF(sf.frame, w.screenX, w.screenY, canvasX, canvasY, canvasW, canvasH, outW, outH)
                            canvas.save()
                            canvas.clipRect(clip.left, clip.top, clip.right, clip.bottom)
                            canvas.drawBitmap(sb, null, RectF(dst.left, dst.top, dst.right, dst.bottom), surfacePaint)
                            canvas.restore()
                        }
                        releaseSurface(sf)
                    }
                    val d = if (s.insetX >= 0 && s.insetY >= 0) {
                        MaskGeometry.windowDestination(
                            w.screenX - s.insetX, w.screenY - s.insetY, s.naturalWidth, s.naturalHeight,
                            canvasX, canvasY, canvasW, canvasH, outW, outH,
                        )
                    } else {
                        MaskGeometry.windowDestination(
                            w.screenX, w.screenY, w.width, w.height, canvasX, canvasY, canvasW, canvasH, outW, outH,
                        )
                    }
                    bitmapPaint.alpha = Math.round(w.params.alpha.coerceIn(0f, 1f) * 255)
                    canvas.drawBitmap(bmp, null, RectF(d.left, d.top, d.right, d.bottom), bitmapPaint)
                    for (m in s.masks) {
                        val r = MaskGeometry.windowRectToOutput(
                            m, w.screenX, w.screenY, canvasX, canvasY, canvasW, canvasH, outW, outH,
                        ) ?: continue
                        canvas.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), maskPaint)
                        painted.add(r)
                    }
                    release(s)
                }
                if (done.get()) return
                val stream = ByteArrayOutputStream(outW * outH / 4)
                val encoded = output.compress(Bitmap.CompressFormat.JPEG, options.jpegQuality.coerceIn(0, 100), stream)
                if (!encoded) return fail(UnavailableReason.ENCODE_FAILED)
                val jpeg = stream.toByteArray()
                val stats = CaptureStats(
                    windowMethods = shots.map { it.method },
                    masks = painted.distinct(),
                    mainThreadMillis = mainNs / 1e6,
                    totalMillis = (SystemClock.elapsedRealtimeNanos() - startNs) / 1e6,
                    peakBitmapBytes = peakBitmapBytes,
                )
                succeed(CaptureResult.Success(jpeg, outW, outH, stats))
            } catch (_: OutOfMemoryError) {
                fail(UnavailableReason.ERROR)
            } catch (t: Throwable) {
                failed("capture compose", t)
            } finally {
                out?.let { recycle(it) }
            }
        }

        private fun releaseSurface(sf: SurfaceShot) {
            val b = sf.bitmap ?: return
            if (!sf.copyPending) {
                sf.bitmap = null
                recycle(b)
            }
        }

        private fun release(s: Shot) {
            s.surfaces.forEach { releaseSurface(it) }
            val b = s.bitmap ?: return
            // A copy still in flight (after a timeout) may write into the bitmap: leave it to the garbage collector.
            if (!s.copyPending) {
                s.bitmap = null
                recycle(b)
            }
        }

        private fun recycle(b: Bitmap) {
            try {
                synchronized(this) { liveBitmapBytes -= b.allocationByteCount }
                b.recycle()
            } catch (_: Throwable) {
            }
        }

        private fun succeed(r: CaptureResult) = deliver(r)

        fun fail(reason: UnavailableReason) {
            if (reason != UnavailableReason.TIMEOUT || !done.get()) PintivLog.d("capture unavailable: $reason")
            deliver(CaptureResult.Unavailable(reason))
        }

        private fun deliver(r: CaptureResult) {
            if (!done.compareAndSet(false, true)) return
            try {
                worker().removeCallbacks(timeout)
                worker().post { PintivFailSafe.run(PintivFailSafe.Part.CAPTURE, "capture release") { shots.forEach { release(it) } } }
            } catch (_: Throwable) {
            }
            busy.set(false)
            mainHandler.post { PintivFailSafe.host { callback.onResult(r) } }
        }
    }

    private object Api24 {
        fun copySurface(view: SurfaceView, dest: Bitmap, handler: Handler, done: (Boolean) -> Unit) {
            try {
                PixelCopy.request(view, dest, { result -> done(result == PixelCopy.SUCCESS) }, handler)
            } catch (_: Throwable) {
                handler.post { done(false) }
            }
        }
    }

    @TargetApi(26)
    private object Api26 {
        fun copyWindow(window: android.view.Window, dest: Bitmap, handler: Handler, done: (Boolean) -> Unit) {
            try {
                // An explicit source rect in window coordinates: PixelCopy offsets it by the surface insets (the shadow
                // margin around dialogs), so the copy matches the root view's bounds and on-screen position.
                val decor = window.peekDecorView()
                if (decor == null) {
                    handler.post { done(false) }
                    return
                }
                val src = Rect(0, 0, decor.width, decor.height)
                PixelCopy.request(window, src, dest, { result -> done(result == PixelCopy.SUCCESS) }, handler)
            } catch (_: Throwable) {
                handler.post { done(false) }
            }
        }
    }

    @TargetApi(34)
    private object Api34 {
        /** Copies the window's whole surface, insets included, into a bitmap PixelCopy allocates at its natural size. */
        fun copyViewWithInsets(root: android.view.View, handler: Handler, done: (Bitmap?) -> Unit) {
            try {
                val request = PixelCopy.Request.Builder.ofWindow(root).build()
                val executor = Executor { r -> handler.post(r) }
                PixelCopy.request(request, executor) { result ->
                    PintivFailSafe.run(PintivFailSafe.Part.CAPTURE, "capture copy result") {
                        done(if (result.status == PixelCopy.SUCCESS) result.bitmap else null)
                    }
                }
            } catch (_: Throwable) {
                handler.post { done(null) }
            }
        }

        fun copyView(root: android.view.View, dest: Bitmap, handler: Handler, done: (Boolean) -> Unit) {
            try {
                // See copyWindow: the source rect leaves the surface insets out.
                val request = PixelCopy.Request.Builder.ofWindow(root)
                    .setSourceRect(Rect(0, 0, root.width, root.height))
                    .setDestinationBitmap(dest)
                    .build()
                val executor = Executor { r -> handler.post(r) }
                PixelCopy.request(request, executor) { result ->
                    PintivFailSafe.run(PintivFailSafe.Part.CAPTURE, "capture copy result") { done(result.status == PixelCopy.SUCCESS) }
                }
            } catch (_: Throwable) {
                handler.post { done(false) }
            }
        }
    }

    /** At most this many SurfaceViews are copied per capture; any more stay black. */
    private const val MAX_SURFACES = 8

    /** At most this many TextureView frames are read per capture (view-draw path only); any more stay blank. */
    private const val MAX_TEXTURE_FRAMES = 1

    /** A capture with more windows than this returns no screenshot (bounded work and memory). */
    private const val MAX_WINDOWS = 16

    /** The colour of a mask: an opaque mid grey, visible on light and dark screens. */
    internal const val MASK_COLOR: Int = 0xFF5F6368.toInt()
}
