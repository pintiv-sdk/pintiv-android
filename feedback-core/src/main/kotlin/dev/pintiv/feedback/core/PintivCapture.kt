@file:OptIn(PintivDebugApi::class, PintivCaptureInternalApi::class, PintivWrapperApi::class)

package dev.pintiv.feedback.core

import android.annotation.TargetApi
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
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

        /** What the walk before the copy found. */
        var firstWalk: List<WalkMask> = emptyList()

        /** Masks in window pixels: both walks', merged after the copy. */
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

        /**
         * The window couldn't be drawn (a dialog with an image a software canvas can't draw, on Android 8): its area
         * is covered whole instead, and the other windows' copies are kept.
         */
        @Volatile
        var coveredWhole = false

        /**
         * The window's pan as its pixels hold it: a copy of its surface holds the content shifted up by the pan
         * ([WindowPan]); a window drawn from its view tree doesn't.
         */
        val pixelPan: WindowPan.Pan
            get() = if (method == WindowMethod.VIEW_DRAW) WindowPan.NONE else window.pan ?: WindowPan.NONE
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
        private var mainCpuNs = 0L

        /** Which try this is: the walks and the copy are taken again when the masks moved. */
        private var attempt = 0

        /** Walk A of this try, per window root: what [begin]'s walk B must find again. */
        private var walksBefore: Map<android.view.View, List<WalkMask>> = emptyMap()

        /** Each window's pan at walk A: walks B and C must find it again (the pan animates in as the keyboard opens). */
        private var pansBefore: Map<android.view.View, WindowPan.Pan> = emptyMap()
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
            val c0 = Debug.threadCpuTimeNanos()
            try {
                return block()
            } finally {
                mainNs += SystemClock.elapsedRealtimeNanos() - t0
                val c1 = Debug.threadCpuTimeNanos()
                mainCpuNs = if (c0 < 0 || c1 < 0 || mainCpuNs < 0) -1 else mainCpuNs + (c1 - c0)
            }
        }

        /** The content hook's answers for this capture ([PintivContentHook]), or null when no view was asked. */
        private var content: ContentAnswers? = null

        fun start() {
            try {
                // One limit for the whole capture, every try, every frame it waits for and every wait for the
                // content hook's answers included.
                worker().postDelayed(timeout, options.timeoutMillis.coerceAtLeast(1))
                // A change the app made just before (hiding a view in the same click) is drawn first: walk A starts
                // after a frame was drawn, so the copy can't hold a frame older than what the walks see.
                afterFrames(FIRST_FRAMES, 0L, "capture first frame") { askThenWalk() }
            } catch (_: OutOfMemoryError) {
                fail(UnavailableReason.ERROR)
            } catch (t: Throwable) {
                failed("capture start", t)
            }
        }

        /** The registered views on screen in the activity's windows; none when a window is secure (no capture then). */
        private fun viewsToAsk(): List<View> {
            val windows = WindowFinder.find(activity).windows
            if (windows.isEmpty() || windows.any { it.isSecure }) return emptyList()
            return PintivContentHook.registeredViews(windows.map { it.root })
        }

        /**
         * Main thread (inside [onMain]): each try's start. Views a wrapper SDK answers for (a Capacitor web view) are
         * asked first, and walk A waits for their answers (at most PintivContentHook.TIMEOUT_MILLIS) with the main
         * thread free. Every try asks again, so no mask comes from an answer older than the hook's age rule; a missing
         * or stale answer covers the view whole.
         */
        private fun askThenWalk() {
            val asked = viewsToAsk()
            if (asked.isEmpty()) {
                content = null
                walkBeforeBegin()
                return
            }
            asking = true
            try {
                PintivContentHook.ask(asked, PintivContentReason.SCREENSHOT) { answers -> onAnswers(answers) }
            } finally {
                asking = false
            }
        }

        /**
         * True while [askThenWalk] is inside the ask: answers that come back at once (on the main thread, in the ask) are
         * already on the main thread's books ([onMain] around [askThenWalk]); later ones are counted here.
         */
        private var asking = false

        /** Main thread: a try's answers; then its walk A. */
        private fun onAnswers(answers: ContentAnswers) {
            try {
                if (done.get()) return
                content = answers
                PintivContentHook.remember(answers)
                if (asking) walkBeforeBegin() else onMain { walkBeforeBegin() }
            } catch (_: OutOfMemoryError) {
                fail(UnavailableReason.ERROR)
            } catch (t: Throwable) {
                // As start's own: reported, and the fail-safe turns feedback off.
                failed("capture content", t)
            }
        }

        /**
         * Main thread: walk A, the first of each try's three. Each window's masks now, then [begin] (walk B and the copy)
         * [STILL_FRAMES] frames later. A copy can hold a frame older than the walks around it (the copy lagged a fling
         * by about a frame on the emulator), so a try is only trusted when the masks didn't move at all from A to C.
         */
        private fun walkBeforeBegin() {
            // The same content answers as walks B and C, so a screen that holds still matches its own walks.
            val collector = MaskCollector(sources, options.hiding, content, coverMoving = lastTry)
            val walks = HashMap<android.view.View, List<WalkMask>>()
            val pans = HashMap<android.view.View, WindowPan.Pan>()
            for (w in WindowFinder.find(activity).windows.take(MAX_WINDOWS + 1)) {
                val scan = collector.collect(w.root) ?: return fail(UnavailableReason.MASKING_FAILED)
                // A mask that a View animation moves: wait for it to end (another try), or no screenshot.
                if (scan.animating) return moved()
                walks[w.root] = scan.walk
                // The window's pan can't be read for certain: no screenshot, rather than masks in a guessed place.
                pans[w.root] = w.pan ?: return fail(UnavailableReason.MASKING_FAILED)
            }
            walksBefore = walks
            pansBefore = pans
            afterFrames(STILL_FRAMES, 0L, "capture walk") { begin() }
        }

        /** Main thread: runs [block] (on the main thread's books) [frames] frames from now, after [delayMs]. */
        private fun afterFrames(frames: Int, delayMs: Long, site: String, block: () -> Unit) {
            val callback = object : Choreographer.FrameCallback {
                var left = frames

                override fun doFrame(frameTimeNanos: Long) {
                    try {
                        if (done.get()) return
                        if (--left > 0) {
                            Choreographer.getInstance().postFrameCallback(this)
                            return
                        }
                        onMain { block() }
                    } catch (_: OutOfMemoryError) {
                        fail(UnavailableReason.ERROR)
                    } catch (t: Throwable) {
                        failed(site, t)
                    }
                }
            }
            Choreographer.getInstance().postFrameCallbackDelayed(callback, delayMs)
        }

        /**
         * The last try: content a running View animation moves is covered over the whole area it can draw in, rather
         * than waited for again.
         */
        private val lastTry: Boolean get() = attempt + 1 >= MAX_ATTEMPTS

        /** Windows drawn by the GPU in this try ([drawViewTreeByGpu]): at most [MAX_GPU_DRAWS]. */
        private var gpuDraws = 0

        /** Main thread: the screen moved during this try: another, later, or no screenshot when none are left. */
        private fun moved() {
            if (attempt + 1 < MAX_ATTEMPTS) retry() else fail(UnavailableReason.MASKING_FAILED)
        }

        private fun begin() {
            val found = WindowFinder.find(activity)
            val windows = found.windows
            if (found.reflectionFailed) PintivLog.d("window list unavailable; activity window only")
            if (windows.isEmpty()) return fail(UnavailableReason.NO_WINDOW)
            if (windows.any { it.isSecure }) return fail(UnavailableReason.SECURE_WINDOW)
            if (windows.any { it.pan == null }) return fail(UnavailableReason.MASKING_FAILED)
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

            val collector = MaskCollector(sources, options.hiding, content, coverMoving = lastTry)
            val loc = IntArray(2)
            var surfaceCount = 0
            var textureFrames = 0
            for (s in shots) {
                val scan = collector.collect(s.window.root) ?: return fail(UnavailableReason.MASKING_FAILED)
                if (scan.animating) return moved()
                // Walk B: as walk A found it, with the window's pan as it was, or the screen is moving.
                val before = walksBefore[s.window.root]
                if (before == null || !MaskGeometry.sameWalks(before, scan.walk)) return moved()
                if (pansBefore[s.window.root] != s.window.pan) return moved()
                s.firstWalk = scan.walk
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
                    // A surface can be secure (SurfaceView.setSecure), which Android doesn't let an app read back, and
                    // its copy would show it: left black, unless the app opts the view in (pintivMasked = false) or a
                    // wrapper SDK answers for what it draws (a Flutter view; its answer's masks are painted over it).
                    if (!surfaceCopyAllowed(sv)) {
                        PintivLog.d("surface left black (not opted in)")
                        continue
                    }
                    val clip = MaskCollector.rectOf(sv) ?: continue
                    sv.getLocationInWindow(loc)
                    // getLocationInWindow takes the window's pan away; the view tree's own place (as the clip and the
                    // masks have it) is the pan lower.
                    val y = loc[1] + (s.window.pan?.low ?: 0)
                    val frame = PxRect(loc[0].toFloat(), y.toFloat(), (loc[0] + sv.width).toFloat(), (y + sv.height).toFloat())
                    s.surfaces.add(SurfaceShot(sv, frame, clip))
                    surfaceCount++
                }
            }

            walksBefore = emptyMap()
            pansBefore = emptyMap()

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
                        var drawn = drawViewTree(s, bmp)
                        // A software canvas can't draw a hardware bitmap (an image library's): on Android 9 and later
                        // the window is recorded and drawn by the GPU instead.
                        if (!drawn) drawn = drawViewTreeByGpu(s)
                        s.copyPending = false
                        if (!drawn) {
                            // Any other window than the activity's: covered whole, and the rest of the screen kept.
                            if (w.isActivityWindow) return fail(UnavailableReason.COPY_FAILED)
                            PintivLog.d("a window couldn't be drawn; covered whole")
                            s.bitmap?.let { recycle(it) }
                            s.bitmap = null
                            s.coveredWhole = true
                        }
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

        /**
         * Main thread, Android 9 and later: the window's view tree recorded into a [Picture] and drawn by the GPU into a
         * hardware bitmap (which can hold hardware bitmaps), then read back at output size. Replaces [Shot.bitmap].
         */
        private fun drawViewTreeByGpu(s: Shot): Boolean {
            if (Build.VERSION.SDK_INT < 28) return false
            // A GPU render and a read-back on the main thread: at most one per try (and so per capture at most
            // MAX_ATTEMPTS), so the cost stays bounded.
            if (gpuDraws >= MAX_GPU_DRAWS) return false
            gpuDraws++
            val old = s.bitmap ?: return false
            var drawn: Bitmap? = null
            return try {
                drawn = Api28.drawByGpu(s.window.root, old.width, old.height, s.window.width, s.window.height) ?: return false
                trackAlloc(drawn.allocationByteCount.toLong())
                // TextureViews over it, as on the software path, into the read-back copy.
                if (s.textureViews.isNotEmpty()) {
                    val c = Canvas(drawn)
                    c.scale(drawn.width.toFloat() / s.window.width, drawn.height.toFloat() / s.window.height)
                    for (tv in s.textureViews) drawTexture(c, s, tv)
                }
                recycle(old)
                s.bitmap = drawn
                drawn = null
                true
            } catch (_: Throwable) {
                PintivLog.d("window draw by the GPU failed")
                false
            } finally {
                drawn?.let { recycle(it) }
            }
        }

        /**
         * Main thread: whether [sv]'s surface may be copied. Android doesn't let an app read whether a surface is secure
         * (SurfaceView.setSecure), and PixelCopy copies one anyway, so a surface is copied only when the app opts the
         * view in (`pintivMasked = false`) or a wrapper SDK answers for it (its masks cover what it draws).
         */
        private fun surfaceCopyAllowed(sv: SurfaceView): Boolean =
            sv.pintivMasked == false || content?.wasAsked(sv) == true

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
                // The view tree's own place: getLocationInWindow takes the window's pan away, a view-tree draw has none.
                loc[1] += s.window.pan?.low ?: 0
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
                        val first = content
                        val asked = first?.views().orEmpty()
                        if (first == null || asked.isEmpty()) return@onMain walkC(null, emptySet())
                        // The page's answer may be older than the copy: ask again, and trust the try only when the
                        // page's masks are where they were (a page that scrolled or animated since moved them).
                        asking = true
                        val askedAt = SystemClock.uptimeMillis()
                        try {
                            PintivContentHook.ask(asked, PintivContentReason.SCREENSHOT) { second ->
                                // Debug builds only: the second ask's round trip (a number, never the answer).
                                PintivLog.d("content: asked again after the copy, answered in ${SystemClock.uptimeMillis() - askedAt} ms")
                                onSecondAnswers(first, second)
                            }
                        } finally {
                            asking = false
                        }
                    }
                } catch (_: OutOfMemoryError) {
                    fail(UnavailableReason.ERROR)
                } catch (t: Throwable) {
                    failed("capture masks", t)
                }
            }
        }

        /**
         * Main thread: the page's answers after the copy. A view whose masks aren't where the try's first answer had
         * them (or that has no usable answer now, when it had one) moved during the copy: another try; after the last
         * one, the copy is used with those views covered whole.
         */
        private fun onSecondAnswers(first: ContentAnswers, second: ContentAnswers) {
            try {
                if (done.get()) return
                val moved = first.views().filter { v -> !ContentAnswerCheck.sameMasks(first.usable(v), second.usable(v)) }
                if (moved.isNotEmpty() && attempt + 1 < MAX_ATTEMPTS) {
                    PintivLog.d("content: the page moved during the copy; capturing again")
                    if (asking) retry() else onMain { retry() }
                    return
                }
                if (moved.isNotEmpty()) PintivLog.d("content: the page kept moving; its views covered whole")
                if (asking) walkC(first, moved.toSet()) else onMain { walkC(first, moved.toSet()) }
            } catch (_: OutOfMemoryError) {
                fail(UnavailableReason.ERROR)
            } catch (t: Throwable) {
                failed("capture masks", t)
            }
        }

        /**
         * Main thread: walk C, with this try's [answers] (the same as walks A and B, so a screen that held still matches
         * them), then the paint. The views in [coverWhole] (their page kept moving) are painted covered whole.
         */
        private fun walkC(answers: ContentAnswers?, coverWhole: Set<View>) {
            val collector = MaskCollector(sources, options.hiding, answers, coverMoving = lastTry)
            val painter = if (answers != null && coverWhole.isNotEmpty()) {
                MaskCollector(sources, options.hiding, answers.withoutAnswers(coverWhole), coverMoving = lastTry)
            } else {
                null
            }
            for (s in shots) {
                val again = collector.collect(s.window.root) ?: return fail(UnavailableReason.MASKING_FAILED)
                if (again.animating) return moved()
                // Walk C: the masks must be where walks A and B found them, and the window's pan the same. If anything
                // moved, the copy may hold any frame of that motion, older ones included: another try, or no screenshot.
                if (!MaskGeometry.sameWalks(s.firstWalk, again.walk)) return moved()
                if (WindowPan.of(s.window.root) != s.window.pan) return moved()
                val paint = if (painter == null) again else painter.collect(s.window.root) ?: return fail(UnavailableReason.MASKING_FAILED)
                s.firstWalk = emptyList()
                s.masks.clear()
                s.masks.addAll(paint.masks)
            }
            worker().post { compose() }
        }

        /**
         * Main thread, with no copy in flight: drops this try's copies and starts again (walks A, B and C, and the copy),
         * later each time ([RETRY_DELAYS_MS]) so a fling has time to stop. Within the same time limit
         * ([CaptureOptions.timeoutMillis]).
         */
        private fun retry() {
            attempt++
            gpuDraws = 0
            val old = shots
            shots = emptyList()
            old.forEach { release(it) }
            walksBefore = emptyMap()
            pansBefore = emptyMap()
            PintivLog.d("masks moved during the capture; capturing again (try ${attempt + 1} of $MAX_ATTEMPTS)")
            val delay = RETRY_DELAYS_MS.getOrElse(attempt - 1) { RETRY_DELAYS_MS.last() }
            afterFrames(1, delay, "capture retry") { askThenWalk() }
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
                var covered = 0
                for ((index, s) in shots.withIndex()) {
                    val w = s.window
                    if (index == dimIndex) canvas.drawColor(Color.argb(Math.round(w.dimBehind * 255), 0, 0, 0))
                    if (s.coveredWhole) {
                        // A window that couldn't be drawn: its whole area, solid.
                        val whole = MaskGeometry.windowRectToOutput(
                            PxRect(0f, 0f, w.width.toFloat(), w.height.toFloat()), w.screenX, w.screenY, canvasX, canvasY, canvasW, canvasH, outW, outH,
                        )
                        if (whole != null) {
                            canvas.drawRect(whole.left.toFloat(), whole.top.toFloat(), whole.right.toFloat(), whole.bottom.toFloat(), maskPaint)
                            painted.add(whole)
                        }
                        covered++
                        release(s)
                        continue
                    }
                    val bmp = s.bitmap ?: return fail(UnavailableReason.COPY_FAILED)
                    // The masks, surfaces and their clips are in the view tree's places: a copy of a panned window's
                    // surface holds everything the pan higher.
                    val pan = s.pixelPan
                    // SurfaceViews sit under their window, which leaves a transparent hole over them.
                    for (sf in s.surfaces) {
                        val sb = sf.bitmap
                        if (sf.copied && sb != null && !sb.isRecycled) {
                            val clip = MaskGeometry.windowRectToOutputF(sf.clip.offset(0f, -pan.low.toFloat()), w.screenX, w.screenY, canvasX, canvasY, canvasW, canvasH, outW, outH)
                            val dst = MaskGeometry.windowRectToOutputF(sf.frame.offset(0f, -pan.low.toFloat()), w.screenX, w.screenY, canvasX, canvasY, canvasW, canvasH, outW, outH)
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
                            MaskGeometry.shiftForPan(m, pan.low, pan.high), w.screenX, w.screenY, canvasX, canvasY, canvasW, canvasH, outW, outH,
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
                    mainThreadCpuMillis = if (mainCpuNs < 0) -1.0 else mainCpuNs / 1e6,
                    coveredWindows = covered,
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

    @TargetApi(28)
    private object Api28 {
        /**
         * [root] drawn at [w] × [h] (scaled from [rootW] × [rootH]) by the GPU, read back into a software bitmap; null
         * when it can't be.
         */
        fun drawByGpu(root: View, w: Int, h: Int, rootW: Int, rootH: Int): Bitmap? {
            val picture = Picture()
            val c = picture.beginRecording(w, h)
            try {
                c.scale(w.toFloat() / rootW, h.toFloat() / rootH)
                root.draw(c)
            } finally {
                picture.endRecording()
            }
            val gpu = Bitmap.createBitmap(picture)
            return try {
                // Mutable: TextureView frames are drawn over it.
                gpu.copy(Bitmap.Config.ARGB_8888, true)
            } finally {
                gpu.recycle()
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

    /** At most this many tries per capture while the masks move (a list still scrolling); then no screenshot. */
    private const val MAX_ATTEMPTS = 5

    /** How long each new try waits: 50 ms, then 100, 300 and 600 ms (about 1.1 s in all, within the 3 s limit). */
    private val RETRY_DELAYS_MS = longArrayOf(50L, 100L, 300L, 600L)

    /**
     * Frames between walk A and walk B: the copy may show a frame this much older than walk B and still match (the
     * emulator's copy lagged a fling by about one).
     */
    private const val STILL_FRAMES = 2

    /** At most this many windows per try are drawn by the GPU (a main-thread render and read-back each). */
    private const val MAX_GPU_DRAWS = 1

    /** Frames drawn before walk A: what the app changed just before the capture is on screen by then. */
    private const val FIRST_FRAMES = 2

    /** At most this many SurfaceViews are copied per capture; any more stay black. */
    private const val MAX_SURFACES = 8

    /** At most this many TextureView frames are read per capture (view-draw path only); any more stay blank. */
    private const val MAX_TEXTURE_FRAMES = 1

    /** A capture with more windows than this returns no screenshot (bounded work and memory). */
    private const val MAX_WINDOWS = 16

    /** The colour of a mask: an opaque mid grey, visible on light and dark screens. */
    internal const val MASK_COLOR: Int = 0xFF5F6368.toInt()
}
