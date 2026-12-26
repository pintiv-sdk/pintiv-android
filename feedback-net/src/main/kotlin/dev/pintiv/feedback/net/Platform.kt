package dev.pintiv.feedback.net

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Monotonic time in milliseconds (never the wall clock, which the user can change). */
internal fun interface Clock {
    fun nowMillis(): Long
}

/** Runs work off the main thread, now or later. */
internal interface Scheduler {
    fun execute(task: Runnable)
    fun schedule(delayMillis: Long, task: Runnable)
}

/** Delivers callbacks on the main thread. */
internal fun interface MainThread {
    fun post(task: Runnable)
}

internal object SystemClockSource : Clock {
    override fun nowMillis(): Long = SystemClock.elapsedRealtime()
}

internal object AndroidMainThread : MainThread {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun post(task: Runnable) {
        try {
            handler.post(task)
        } catch (_: Throwable) {
        }
    }

    /** Runs [task] on the main thread after [delayMillis] (a timer: the task must be short). */
    fun postDelayed(delayMillis: Long, task: Runnable) {
        try {
            handler.postDelayed(task, delayMillis.coerceAtLeast(0))
        } catch (_: Throwable) {
        }
    }
}

/**
 * App Review's own lane: one background thread, so its uploads never hold the threads the config
 * and feedback's sends use, its requests go one at a time, and its outbox's saves and deletes run in the order they
 * were asked for (a `reset()` after a save always deletes it).
 */
internal object ReviewExecutor : Scheduler by SerialLane("pintiv-review")

/**
 * "Is this fixed for you?"'s own lane: one background thread, so an answer and the offline answers'
 * sends go one at a time (never one answer twice at once), and its saves and deletes run in the order they were asked
 * for (a `reset()` after a save always deletes it).
 */
internal object FixAskExecutor : Scheduler by SerialLane("pintiv-fix-ask")

/** One background thread, made on first use and gone after 15 seconds idle; never throws to the caller. */
internal class SerialLane(private val name: String) : Scheduler {
    private val executor by lazy {
        ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                r.run()
            }, name).apply { isDaemon = true }
        }).apply {
            setKeepAliveTime(15, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
        }
    }

    override fun execute(task: Runnable) {
        schedule(0, task)
    }

    override fun schedule(delayMillis: Long, task: Runnable) {
        try {
            executor.schedule(guarded(task), delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            NetLog.d("executor refused a task")
        }
    }
}

/**
 * The SDK's own small executor: two background threads at most, created on first use (never at configure) and gone
 * after 15 seconds idle. Its work is bounded by design: one config fetch, one draft's submission and one sign-in call
 * at a time.
 */
/**
 * The change signal's cancels: each on a short-lived daemon thread of its own, so a background or a reset disconnects
 * the held request at once, never waiting behind [NetExecutor]'s requests, and never on the main thread. A cancel only
 * closes a socket. Never throws.
 */
internal object CancelThreads {
    fun run(task: Runnable) {
        try {
            Thread(guarded(task), "pintiv-config-changes-cancel").apply { isDaemon = true }.start()
        } catch (_: Throwable) {
            NetLog.d("config changes: cancel not started")
        }
    }
}

internal object NetExecutor : Scheduler {
    private val count = AtomicInteger()

    private val executor by lazy {
        ScheduledThreadPoolExecutor(2, ThreadFactory { r ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                r.run()
            }, "pintiv-net-${count.incrementAndGet()}").apply { isDaemon = true }
        }).apply {
            setKeepAliveTime(15, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
        }
    }

    override fun execute(task: Runnable) {
        schedule(0, task)
    }

    override fun schedule(delayMillis: Long, task: Runnable) {
        try {
            executor.schedule(guarded(task), delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            NetLog.d("executor refused a task")
        }
    }
}

/**
 * The usage counts' own executor: one background thread, created on first use (never at configure) and gone after 15
 * seconds idle, so a usage request (and its retry) never holds one of [NetExecutor]'s two threads from the config
 * fetch, a submission or the outbox.
 */
internal object UsageExecutor : Scheduler {
    private val executor by lazy {
        ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                r.run()
            }, "pintiv-usage").apply { isDaemon = true }
        }).apply {
            setKeepAliveTime(15, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
        }
    }

    override fun execute(task: Runnable) {
        schedule(0, task)
    }

    override fun schedule(delayMillis: Long, task: Runnable) {
        try {
            executor.schedule(guarded(task), delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            NetLog.d("usage executor refused a task")
        }
    }
}

/**
 * The change signal's own lane: one background thread, created on first use (never at configure) and gone after 15
 * seconds idle, so its held request (up to a minute) never takes one of [NetExecutor]'s threads. Its timers can be
 * cancelled (and are removed from the queue then), so a cancelled wait never keeps the thread alive.
 */
internal object ConfigChangesExecutor : WatcherLane {
    private val executor by lazy {
        ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                r.run()
            }, "pintiv-config-changes").apply { isDaemon = true }
        }).apply {
            setKeepAliveTime(15, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
        }
    }

    override fun execute(task: Runnable) {
        schedule(0, task)
    }

    override fun schedule(delayMillis: Long, task: Runnable): () -> Unit = try {
        val f = executor.schedule(guarded(task), delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        ({
            try {
                f.cancel(false)
            } catch (_: Throwable) {
            }
        })
    } catch (_: Throwable) {
        NetLog.d("config changes executor refused a task")
        ({})
    }
}

/** The network events' delivery on the main thread: whether the one being delivered now is stale. */
internal object NetEvents {
    /** True while a stale event (a retired core's, or a send's from before a reset) is being delivered. Main thread. */
    @Volatile
    var deliveringStale: Boolean = false
        private set

    inline fun deliver(stale: Boolean, block: () -> Unit) {
        val before = deliveringStale
        deliveringStale = stale
        try {
            block()
        } finally {
            deliveringStale = before
        }
    }
}

/**
 * Wraps a task so nothing it throws reaches the thread (or the host app): an error there is pintiv's own, handed to
 * [NetFailSafe.sink] (the feedback UI's fail-safe: reported, and feedback off until the app restarts).
 */
internal fun guarded(task: Runnable): Runnable = Runnable {
    try {
        task.run()
    } catch (t: Throwable) {
        NetLog.d("background task failed: ${t.javaClass.simpleName}")
        NetFailSafe.report(t)
    }
}

/** Where the network's background errors go (this module has no dependency: the feedback UI sets it). */
internal object NetFailSafe {
    @Volatile
    var sink: ((Throwable) -> Unit)? = null

    /**
     * An error of pintiv's own, caught in a background task that keeps going (never a network or storage failure, which
     * stay plain drops): handed to [sink]. Any thread; never throws.
     */
    fun report(t: Throwable) {
        try {
            sink?.invoke(t)
        } catch (_: Throwable) {
        }
    }
}

/** Debug-only logging: reasons, status codes and counts, never content. Silent in a release (non-debuggable) host app. */
internal object NetLog {
    @Volatile
    var debuggable: Boolean = false

    fun d(message: String) {
        if (!debuggable) return
        try {
            Log.d("pintiv", message)
        } catch (_: Throwable) {
        }
    }

    /** A warning about how the app uses pintiv (debug builds only, as [d]). */
    fun w(message: String) {
        if (!debuggable) return
        try {
            warnings?.invoke(message)
            Log.w("pintiv", message)
        } catch (_: Throwable) {
        }
    }

    /** Tests: receives each warning [w] logs. */
    @Volatile
    var warnings: ((String) -> Unit)? = null
}
