@file:OptIn(PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.net.OutboxEvent
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.PintivResult
import dev.pintiv.feedback.net.SavedReport

// Offline: the note above Send, the pills ("Saved…" and "N saved reports sent"), My feedback's waiting
// reports and the triggers that send them (the network back, the app in front, configure, feedback opening).
// Main thread, except where it says otherwise. The files themselves are `feedback-net`'s (this module writes none).

/** The UI's view of an outbox: the network's own, or the debug fake's. Callbacks on the main thread. */
internal interface OutboxAccess {
    /** Sends what waits; [done] gets the number sent (-1: a flush was already running). */
    fun flush(done: (Int) -> Unit)

    /** The current user's saved reports, oldest first. */
    fun savedReports(done: (List<SavedReport>) -> Unit)

    /** A saved report's masked JPEG, for its thumbnail (in memory only). */
    fun screenshot(id: String, done: (ByteArray?) -> Unit)

    /** Discards one (false: not this user's, gone, or on its way now). */
    fun discard(id: String, done: (Boolean) -> Unit)

    /** Whether anything waits: lists the folder only. Worker thread only. */
    fun hasWaiting(): Boolean

    /** Asks a running flush to stop after the report on its way. */
    fun cancelFlush() = Unit

    /** `Pintiv.reset()`: what this outbox keeps goes (the network's own drops its files itself). */
    fun onReset() = cancelFlush()
}

/** The network's outbox (`feedback-net`). */
internal object NetworkOutbox : OutboxAccess {
    override fun flush(done: (Int) -> Unit) = PintivNetwork.flushOutbox { r -> done((r as? PintivResult.Success)?.value ?: 0) }

    override fun savedReports(done: (List<SavedReport>) -> Unit) =
        PintivNetwork.savedReports { r -> done((r as? PintivResult.Success)?.value ?: emptyList()) }

    override fun screenshot(id: String, done: (ByteArray?) -> Unit) =
        PintivNetwork.savedScreenshot(id) { r -> done((r as? PintivResult.Success)?.value) }

    override fun discard(id: String, done: (Boolean) -> Unit) =
        PintivNetwork.discardSavedReport(id) { r -> done((r as? PintivResult.Success)?.value == true) }

    override fun hasWaiting(): Boolean = PintivNetwork.hasSavedReports()

    override fun cancelFlush() = PintivNetwork.cancelFlush()
}

/** The outbox's events as the app's (counts only). One `savedReportExpired` per report, at most 100 at once. */
internal object OutboxEvents {
    const val MAX_EXPIRED_EVENTS: Int = 100

    fun mapped(e: OutboxEvent): List<Pair<PintivEvent, PintivEventProperties>> = when (e) {
        OutboxEvent.Saved -> listOf(PintivEvent.REPORT_SAVED_OFFLINE to PintivEventProperties.NONE)
        is OutboxEvent.Sent -> listOf(PintivEvent.SAVED_REPORT_SENT to PintivEventProperties(waitSeconds = maxOf(0L, e.waitSeconds)))
        OutboxEvent.Discarded -> listOf(PintivEvent.SAVED_REPORT_DISCARDED to PintivEventProperties.NONE)
        is OutboxEvent.Expired -> List(e.count.coerceIn(0, MAX_EXPIRED_EVENTS)) {
            PintivEvent.SAVED_REPORT_EXPIRED to PintivEventProperties(reason = e.reason.wire)
        }
        is OutboxEvent.Flushed -> emptyList()
    }
}

/**
 * The waiting reports' ages: "Just now", "5 min ago", "3 hr ago", "1 day ago", "2 days ago"; and what TalkBack reads.
 */
internal object SavedAges {
    /** [shown] and [spoken] for a report saved at [createdAtMillis], at [nowMillis] (wall clock). */
    fun age(context: Context, createdAtMillis: Long, nowMillis: Long): Pair<String, String> {
        val seconds = (nowMillis - createdAtMillis) / 1000
        val r = context.resources
        return when {
            seconds < 60 -> r.getString(R.string.pintiv_saved_just_now).let { it to it }
            seconds < 3_600 -> (seconds / 60).toInt().let { m ->
                r.getString(R.string.pintiv_saved_minutes_ago, m) to r.getQuantityString(R.plurals.pintiv_saved_minutes_ago_spoken, m, m)
            }
            seconds < 86_400 -> (seconds / 3_600).toInt().let { h ->
                r.getString(R.string.pintiv_saved_hours_ago, h) to r.getQuantityString(R.plurals.pintiv_saved_hours_ago_spoken, h, h)
            }
            else -> (seconds / 86_400).toInt().let { d -> r.getQuantityString(R.plurals.pintiv_saved_days_ago, d, d).let { it to it } }
        }
    }

    /** The age's bucket, for tests: 0 just now, 1 minutes, 2 hours, 3 days, and the number. */
    fun bucket(createdAtMillis: Long, nowMillis: Long): Pair<Int, Long> {
        val seconds = (nowMillis - createdAtMillis) / 1000
        return when {
            seconds < 60 -> 0 to 0L
            seconds < 3_600 -> 1 to seconds / 60
            seconds < 86_400 -> 2 to seconds / 3_600
            else -> 3 to seconds / 86_400
        }
    }
}

/**
 * Whether the device has a validated network (`ConnectivityManager`), watched only while someone needs it: the comment
 * sheet ("composer") or reports waiting ("outbox"). Registered off the main thread; answers on it. Without the
 * permission or the service it reports online (the note never shows) and never throws.
 */
internal object Connectivity {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val users = HashSet<String>()

    /** Debug builds and tests: a fixed answer (true: offline), with no system callback. Null: the real one. */
    var override: Boolean? = null
        set(value) {
            field = value
            if (value != null) {
                stopMonitor()
                update(value)
            }
        }

    /** Whether there's no validated network now (false while nobody watches). */
    var isOffline: Boolean = false
        private set

    /** Called on the main thread each time [isOffline] changes. */
    val listeners = LinkedHashSet<() -> Unit>()

    /** The network came back (offline to online), or a new default network is available. */
    var onBackOnline: (() -> Unit)? = null

    /** Set and cleared on the SDK's background thread (one thread: a stop always runs after its start). */
    @Volatile
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var monitoring = false

    var appContext: Context? = null

    fun start(user: String) {
        users.add(user)
        if (monitoring || override != null) return
        val ctx = appContext ?: return
        monitoring = true
        FeedbackFlow.offMain(Runnable { register(ctx) })
    }

    fun stop(user: String) {
        users.remove(user)
        if (users.isEmpty() && monitoring) stopMonitor()
    }

    val watchers: Set<String> get() = users

    private fun stopMonitor() {
        if (!monitoring) return
        monitoring = false
        val ctx = appContext
        if (ctx != null) {
            FeedbackFlow.offMain(Runnable {
                val cb = callback ?: return@Runnable
                callback = null
                try {
                    (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(cb)
                } catch (_: Throwable) {
                }
            })
        }
        if (override == null) update(false)
    }

    /** The SDK's background thread. */
    private fun register(ctx: Context) {
        if (!monitoring || callback != null) return
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val offlineNow = !validated(cm, cm.activeNetwork)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Only a network coming back counts (registering calls this at once for the network in use).
                    main.post { safely("network available") { if (monitoring && override == null && isOffline) onBackOnline?.invoke() } }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    main.post { safely("network") { if (monitoring && override == null) update(!online) } }
                }

                override fun onLost(network: Network) {
                    val off = try {
                        !validated(cm, cm.activeNetwork)
                    } catch (_: Throwable) {
                        true
                    }
                    main.post { safely("network lost") { if (monitoring && override == null) update(off) } }
                }
            }
            main.post { safely("network") { if (monitoring && override == null) update(offlineNow) } }
            cm.registerDefaultNetworkCallback(cb)
            callback = cb
        } catch (t: Throwable) {
            // No ACCESS_NETWORK_STATE (the app removed it), or the service failed: the note never shows.
            UiLog.d("connectivity: unavailable (${t.javaClass.simpleName})")
            main.post { safely("network") { monitoring = false } }
        }
    }

    private fun validated(cm: ConnectivityManager, network: Network?): Boolean {
        val n = network ?: return false
        return cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    /** Main thread. */
    fun update(offline: Boolean) {
        if (offline == isOffline) return
        isOffline = offline
        listeners.toList().forEach { l -> safely("connectivity listener") { l() } }
        if (!offline) safely("back online") { onBackOnline?.invoke() }
    }

    fun resetForTests() {
        users.clear()
        listeners.clear()
        monitoring = false
        callback = null
        override = null
        isOffline = false
        onBackOnline = null
    }
}

/**
 * The outbox's coordinator: when to send what waits, what My feedback lists, and the pills. Main thread.
 */
internal object OfflineOutbox {
    /** How long a pill shows. */
    const val PILL_MILLIS: Long = 4_000

    /** The pill is announced once the sheet has gone. */
    const val ANNOUNCE_AFTER_MILLIS: Long = 600

    /** Where its work runs: the SDK's background thread and the main thread (tests run both inline). */
    interface Runner {
        /** False when the work couldn't be handed over. */
        fun offMain(r: Runnable): Boolean
        fun onMain(r: Runnable)
    }

    var runner: Runner = object : Runner {
        // A short-lived thread of its own (ended 200 ms after its last task), not pintiv's UI thread: configure looks
        // at the folder too, and nothing of pintiv keeps running after launch when nothing waits.
        override fun offMain(r: Runnable): Boolean = try {
            checker.execute { safely("outbox check") { r.run() } }
            true
        } catch (_: Throwable) {
            false
        }
        override fun onMain(r: Runnable) = FeedbackFlow.onMain(r)
    }

    /** One thread at most, ended 200 ms after its last task; at most 16 waiting checks. */
    private val checker: java.util.concurrent.ThreadPoolExecutor by lazy {
        java.util.concurrent.ThreadPoolExecutor(1, 1, 200, java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue(16)) { r ->
            Thread(r, "pintiv-outbox").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    /** The outbox in use: the sender's (the network's, or the debug fake's). */
    var access: () -> OutboxAccess? = { FeedbackFlow.sender.outbox }

    /** Whether an activity of the app is in the foreground (the sent pill shows only then). */
    var isAppInFront: () -> Boolean = { true }

    /** Emits the app's events. */
    var emit: (PintivEvent, PintivEventProperties) -> Unit = { _, _ -> }

    /** Shows a pill (tests replace it). */
    var showPill: (Pill) -> Unit = { p -> PillPresenter.show(p) }

    /** Bumped each time what waits may have changed: My feedback reads it again. */
    var revision: Int = 0
        private set

    /** Called on each [revision] change. */
    val revisionListeners = LinkedHashSet<() -> Unit>()

    private var flushing = false
    private var flushAgain = false
    private var saves = 0
    private var started = false

    sealed class Pill {
        object Saved : Pill()
        class Sent(val count: Int) : Pill()

        override fun toString(): String = if (this is Sent) "Sent($count)" else "Saved"
    }

    /** `Pintiv.configure` (next main turn): the triggers are set up once, then what waits is sent. */
    fun start() {
        if (!started) {
            started = true
            Connectivity.onBackOnline = { flushIfWaiting() }
        }
        flushIfWaiting()
    }

    /** The app came to the foreground. */
    fun onForeground() = flushIfWaiting()

    /** Feedback is opening. */
    fun feedbackOpened() = flushIfWaiting()

    /** The outbox's events (main thread): the app's events, and what waits changed. */
    fun onEvent(e: OutboxEvent) {
        OutboxEvents.mapped(e).forEach { (event, props) -> safely("outbox event") { emit(event, props) } }
        when (e) {
            OutboxEvent.Saved -> savedInBackground()
            is OutboxEvent.Sent, OutboxEvent.Discarded, is OutboxEvent.Expired -> changed()
            is OutboxEvent.Flushed -> Unit
        }
    }

    /** A send was saved and its sheet closed: the Saved pill. */
    fun reportSaved() {
        safely("saved pill") { showPill(Pill.Saved) }
        savedInBackground()
    }

    private fun savedInBackground() {
        saves++
        bump()
        if (flushing) flushAgain = true
        Connectivity.start(WATCHER)
    }

    private fun changed() {
        bump()
        if (flushing) return
        val savesNow = saves
        val a = access() ?: return
        runner.offMain(Runnable {
            val waiting = try {
                a.hasWaiting()
            } catch (_: Throwable) {
                false
            }
            runner.onMain(Runnable { safely("outbox changed") { if (!flushing && saves == savesNow && !waiting) Connectivity.stop(WATCHER) } })
        })
    }

    /** Sends what waits, unless nothing does (the folder is listed off the main thread first). */
    fun flushIfWaiting() {
        if (flushing) {
            flushAgain = true
            return
        }
        val a = access() ?: return
        flushing = true
        val posted = runner.offMain(Runnable {
            val waiting = try {
                a.hasWaiting()
            } catch (_: Throwable) {
                false
            }
            runner.onMain(Runnable {
                safely("outbox flush") {
                    if (!waiting) {
                        finishFlush(0, false)
                    } else {
                        Connectivity.start(WATCHER)
                        try {
                            a.flush { n -> safely("outbox flushed") { finishFlush(n, true) } }
                        } catch (t: Throwable) {
                            UiLog.w("outbox flush failed: ${t.javaClass.simpleName}")
                            finishFlush(0, false)
                        }
                    }
                }
            })
        })
        if (!posted) flushing = false
    }

    private fun finishFlush(sent: Int, checkWaiting: Boolean) {
        flushing = false
        if (sent > 0) {
            bump()
            if (isAppInFront()) safely("sent pill") { showPill(Pill.Sent(sent)) }
        }
        if (flushAgain) {
            flushAgain = false
            flushIfWaiting()
            return
        }
        if (!checkWaiting) {
            Connectivity.stop(WATCHER)
            return
        }
        changedAfterFlush()
    }

    private fun changedAfterFlush() {
        val savesNow = saves
        val a = access() ?: return
        runner.offMain(Runnable {
            val waiting = try {
                a.hasWaiting()
            } catch (_: Throwable) {
                false
            }
            runner.onMain(Runnable { safely("outbox after flush") { if (!flushing && saves == savesNow && !waiting) Connectivity.stop(WATCHER) } })
        })
    }

    /** `Pintiv.reset()`: a running flush stops after the report on its way (the network deletes the files). */
    fun onReset() {
        try {
            access()?.onReset()
        } catch (_: Throwable) {
        }
        PillPresenter.dismiss()
        bump()
    }

    private fun bump() {
        revision++
        revisionListeners.toList().forEach { l -> safely("outbox revision") { l() } }
    }

    val isFlushing: Boolean get() = flushing

    fun resetForTests() {
        flushing = false
        flushAgain = false
        saves = 0
        started = false
        revision = 0
        revisionListeners.clear()
    }

    const val WATCHER: String = "outbox"
}

/** The Saved and sent pills: bottom-centred over the app for 4 s, touches pass through, announced for TalkBack. */
internal object PillPresenter {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var current: PillWindow? = null
    private var hide: Runnable? = null

    /** The resumed activity to show over. */
    var activity: () -> Activity? = { FeedbackFlow.host?.resumedActivity() }

    /** pintiv's window on top (the feedback overlay, My feedback, the chooser): the pill shows above it. */
    var parentToken: () -> android.os.IBinder? = {
        FeedbackFlow.session?.dialog?.takeIf { it.isShowing }?.window?.decorView?.windowToken ?: EntryFlow.topSheetToken
    }

    private var shownOn: java.lang.ref.WeakReference<Activity>? = null

    var theme: () -> dev.pintiv.feedback.PintivTheme = { FeedbackFlow.host?.theme ?: dev.pintiv.feedback.PintivTheme.DEFAULT }

    /** The pill showing now, for the debug API ("saved" or "sent"), and its text. */
    val showing: OfflineOutbox.Pill? get() = current?.pill
    val showingText: String? get() = current?.text

    fun show(pill: OfflineOutbox.Pill) {
        dismiss()
        val a = activity() ?: return
        if (a.isFinishing || a.isDestroyed) return
        showFor(a, pill, OfflineOutbox.PILL_MILLIS)
        val w = current ?: return
        // Announced once the sheet has gone (TalkBack reads the closing first).
        main.postDelayed({ safely("pill announce") { w.announce() } }, OfflineOutbox.ANNOUNCE_AFTER_MILLIS)
    }

    private fun showFor(a: Activity, pill: OfflineOutbox.Pill, millis: Long) {
        val w = PillWindow.show(a, theme(), pill, parentToken()) ?: return
        current = w
        shownOn = java.lang.ref.WeakReference(a)
        val endsAt = android.os.SystemClock.uptimeMillis() + millis
        // Its parent sheet closed under it: it shows again, over what is on top now, for the time it had left.
        w.onLost = {
            main.post {
                safely("pill again") {
                    if (current === w) {
                        hide?.let { main.removeCallbacks(it) }
                        current = null
                        val left = endsAt - android.os.SystemClock.uptimeMillis()
                        val act = shownOn?.get()
                        if (left > 300 && act != null && !act.isFinishing && !act.isDestroyed) showFor(act, pill, left) else dismiss()
                    }
                }
            }
        }
        val h = Runnable { safely("pill hide") { dismiss() } }
        hide = h
        main.postDelayed(h, millis)
    }

    /** Its activity is going: the pill goes with it (no leaked window). */
    fun onActivityDestroyed(activity: Activity) {
        if (shownOn?.get() === activity) dismiss()
    }

    fun dismiss() {
        shownOn = null
        hide?.let { main.removeCallbacks(it) }
        hide = null
        current?.remove()
        current = null
    }
}
