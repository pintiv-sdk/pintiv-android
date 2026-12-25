package dev.pintiv.feedback.ui

import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * App Review's watches: one watcher per key (a window), both held weakly, so a window that goes away takes its entry
 * with it. Main thread only.
 *
 * The garbage collector clears a weak key at any moment, even between two calls on the same line: the map's size can
 * count an entry its walk no longer finds. Nothing here trusts the size while walking ([live] only follows the
 * iterator, which skips a cleared key), and nothing is removed while a walk is under way (the walk is over a copy).
 */
internal class WeakWatches<K : Any, W : Any>(
    private val map: MutableMap<K, WeakReference<W>> = WeakHashMap(),
) {
    operator fun get(key: K): W? = map[key]?.get()

    operator fun set(key: K, watcher: W) {
        map[key] = WeakReference(watcher)
    }

    /** The entries still known (a cleared key may still count until the map next tidies itself). */
    val size: Int get() = map.size

    /** A copy of the live entries, each key and watcher held strongly for as long as the copy is. Never throws. */
    fun live(): List<Pair<K, W>> = walk().first

    /** [live], and what stopped the walk early (null: it went through every entry). Never throws. */
    private fun walk(): Pair<List<Pair<K, W>>, Throwable?> {
        val out = ArrayList<Pair<K, W>>()
        return try {
            val entries = map.entries.iterator()
            while (entries.hasNext()) {
                val e = entries.next()
                // A key the GC cleared after the iterator passed it reads as null here: skipped, like a cleared watcher.
                val key: K? = e.key
                val watcher = e.value?.get()
                if (key != null && watcher != null) out.add(key to watcher)
            }
            out to null
        } catch (t: Throwable) {
            // What was copied before the failure is still detached; the failure goes to the caller, to be contained.
            out to t
        }
    }

    /**
     * Turns every watch off and takes it out where it can: [stop] each watcher first (it then passes everything through,
     * whatever happens next), then [restore] it (true: it is out of the window, so it is forgotten; false: it stays
     * known, inert, for a later start to turn back on). Each entry is on its own: one that fails never keeps the others
     * from being stopped and restored. Returns the first failure (null: none), for the caller to contain.
     */
    fun detachAll(stop: (W) -> Unit, restore: (K, W) -> Boolean): Throwable? {
        val (entries, walkFailure) = walk()
        var failure: Throwable? = walkFailure
        for ((key, watcher) in entries) {
            try {
                stop(watcher)
            } catch (t: Throwable) {
                if (failure == null) failure = t
            }
            try {
                if (restore(key, watcher)) map.remove(key)
            } catch (t: Throwable) {
                if (failure == null) failure = t
            }
        }
        return failure
    }
}
