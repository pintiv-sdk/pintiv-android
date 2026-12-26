package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.CaptureResult
import dev.pintiv.feedback.core.PintivCapture
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import java.lang.ref.WeakReference
import kotlin.math.sqrt

/**
 * The screenshot feedback prompt and shake.
 *
 * - **Screenshot feedback prompt** (`screenshotPrompt`), Android 14 and later only: `Activity.ScreenCaptureCallback`,
 *   registered while each activity is started (the `DETECT_SCREEN_CAPTURE` permission is a normal one: no prompt).
 *   After a system screenshot, a dark banner offers to send this screen for 6 seconds; Send takes pintiv's own masked
 *   capture (never the gallery: nothing here reads the system's screenshot). Older versions: nothing.
 * - **Shake** (`shake`): the accelerometer listener is registered only while an activity is resumed (the app in the
 *   foreground) and only when the config in memory turns shake on for this install; a shake opens feedback.
 *
 * Neither starts any work at app launch: registering the callback stores it. When a screenshot is taken or the device
 * shaken, the config decides as for an open: asked for again (600 ms at most, off the main thread, within the config
 * requests' bounds), or fetched once, as `open()` would, when none is in memory. Main thread. Never throws.
 */
internal object Triggers {
    interface Host {
        val theme: PintivTheme
        fun emit(event: PintivEvent)

        /** pintiv is configured and enabled, not turned off remotely. */
        fun allowed(): Boolean

        /** Feedback (the overlay, the chooser, My feedback or "Go to the screen") is open. */
        fun busy(): Boolean

        /** Whether [activity]'s screen is excluded (no capture there). */
        fun excluded(activity: Activity): Boolean

        /** `Pintiv.open()`, with no second wait for the config ([ensureConfig] asked already). */
        fun open()

        /** Feedback mode on [activity] (pintiv's own masked capture). */
        fun capture(activity: Activity)

        /**
         * The config as an open asks for it: fetched when none is in memory, else asked for again (600 ms at most);
         * [done] runs on the main thread once the newest config is in memory (not at all while an open is waiting).
         */
        fun ensureConfig(done: () -> Unit)
    }

    @Volatile
    var host: Host? = null

    private val main = Handler(Looper.getMainLooper())
    const val BANNER_MILLIS: Long = 6_000
    const val SHAKE_COOLDOWN_MILLIS: Long = 1_500

    // ---- Screenshot feedback prompt ----

    private val callbacks = HashMap<Activity, Any>()

    /** The activities started now (weakly): the callback is registered on them once the prompt is known to be on. */
    private val started = java.util.WeakHashMap<Activity, Unit>()

    /**
     * Whether Android's screenshot detection may be registered: pintiv on and allowed, and the screenshot prompt on in
     * the config in memory, or, until this launch's config, in the last one (kept on the device). Never on a guess:
     * registering makes Android tell the user the app detected their screenshot.
     */
    fun screenCapturePromptOn(): Boolean {
        val h = host ?: return false
        if (!h.allowed()) return false
        return if (FeaturesEnvironment.hasConfig()) {
            FeaturesEnvironment.isOn(Feature.SCREENSHOT_PROMPT)
        } else {
            ScreenshotPromptRules.registerWithoutConfig(LastSettings.kept?.screenshotPrompt)
        }
    }

    /** An activity started: the screenshot callback is registered on it when the prompt is known to be on. */
    fun onActivityStarted(activity: Activity) {
        started[activity] = Unit
        if (screenCapturePromptOn()) register(activity)
    }

    /** The config, the kept settings or pintiv's switches changed: the callbacks follow, on every started activity. */
    fun refreshScreenCaptureCallbacks() {
        if (screenCapturePromptOn()) {
            for (a in started.keys.toList()) if (!a.isFinishing && !a.isDestroyed) register(a)
        } else {
            for (a in callbacks.keys.toList()) unregister(a)
        }
    }

    private fun unregister(activity: Activity) {
        val cb = callbacks.remove(activity) ?: return
        if (Build.VERSION.SDK_INT < 34) return
        try {
            activity.unregisterScreenCaptureCallback(cb as Activity.ScreenCaptureCallback)
        } catch (_: Throwable) {
        }
    }

    private fun register(activity: Activity) {
        if (Build.VERSION.SDK_INT < 34 || host == null) return
        if (callbacks.containsKey(activity)) return
        try {
            val ref = WeakReference(activity)
            val cb = Activity.ScreenCaptureCallback {
                safely("screen captured") { main.post { safely("screen captured") { ref.get()?.let { onScreenCaptured(it) } } } }
            }
            activity.registerScreenCaptureCallback(activity.mainExecutor, cb)
            callbacks[activity] = cb
        } catch (t: Throwable) {
            // No permission (a host that removed it from its manifest) or an old platform: no prompt.
            UiLog.d("screen capture callback: ${t.javaClass.simpleName}")
        }
    }

    fun onActivityStopped(activity: Activity) {
        started.remove(activity)
        if (!callbacks.containsKey(activity)) return
        unregister(activity)
        if (banner?.activity?.get() === activity) removeBanner(dismissed = true)
    }

    /** Whether a trigger may start on [activity] now (enabled, not busy, screen not excluded). */
    private fun canTrigger(activity: Activity): Boolean {
        val h = host ?: return false
        return h.allowed() && !h.busy() && !activity.isFinishing && !activity.isDestroyed && !h.excluded(activity)
    }

    /**
     * A system screenshot: the config decides (fetched once if none is in memory), then the banner. Never while the app
     * holds pintiv's own prompts (`Pintiv.holdsPrompts`): it belongs to that moment, so it's dropped, not kept for later.
     */
    fun onScreenCaptured(activity: Activity) {
        val h = host ?: return
        // No longer allowed (turned off since it was registered): unregistered, so Android stops saying it detects.
        if (!screenCapturePromptOn()) return refreshScreenCaptureCallbacks()
        if (banner != null || PromptHold.held || !canTrigger(activity)) return
        // Weakly: the answer may wait for a config fetch while the activity goes.
        val ref = WeakReference(activity)
        h.ensureConfig {
            safely("screenshot prompt") {
                val a = ref.get() ?: return@safely
                if (banner == null && !PromptHold.held && canTrigger(a) && FeaturesEnvironment.isOn(Feature.SCREENSHOT_PROMPT)) showBanner(a)
            }
        }
    }

    private class Banner(val activity: WeakReference<Activity>, val wm: WindowManager, val root: View, val generation: Int) {
        var thumbnail: Bitmap? = null
    }

    private var banner: Banner? = null
    private var generation = 0

    /** Whether the banner shows (debug API and tests). */
    val isBannerShowing: Boolean get() = banner != null

    private fun showBanner(activity: Activity) {
        val h = host ?: return
        val decor = activity.window?.peekDecorView() ?: return
        if (decor.windowToken == null) return
        val gen = ++generation
        val root = BannerView(activity, onSend = { accept(gen) }, onClose = { removeBanner(dismissed = true, gen) })
        val safe = SafeInsets.of(decor.rootWindowInsets)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            token = decor.windowToken
            gravity = Gravity.BOTTOM
            // Above the navigation bar and the app's own bottom bar.
            y = safe.bottom + activity.dp(APP_BAR_DP)
            title = "pintiv screenshot prompt"
        }
        val wm = activity.windowManager
        try {
            wm.addView(root, lp)
        } catch (t: Throwable) {
            UiLog.w("screenshot prompt failed: ${t.javaClass.simpleName}")
            return
        }
        val b = Banner(WeakReference(activity), wm, root, gen)
        banner = b
        h.emit(PintivEvent.SCREENSHOT_PROMPT_SHOWN)
        if (animationsEnabled(activity)) {
            root.alpha = 0f
            root.translationY = activity.dpF(24f)
            root.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
        main.postDelayed({ safely("prompt timeout") { removeBanner(dismissed = true, gen) } }, BANNER_MILLIS)
        // The thumbnail: pintiv's own masked capture, small, in memory only.
        PintivCapture.capture(activity, ScreenshotHidingEnvironment.options(ScreenshotHidingEnvironment.level())) { result ->
            safely("prompt thumbnail") {
                if (result !is CaptureResult.Success) return@safely
                val jpeg = result.jpeg
                FeedbackFlow.offMain(Runnable {
                    val bmp = try {
                        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 8 })
                    } catch (_: Throwable) {
                        null
                    }
                    FeedbackFlow.onMain(Runnable {
                        val cur = banner
                        if (bmp == null) return@Runnable
                        if (cur == null || cur.generation != gen) {
                            bmp.recycle()
                            return@Runnable
                        }
                        cur.thumbnail = bmp
                        root.setThumbnail(bmp)
                    })
                })
            }
        }
    }

    private fun accept(gen: Int) {
        val b = banner ?: return
        if (b.generation != gen) return
        val activity = b.activity.get()
        host?.emit(PintivEvent.SCREENSHOT_PROMPT_ACCEPTED)
        removeBanner(dismissed = false, gen)
        // Its own masked capture once the banner is gone (the banner's window is excluded from capture anyway), after
        // the thumbnail's capture has finished: one capture runs at a time, and a busy one would make it text-only.
        if (activity != null) captureWhenFree(WeakReference(activity), 0)
    }

    private fun captureWhenFree(ref: WeakReference<Activity>, attempt: Int) {
        main.postDelayed({
            safely("prompt capture") {
                val a = ref.get() ?: return@safely
                if (PintivCapture.isCapturing && attempt < 40) return@safely captureWhenFree(ref, attempt + 1)
                if (canTrigger(a) && FeaturesEnvironment.isOn(Feature.SCREENSHOT_PROMPT)) host?.capture(a)
            }
        }, if (attempt == 0) 0L else 50L)
    }

    fun removeBanner(dismissed: Boolean, gen: Int = generation) {
        val b = banner ?: return
        if (b.generation != gen) return
        banner = null
        try {
            b.wm.removeViewImmediate(b.root)
        } catch (_: Throwable) {
        }
        b.thumbnail?.let {
            (b.root as? BannerView)?.setThumbnail(null)
            it.recycle()
        }
        if (dismissed) host?.emit(PintivEvent.SCREENSHOT_PROMPT_DISMISSED)
    }

    /** The banner's Send and × centers on screen (debug API): "promptSend", "promptClose". */
    fun controlCenterOnScreen(name: String): IntArray? {
        val root = banner?.root as? BannerView ?: return null
        val v = when (name) {
            "promptSend" -> root.send
            "promptClose" -> root.close
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /** The banner: dark, a small thumbnail, the two lines, a pintiv-blue Send pill and ×. */
    @SuppressLint("ViewConstructor")
    private class BannerView(context: Context, onSend: () -> Unit, onClose: () -> Unit) : FrameLayout(context) {
        private val thumb = ImageView(context)
        val send = TextView(context)
        val close = ImageView(context)

        init {
            pintivExcludedFromCapture = true
            setPadding(dp(12), 0, dp(12), 0)
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(INK, dpF(20f))
                elevation = dpF(6f)
                setPadding(dp(10), dp(10), dp(4), dp(10))
                isClickable = true
            }
            thumb.apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(0xFF2A2D4A.toInt(), dpF(6f))
                clipToOutline = true
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            card.addView(thumb, LinearLayout.LayoutParams(dp(36), dp(64)).apply { marginEnd = dp(12) })
            val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(context).apply {
                setText(R.string.pintiv_prompt_title)
                style(Type.LABEL_LARGE, Color.WHITE)
            })
            texts.addView(TextView(context).apply {
                setText(R.string.pintiv_prompt_subtitle)
                style(Type.BODY_SMALL, 0xFFC6C6DA.toInt())
            })
            card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            send.apply {
                setText(R.string.pintiv_prompt_send)
                // Branding's accent of the mode (pintiv's blue without), from the newest config: not an open yet.
                val fill = BrandingEnvironment.latest().let { b ->
                    b.accent(b.night(BrandingEnvironment.systemNight(context))) ?: PintivTheme.DEFAULT_PRIMARY
                }
                style(Type.LABEL_LARGE, BrandColors.onAccent(fill))
                gravity = Gravity.CENTER
                minHeight = dp(40)
                setPadding(dp(18), 0, dp(18), 0)
                background = ripple(rounded(fill, dpF(20f)), rounded(Color.BLACK, dpF(20f)), 0x33FFFFFF)
                isClickable = true
                isFocusable = true
                setOnClickListener { safely("prompt send") { onSend() } }
            }
            card.addView(send, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginStart = dp(8) })
            close.apply {
                setImageDrawable(IconDrawable(context, Icon.CLOSE, 11f, 0xFFC6C6DA.toInt()))
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = context.getString(R.string.pintiv_prompt_close)
                isClickable = true
                isFocusable = true
                background = ripple(null, rounded(Color.BLACK, dpF(24f)), 0x33FFFFFF)
                setOnClickListener { safely("prompt close") { onClose() } }
            }
            card.addView(close, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        }

        fun setThumbnail(b: Bitmap?) = thumb.setImageBitmap(b)
    }

    private const val INK: Int = 0xFF070A2B.toInt()

    /** The app's bottom bar's usual height: the banner sits above it. */
    private const val APP_BAR_DP = 88

    // ---- Shake ----

    private var sensorManager: SensorManager? = null
    private var listening = false
    private var shakeActivity: WeakReference<Activity>? = null
    private val detector = ShakeDetector()

    private val shakeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            safely("shake") {
                val e = event ?: return@safely
                if (e.values.size < 3) return@safely
                if (detector.onSample(e.values[0], e.values[1], e.values[2], SystemClock.elapsedRealtime())) onShake()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** An activity resumed: listen when shake is on for this install (config in memory), else not. */
    fun onActivityResumed(activity: Activity) {
        shakeActivity = WeakReference(activity)
        appContext = activity.applicationContext
        loadShakeMemory()
        refreshShake()
        // The project turned off meanwhile (a `403`), or pintiv's own error: Android's screenshot detection goes.
        refreshScreenCaptureCallbacks()
    }

    // An earlier launch's config said shake is off for this install: no listener before this launch's config.
    private const val SHAKE_OFF_KEY_PREFIX = "shake_off_"

    /** Per project key and server (a hash, never the key itself): another project's "off" never applies here. */
    private fun shakeKey(): String = SHAKE_OFF_KEY_PREFIX + Integer.toHexString((FeedbackFlow.scope ?: "").hashCode())
    private var appContext: Context? = null

    /** null until read (off the main thread, once per process); then whether the last config said shake is off. */
    @Volatile
    private var shakeOffRemembered: Boolean? = null
    private var shakeMemoryLoading = false

    private fun loadShakeMemory() {
        if (shakeOffRemembered != null || shakeMemoryLoading) return
        // Only when it can change anything: pintiv configured and on (one small read per process, off the main thread).
        if (host?.allowed() != true) return
        val ctx = appContext ?: return
        shakeMemoryLoading = true
        val key = shakeKey()
        // On the short-lived settings thread (the tour's), never pintiv's background thread: that one starts only
        // when feedback first opens or a trigger needs it. The launch's read
        // ([shakeMemoryLaunchRead]) may land first: the later answer is dropped.
        val posted = SettingsThread.execute("shake memory") { readShakeMemory(ctx, key) }
        if (!posted) {
            // Couldn't read it: as with nothing remembered.
            shakeMemoryLoading = false
            shakeOffRemembered = false
        }
    }

    /**
     * The launch's read of whether shake is off, for the tour's read of the same file just after launch (on its
     * thread): made on the main thread at configure, with this project's key; null when it has been read already.
     */
    fun shakeMemoryLaunchRead(context: Context): (() -> Unit)? {
        if (shakeOffRemembered != null) return null
        val ctx = context.applicationContext ?: context
        val key = shakeKey()
        return { readShakeMemory(ctx, key) }
    }

    /** The settings thread: reads the remembered "shake off" under [key]; memory takes it on the main thread. */
    private fun readShakeMemory(ctx: Context, key: String) {
        @OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
        val off = dev.pintiv.feedback.net.PintivUiSettings.read(ctx, key) == "1"
        FeedbackFlow.onMain(Runnable {
            // Another project since (its own read follows), or read already: nothing to take.
            if (key != shakeKey() || shakeOffRemembered != null) return@Runnable
            shakeOffRemembered = off
            shakeMemoryLoading = false
            refreshShake()
        })
    }

    /** Remembers this config's answer for the next launch (off the main thread, only when it changed). */
    private fun rememberShake(off: Boolean) {
        if (shakeOffRemembered == off) return
        shakeOffRemembered = off
        val ctx = appContext ?: return
        val key = shakeKey()
        SettingsThread.execute("shake memory write") {
            @OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
            dev.pintiv.feedback.net.PintivUiSettings.write(ctx, key, if (off) "1" else null)
        }
    }

    fun onActivityPaused(activity: Activity) {
        if (shakeActivity?.get() === activity) shakeActivity = null
        stopShake()
    }

    /** The config or pintiv's settings changed: listening follows. */
    fun refreshShake() {
        // A wrapper's development build owns the shake (WrapperShake): no listener, whatever the project says.
        if (WrapperShake.ownedByHost) {
            stopShake()
            return
        }
        val activity = shakeActivity?.get()
        val h = host
        // With a config in memory, its level decides (and is remembered for the next launch). Without one yet, listen
        // and decide on the shake, fetching the config then, as iOS does, unless an earlier launch's config said off.
        val hasConfig = FeaturesEnvironment.hasConfig()
        val configOn = hasConfig && FeaturesEnvironment.isOn(Feature.SHAKE)
        if (hasConfig && FeaturesEnvironment.override == null) rememberShake(!configOn)
        val on = activity != null && h != null && h.allowed() &&
            (if (hasConfig) configOn else ShakeRules.listenWithoutConfig(shakeOffRemembered, LastSettings.kept?.shake))
        if (on && activity != null) startShake(activity) else stopShake()
    }

    private fun startShake(activity: Activity) {
        if (listening) return
        try {
            val sm = sensorManager ?: (activity.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.also { sensorManager = it }
            val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            listening = sm.registerListener(shakeListener, accel, SensorManager.SENSOR_DELAY_UI, main)
            detector.reset()
        } catch (t: Throwable) {
            UiLog.d("shake: ${t.javaClass.simpleName}")
        }
    }

    private fun stopShake() {
        if (!listening) return
        listening = false
        try {
            sensorManager?.unregisterListener(shakeListener)
        } catch (_: Throwable) {
        }
    }

    /** Whether the accelerometer listener is registered (debug API and tests). */
    val isListeningForShake: Boolean get() = listening

    fun onShake() {
        val activity = shakeActivity?.get() ?: return
        val h = host ?: return
        if (!canTrigger(activity)) return
        val ref = WeakReference(activity)
        h.ensureConfig {
            safely("shake") {
                val a = ref.get() ?: return@safely
                if (!FeaturesEnvironment.isOn(Feature.SHAKE)) return@safely refreshShake()
                if (!canTrigger(a)) return@safely
                // `shakeOpened` is counted where this open ends ([ShakeOpenCount]), however long its own wait for the
                // config takes, and only when it opened feedback.
                h.open()
            }
        }
    }

    /** Whether the screen capture callback is registered for [activity] (debug API). */
    fun isPromptRegistered(activity: Activity): Boolean = callbacks.containsKey(activity)

    fun reset() {
        removeBanner(dismissed = true)
        stopShake()
    }

    /** Another project key or server: its own memory of shake is read afresh. */
    fun onScopeChanged() {
        shakeOffRemembered = null
        shakeMemoryLoading = false
        loadShakeMemory()
        // The old project's "on" never registers Android's screenshot detection for the new one.
        refreshScreenCaptureCallbacks()
        refreshShake()
    }
}

/**
 * `shakeOpened`, counted where a shake's open ends: once, when that open opened feedback (the overlay, the chooser or
 * "Go to the screen"). An open that did nothing (pintiv off, no screen, feedback already open, another open still
 * waiting for its config) isn't counted, whatever opens later. Pure, for the JVM tests. Main thread.
 */
internal object ShakeOpenCount {
    /** Runs [open]; for a [shake] whose open took feedback from closed ([busy] false) to open, calls [count] once. */
    inline fun open(shake: Boolean, busy: () -> Boolean, open: () -> Unit, count: () -> Unit) {
        if (!shake) return open()
        val before = busy()
        open()
        if (!before && busy()) count()
    }
}

/**
 * Whether to listen for a shake before this launch's config: only when the last config is known to have said on
 * ([keptOn], kept on the device), and an earlier launch's memory doesn't say off. Unknown is off: the accelerometer
 * never runs for a feature the project may not have turned on.
 */
internal object ShakeRules {
    fun listenWithoutConfig(rememberedOff: Boolean?, keptOn: Boolean?): Boolean = keptOn == true && rememberedOff != true
}

/** Whether to register Android's screenshot detection before this launch's config: only when the last said on. */
internal object ScreenshotPromptRules {
    fun registerWithoutConfig(keptOn: Boolean?): Boolean = keptOn == true
}

/**
 * Shake detection: [HITS] samples over [THRESHOLD_G] g within [WINDOW_MILLIS], then quiet for the cooldown. Pure, for
 * the JVM tests.
 */
internal class ShakeDetector {
    private var first = 0L
    private var hits = 0
    private var last = -Triggers.SHAKE_COOLDOWN_MILLIS

    fun reset() {
        first = 0L
        hits = 0
    }

    fun onSample(x: Float, y: Float, z: Float, nowMillis: Long): Boolean {
        val g = sqrt((x * x + y * y + z * z).toDouble()) / 9.80665
        if (g < THRESHOLD_G) return false
        if (hits == 0 || nowMillis - first > WINDOW_MILLIS) {
            first = nowMillis
            hits = 0
        }
        hits++
        if (hits < HITS || nowMillis - last < Triggers.SHAKE_COOLDOWN_MILLIS) return false
        hits = 0
        last = nowMillis
        return true
    }

    companion object {
        const val THRESHOLD_G: Double = 2.5
        const val HITS: Int = 3
        const val WINDOW_MILLIS: Long = 600
    }
}
