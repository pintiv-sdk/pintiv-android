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
}

/**
 * The SDK's own small executor: two background threads at most, created on first use (never at configure) and gone
 * after 15 seconds idle. Its work is bounded by design: one config fetch, one draft's submission and one sign-in call
 * at a time.
 */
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

/** Wraps a task so nothing it throws reaches the thread (or the host app). */
internal fun guarded(task: Runnable): Runnable = Runnable {
    try {
        task.run()
    } catch (t: Throwable) {
        NetLog.d("background task failed: ${t.javaClass.simpleName}")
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
}
