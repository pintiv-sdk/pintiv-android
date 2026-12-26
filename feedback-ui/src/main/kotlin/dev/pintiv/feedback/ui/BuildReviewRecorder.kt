@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.net.BuildReviewArea
import dev.pintiv.feedback.net.BuildReviewConfig
import dev.pintiv.feedback.net.BuildReviewKey
import dev.pintiv.feedback.net.BuildReviewRef
import dev.pintiv.feedback.net.BuildReviewResult
import dev.pintiv.feedback.net.BuildReviewResult.FailureKind
import dev.pintiv.feedback.net.BuildReviewResult.ScreenStatus
import dev.pintiv.feedback.net.BuildReviewSavedScreen
import dev.pintiv.feedback.net.BuildReviewTap

/** Why a screen wasn't saved: `buildReviewCaptureSkipped`'s `reason`. */
internal enum class BuildReviewSkip(val wire: String) {
    /** Data Saver is on: nothing is captured or sent (asked again on the next screen). */
    LOW_DATA("lowData"),

    /** The screen is one the app or the dashboard excludes from screenshots. */
    EXCLUDED_SCREEN("excludedScreen"),

    /** No masked image could be made (a FLAG_SECURE window, masks not found with certainty, a failure): nothing is sent. */
    CAPTURE_FAILED("captureFailed"),

    /** The screen changed (or pintiv's UI opened) between the ask and the capture. */
    SCREEN_CHANGED("screenChanged"),

    /** One of the server's limits (builds per app, screens per build, image size). */
    LIMIT("limit"),

    /** The server's setting, plan or build check refused it. */
    REFUSED("refused"),
}

/** A masked capture for App Review, or why there's none. */
internal sealed class BuildReviewShot {
    class Jpeg(val bytes: ByteArray) : BuildReviewShot()

    /** No image: [retry] when another capture was running (the screen is asked again later), else a failure. */
    class None(val retry: Boolean) : BuildReviewShot()
}

/** What the recorder needs from the app and the SDK: the Android glue in the app, fakes in the tests. Main thread. */
internal interface BuildReviewEnv {
    /** Whether pintiv may work now: `isEnabled` and configured. */
    fun allowed(): Boolean

    /** Whether the app is in the foreground with an activity resumed: the ticks stop while it isn't. */
    fun inForeground(): Boolean

    /** Whether the app's own screen is on show with nothing of pintiv's over it (feedback, a chooser, a banner, a tip). */
    fun quiet(): Boolean

    /** The screen on show's key (the app's name for it, else its activity's and fragment's classes); null with none. */
    fun currentKey(): String?

    /** Whether [key] is excluded from screenshots (the app's `excludeScreens`, or the dashboard's). */
    fun excluded(key: String): Boolean

    /** Data Saver is on (the system restricts this app's data on metered networks). */
    fun dataSaver(): Boolean

    /** A finger is on the screen or moved in the last moments (a scroll): no capture now. */
    fun touching(): Boolean

    /** Starts or stops the tap observer on the app's windows. */
    fun observeTaps(on: Boolean)

    /** A masked JPEG of the screen on show, its long edge at most [maxEdge] pixels. Off the main thread but drawing. */
    fun capture(maxEdge: Int, done: (BuildReviewShot) -> Unit)

    /** The project and server in use now (`key|baseUrl`), or null. */
    fun scope(): String?

    fun sendScreen(scope: String, ref: BuildReviewRef, key: String, jpeg: ByteArray?, done: (BuildReviewResult) -> Unit)

    fun sendTaps(scope: String, ref: BuildReviewRef, from: String, taps: List<BuildReviewTap>, done: (BuildReviewResult) -> Unit)

    fun outboxSave(scope: String, ref: BuildReviewRef, key: String, jpeg: ByteArray)

    fun outboxItems(scope: String, done: (List<BuildReviewSavedScreen>) -> Unit)

    fun outboxImage(item: BuildReviewSavedScreen, done: (ByteArray?) -> Unit)

    fun outboxDelete(id: String)

    fun outboxClear()

    /** `buildReviewCaptureSaved` ([skip] null) or `buildReviewCaptureSkipped` with its reason. */
    fun emit(skip: BuildReviewSkip?)
}

/**
 * App Review on Android: a tester build saves each screen once per build, masked, and which tap led
 * to the next screen, so the team can click through the build in pintiv's web app. The same rules as the iOS SDK's:
 *
 * - **Only when allowed**: the config says `reviewBuild.capture` (the app's setting, its plan, and a tester build the
 *   server checks again on every request), the build is a tester build (debuggable, or configured as a testing
 *   build; never a Google Play install, nor a release on pintiv's staging server), `isEnabled`, and feedback was asked to open in this launch (nothing at app launch).
 * - **Cheap and quiet**: a screen is captured once it has been on show [SETTLE_MILLIS] with no finger on it, at most one
 *   capture every [MIN_CAPTURE_GAP_MILLIS], one screen in flight; the server is asked first and the image is sent only
 *   when the build has none (`image_needed`). Each screen is asked about once per launch per build.
 * - **Masked**: the capture masks at least at `standard`, in memory, before the image exists ([BuildReviewEnv.capture]).
 * - **Offline**: a screen that couldn't be sent waits in App Review's outbox (bounded) and is sent later.
 *
 * Main thread only; every entry point is safe to call at any time and never throws.
 */
internal class BuildReviewRecorder(
    private val env: BuildReviewEnv,
    private val clock: Clock,
    private val scheduler: Scheduler,
) {
    private class Session(val scope: String, val ref: BuildReviewRef, val config: BuildReviewConfig) {
        val id: String = sessionId(scope, ref)
    }

    private class LastTap(val fromKey: String, val area: BuildReviewArea, val at: Long)

    private var session: Session? = null

    /** Bumped by [stop]: an answer for an older generation is dropped. */
    private var generation = 0

    /** Per session id: the screens asked about and settled in this launch (saved, on the server, excluded, refused). */
    private val handled = HashMap<String, MutableSet<String>>()

    /** Per session id: the screens the server has (taps may be sent from them). */
    private val onServer = HashMap<String, MutableSet<String>>()

    /** Per session id: the (from, to) pairs already linked in this launch. */
    private val links = HashMap<String, MutableSet<String>>()

    /** The taps waiting to be sent, per from-screen, in order ([MAX_PENDING_TAPS] at most). */
    private val pendingTaps = LinkedHashMap<String, MutableList<BuildReviewTap>>()

    private var currentKey: String? = null
    private var currentSince = 0L
    private var lastCaptureAt = Long.MIN_VALUE / 2
    private var lastFlushAt = Long.MIN_VALUE / 2
    private var pausedUntil = Long.MIN_VALUE / 2
    private var inFlight: String? = null
    private var sendingTaps = false
    private var flushing = false
    private var lastTap: LastTap? = null
    private val lowDataSkipped = HashSet<String>()

    private val tickTask = Runnable { safely("app review tick") { tick() } }

    val isRecording: Boolean get() = session != null

    // --- Lifecycle ---

    /**
     * A config arrived (after each fetch) or something that gates App Review changed. [ref] is this build's (null for a
     * store build or an unknown version), [scope] the project and server, [hasOpened] whether feedback was asked to
     * open in this launch: a config fetched before that never starts anything.
     */
    fun configArrived(config: BuildReviewConfig?, remotelyEnabled: Boolean, ref: BuildReviewRef?, scope: String?, hasOpened: Boolean) {
        val gateOpen = config != null && config.capture && remotelyEnabled && ref != null && scope != null && env.allowed()
        if (!gateOpen || ref == null || scope == null || config == null) return stop()
        val current = session
        if (current == null && !hasOpened) return
        val next = Session(scope, ref, config)
        if (current != null && current.id == next.id) {
            // The same build: the newer caps apply.
            session = next
            return
        }
        stop()
        // Stopping the last build's recording can turn App Review off for the launch (its cleanup failed): no new one.
        if (!env.allowed()) return
        session = next
        env.observeTaps(true)
        scheduleTick()
        flushOutbox()
    }

    /** Stops recording (the outbox stays): `isEnabled` off, a config saying no, a refusal. */
    fun stop() {
        val was = session != null
        generation++
        session = null
        currentKey = null
        inFlight = null
        lastTap = null
        pendingTaps.clear()
        lowDataSkipped.clear()
        sendingTaps = false
        flushing = false
        // The links whose taps were waiting go with them, so a later visit can record them again (as on iOS).
        links.clear()
        scheduler.cancel(tickTask)
        if (was) env.observeTaps(false)
    }

    /** `Pintiv.reset()` and another key or host: stops, forgets this launch's state and deletes the outbox. */
    fun reset() {
        stop()
        handled.clear()
        onServer.clear()
        links.clear()
        pausedUntil = Long.MIN_VALUE / 2
        lastCaptureAt = Long.MIN_VALUE / 2
        env.outboxClear()
    }

    /** The app came back to the foreground (an activity resumed): the ticks run again while recording. */
    fun resume() {
        if (session != null) scheduleTick()
    }

    private fun scheduleTick() {
        scheduler.cancel(tickTask)
        scheduler.postDelayed(tickTask, TICK_MILLIS)
    }

    // --- The tick ---

    /** Every [TICK_MILLIS] while recording. */
    internal fun tick() {
        val s = session ?: return
        if (!env.allowed()) return stop()
        val now = clock.nowMillis()
        // In the background: no more ticks until an activity resumes ([resume]); nothing wakes the app meanwhile.
        if (!env.inForeground()) {
            currentKey = null
            return
        }
        scheduleTick()
        if (!env.quiet()) {
            currentKey = null
            return
        }
        val key = env.currentKey()?.let { BuildReviewKey.clean(it) }
        if (key != currentKey) {
            if (key != null) linkLastTap(s, key, now)
            currentKey = key
            currentSince = now
            lastTap = null
            return
        }
        if (key == null) return
        val lowData = env.dataSaver()
        if (inFlight == null && now >= pausedUntil && !lowData) {
            sendTaps()
            if (now - lastFlushAt >= FLUSH_INTERVAL_MILLIS) flushOutbox()
        }
        if (now - currentSince < SETTLE_MILLIS || inFlight != null || now < pausedUntil) return
        if (now - lastCaptureAt < MIN_CAPTURE_GAP_MILLIS) return
        val done = handled.getOrPut(s.id) { HashSet() }
        if (key in done || done.size >= s.config.maxScreensPerBuild) return
        if (env.excluded(key)) {
            done.add(key)
            env.emit(BuildReviewSkip.EXCLUDED_SCREEN)
            return
        }
        if (lowData) {
            if (lowDataSkipped.add(key)) env.emit(BuildReviewSkip.LOW_DATA)
            return
        }
        if (env.touching()) return
        ask(s, key)
    }

    // --- Ask, capture, send ---

    private fun ask(s: Session, key: String) {
        val gen = generation
        if (env.scope() != s.scope) return stop()
        inFlight = key
        env.sendScreen(s.scope, s.ref, key, null) { r ->
            if (gen != generation) return@sendScreen
            when {
                r is BuildReviewResult.Screen && r.status == ScreenStatus.IMAGE_NEEDED -> captureAndSend(s, key, online = true)
                r is BuildReviewResult.Screen -> {
                    saved(s, key, emit = false)
                    inFlight = null
                    sendTaps()
                }
                r is BuildReviewResult.Failed && r.kind == FailureKind.OFFLINE -> captureAndSend(s, key, online = false)
                r is BuildReviewResult.Failed -> {
                    inFlight = null
                    failed(s, key, r)
                }
                else -> inFlight = null
            }
        }
    }

    private fun captureAndSend(s: Session, key: String, online: Boolean) {
        val gen = generation
        // A finger on the screen (a scroll): asked again on a later tick, never marked done.
        if (env.touching()) {
            inFlight = null
            return
        }
        if (!env.quiet() || BuildReviewKey.clean(env.currentKey()) != key) {
            inFlight = null
            env.emit(BuildReviewSkip.SCREEN_CHANGED)
            return
        }
        lastCaptureAt = clock.nowMillis()
        env.capture(s.config.maxImageEdge) { shot ->
            if (gen != generation) return@capture
            val jpeg = (shot as? BuildReviewShot.Jpeg)?.bytes
            if (jpeg == null) {
                inFlight = null
                // Another capture was running (feedback's own): asked again later. Otherwise nothing is sent, ever:
                // never an image that couldn't be masked.
                if ((shot as? BuildReviewShot.None)?.retry != true) {
                    markHandled(s, key)
                    env.emit(BuildReviewSkip.CAPTURE_FAILED)
                }
                return@capture
            }
            // The screen changed while it was captured: what was drawn may be the next one's.
            if (BuildReviewKey.clean(env.currentKey()) != key) {
                inFlight = null
                env.emit(BuildReviewSkip.SCREEN_CHANGED)
                return@capture
            }
            if (!online) {
                keep(s, key, jpeg)
                inFlight = null
                return@capture
            }
            env.sendScreen(s.scope, s.ref, key, jpeg) { r ->
                if (gen != generation) return@sendScreen
                inFlight = null
                when {
                    r is BuildReviewResult.Screen && r.status != ScreenStatus.IMAGE_NEEDED -> {
                        saved(s, key, emit = r.status == ScreenStatus.STORED)
                        flushOutbox()
                    }
                    r is BuildReviewResult.Failed && (r.kind == FailureKind.OFFLINE || r.kind == FailureKind.RETRY_LATER ||
                        r.kind == FailureKind.UNAUTHORIZED) -> {
                        if (r.kind != FailureKind.OFFLINE) pause(if (r.kind == FailureKind.UNAUTHORIZED) DEFAULT_BACKOFF_SECONDS else r.retryAfterSeconds)
                        keep(s, key, jpeg)
                    }
                    r is BuildReviewResult.Failed -> failed(s, key, r)
                    else -> markHandled(s, key)
                }
            }
        }
    }

    /** The screen waits in the outbox (masked JPEG only) and isn't asked about again in this launch. */
    private fun keep(s: Session, key: String, jpeg: ByteArray) {
        markHandled(s, key)
        env.outboxSave(s.scope, s.ref, key, jpeg)
    }

    private fun saved(s: Session, key: String, emit: Boolean) {
        markHandled(s, key)
        onServer.getOrPut(s.id) { HashSet() }.add(key)
        if (emit) env.emit(null)
    }

    private fun markHandled(s: Session, key: String) {
        handled.getOrPut(s.id) { HashSet() }.add(key)
    }

    private fun failed(s: Session, key: String, r: BuildReviewResult.Failed) {
        when (r.kind) {
            FailureKind.REFUSED -> {
                env.emit(BuildReviewSkip.REFUSED)
                stop()
            }
            FailureKind.LIMIT -> {
                markHandled(s, key)
                env.emit(BuildReviewSkip.LIMIT)
            }
            FailureKind.RETRY_LATER -> pause(r.retryAfterSeconds)
            FailureKind.UNAUTHORIZED -> pause(DEFAULT_BACKOFF_SECONDS)
            else -> markHandled(s, key)
        }
    }

    private fun pause(seconds: Long?) {
        val s = (seconds ?: DEFAULT_BACKOFF_SECONDS).coerceIn(1, MAX_BACKOFF_SECONDS)
        pausedUntil = clock.nowMillis() + s * 1000
    }

    // --- Taps ---

    /**
     * A tap landed on [key]'s screen, on [area] (fractions of the window). Kept as the last tap: when the screen changes
     * within [TAP_WINDOW_MILLIS], it is what led to the next one.
     */
    fun tapped(key: String?, area: BuildReviewArea?) {
        val s = session ?: return
        val from = BuildReviewKey.clean(key) ?: return
        if (area == null || !area.isValid) return
        val now = clock.nowMillis()
        // The tap's screen differs from the one the tick knows: the change comes first.
        if (from != currentKey) {
            linkLastTap(s, from, now)
            currentKey = from
            currentSince = now
        }
        lastTap = LastTap(from, area, now)
    }

    private fun linkLastTap(s: Session, to: String, now: Long) {
        val tap = lastTap ?: return
        lastTap = null
        if (tap.fromKey == to || now - tap.at > TAP_WINDOW_MILLIS) return
        if (env.excluded(tap.fromKey) || env.excluded(to)) return
        if (!links.getOrPut(s.id) { HashSet() }.add(tap.fromKey + "\u0000" + to)) return
        pendingTaps.getOrPut(tap.fromKey) { ArrayList() }.add(BuildReviewTap(to, tap.area))
        capTaps()
        sendTaps()
    }

    /** At most [MAX_PENDING_TAPS] wait: the oldest go first. */
    private fun capTaps() {
        var total = pendingTaps.values.sumOf { it.size }
        val it = pendingTaps.entries.iterator()
        while (total > MAX_PENDING_TAPS && it.hasNext()) {
            val e = it.next()
            while (total > MAX_PENDING_TAPS && e.value.isNotEmpty()) {
                e.value.removeAt(0)
                total--
            }
            if (e.value.isEmpty()) it.remove()
        }
    }

    /** Sends the taps of one screen the server has, one request at a time (20 taps at most). */
    private fun sendTaps() {
        val s = session ?: return
        if (sendingTaps || clock.nowMillis() < pausedUntil || env.dataSaver()) return
        val known = onServer[s.id] ?: return
        val from = pendingTaps.keys.firstOrNull { it in known } ?: return
        val list = pendingTaps[from] ?: return
        val batch = list.take(MAX_TAPS_PER_REQUEST)
        if (batch.isEmpty()) {
            pendingTaps.remove(from)
            return
        }
        if (env.scope() != s.scope) return stop()
        sendingTaps = true
        val gen = generation
        env.sendTaps(s.scope, s.ref, from, batch) { r ->
            if (gen != generation) return@sendTaps
            sendingTaps = false
            if (r is BuildReviewResult.Failed) {
                when (r.kind) {
                    FailureKind.OFFLINE -> return@sendTaps
                    FailureKind.RETRY_LATER -> return@sendTaps pause(r.retryAfterSeconds)
                    FailureKind.UNAUTHORIZED -> return@sendTaps pause(DEFAULT_BACKOFF_SECONDS)
                    FailureKind.REFUSED -> return@sendTaps stop()
                    // screen_not_saved, a limit, anything else: this batch is dropped.
                    else -> Unit
                }
            }
            // The batch's own taps (the cap may have dropped some of them meanwhile, never newer ones).
            pendingTaps[from]?.let { l ->
                l.removeAll { t -> batch.any { it === t } }
                if (l.isEmpty()) pendingTaps.remove(from)
            }
            sendTaps()
        }
    }

    // --- The outbox ---

    /** Sends what waits for this project and server, oldest first, one at a time: asked first, then the image. */
    private fun flushOutbox() {
        val s = session ?: return
        if (flushing || clock.nowMillis() < pausedUntil || env.dataSaver()) return
        flushing = true
        lastFlushAt = clock.nowMillis()
        val gen = generation
        env.outboxItems(s.scope) { items ->
            if (gen != generation) return@outboxItems
            flushNext(s, items, 0, gen)
        }
    }

    private fun flushNext(s: Session, items: List<BuildReviewSavedScreen>, index: Int, gen: Int) {
        if (gen != generation) return
        if (index >= items.size || env.scope() != s.scope || env.dataSaver()) {
            flushing = false
            sendTaps()
            return
        }
        val item = items[index]
        val next = { flushNext(s, items, index + 1, gen) }
        val end = { flushing = false }
        val sid = sessionId(s.scope, item.ref)
        env.sendScreen(s.scope, item.ref, item.screenKey, null) { asked ->
            if (gen != generation) return@sendScreen
            when {
                asked is BuildReviewResult.Screen && asked.status == ScreenStatus.IMAGE_NEEDED -> env.outboxImage(item) { jpeg ->
                    if (gen != generation) return@outboxImage
                    if (jpeg == null) return@outboxImage next()
                    env.sendScreen(s.scope, item.ref, item.screenKey, jpeg) { r ->
                        if (gen != generation) return@sendScreen
                        if (outboxAnswer(s, item, sid, r)) next() else end()
                    }
                }
                else -> if (outboxAnswer(s, item, sid, asked)) next() else end()
            }
        }
    }

    /** What a saved screen's answer does; false stops the flush (the item stays). */
    private fun outboxAnswer(@Suppress("UNUSED_PARAMETER") s: Session, item: BuildReviewSavedScreen, sid: String, r: BuildReviewResult): Boolean {
        if (r is BuildReviewResult.Screen) {
            env.outboxDelete(item.id)
            if (r.status == ScreenStatus.IMAGE_NEEDED) return true
            onServer.getOrPut(sid) { HashSet() }.add(item.screenKey)
            handled.getOrPut(sid) { HashSet() }.add(item.screenKey)
            if (r.status == ScreenStatus.STORED) env.emit(null)
            return true
        }
        val f = r as? BuildReviewResult.Failed ?: return true
        return when (f.kind) {
            FailureKind.OFFLINE -> false
            FailureKind.UNAUTHORIZED -> {
                pause(DEFAULT_BACKOFF_SECONDS)
                false
            }
            FailureKind.RETRY_LATER -> {
                pause(f.retryAfterSeconds)
                false
            }
            // The setting may come back within the outbox's 7 days: the item stays.
            FailureKind.REFUSED -> false
            FailureKind.LIMIT -> {
                env.outboxDelete(item.id)
                env.emit(BuildReviewSkip.LIMIT)
                true
            }
            else -> {
                env.outboxDelete(item.id)
                true
            }
        }
    }

    internal companion object {
        /** One build of one project on one server: what [handled], [onServer] and [links] are kept under. */
        fun sessionId(scope: String, ref: BuildReviewRef): String =
            scope + "\u0000" + ref.version + "\u0000" + ref.buildNumber + "\u0000" + ref.channel

        /** A screen is captured once it has been on show this long. */
        const val SETTLE_MILLIS: Long = 1_000

        /** At most one capture a second. */
        const val MIN_CAPTURE_GAP_MILLIS: Long = 1_000

        const val TICK_MILLIS: Long = 500

        /** A tap followed by a screen change within this long led to it. */
        const val TAP_WINDOW_MILLIS: Long = 3_000

        const val MAX_PENDING_TAPS: Int = 200
        const val MAX_TAPS_PER_REQUEST: Int = 20
        const val FLUSH_INTERVAL_MILLIS: Long = 60_000
        const val DEFAULT_BACKOFF_SECONDS: Long = 60
        const val MAX_BACKOFF_SECONDS: Long = 3_600
    }
}
