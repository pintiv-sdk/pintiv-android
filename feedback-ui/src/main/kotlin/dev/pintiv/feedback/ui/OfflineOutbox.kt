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
import dev.pintiv.feedback.net.NetEvent
import dev.pintiv.feedback.net.OutboxEvent
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.PintivResult
import dev.pintiv.feedback.net.SavedReport

// Offline: the note above Send, the pills ("Saved…" and "N pieces of saved feedback sent"), My feedback's waiting
// reports and the triggers that send them (the network back, the app in front for 3 s, feedback opening).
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

    /**
     * The person deleted the report sent with [idempotencyKey] before it landed: it's taken out of the outbox and never
     * sent again (after a relaunch too). Main thread; returns at once.
     */
    fun withdraw(idempotencyKey: String) = Unit

    /**
     * `Pintiv.reset()`: a running flush stops after the report on its way. Nothing saved is deleted (each still sends
     * as its sender); the network gives the install a new ID, so none is listed to the next person.
     */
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

    // The composer's key: the sender knows the network's key it went under.
    override fun withdraw(idempotencyKey: String) = NetworkSender.withdraw(idempotencyKey)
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
        is OutboxEvent.Flushed, OutboxEvent.Changed -> emptyList()
        // A pin deleted before it landed. Taken out unsent: as Undo, nothing was sent. Landed anyway and
        // deleted on the server: counted as any delete, once the server took it.
        OutboxEvent.WithdrawnUnsent -> listOf(PintivEvent.COMMENT_UNDONE to PintivEventProperties.NONE)
        OutboxEvent.WithdrawnDeleted -> listOf(PintivEvent.COMMENT_DELETED to PintivEventProperties.NONE)
    }
}

/** Why a submission failed, as `submitFailed`'s `reason` (fixed values, never the token, its `sub` or the comment). */
internal object SubmitFailure {
    /** The identity token was refused (expired or not valid): the app should call `identify` with a new one. */
    const val IDENTITY_TOKEN: String = "identityToken"

    fun properties(e: NetEvent): PintivEventProperties = when (e) {
        NetEvent.SUBMIT_FAILED_IDENTITY -> PintivEventProperties(reason = IDENTITY_TOKEN)
        else -> PintivEventProperties.NONE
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
                    safely("network available callback") {
                        // Only a network coming back counts (registering calls this at once for the network in use).
                        main.post { safely("network available") { if (monitoring && override == null && isOffline) onBackOnline?.invoke() } }
                    }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    safely("network capabilities callback") {
                        val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        main.post { safely("network") { if (monitoring && override == null) update(!online) } }
                    }
                }

                override fun onLost(network: Network) {
                    safely("network lost callback") {
                        val off = try {
                            !validated(cm, cm.activeNetwork)
                        } catch (_: Throwable) {
                            true
                        }
                        main.post { safely("network lost") { if (monitoring && override == null) update(off) } }
                    }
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
        // A short-lived thread of its own (ended 200 ms after its last task), not pintiv's UI thread: the app in the
        // foreground looks at the folder too, and nothing of pintiv keeps running after that when nothing waits.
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

    /**
     * Whether saved reports may be sent now: `Pintiv.isEnabled` (apps set it false to withdraw consent). While false,
     * nothing waiting is sent, whatever the trigger; they're kept (and expire as ever).
     */
    var isAllowed: () -> Boolean = { true }

    /** Emits the app's events. */
    var emit: (PintivEvent, PintivEventProperties) -> Unit = { _, _ -> }

    /** Whether the app holds pintiv's own prompts now (`Pintiv.holdsPrompts`; tests replace it). */
    var isHeld: () -> Boolean = { PromptHold.held }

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

        /** Saved while online (the server was busy): it sends in a little while. */
        object SavedLater : Pill()
        class Sent(val count: Int) : Pill()

        /** A comment refused after feedback closed: it couldn't go, and it's kept for the next open. */
        object Kept : Pill()

        override fun toString(): String = when (this) {
            is Sent -> "Sent($count)"
            SavedLater -> "SavedLater"
            Saved -> "Saved"
            Kept -> "Kept"
        }
    }

    /**
     * [OutboxLaunchGate]'s look (never at `configure`): the network-back trigger is set up once, then what waits is
     * sent.
     */
    fun start() {
        if (!started) {
            started = true
            Connectivity.onBackOnline = { flushIfWaiting() }
        }
        flushIfWaiting()
        // The same moment, once a launch: a kept comment left by an earlier launch that's 24 hours old is deleted (in
        // the background), even if feedback never opens again.
        safely("kept draft launch sweep") { dev.pintiv.feedback.net.PintivKeptDraft.launchSweep(FeedbackFlow.scope != null) }
    }

    /** The app has been in the foreground [OutboxLaunchGate.IN_FRONT_MILLIS]. */
    fun onForeground() = start()

    /** Feedback is opening. */
    fun feedbackOpened() = start()

    /**
     * `Pintiv.identify` gave a token: what waits for this person is sent (the network layer lets a report refused for
     * an expired token go at once). Only once the launch gate has let saved reports be looked for ([start]): an
     * identify at launch never looks at the folder before the gate does.
     */
    fun identityGiven() {
        if (started) flushIfWaiting()
    }

    /** How many times the folder was listed to send what waits (the debug API: none at launch). */
    @Volatile
    var folderLooks: Int = 0
        private set

    /** The outbox's events (main thread): the app's events, and what waits changed. */
    fun onEvent(e: OutboxEvent) {
        OutboxEvents.mapped(e).forEach { (event, props) -> safely("outbox event") { emit(event, props) } }
        when (e) {
            OutboxEvent.Saved -> savedInBackground()
            is OutboxEvent.Sent, OutboxEvent.Discarded, is OutboxEvent.Expired -> changed()
            is OutboxEvent.Flushed -> Unit
            // Who is signed in changed: My feedback reads its list again (no app event).
            OutboxEvent.Changed -> bump()
            OutboxEvent.WithdrawnUnsent, OutboxEvent.WithdrawnDeleted -> Unit
        }
    }

    /**
     * A comment sent just before feedback closed was refused, and it's kept for the next open: the Kept pill over the
     * app, so the person doesn't leave believing it went. As the Sent pill: only with the app in front, and not while
     * the app holds pintiv's own prompts (`Pintiv.holdsPrompts`).
     */
    fun reportKeptAfterClose() {
        if (isAppInFront() && !isHeld()) safely("kept pill") { showPill(Pill.Kept) }
    }

    /** A send was saved and its sheet closed: the Saved pill ([later]: saved while online, the server busy). */
    fun reportSaved(later: Boolean = false) {
        safely("saved pill") { showPill(if (later) Pill.SavedLater else Pill.Saved) }
        savedInBackground()
    }

    /**
     * A pin's upload found the server busy while online (`408`, `429`, `5xx` after the retries) and was saved:
     * nothing shows, now or when it sends (the Sent pill doesn't count it), and it's tried again
     * quietly a little later ([QUIET_RETRY_MILLIS], the outbox's own first wait being 30 s), a few times at most.
     */
    fun reportSavedQuietly() {
        quietSaved = (quietSaved + 1).coerceAtMost(MAX_QUIET)
        savedInBackground()
        scheduleQuietRetry(0)
    }

    /** Saved reports that show nothing when they send (see [reportSavedQuietly]), at most [MAX_QUIET]. */
    var quietSaved: Int = 0
        private set

    private var quietRetry: Runnable? = null

    private fun scheduleQuietRetry(tries: Int) {
        if (tries >= QUIET_RETRIES) return
        quietRetry?.let { quietScheduler.cancel(it) }
        val r = Runnable {
            safely("quiet retry") {
                quietRetry = null
                if (quietSaved > 0) {
                    flushIfWaiting()
                    scheduleQuietRetry(tries + 1)
                }
            }
        }
        quietRetry = r
        quietScheduler.postDelayed(r, QUIET_RETRY_MILLIS * (tries + 1))
    }

    /** Where the quiet retries wait (the main thread in the app; tests replace it). */
    var quietScheduler: Scheduler = object : Scheduler {
        private val h by lazy { Handler(Looper.getMainLooper()) }
        override fun post(r: Runnable) { h.post(r) }
        override fun postDelayed(r: Runnable, delayMillis: Long) { h.postDelayed(r, delayMillis) }
        override fun cancel(r: Runnable) = h.removeCallbacks(r)
    }

    /** A report saved quietly was deleted by the person (withdrawn): it will never send, so it's no longer counted. */
    fun forgetQuiet() {
        if (quietSaved > 0) quietSaved--
    }

    /** Of [sent] reports a flush sent, how many the Sent pill counts: those saved quietly don't show. */
    fun shownOfSent(sent: Int): Int {
        val quiet = minOf(sent, quietSaved)
        quietSaved -= quiet
        return sent - quiet
    }

    /** How long after a quiet save the outbox is tried again (then twice and three times that). */
    const val QUIET_RETRY_MILLIS: Long = 31_000
    const val QUIET_RETRIES: Int = 3
    private const val MAX_QUIET: Int = 20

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

    /** Sends what waits, unless nothing does (the folder is listed off the main thread first) or it isn't allowed now. */
    fun flushIfWaiting() {
        if (!isAllowed()) return
        if (flushing) {
            flushAgain = true
            return
        }
        val a = access() ?: return
        flushing = true
        folderLooks++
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
                    } else if (!isAllowed()) {
                        // Turned off while the folder was listed.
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
            val shown = shownOfSent(sent)
            // Not while the app holds pintiv's own prompts (`Pintiv.holdsPrompts`): sent all the same, with no pill.
            if (shown > 0 && isAppInFront() && !isHeld()) safely("sent pill") { showPill(Pill.Sent(shown)) }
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

    /** `Pintiv.isEnabled` changed: off, a running flush stops after the report on its way; on, what waits is sent. */
    fun enabledChanged(enabled: Boolean) {
        if (enabled) {
            // Only once the launch gate has let saved reports be looked for (`start`): turning it on at
            // launch never looks at the folder before the gate does.
            if (started) flushIfWaiting()
        } else {
            flushAgain = false
            try {
                access()?.cancelFlush()
            } catch (_: Throwable) {
            }
        }
    }

    /** `Pintiv.reset()`: a running flush stops after the report on its way; the saved reports stay (never listed again). */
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
        isAllowed = { true }
        isHeld = { PromptHold.held }
        folderLooks = 0
        revision = 0
        revisionListeners.clear()
        quietSaved = 0
        quietRetry?.let { r -> safely("quiet retry") { quietScheduler.cancel(r) } }
        quietRetry = null
    }

    const val WATCHER: String = "outbox"
}

/**
 * When saved reports are first looked for and sent: never at `configure` or at launch. Each time the
 * app comes to the foreground, once it has stayed there [IN_FRONT_MILLIS], or when feedback opens, whichever comes
 * first. Going to the background before then drops the wait. Main thread; pure, for the JVM tests.
 */
internal class OutboxLaunchGate(
    private val scheduler: Scheduler,
    /** Whether the app is in the foreground now (checked when the wait ends). */
    private val inFront: () -> Boolean,
    /** The look: [OfflineOutbox.start] (the folder listed off the main thread, then what waits is sent). */
    private val look: () -> Unit,
) {
    private var pending: Runnable? = null

    /** Whether a foreground wait is running. */
    val isWaiting: Boolean get() = pending != null

    /** The app came to the foreground (or `configure` was called from a started activity): the wait starts again. */
    fun onForeground() {
        cancel()
        val r = safeRunnable("outbox launch look") {
            pending = null
            if (inFront()) look()
        }
        pending = r
        scheduler.postDelayed(r, IN_FRONT_MILLIS)
    }

    /** The app went to the background: no look until it comes back. */
    fun onBackground() = cancel()

    /** Feedback is opening: the look now (the wait, if any, ends). */
    fun onFeedbackOpened() {
        cancel()
        look()
    }

    private fun cancel() {
        pending?.let { scheduler.cancel(it) }
        pending = null
    }

    companion object {
        /** How long the app stays in the foreground before saved reports are looked for: after its launch work. */
        const val IN_FRONT_MILLIS: Long = 3_000
    }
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

    /**
     * How far up the pill goes (px) so it never covers the Sent toast and its Undo, the Done bar or the dock of the
     * feedback overlay showing now; 0 when none is up.
     */
    var lift: () -> Int = {
        FeedbackFlow.session?.takeIf { !it.closed }?.dialog?.root?.let { r ->
            PillPlacement.lift(r.height, r.bottomControlTops(), r.dp(PillPlacement.PAD_BOTTOM_DP), r.dp(PillPlacement.GAP_DP))
        } ?: 0
    }

    /** pintiv's overlay moved its bottom controls (the toast showed or hid, the Done bar, the dock): the pill follows. */
    fun reposition() {
        val w = current ?: return
        val y = try {
            lift()
        } catch (_: Throwable) {
            0
        }
        w.lift(y)
    }

    /** The pill showing now, for the debug API ("saved" or "sent"), and its text. */
    val showing: OfflineOutbox.Pill? get() = current?.pill
    val showingText: String? get() = current?.text

    fun show(pill: OfflineOutbox.Pill) {
        dismiss()
        // After an error of pintiv's own, pintiv shows nothing until the app restarts.
        if (UiFailSafe.isTripped) return
        val a = activity() ?: return
        if (a.isFinishing || a.isDestroyed) return
        showFor(a, pill, OfflineOutbox.PILL_MILLIS)
        val w = current ?: return
        // Announced once the sheet has gone (TalkBack reads the closing first).
        main.postDelayed({ safely("pill announce") { w.announce() } }, OfflineOutbox.ANNOUNCE_AFTER_MILLIS)
    }

    private fun showFor(a: Activity, pill: OfflineOutbox.Pill, millis: Long) {
        val y = try {
            lift()
        } catch (_: Throwable) {
            0
        }
        val w = PillWindow.show(a, theme(), pill, parentToken(), y) ?: return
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
