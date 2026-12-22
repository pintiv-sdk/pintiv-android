package dev.pintiv.feedback.net

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * App Review's tip ("Your team asked you to open …"): the builds whose tip was dismissed with "Got it", kept on the
 * device in the SDK's own preferences file (the build's version and build number only, never a person or a screen), at
 * most [MAX_BUILDS], the oldest dropped first. Read and written off the main thread, in order (one worker);
 * `Pintiv.reset()` clears it.
 */
@PintivInternalApi
public object ReviewAskStore {
    internal const val FILE: String = "dev.pintiv.review_ask"
    internal const val KEY: String = "dismissed"
    public const val MAX_BUILDS: Int = 20
    private const val MAX_KEY_CHARS = 200

    /** Where the list lives: the app's preferences file, or memory in the JVM tests. */
    internal interface Storage {
        fun read(): String?
        fun write(value: String?)
    }

    private class Prefs(private val app: Context) : Storage {
        private val prefs by lazy { app.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
        override fun read(): String? = prefs.getString(KEY, null)
        override fun write(value: String?) {
            val e = prefs.edit()
            if (value == null) e.remove(KEY) else e.putString(KEY, value)
            e.apply()
        }
    }

    @Volatile
    internal var storage: Storage? = null

    /** One thread of its own, made on first use, so the reads and writes run in the order they were asked for. */
    private val serial by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pintiv-review-ask").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    }

    /** Runs the store's work in order, off the main thread, on [serial] (the JVM tests run it at once). */
    @Volatile
    internal var worker: (Runnable) -> Unit = { r -> serial.execute(r) }

    /** Hands an answer back to the main thread (the JVM tests run it at once). */
    @Volatile
    internal var main: (Runnable) -> Unit = { r -> Handler(Looper.getMainLooper()).post(r) }

    private val lock = Any()

    /** What was read (null until the first read finished). Under [lock]. */
    private var dismissed: List<String>? = null

    /** Bumped by [clear]: a read that started before it is dropped. Under [lock]. */
    private var generation = 0

    /** `PintivNetwork.configure`: the app's preferences (nothing is read until the first tip). */
    internal fun attach(app: Context) {
        if (storage == null) storage = Prefs(app.applicationContext ?: app)
    }

    /** The list as stored: one build key a line, at most [MAX_BUILDS] (the newest), each at most 200 characters. Pure. */
    internal fun decode(value: String?): List<String> =
        value.orEmpty().split('\n').filter { it.isNotEmpty() && it.length <= MAX_KEY_CHARS }.distinct().takeLast(MAX_BUILDS)

    internal fun encode(list: List<String>): String = list.takeLast(MAX_BUILDS).joinToString("\n")

    /** [list] with [buildKey] last (moved there when it was in it), at most [MAX_BUILDS], the oldest dropped. Pure. */
    internal fun with(list: List<String>, buildKey: String): List<String> = (list.filter { it != buildKey } + buildKey).takeLast(MAX_BUILDS)

    /** Whether [buildKey]'s tip was dismissed; [done] on the main thread (read once per launch, off the main thread). */
    @JvmStatic
    public fun isDismissed(buildKey: String, done: (Boolean) -> Unit) {
        val known = synchronized(lock) { dismissed }
        if (known != null) {
            post(main) { done(buildKey in known) }
            return
        }
        val started = synchronized(lock) { generation }
        post(worker) {
            val list = try {
                decode(storage?.read())
            } catch (_: Throwable) {
                emptyList()
            }
            val now = synchronized(lock) {
                if (generation == started && dismissed == null) dismissed = list
                dismissed ?: list
            }
            post(main) { done(buildKey in now) }
        }
    }

    /** "Got it": kept for [buildKey] (written off the main thread). */
    @JvmStatic
    public fun dismiss(buildKey: String) {
        if (buildKey.isEmpty() || buildKey.length > MAX_KEY_CHARS || '\n' in buildKey) return
        val read = synchronized(lock) {
            val was = dismissed
            dismissed = with(was.orEmpty(), buildKey)
            was != null
        }
        post(worker) {
            try {
                val s = storage ?: return@post
                // Not read yet in this launch: merged with what's stored, so nothing kept is lost.
                val list = if (read) synchronized(lock) { dismissed.orEmpty() } else with(decode(s.read()), buildKey)
                s.write(encode(list))
            } catch (_: Throwable) {
            }
        }
    }

    /** `Pintiv.reset()`: forgotten. */
    @JvmStatic
    public fun clear() {
        synchronized(lock) {
            generation++
            dismissed = emptyList()
        }
        post(worker) {
            try {
                storage?.write(null)
            } catch (_: Throwable) {
            }
        }
    }

    /** Tests: forgets what was read (the next [isDismissed] reads the storage again). */
    internal fun resetForTests() = synchronized(lock) {
        generation++
        dismissed = null
    }

    /**
     * Hands [r] to [on]: what it throws is pintiv's own, handed to the background error sink ([guarded]: reported, and
     * feedback off until the app restarts), never to the thread. The storage's own failures are caught where they happen.
     */
    private inline fun post(on: (Runnable) -> Unit, crossinline r: () -> Unit) {
        try {
            on(guarded(Runnable { r() }))
        } catch (_: Throwable) {
        }
    }
}
