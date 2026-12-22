package dev.pintiv.feedback.net

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * What the emoji picker remembers, as the web's and the iOS SDK's do: the last picks (Frequently used: at most
 * [FREQUENT_MAX], most recent first) and the skin tone (0, the default, to 5), in the SDK's own preferences file
 * (emoji only, never a person, a text or a screen). Read when the picker first opens, never at launch; read and written
 * off the main thread, in order (one worker); every value checked when read (anything unexpected is ignored).
 * `Pintiv.reset()` clears both.
 */
@PintivInternalApi
public object EmojiPickerStore {
    internal const val FILE: String = "dev.pintiv.emoji"
    internal const val KEY_FREQUENT: String = "frequent"
    internal const val KEY_TONE: String = "tone"
    public const val FREQUENT_MAX: Int = 16

    /** Longer than any emoji the picker shows, in UTF-8 bytes: such a stored value is ignored. */
    public const val MAX_EMOJI_BYTES: Int = 64

    /** The skin tones: 0 (the default) to 5. */
    internal const val TONE_COUNT: Int = 6

    /** Longer than any list this code writes: such a stored value is ignored rather than split. */
    private const val MAX_STORED_CHARS = 4096

    /** Frequently used before any pick (the web's); the caller keeps the ones its catalog knows. */
    @JvmField
    public val FREQUENT_DEFAULT: List<String> = listOf("👍", "❤️", "😂", "🔥", "👀", "🎉", "🙏", "✅", "🚀")

    /** Where the picks and tone live: the app's preferences file, or memory in the JVM tests. */
    internal interface Storage {
        fun readFrequent(): String?
        fun readTone(): Int?
        fun writeFrequent(value: String?)
        fun writeTone(value: Int?)
    }

    private class Prefs(private val app: Context) : Storage {
        private val prefs by lazy { app.getSharedPreferences(FILE, Context.MODE_PRIVATE) }

        override fun readFrequent(): String? = try {
            prefs.getString(KEY_FREQUENT, null)
        } catch (_: Throwable) {
            null // another type under the key: ignored
        }

        override fun readTone(): Int? = try {
            if (prefs.contains(KEY_TONE)) prefs.getInt(KEY_TONE, 0) else null
        } catch (_: Throwable) {
            null
        }

        override fun writeFrequent(value: String?) {
            val e = prefs.edit()
            if (value == null) e.remove(KEY_FREQUENT) else e.putString(KEY_FREQUENT, value)
            e.apply()
        }

        override fun writeTone(value: Int?) {
            val e = prefs.edit()
            if (value == null) e.remove(KEY_TONE) else e.putInt(KEY_TONE, value)
            e.apply()
        }
    }

    @Volatile
    internal var storage: Storage? = null

    /** One thread of its own, made on first use, so the reads and writes run in the order they were asked for. */
    private val serial by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pintiv-emoji-store").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    }

    /** Runs the store's work in order, off the main thread, on [serial] (the JVM tests run it at once). */
    @Volatile
    internal var worker: (Runnable) -> Unit = { r -> serial.execute(r) }

    /** Hands an answer back to the main thread (the JVM tests run it at once). */
    @Volatile
    internal var main: (Runnable) -> Unit = { r -> Handler(Looper.getMainLooper()).post(r) }

    private val lock = Any()

    /** The picks (null until the first read finished). Under [lock]. */
    private var picks: List<String>? = null

    /** Picked before the first read finished, oldest first: put over what's read. Under [lock]. */
    private val pending = ArrayList<String>()

    /** The tone (null until read or set). Under [lock]. */
    private var tone: Int? = null

    /** Bumped by [clear]: a read or write that started before it is dropped. Under [lock]. */
    private var generation = 0

    /** `PintivNetwork.configure`: the app's preferences (nothing is read until the picker opens). */
    internal fun attach(app: Context) {
        if (storage == null) storage = Prefs(app.applicationContext ?: app)
    }

    /** Whether [emoji] can be kept: not empty, at most [MAX_EMOJI_BYTES] UTF-8 bytes, no line break. Pure. */
    internal fun isKeepable(emoji: String): Boolean =
        emoji.isNotEmpty() && '\n' !in emoji && emoji.length <= MAX_EMOJI_BYTES && utf8Bytes(emoji) <= MAX_EMOJI_BYTES

    /** Only keepable emoji, once each, at most [FREQUENT_MAX], in order. Pure. */
    internal fun clean(list: List<String>): List<String> {
        val out = ArrayList<String>()
        for (emoji in list) {
            if (!isKeepable(emoji) || emoji in out) continue
            out.add(emoji)
            if (out.size >= FREQUENT_MAX) break
        }
        return out
    }

    /** [list] with [emoji] first (moved there when it was in it), at most [FREQUENT_MAX]. Pure. */
    internal fun with(list: List<String>, emoji: String): List<String> = clean(listOf(emoji) + list)

    /** The picks as stored: one emoji a line, most recent first, cleaned. Pure. */
    internal fun decode(value: String?): List<String> {
        if (value == null || value.length > MAX_STORED_CHARS) return emptyList()
        return clean(value.split('\n').take(FREQUENT_MAX * 4))
    }

    internal fun encode(list: List<String>): String = clean(list).joinToString("\n")

    /** A stored tone: 0 to 5, else 0. Pure. */
    internal fun decodeTone(value: Int?): Int = if (value != null && value in 0 until TONE_COUNT) value else 0

    /**
     * Frequently used (the stored picks, most recent first; empty when there are none: the caller then shows
     * [FREQUENT_DEFAULT]) and the skin tone; [done] on the main thread (read once per launch, off the main thread).
     */
    @JvmStatic
    public fun load(done: (frequent: List<String>, tone: Int) -> Unit) {
        try {
            val known = synchronized(lock) {
                val p = picks
                val t = tone
                if (p != null && t != null) p to t else null
            }
            if (known != null) {
                post(main) { done(known.first, known.second) }
                return
            }
            val started = synchronized(lock) { generation }
            post(worker) {
                val s = storage
                val stored = try {
                    decode(s?.readFrequent())
                } catch (_: Throwable) {
                    emptyList()
                }
                val storedTone = try {
                    decodeTone(s?.readTone())
                } catch (_: Throwable) {
                    0
                }
                val now = synchronized(lock) {
                    if (generation == started) {
                        if (picks == null) mergePending(stored)
                        if (tone == null) tone = storedTone
                    }
                    (picks ?: applyPending(stored)) to (tone ?: storedTone)
                }
                post(main) { done(now.first, now.second) }
            }
        } catch (_: Throwable) {
            post(main) { done(emptyList(), 0) }
        }
    }

    /** Puts [emoji] first in Frequently used (moved up when it's there already) and stores it; returns the new list. */
    @JvmStatic
    public fun record(emoji: String): List<String> {
        try {
            if (!isKeepable(emoji)) return synchronized(lock) { picks ?: applyPending(emptyList()) }
            val (list, started) = synchronized(lock) {
                val was = picks
                val now = if (was != null) {
                    with(was, emoji).also { picks = it }
                } else {
                    pending.add(emoji)
                    applyPending(emptyList())
                }
                now to generation
            }
            post(worker) {
                val s = storage ?: return@post
                val read = synchronized(lock) { if (generation != started) return@post else picks }
                // Not read yet in this launch: merged with what's stored, so no earlier pick is lost.
                val toWrite = read ?: run {
                    val stored = decode(s.readFrequent())
                    synchronized(lock) {
                        if (generation != started) return@post
                        if (picks == null) mergePending(stored)
                        picks.orEmpty()
                    }
                }
                s.writeFrequent(encode(toWrite))
            }
            return list
        } catch (_: Throwable) {
            return listOf(emoji).filter { isKeepable(it) }
        }
    }

    /** The skin tone chosen, 0 (default) to 5; anything else is ignored. */
    @JvmStatic
    public fun setTone(tone: Int) {
        if (tone !in 0 until TONE_COUNT) return
        try {
            val started = synchronized(lock) {
                this.tone = tone
                generation
            }
            post(worker) {
                val s = storage ?: return@post
                if (synchronized(lock) { generation != started }) return@post
                s.writeTone(tone)
            }
        } catch (_: Throwable) {
        }
    }

    /** `Pintiv.reset()`: the picks and the tone forgotten. */
    @JvmStatic
    public fun clear() {
        try {
            synchronized(lock) {
                generation++
                picks = emptyList()
                pending.clear()
                tone = 0
            }
            post(worker) {
                val s = storage ?: return@post
                s.writeFrequent(null)
                s.writeTone(null)
            }
        } catch (_: Throwable) {
        }
    }

    /** Tests: forgets what was read (the next [load] reads the storage again). */
    internal fun resetForTests() = synchronized(lock) {
        generation++
        picks = null
        pending.clear()
        tone = null
    }

    /** Under [lock]: the picks made before the read, put over [stored]. */
    private fun applyPending(stored: List<String>): List<String> = pending.fold(stored) { list, emoji -> with(list, emoji) }

    /** Under [lock]: [picks] from [stored] and the pending picks. */
    private fun mergePending(stored: List<String>) {
        picks = applyPending(stored)
        pending.clear()
    }

    private fun utf8Bytes(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            bytes += when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return bytes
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
