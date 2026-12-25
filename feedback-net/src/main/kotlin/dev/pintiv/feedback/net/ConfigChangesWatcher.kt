package dev.pintiv.feedback.net

import java.io.IOException
import kotlin.random.Random

/** How a config request ended, as [NetCore] tells the change signal's watcher. */
internal class ConfigOutcome(
    /** A `200` config, or a `304` that kept the copy. False: any other status, no network, the timeout. */
    val ok: Boolean,
    /** The config in use now (the new one, the copy kept, or the last copy after a failure), or null. */
    val config: SdkConfig?,
    /** A failed request's `Retry-After`, in seconds, or null. */
    val retryAfterSeconds: Long?,
)

/** `SdkConfigChanges`: the change signal's answer. */
internal class ConfigChangesAnswer(val enabled: Boolean, val changed: Boolean)

/** A background lane for the watcher: its own thread, so its held request never takes one the config or sends use. */
internal interface WatcherLane {
    fun execute(task: Runnable)

    /** Runs [task] after [delayMillis]; the returned function cancels it (a no-op once it ran). */
    fun schedule(delayMillis: Long, task: Runnable): () -> Unit
}

/**
 * The change signal (`GET /v1/sdk/config/changes`): while the app is in the foreground and the config in use allows it
 * (`configChanges.enabled` and a `configVersion`), one request is held at a time with that version as `since`; the
 * server answers as soon as the app's config changes, and the config is then asked for again through [core] (with
 * If-None-Match), so a change made in the dashboard shows within seconds. One watcher per core.
 *
 * The rules (the spec's, for every SDK):
 * - Only in the foreground ([setForeground]); going to the background cancels the held request and every timer, and
 *   nothing is sent until the foreground again, which asks for the config (as the app does on foreground) and then waits
 *   with its version.
 * - `changed: true`: the config is asked for again, allowed within the 5-second minimum gap once (never past the hourly
 *   cap). Its `200` or `304`: wait again with the version in use. Its failure: no wait until a request for the config
 *   succeeds, retried after its `Retry-After`, else after the backoff.
 * - `changed: false`: wait again after a random 0 to 1 second.
 * - `enabled: false`, a config without the switch on or without a version, a `401` or a `403`: stop until a config
 *   fetch says otherwise. A `429`: the same, and not before its `Retry-After` (60 seconds without one).
 * - Any other failure: wait a random time in [0, backoff] (full jitter), the backoff doubling from 1 second to 60; a
 *   `200` resets it.
 *
 * Threads: [setForeground] on the main thread (a lock, a timer's cancel, nothing else); the request runs on [lane];
 * [onConfigOutcome] on the thread the config request ended on. Never throws; failures are dropped (statuses logged
 * in debug builds only).
 */
internal class ConfigChangesWatcher(
    private val core: NetCore,
    private val lane: WatcherLane,
    private val clock: Clock,
    private val random: Random = Random.Default,
    /** Runs a held request's cancel (it disconnects the socket): off the main thread in the app. */
    private val cancelRunner: (Runnable) -> Unit = { it.run() },
) {
    private enum class Phase {
        /** Nothing to do: the background, no config allowing it, or a config fetch awaited by nobody. */
        IDLE,

        /** A wait starts when the timer fires. */
        WAIT_TIMER,

        /** A request is held (or about to be sent). */
        WAITING,

        /** The config is being asked for again; the next wait starts with its outcome. */
        AWAIT_REFETCH,

        /** The config's request failed: asked again when the timer fires. */
        REFETCH_TIMER,

        /** Stopped until the next config fetch (`enabled: false`, `401`, `403`, `429`). */
        STOPPED,
    }

    private val lock = Any()
    private var foreground = false
    private var retired = false
    private var phase = Phase.IDLE

    /** A request's thread is running (even a cancelled one, until it returns): never two at once. */
    private var inFlight = false
    private var held: CancelHandle? = null

    /** Bumped by every foreground change and the retire: a request or a timer of an earlier one is dropped. */
    private var generation = 0L
    private var timerCancel: (() -> Unit)? = null
    private var timerId = 0L

    /** The failures' backoff now (the next failure waits a random time up to it). */
    private var backoffMillis = INITIAL_BACKOFF_MILLIS

    /** A `429`'s `Retry-After`: no wait starts before this ([clock] time). */
    private var notBefore = 0L

    /** True while a long-poll request is held (the device tests, the UI). */
    val isWaiting: Boolean
        get() = synchronized(lock) { phase == Phase.WAITING && inFlight && held?.isCancelled == false }

    /** The failures' backoff now (tests). */
    internal val backoffForTests: Long get() = synchronized(lock) { backoffMillis }

    /** The phase's name (tests). */
    internal val phaseForTests: String get() = synchronized(lock) { phase.name }

    /**
     * The app came to the foreground ([foreground] true) or went to the background (false). Main thread; cheap: no
     * I/O. In the foreground with a config that allows it, the config is asked for again (or the request already
     * running is joined), and the wait starts with its outcome; with none due, the wait starts with the version in use.
     */
    fun setForeground(foreground: Boolean) {
        try {
            var cancel: CancelHandle? = null
            var refetch = false
            synchronized(lock) {
                if (retired || this.foreground == foreground) return
                this.foreground = foreground
                generation++
                cancelTimerLocked()
                if (!foreground) {
                    cancel = held
                    held = null
                    if (phase != Phase.STOPPED) phase = Phase.IDLE
                    NetLog.d("config changes: paused (background)")
                } else if (phase != Phase.STOPPED && allowedVersion(core.cachedConfig()) != null) {
                    phase = Phase.AWAIT_REFETCH
                    refetch = true
                }
            }
            cancel?.let { h -> cancelRunner(Runnable { h.cancel() }) }
            if (refetch) refetch(skipGap = false, onForeground = true)
        } catch (t: Throwable) {
            NetLog.d("config changes: ${t.javaClass.simpleName}")
        }
    }

    /** The core was replaced (another project or server): the held request is cancelled, nothing more is sent. */
    fun retire() {
        val cancel = synchronized(lock) {
            retired = true
            generation++
            cancelTimerLocked()
            phase = Phase.IDLE
            held.also { held = null }
        }
        cancel?.let { h -> cancelRunner(Runnable { h.cancel() }) }
    }

    /**
     * `reset()` gave the install a new ID: the request held under the old one is cancelled at once, and the wait starts
     * again under the new one (with the config in use), so nothing sent after a reset carries the ID before it.
     */
    fun onReset() {
        try {
            val cancel = synchronized(lock) {
                if (retired) return
                generation++
                cancelTimerLocked()
                val h = held
                held = null
                if (phase != Phase.STOPPED) {
                    phase = Phase.IDLE
                    if (foreground) waitWithVersionLocked(core.cachedConfig())
                }
                h
            }
            cancel?.let { h -> cancelRunner(Runnable { h.cancel() }) }
        } catch (t: Throwable) {
            NetLog.d("config changes: ${t.javaClass.simpleName}")
        }
    }

    /** A config request of [core]'s ended (any, not only the watcher's own), in the order they were applied. */
    fun onConfigOutcome(o: ConfigOutcome) {
        try {
            var cancel: CancelHandle? = null
            synchronized(lock) {
                if (retired) return
                if (o.ok && phase == Phase.STOPPED) phase = Phase.IDLE
                if (!foreground) return
                when (phase) {
                    Phase.AWAIT_REFETCH -> if (o.ok) waitWithVersionLocked(o.config) else refetchFailedLocked(o.retryAfterSeconds)
                    // Someone else's request brought the config: no need to retry ours.
                    Phase.REFETCH_TIMER -> if (o.ok) {
                        cancelTimerLocked()
                        waitWithVersionLocked(o.config)
                    }
                    Phase.IDLE -> if (o.ok) waitWithVersionLocked(o.config)
                    // A config that no longer allows waiting ends the wait under way.
                    Phase.WAITING, Phase.WAIT_TIMER -> if (o.ok && allowedVersion(o.config) == null) {
                        cancelTimerLocked()
                        if (phase == Phase.WAITING) {
                            generation++
                            cancel = held
                            held = null
                        }
                        phase = Phase.IDLE
                    }
                    Phase.STOPPED -> Unit
                }
            }
            cancel?.let { h -> cancelRunner(Runnable { h.cancel() }) }
        } catch (t: Throwable) {
            NetLog.d("config changes: ${t.javaClass.simpleName}")
        }
    }

    /** The version to wait with: the config's, when it allows waiting and the network is on; else null. */
    private fun allowedVersion(c: SdkConfig?): String? {
        if (c == null || !c.configChangesEnabled || core.baseUrl == BaseUrls.OFF) return null
        return c.configVersion?.takeIf { ApiClient.CONFIG_VERSION.matches(it) }
    }

    /** The lock held: waits with [config]'s version (now, or at a `429`'s `Retry-After`), or stops without one. */
    private fun waitWithVersionLocked(config: SdkConfig?) {
        if (allowedVersion(config) == null) {
            phase = Phase.IDLE
            return
        }
        val wait = notBefore - clock.nowMillis()
        if (wait > 0) scheduleWaitLocked(wait) else startWaitLocked()
    }

    /** The lock held: a wait starts after [delayMillis]. */
    private fun scheduleWaitLocked(delayMillis: Long) {
        phase = Phase.WAIT_TIMER
        scheduleLocked(delayMillis) {
            if (phase == Phase.WAIT_TIMER) startWaitLocked()
        }
    }

    /** The lock held: sends the wait now, unless a request still runs (it starts this one when it returns). */
    private fun startWaitLocked() {
        phase = Phase.WAITING
        if (inFlight) return
        val since = allowedVersion(core.cachedConfig())
        if (since == null || !foreground || retired) {
            phase = Phase.IDLE
            return
        }
        inFlight = true
        val handle = CancelHandle()
        held = handle
        val g = generation
        lane.execute(Runnable { runWait(g, since, handle) })
    }

    /** The lane: one wait, from send to answer. */
    private fun runWait(g: Long, since: String, handle: CancelHandle) {
        var status = -1
        var answer: ConfigChangesAnswer? = null
        var retryAfter: Long? = null
        var sent = true
        try {
            val r = core.waitForConfigChange(since, handle)
            if (r == null) {
                sent = false
            } else {
                status = r.status
                if (status == 200) answer = ApiClient.parseConfigChanges(r.body)
                retryAfter = r.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            }
        } catch (_: IOException) {
            // No network, a time-out, or the cancel: status stays -1.
        } catch (t: Throwable) {
            NetLog.d("config changes: ${t.javaClass.simpleName}")
        }
        var refetch = false
        synchronized(lock) {
            inFlight = false
            if (held === handle) held = null
            if (g != generation || handle.isCancelled || retired || phase != Phase.WAITING || !foreground) {
                // Dropped silently (the background, a retire, a config that ended it). A wait asked for meanwhile
                // starts now that this one is over.
                if (phase == Phase.WAITING && foreground && !retired) startWaitLocked()
                return
            }
            if (!sent) {
                phase = Phase.IDLE
                return
            }
            NetLog.d(if (status < 0) "config changes: network error" else "config changes: $status")
            when {
                status == 200 && answer != null -> {
                    backoffMillis = INITIAL_BACKOFF_MILLIS
                    when {
                        !answer.enabled -> phase = Phase.STOPPED
                        answer.changed -> {
                            phase = Phase.AWAIT_REFETCH
                            refetch = true
                        }
                        else -> scheduleWaitLocked(random.nextLong(0, MAX_REWAIT_MILLIS + 1))
                    }
                }
                status == 429 -> {
                    phase = Phase.STOPPED
                    notBefore = clock.nowMillis() + (retryAfter ?: DEFAULT_429_SECONDS).coerceAtMost(MAX_RETRY_AFTER_SECONDS) * 1000
                }
                status == 401 || status == 403 -> phase = Phase.STOPPED
                else -> scheduleWaitLocked(nextBackoffLocked())
            }
        }
        if (refetch) refetch(skipGap = true, onForeground = false)
    }

    /**
     * Asks [core] for the config (outside the lock: its outcome may come on this thread). A refusal by the bounds is a
     * failed refetch, except the foreground's: then the wait starts with the version in use.
     */
    private fun refetch(skipGap: Boolean, onForeground: Boolean) {
        val g = synchronized(lock) { generation }
        val asked = try {
            core.requestConfig(null, joinRunning = true, skipGap = skipGap)
        } catch (_: Throwable) {
            false
        }
        if (asked) return
        synchronized(lock) {
            if (g != generation || phase != Phase.AWAIT_REFETCH || !foreground || retired) return
            if (onForeground) waitWithVersionLocked(core.cachedConfig()) else refetchFailedLocked(null)
        }
    }

    /** The lock held: the config's request failed: asked again after [retryAfterSeconds], else after the backoff. */
    private fun refetchFailedLocked(retryAfterSeconds: Long?) {
        phase = Phase.REFETCH_TIMER
        val delay = retryAfterSeconds?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)?.times(1000) ?: nextBackoffLocked()
        scheduleLocked(delay) {
            if (phase == Phase.REFETCH_TIMER) {
                phase = Phase.AWAIT_REFETCH
                // Outside the lock: the lane runs the request's start (cheap: a lock and the executor's queue).
                lane.execute(Runnable { refetch(skipGap = false, onForeground = false) })
            }
        }
    }

    /** The lock held: a random wait in [0, backoff] (full jitter); the backoff doubles, to [MAX_BACKOFF_MILLIS]. */
    private fun nextBackoffLocked(): Long {
        val wait = random.nextLong(0, backoffMillis + 1)
        backoffMillis = (backoffMillis * 2).coerceAtMost(MAX_BACKOFF_MILLIS)
        return wait
    }

    /** The lock held: [block] runs under the lock after [delayMillis], unless the timer is cancelled or replaced. */
    private fun scheduleLocked(delayMillis: Long, block: () -> Unit) {
        cancelTimerLocked()
        val id = ++timerId
        val g = generation
        timerCancel = lane.schedule(delayMillis.coerceAtLeast(0), Runnable {
            synchronized(lock) {
                if (id != timerId || g != generation || retired || !foreground) return@Runnable
                timerCancel = null
                block()
            }
        })
    }

    private fun cancelTimerLocked() {
        timerId++
        val c = timerCancel ?: return
        timerCancel = null
        try {
            c()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val INITIAL_BACKOFF_MILLIS: Long = 1_000
        const val MAX_BACKOFF_MILLIS: Long = 60_000

        /** After `changed: false`: wait again within this long (a random time). */
        const val MAX_REWAIT_MILLIS: Long = 1_000

        /** A `429` without a `Retry-After`. */
        const val DEFAULT_429_SECONDS: Long = 60

        /** The longest `Retry-After` honoured. */
        const val MAX_RETRY_AFTER_SECONDS: Long = 3_600
    }
}
