@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.pintiv.feedback.net.PintivUiSettings
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The tour's state in the SDK's one settings file (`pintiv_sdk.xml`, under `ui_tour`): visits, tips seen, the last
 * config's tour switches. Never personal data. Read and written on one short-lived background thread, in order (a write
 * never lands before an earlier one); the thread ends when idle, so nothing of pintiv keeps running after launch.
 */
internal class SettingsTourStore(
    context: Context,
    /**
     * Run on the store's thread before each load (the first is the launch's): other reads of the same file that
     * must not start a thread of their own (`reset()`'s flag and whether shake is off). Caught if it
     * throws.
     */
    private val alsoOnLoad: () -> Unit = {},
) : TourStore {
    private val app: Context = context.applicationContext ?: context
    private val main = Handler(Looper.getMainLooper())

    override fun load(done: (TourState) -> Unit) {
        // When the thread can't take it, the state stays unread: no tip shows in this process, and nothing on disk is
        // overwritten.
        background {
            safely("tour store also") { alsoOnLoad() }
            val state = TourStateCodec.decode(PintivUiSettings.read(app, KEY))
            main.post { safely("tour state") { done(state) } }
        }
    }

    override fun save(state: TourState) {
        val encoded = TourStateCodec.encode(state) ?: return
        background { PintivUiSettings.write(app, KEY, encoded, TourStateCodec.MAX_CHARS) }
    }

    override fun clear() {
        background { PintivUiSettings.write(app, KEY, null) }
    }

    private fun background(block: () -> Unit): Boolean = SettingsThread.execute("tour store", block)

    companion object {
        const val KEY: String = "tour"
    }
}

/**
 * The short-lived thread for pintiv's small settings reads and writes (`pintiv_sdk.xml`): the tour's state, whether
 * shake is off, `reset()`'s flag. One thread at most, `pintiv-tour`, ended 200 ms after its last task; at most 16
 * waiting tasks (older work isn't dropped: new is); tasks run in order. With it, neither `configure` nor the app's
 * first screen starts any other pintiv thread; the look for saved reports 3 s after the app
 * comes to the foreground, and the triggers (a screenshot's prompt), start their own later.
 */
internal object SettingsThread {
    private val executor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(1, 1, 200, TimeUnit.MILLISECONDS, LinkedBlockingQueue(16)) { r ->
            Thread(r, "pintiv-tour").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    /** Runs [block] on the thread, caught as [what]. False when it couldn't be handed over. */
    fun execute(what: String, block: () -> Unit): Boolean = try {
        executor.execute { safely(what) { block() } }
        true
    } catch (_: Throwable) {
        false
    }
}

/** The main thread's timer for the tour's checks. */
internal object TourMainScheduler {
    private val main = Handler(Looper.getMainLooper())

    fun schedule(delayMillis: Long, action: () -> Unit): TourCancellable {
        val r = Runnable { safely("tour timer") { action() } }
        main.postDelayed(r, delayMillis.coerceAtLeast(0))
        return TourCancellable { main.removeCallbacks(r) }
    }
}

/**
 * Where the tour reads the config: the network's (feedback-net's config in memory), or the debug fake network's
 * (`PintivFakeNetwork.tour`), which also replaces the unanchored where-to-find tip's fetch.
 */
@OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
internal object TourOverrides {
    @Volatile
    var readConfig: (() -> TourConfigReading?)? = null

    @Volatile
    var fetchConfig: ((done: () -> Unit) -> Unit)? = null

    /**
     * The open's own request (`GET /v1/sdk/config`), with its bounds (the copy in memory while it's fresh; else the
     * request already running, or a new one within 5 s and 60 an hour), on the SDK's network thread; [done] runs on
     * the main thread.
     */
    fun networkFetch(done: () -> Unit) {
        dev.pintiv.feedback.net.PintivNetwork.refreshConfig { safely("tour config") { done() } }
    }

    /** The config in memory: none before the first fetch, off with the remote off switch, else its `tour` and shake. */
    fun networkReading(): TourConfigReading {
        val c = dev.pintiv.feedback.net.PintivNetwork.config ?: return TourConfigReading.None
        if (!c.enabled) return TourConfigReading.Off
        val t = c.tour
        val shake = FeatureGates.isOn(FeatureGates.level(c.features.shake), dev.pintiv.feedback.net.PintivNetwork.isTester())
        return TourConfigReading.On(TourSettings(t.tips, t.whereToFind, t.whereToFindText), shake)
    }
}
