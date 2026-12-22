package dev.pintiv.feedback.net

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Whether `Pintiv.reset()` has anything to forget: "clean" once a full reset has finished (its file and Keystore work
 * included) and, since, nothing was set (an identity token, a non-empty context, a pintiv sign-in session) and this
 * install sent or saved no feedback (a submission sent, staged or saved; a pin reply, reaction or upvote sent). A reset
 * while known clean does nothing at all: the installation ID, the tour and an open feedback flow all stay.
 *
 * One boolean, kept in the SDK's file ([read] and [write], worker only) and cached in memory, so [reset] is cheap
 * on the main thread. Not known yet (not read in this process) counts as not clean: the reset runs, at once, as ever.
 * Absent (a fresh install, or an upgrade from a version without it) counts as not clean. Every method may be called
 * from any thread and never throws.
 */
internal class ResetState(
    /** The stored value, or null when there is none (or it can't be read). Worker only. */
    private val read: () -> Boolean?,
    /** Stores the value. Worker only. */
    private val write: (Boolean) -> Unit,
    private val worker: (Runnable) -> Unit,
) {
    private val lock = Any()

    /** The value in memory: a change sets it at once; the file's read only fills it while it's still null. */
    private val cachedRef = AtomicReference<Boolean?>(null)

    /** Null until read (or until something sets it in this process). */
    private var cached: Boolean?
        get() = cachedRef.get()
        set(value) = cachedRef.set(value)

    /** What the file holds as far as this process knows (null: not written by it). Under [lock]. */
    private var written: Boolean? = null

    /** True once "not clean" is known to be in the file (no write needed for the next change). */
    @Volatile
    private var notCleanOnDisk = false

    /** Bumped by every change: a reset finishing after one never records clean. */
    private val changes = AtomicInteger()

    /** Clean now, as known in memory (null: not read yet). */
    val isClean: Boolean? get() = cached

    /**
     * Worker: reads the stored value once (a reset before this runs in full, as ever). Something set while the file is
     * read (an `identify` on the main thread) wins over the file's "clean": the read only fills memory still unset
     * (compare-and-set), so a change's `false` is never overwritten, whatever the order.
     */
    fun load() {
        try {
            synchronized(lock) {
                if (cached != null) return
                val stored = try {
                    read()
                } catch (_: Throwable) {
                    null
                }
                if (cachedRef.compareAndSet(null, stored ?: false)) {
                    written = stored
                    if (stored == false) notCleanOnDisk = true
                }
                // Else a change came first: memory says not clean, and that change writes it to the file.
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Something to forget now (any thread, the main one included): an identity token or a non-empty context, a draft
     * made or written, a Send tapped, an open feedback flow. In memory at once (the next reset is a full one); written
     * to the file on the worker, only when it doesn't say so already. Cheap: called on each draft change.
     */
    fun changed() {
        changes.incrementAndGet()
        cached = false
        if (!notCleanOnDisk) persist()
    }

    /**
     * Worker only: [changed], written before returning. Called before a sign-in session is saved, and before a
     * submission (or a pin reply, reaction or upvote) is staged or sent: the file says "not clean" before anything of
     * this person can be on the server or in the outbox.
     */
    fun changedNow() {
        changes.incrementAndGet()
        cached = false
        writeNow()
    }

    /**
     * Worker only, before a report is written to the outbox: the file says "not clean" when memory does, so a process
     * that dies after the write never finds the file clean with that report still on disk.
     */
    fun writeNow() {
        try {
            synchronized(lock) {
                val v = cached ?: return
                if (v == false && written != false) {
                    write(false)
                    written = false
                }
                if (v == false && written == false) notCleanOnDisk = true
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * `Pintiv.reset()`: does nothing when known clean; otherwise runs [full] (the reset as ever, at once, on the
     * calling thread), which calls its `done` once all its file and Keystore work has finished. Clean is recorded
     * then, and only when nothing was set since the reset began.
     */
    fun reset(full: (done: () -> Unit) -> Unit) {
        if (cached == true) {
            NetLog.d("reset: nothing to forget since the last reset (nothing changed)")
            return
        }
        val ticket = changes.get()
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = {
            if (once.compareAndSet(false, true)) {
                try {
                    worker(Runnable { markClean(ticket) })
                } catch (_: Throwable) {
                }
            }
        }
        try {
            full(done)
        } catch (t: Throwable) {
            NetLog.d("reset failed: ${t.javaClass.simpleName}")
        }
    }

    /** Worker: records clean, unless something was set since [ticket]. */
    private fun markClean(ticket: Int) {
        try {
            synchronized(lock) {
                if (changes.get() != ticket) return
                write(true)
                written = true
                notCleanOnDisk = false
                cached = true
            }
            // A change racing the lines above (it bumps the counter before it writes memory): not clean after all.
            if (changes.get() != ticket) {
                cached = false
                persist()
            }
        } catch (_: Throwable) {
        }
    }

    private fun persist() {
        try {
            worker(Runnable { writeNow() })
        } catch (_: Throwable) {
        }
    }

    companion object {
        /** The key in the SDK's file (`pintiv_sdk.xml`). */
        const val KEY: String = "resetClean"
    }
}
