@file:OptIn(
    dev.pintiv.feedback.net.PintivInternalApi::class,
    dev.pintiv.feedback.core.PintivCaptureInternalApi::class,
)

package dev.pintiv.feedback.ui

import android.annotation.TargetApi
import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ActionMode
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.SearchEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.core.CaptureOptions
import dev.pintiv.feedback.core.CaptureResult
import dev.pintiv.feedback.core.PintivCapture
import dev.pintiv.feedback.core.PintivFailSafe
import dev.pintiv.feedback.core.ScreenshotHiding
import dev.pintiv.feedback.core.UnavailableReason
import dev.pintiv.feedback.net.BuildReviewArea
import dev.pintiv.feedback.net.BuildReviewRef
import dev.pintiv.feedback.net.BuildReviewResult
import dev.pintiv.feedback.net.BuildReviewSavedScreen
import dev.pintiv.feedback.net.BuildReviewTap
import dev.pintiv.feedback.net.PintivNetwork
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/**
 * App Review on Android: the [BuildReviewRecorder] wired to the app (its resumed activity, its windows' taps, pintiv's
 * masked capture, Data Saver) and to the network. Set up by `Pintiv.configure` (hooks only: nothing runs, no thread, no
 * file); it starts only after a config that says so arrives, once feedback was asked to open in this launch.
 */
internal object BuildReview {
    /** What the recorder asks of the `Pintiv` object. Main thread. */
    interface Host {
        fun allowed(): Boolean

        /** No pintiv UI on show (feedback, a chooser, the pick-a-screen pin, a banner, a tip, a config wait). */
        fun pintivUiShowing(): Boolean

        fun inForeground(): Boolean

        fun resumedActivity(): Activity?

        /** The app's name for [activity]'s screen (`setScreen`), else its class's simple name. */
        fun screenName(activity: Activity): String

        fun excluded(name: String): Boolean

        fun emit(event: PintivEvent, properties: PintivEventProperties)
    }

    @Volatile
    var host: Host? = null

    @Volatile
    var appContext: Context? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }

    private val mainScheduler = object : Scheduler {
        override fun post(r: Runnable) {
            main.post(r)
        }

        override fun postDelayed(r: Runnable, delayMillis: Long) {
            main.postDelayed(r, delayMillis)
        }

        override fun cancel(r: Runnable) = main.removeCallbacks(r)
    }

    val recorder: BuildReviewRecorder by lazy { BuildReviewRecorder(AndroidEnv, { SystemClock.elapsedRealtime() }, mainScheduler) }

    /** A config arrived, or `isEnabled` changed (main thread). [hasOpened]: feedback was asked to open in this launch. */
    fun refresh(hasOpened: Boolean) = safely("app review") {
        val config = PintivNetwork.config
        recorder.configArrived(
            config?.reviewBuild,
            remotelyEnabled = config?.enabled == true && !PintivNetwork.isRemotelyDisabled,
            ref = PintivNetwork.reviewBuildRef(),
            scope = PintivNetwork.activeScope,
            hasOpened = hasOpened,
        )
    }

    /** `isEnabled` turned off (main thread). */
    fun stop() = safely("app review stop") { recorder.stop() }

    /** `Pintiv.reset()` (main thread): stops and deletes what waits. */
    fun reset() = safely("app review reset") { recorder.reset() }

    /** An activity resumed: its window's taps are watched while recording. */
    fun onActivityResumed(activity: Activity) = safely("app review resume") {
        if (recorder.isRecording) {
            TapWatch.attach(activity)
            // Back in the foreground: the tick, which stops while the app is in the background, runs again.
            recorder.resume()
        }
    }

    /** App Review's own cleanup failed in this launch: App Review stays off until the app restarts (feedback stays on). */
    @Volatile
    var offForLaunch: Boolean = false
        private set

    /**
     * A failure while App Review cleans up its own watches ([what], pintiv's words): contained to App Review. Feedback
     * stays on (the fail-safe isn't tripped); App Review stays off for the rest of the launch, as its watches may not all
     * be out; the error is logged in debug builds and reported like the fail-safe's (unless the app turned diagnostics
     * off). Never throws.
     */
    fun cleanupFailed(what: String, error: Throwable) {
        offForLaunch = true
        try {
            UiLog.w("$what failed: ${error.javaClass.simpleName}; App Review is off until the app restarts")
        } catch (_: Throwable) {
        }
        try {
            PintivNetwork.reportSdkError(FailSafeParts.of(what).wire, error, what)
        } catch (_: Throwable) {
        }
    }

    /** Tests only: App Review may start again, as in a fresh launch. */
    fun resetForTests() {
        offForLaunch = false
    }

    // --- The environment ---

    private object AndroidEnv : BuildReviewEnv {
        override fun allowed(): Boolean = !offForLaunch && host?.allowed() == true

        override fun inForeground(): Boolean {
            val h = host ?: return false
            return h.inForeground() && h.resumedActivity() != null
        }

        override fun quiet(): Boolean {
            val h = host ?: return false
            val a = h.resumedActivity() ?: return false
            return h.inForeground() && !h.pintivUiShowing() && !a.isFinishing && !a.isDestroyed && a.hasWindowFocus()
        }

        override fun currentKey(): String? {
            val h = host ?: return null
            val a = h.resumedActivity() ?: return null
            return ScreenKeys.key(a, h.screenName(a))
        }

        override fun excluded(key: String): Boolean {
            val h = host ?: return true
            if (h.excluded(key)) return true
            // A key with a fragment: the activity's own name (or the app's name for it) is excluded too.
            val base = key.substringBefore(ScreenKeys.SEPARATOR)
            return base != key && h.excluded(base)
        }

        /** Data Saver, read at most every [DATA_SAVER_MILLIS] (it's a call into the system): the ticks read the copy. */
        private var dataSaverValue = false
        private var dataSaverAt = Long.MIN_VALUE / 2

        override fun dataSaver(): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (now - dataSaverAt >= DATA_SAVER_MILLIS) {
                dataSaverAt = now
                dataSaverValue = try {
                    val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    cm != null && cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
                } catch (_: Throwable) {
                    false
                }
            }
            return dataSaverValue
        }

        override fun touching(): Boolean = TapWatch.touching(SystemClock.elapsedRealtime())

        override fun observeTaps(on: Boolean) {
            if (!on) return TapWatch.detachAll()
            host?.resumedActivity()?.let { TapWatch.attach(it) }
        }

        override fun capture(maxEdge: Int, done: (BuildReviewShot) -> Unit) {
            val a = host?.resumedActivity() ?: return done(BuildReviewShot.None(retry = true))
            // Always at least `standard` (the strictest level): sensitive fields, the app's own marks, web views.
            val options = CaptureOptions(maxLongEdge = maxEdge, jpegQuality = JPEG_QUALITY).withScreenshotHiding(ScreenshotHiding.STANDARD)
            PintivCapture.capture(a, options) { r ->
                safely("app review capture") {
                    when (r) {
                        is CaptureResult.Success -> done(BuildReviewShot.Jpeg(r.jpeg))
                        is CaptureResult.Unavailable -> done(BuildReviewShot.None(retry = r.reason == UnavailableReason.BUSY))
                    }
                }
            }
        }

        override fun scope(): String? = PintivNetwork.activeScope

        override fun sendScreen(scope: String, ref: BuildReviewRef, key: String, jpeg: ByteArray?, done: (BuildReviewResult) -> Unit) =
            PintivNetwork.reviewBuildScreen(scope, ref, key, jpeg) { r -> safely("app review answer") { done(r) } }

        override fun sendTaps(scope: String, ref: BuildReviewRef, from: String, taps: List<BuildReviewTap>, done: (BuildReviewResult) -> Unit) =
            PintivNetwork.reviewBuildTaps(scope, ref, from, taps) { r -> safely("app review answer") { done(r) } }

        override fun outboxSave(scope: String, ref: BuildReviewRef, key: String, jpeg: ByteArray) =
            PintivNetwork.reviewOutboxSave(scope, ref, key, jpeg, null)

        override fun outboxItems(scope: String, done: (List<BuildReviewSavedScreen>) -> Unit) =
            PintivNetwork.reviewOutboxItems(scope) { items -> safely("app review outbox") { done(items) } }

        override fun outboxImage(item: BuildReviewSavedScreen, done: (ByteArray?) -> Unit) =
            PintivNetwork.reviewOutboxImage(item) { jpeg -> safely("app review outbox") { done(jpeg) } }

        override fun outboxDelete(id: String) = PintivNetwork.reviewOutboxDelete(id)

        override fun outboxClear() = PintivNetwork.reviewOutboxClear()

        override fun emit(skip: BuildReviewSkip?) {
            val h = host ?: return
            if (skip == null) {
                h.emit(PintivEvent.BUILD_REVIEW_CAPTURE_SAVED, PintivEventProperties.NONE)
            } else {
                h.emit(PintivEvent.BUILD_REVIEW_CAPTURE_SKIPPED, PintivEventProperties(reason = skip.wire))
            }
        }
    }

    /** Lighter than feedback's 80: the team clicks through the screens, it doesn't zoom into them. */
    const val JPEG_QUALITY: Int = 70

    /** How long a Data Saver reading is used before it's read again. */
    const val DATA_SAVER_MILLIS: Long = 5_000
}

/**
 * A screen's key for App Review: the app's name for it (`Pintiv.setScreen`), else its activity's class and, in an app of
 * AndroidX fragments, the fragment on show (`HomeActivity/SettingsFragment`). Never text read from the screen.
 */
internal object ScreenKeys {
    const val SEPARATOR: Char = '/'

    /** [name] is the app's name for the screen, or the activity's class's simple name when it gave none. */
    fun key(activity: Activity, name: String): String {
        val simple = activity.javaClass.simpleName
        if (name != simple) return name
        val base = simple.ifEmpty { activity.javaClass.name }
        val fragment = Fragments.visibleLeaf(activity)?.let { f -> f.javaClass.simpleName.ifEmpty { f.javaClass.name } }
        return if (fragment == null) base else base + SEPARATOR + fragment
    }

    /** [base] and a fragment's class name as a key (pure: for the tests). */
    fun join(base: String, fragment: String?): String = if (fragment == null) base else base + SEPARATOR + fragment
}

/**
 * The AndroidX fragment on show, read by reflection (pintiv has no AndroidX dependency): the deepest visible fragment of
 * the activity's `getSupportFragmentManager()`, at most [MAX_DEPTH] levels down. Null without AndroidX fragments, or on
 * any failure. Main thread; a few reflective calls per screen.
 */
internal object Fragments {
    private const val MAX_DEPTH = 8
    private const val MAX_FRAGMENTS = 64

    private val methods = HashMap<Pair<Class<*>, String>, Method?>()

    private fun method(c: Class<*>, name: String): Method? = methods.getOrPut(c to name) {
        try {
            c.getMethod(name)
        } catch (_: Throwable) {
            null
        }
    }

    fun visibleLeaf(activity: Activity): Any? = leafOf(activity)

    /** [host]'s fragment on show (an object with `getSupportFragmentManager()`; pure, for the tests). */
    fun leafOf(host: Any): Any? = try {
        val fm = method(host.javaClass, "getSupportFragmentManager")?.invoke(host)
        if (fm == null) null else leaf(fm, 0)
    } catch (_: Throwable) {
        null
    }

    private fun leaf(fm: Any, depth: Int): Any? {
        if (depth >= MAX_DEPTH) return null
        val list = method(fm.javaClass, "getFragments")?.invoke(fm) as? List<*> ?: return null
        for (f in list.takeLast(MAX_FRAGMENTS).asReversed()) {
            if (f == null) continue
            val visible = method(f.javaClass, "isVisible")?.invoke(f) as? Boolean ?: false
            if (!visible) continue
            // A pager's page kept off screen is attached and "visible": only the one the person is on is resumed (and,
            // with the old pagers, has the user-visible hint).
            val resumed = method(f.javaClass, "isResumed")?.invoke(f) as? Boolean ?: true
            val hint = method(f.javaClass, "getUserVisibleHint")?.invoke(f) as? Boolean ?: true
            if (!resumed || !hint) continue
            val child = method(f.javaClass, "getChildFragmentManager")?.invoke(f)?.let { leaf(it, depth + 1) }
            return child ?: f
        }
        return null
    }
}

/**
 * Watches the taps on the app's activity windows, for App Review's "which tap led to the next screen": a pass-through
 * [Window.Callback] that only looks at touches (never consumes, delays or changes one) and gives everything else to the
 * app's own callback. On only while App Review records (a tester build with the setting on), off again when it stops.
 */
internal object TapWatch {
    /** Every window's one watcher (another library may have wrapped it since: it still gets the touches through it). */
    private val watched = WeakWatches<Window, Watcher>()

    @Volatile
    private var down = false

    @Volatile
    private var lastMotionAt = Long.MIN_VALUE / 2

    /** A finger is down, or moved in the last [SETTLE_AFTER_MOTION_MILLIS] (a scroll, a fling's start). */
    fun touching(now: Long): Boolean = down || now - lastMotionAt < SETTLE_AFTER_MOTION_MILLIS

    fun attach(activity: Activity) = safely("tap watch") {
        val window = activity.window ?: return@safely
        val existing = watched[window]
        if (existing != null) {
            // Ours is still in the chain (on top, or under a wrapper another library added since): never a second one.
            existing.active = true
            return@safely
        }
        val app = window.callback ?: return@safely
        val w = Watcher(app, WeakReference(activity), ViewConfiguration.get(activity).scaledTouchSlop.toFloat())
        window.callback = w.callback
        watched[window] = w
    }

    /**
     * Takes every watch off (App Review stopped). Windows may come and go meanwhile (an activity destroyed, its window
     * collected): the walk never throws for that, and never leaves a watch on. A failure here is App Review's own
     * cleanup's: it is contained to App Review ([BuildReview.cleanupFailed]), and feedback stays on.
     */
    fun detachAll() {
        val failure = try {
            PintivFailSafe.checkFault("tap watch")
            watched.detachAll(
                stop = { w -> w.active = false },
                // Put the app's callback back when nothing replaced ours since. Else ours stays in the chain, passing
                // everything through, and stays known here: a later start turns it back on instead of adding another.
                restore = { window, w ->
                    if (window.callback === w.callback) {
                        window.callback = w.app
                        true
                    } else {
                        false
                    }
                },
            )
        } catch (t: Throwable) {
            t
        }
        down = false
        if (failure != null) BuildReview.cleanupFailed("tap watch detach", failure)
    }

    const val SETTLE_AFTER_MOTION_MILLIS: Long = 400
    private const val MAX_TAP_MILLIS: Long = 1_000

    /** One window's watcher: [callback] is what is installed; it shows the touches to [observe]. */
    internal class Watcher(
        app: Window.Callback,
        private val activity: WeakReference<Activity>,
        private val slop: Float,
    ) {
        private val passThrough = PassThroughWindowCallback(app) { onTouch(it) }

        /** The callback ours passes everything to. */
        val app: Window.Callback get() = passThrough.app

        /** What is installed as the window's callback. */
        val callback: Window.Callback get() = passThrough.callback

        var active: Boolean
            get() = passThrough.active
            set(value) {
                passThrough.active = value
            }

        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L
        private var moved = false

        private fun onTouch(event: MotionEvent) {
            val e = event
            val now = SystemClock.elapsedRealtime()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down = true
                    moved = false
                    downX = e.rawX
                    downY = e.rawY
                    downAt = now
                    lastMotionAt = now
                }
                MotionEvent.ACTION_MOVE -> {
                    lastMotionAt = now
                    if (Math.abs(e.rawX - downX) > slop || Math.abs(e.rawY - downY) > slop) moved = true
                }
                MotionEvent.ACTION_POINTER_DOWN -> moved = true
                MotionEvent.ACTION_CANCEL -> {
                    down = false
                    lastMotionAt = now
                }
                MotionEvent.ACTION_UP -> {
                    down = false
                    lastMotionAt = now
                    if (!moved && now - downAt <= MAX_TAP_MILLIS) tapped(e.rawX, e.rawY)
                }
            }
        }

        /** A tap at [x], [y] on screen: the element under it, as fractions of the window, for the recorder. */
        private fun tapped(x: Float, y: Float) {
            if (!BuildReview.recorder.isRecording) return
            val a = activity.get() ?: return
            val h = BuildReview.host ?: return
            val decor = a.window?.peekDecorView() ?: return
            val area = TapTargets.area(decor, x, y) ?: return
            BuildReview.recorder.tapped(ScreenKeys.key(a, h.screenName(a)), area)
        }
    }
}

/**
 * The element a tap landed on: the deepest visible clickable view under the point, when it covers at most half the
 * window; else a 48 dp square around the point (Compose, a custom view). Frames only, never text. Main thread; a
 * bounded walk ([MAX_VIEWS] views).
 */
internal object TapTargets {
    private const val MAX_VIEWS = 3_000
    private const val MAX_SHARE = 0.5
    private const val FALLBACK_DP = 48f

    fun area(decor: View, x: Float, y: Float): BuildReviewArea? {
        val origin = IntArray(2)
        decor.getLocationOnScreen(origin)
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return null
        val lx = x - origin[0]
        val ly = y - origin[1]
        val hit = clickableAt(decor, x, y)
        val r = if (hit != null && hit.width().toLong() * hit.height() <= MAX_SHARE * w * h) {
            floatArrayOf(hit.left - origin[0].toFloat(), hit.top - origin[1].toFloat(), hit.right - origin[0].toFloat(), hit.bottom - origin[1].toFloat())
        } else {
            val half = FALLBACK_DP * decor.resources.displayMetrics.density / 2f
            square(lx, ly, half, w, h)
        }
        return BuildReviewArea.fractions(r[0], r[1], r[2], r[3], w, h)
    }

    /** A square of side 2 × [half] centered on [x], [y], moved inside a [w] × [h] window. Pure. */
    fun square(x: Float, y: Float, half: Float, w: Int, h: Int): FloatArray {
        val side = minOf(2 * half, w.toFloat(), h.toFloat())
        val left = (x - side / 2).coerceIn(0f, w - side)
        val top = (y - side / 2).coerceIn(0f, h - side)
        return floatArrayOf(left, top, left + side, top + side)
    }

    private fun clickableAt(root: View, x: Float, y: Float): android.graphics.Rect? {
        var best: android.graphics.Rect? = null
        var visited = 0
        val loc = IntArray(2)
        fun visit(v: View) {
            if (visited++ > MAX_VIEWS || v.visibility != View.VISIBLE || v.alpha <= 0.01f) return
            v.getLocationOnScreen(loc)
            if (x < loc[0] || y < loc[1] || x >= loc[0] + v.width || y >= loc[1] + v.height) return
            if ((v.isClickable || v.isLongClickable) && v.isEnabled) {
                best = android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
            }
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) {
                    val before = best
                    visit(v.getChildAt(i) ?: continue)
                    // The topmost child under the point wins: stop at the first that found something.
                    if (best !== before) return
                }
            }
        }
        visit(root)
        return best
    }
}
