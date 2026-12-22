package dev.pintiv.feedback.ui

import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Executors
import java.util.zip.Inflater

// The full emoji picker's catalog (the long-press bar's +), the same as the web SDK's picker and the iOS SDK's
// (EmojiPickerCatalog.swift): EmojiData's packed text decoded once, off the main thread, the first time the picker
// opens; the skin tones; the lookup from any emoji the picker shows (toned forms too) to its entry; and the search,
// with the web's ranking. What's typed in the search stays on the device: it's never sent, kept or logged. Nothing
// here runs at app launch, and a failure is dropped (the picker then shows Frequently used only).

/** The decoded emoji: every entry in the categories' order. Immutable once made, so it's shared across threads freely. */
internal class EmojiCatalog private constructor(
    val categories: List<Category>,
    val entries: List<Entry>,
) {
    internal data class Entry(
        /** The emoji without a skin tone. */
        val emoji: String,
        /** Its name, such as "face with tears of joy" (TalkBack reads it). */
        val name: String,
        /** Its shortcode without colons, such as "joy". */
        val code: String,
        /** 0: no skin tones; 1: a tone after the first code point; 2: after the first and the last. */
        val tone: Int,
        /** The lower-case name, shortcode and keywords, for the search. */
        val hay: String,
        /** Its category's index in [categories]. */
        val category: Int,
    )

    /** A category: its entries are `entries[start until end]`. */
    internal data class Category(val name: String, val start: Int, val end: Int)

    /** Every emoji shown (each toned form too) to its entry's index and tone. */
    private val byEmoji: Map<String, Pair<Int, Int>> = index(entries)

    /** The emoji of entry [index] in skin tone [tone] (0 to 5); "" for an index out of range. */
    fun toned(index: Int, tone: Int): String = entries.getOrNull(index)?.let { toned(it, tone) } ?: ""

    /** The entry index and tone of an emoji the picker shows; null for one it doesn't know. */
    fun lookup(emoji: String): Pair<Int, Int>? = byEmoji[emoji]

    /** The name of an emoji the picker shows (toned ones have their base's), or null. */
    fun name(emoji: String): String? = lookup(emoji)?.let { entries.getOrNull(it.first)?.name }

    /**
     * The entries (indices) whose name, shortcode or keywords contain every word of [query] (case-insensitive, colons
     * ignored, the first [MAX_SEARCH_WORDS] words), best first: the name or shortcode exactly, then a name or shortcode
     * that starts with the query, then the rest, each in the categories' order. An empty query finds nothing. The
     * web's `searchEmoji`.
     */
    fun search(query: String): List<Int> {
        val q = query.lowercase().replace(':', ' ').trim()
        if (q.isEmpty()) return emptyList()
        val words = splitWhitespace(q).take(MAX_SEARCH_WORDS)
        val qs = snake(q)
        val ranks = List(3) { ArrayList<Int>() }
        for ((index, entry) in entries.withIndex()) {
            if (!words.all { entry.hay.contains(it) }) continue
            val name = entry.name.lowercase()
            val rank = when {
                name == q || entry.code == q || entry.code == qs -> 0
                name.startsWith(q) || entry.code.startsWith(q) || (qs.isNotEmpty() && entry.code.startsWith(qs)) -> 1
                else -> 2
            }
            ranks[rank].add(index)
        }
        return ranks.flatten()
    }

    /**
     * A catalog without the entries whose base emoji [keep] rejects (such as the ones the device's font can't draw),
     * empty categories dropped (this one when nothing is left out); null when nothing is left. A throw from [keep]
     * keeps the emoji.
     */
    fun filtered(keep: (String) -> Boolean): EmojiCatalog? {
        val outCategories = ArrayList<Category>()
        val outEntries = ArrayList<Entry>()
        for (category in categories) {
            val start = outEntries.size
            val newIndex = outCategories.size
            for (i in category.start until category.end) {
                val entry = entries.getOrNull(i) ?: continue
                val kept = try {
                    keep(entry.emoji)
                } catch (_: Throwable) {
                    true
                }
                if (kept) outEntries.add(entry.copy(category = newIndex))
            }
            if (outEntries.size > start) outCategories.add(Category(category.name, start, outEntries.size))
        }
        if (outCategories.isEmpty()) return null
        // Nothing left out: this one (immutable, so shared).
        if (outEntries.size == entries.size) return this
        return EmojiCatalog(outCategories, outEntries)
    }

    internal companion object {
        /** The skin tone modifiers, 1 to 5 (0 is the default yellow). */
        val TONE_MARKS: List<Int?> = listOf(null, 0x1F3FB, 0x1F3FC, 0x1F3FD, 0x1F3FE, 0x1F3FF)
        const val TONE_COUNT: Int = 6

        /** The most words of a query searched (the web's 8). */
        const val MAX_SEARCH_WORDS: Int = 8

        /** The longest decoded text taken, in bytes (EmojiData's is about 95 KB). */
        const val MAX_PACKED_BYTES: Int = 512 * 1024

        /** The generator's 32 characters (emoji-data.py's ALPHABET): no letters. */
        const val ALPHABET: String = "0123456789!#\$%&()*+,-/;<=>?@[]^_"

        private const val VARIATION_SELECTOR = 0xFE0F

        private val VALUES: IntArray = IntArray(128) { -1 }.also { v -> ALPHABET.forEachIndexed { i, c -> v[c.code] = i } }

        /** The catalog of [text] (EmojiData's format: a category per line, `name<TAB>records`); null when there's no usable category. */
        fun parse(text: String): EmojiCatalog? = try {
            parseOrNull(text)
        } catch (_: Throwable) {
            null
        }

        private fun parseOrNull(text: String): EmojiCatalog? {
            val categories = ArrayList<Category>()
            val entries = ArrayList<Entry>()
            val seen = HashMap<String, Pair<Int, Int>>()
            for (line in text.split('\n')) {
                if (line.isEmpty()) continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val categoryName = line.substring(0, tab)
                val start = entries.size
                val category = categories.size
                for (record in line.substring(tab + 1).split('|')) {
                    if (record.isEmpty()) continue
                    val fields = record.split('~')
                    if (fields.size != 5 || fields[0].isEmpty() || fields[3].isEmpty()) continue
                    val emoji = fields[0]
                    if (seen.containsKey(emoji)) continue
                    val name = fields[3]
                    val code = fields[2].ifEmpty { snake(name) }
                    val tone = when (fields[1]) {
                        "2" -> 2
                        "1" -> 1
                        else -> 0
                    }
                    val keywords = fields[4].split(';').filter { it.isNotEmpty() }.joinToString(" ")
                    val entry = Entry(emoji, name, code, tone, "${name.lowercase()} $code $keywords", category)
                    val index = entries.size
                    entries.add(entry)
                    seen[emoji] = index to 0
                    if (tone > 0) for (shade in 1 until TONE_COUNT) seen[toned(entry, shade)] = index to shade
                }
                if (entries.size == start) continue
                categories.add(Category(categoryName, start, entries.size))
            }
            if (categories.isEmpty()) return null
            return EmojiCatalog(categories, entries)
        }

        /** EmojiData's catalog; null when it can't be decoded. */
        fun decodeBundled(): EmojiCatalog? = try {
            decode(EmojiData.PACKED, EmojiData.PACKED_BYTES)
        } catch (_: Throwable) {
            null
        }

        /** The catalog of [encoded] (base 32 over [ALPHABET], zlib-compressed); null, never a throw, when anything about it is wrong. */
        fun decode(encoded: String, expectedBytes: Int): EmojiCatalog? = try {
            if (expectedBytes <= 0 || expectedBytes > MAX_PACKED_BYTES) {
                null
            } else {
                base32(encoded)?.let { inflate(it, expectedBytes) }?.let { utf8(it) }?.let { parseOrNull(it) }
            }
        } catch (_: Throwable) {
            null
        }

        /**
         * The bytes of [text], base 32 over [ALPHABET] (5 bits a character, most significant first); line breaks and
         * spaces are skipped, anything else outside the alphabet is null, and so is an empty result.
         */
        fun base32(text: String): ByteArray? {
            val out = ByteArray(text.length * 5 / 8 + 1)
            var size = 0
            var accumulator = 0
            var bits = 0
            for (ch in text) {
                if (ch == '\n' || ch == '\r' || ch == ' ') continue
                val value = if (ch.code < 128) VALUES[ch.code] else -1
                if (value < 0) return null
                accumulator = (accumulator shl 5) or value
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out[size++] = (accumulator ushr bits).toByte()
                }
                accumulator = accumulator and ((1 shl bits) - 1)
            }
            return if (size == 0) null else out.copyOf(size)
        }

        /** [data] inflated (zlib), when it's whole and exactly [expectedBytes] long; else null. */
        private fun inflate(data: ByteArray, expectedBytes: Int): ByteArray? {
            val inflater = Inflater()
            try {
                inflater.setInput(data)
                // One byte more than expected: anything longer is wrong, and is never inflated past that.
                val out = ByteArray(expectedBytes + 1)
                var size = 0
                while (size < out.size && !inflater.finished()) {
                    val n = inflater.inflate(out, size, out.size - size)
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                    size += n
                }
                if (!inflater.finished() || size != expectedBytes) return null
                return out.copyOf(size)
            } finally {
                inflater.end()
            }
        }

        private fun utf8(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            null
        }

        /** The emoji of [entry] in skin tone [tone] (0 to 5), or as it is when it takes no tone. */
        fun toned(entry: Entry, tone: Int): String {
            if (entry.tone <= 0 || tone <= 0 || tone >= TONE_MARKS.size) return entry.emoji
            val mark = TONE_MARKS[tone] ?: return entry.emoji
            val text = entry.emoji
            if (text.isEmpty()) return text
            val first = text.codePointAt(0)
            var rest = Character.charCount(first)
            if (rest < text.length && text.codePointAt(rest) == VARIATION_SELECTOR) rest += Character.charCount(VARIATION_SELECTOR)
            val out = StringBuilder(text.length + 4)
            out.appendCodePoint(first).appendCodePoint(mark).append(text, rest, text.length)
            if (entry.tone == 2) out.appendCodePoint(mark)
            return out.toString()
        }

        /** Lower case, every run of characters other than a-z and 0-9 one "_", none at either end (the web's `snake`). */
        fun snake(text: String): String {
            val out = StringBuilder()
            var pendingUnderscore = false
            for (ch in text.lowercase()) {
                if (ch in 'a'..'z' || ch in '0'..'9') {
                    if (pendingUnderscore && out.isNotEmpty()) out.append('_')
                    pendingUnderscore = false
                    out.append(ch)
                } else {
                    pendingUnderscore = true
                }
            }
            return out.toString()
        }

        private fun splitWhitespace(text: String): List<String> {
            val out = ArrayList<String>()
            var start = -1
            for (i in text.indices) {
                if (Character.isWhitespace(text[i]) || Character.isSpaceChar(text[i])) {
                    if (start >= 0) out.add(text.substring(start, i))
                    start = -1
                } else if (start < 0) {
                    start = i
                }
            }
            if (start >= 0) out.add(text.substring(start))
            return out
        }

        private fun index(entries: List<Entry>): Map<String, Pair<Int, Int>> {
            val map = HashMap<String, Pair<Int, Int>>(entries.size * 2)
            for ((index, entry) in entries.withIndex()) {
                map[entry.emoji] = index to 0
                if (entry.tone > 0) for (shade in 1 until TONE_COUNT) map[toned(entry, shade)] = index to shade
            }
            return map
        }
    }
}

/**
 * The catalog, decoded once off the main thread when the picker first opens (the emoji the device's font can't draw
 * left out) and kept in memory while the app runs, until [release] drops it (the next open decodes it again).
 */
internal object EmojiPickerData {
    private val lock = Any()

    /** Under [lock]. */
    private var cached: EmojiCatalog? = null

    /** Waiting for the decode running now (null: none runs). Under [lock]. */
    private var waiting: MutableList<(EmojiCatalog?) -> Unit>? = null

    /** Bumped by [release]: a decode that started before it isn't kept (still handed to whoever waits for it). Under [lock]. */
    private var generation = 0

    /** The decoder (tests give their own); EmojiData's by default. */
    @Volatile
    var decoder: () -> EmojiCatalog? = { EmojiCatalog.decodeBundled() }

    /** Whether the device can draw an emoji (tests give their own); called on the worker only, one decode at a time. */
    @Volatile
    var drawable: (String) -> Boolean = { emoji -> glyphPaint.hasGlyph(emoji) }

    /** Made on the worker, the first time the default [drawable] is asked. */
    private val glyphPaint: Paint by lazy { Paint() }

    private val serial by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "pintiv-emoji").apply { isDaemon = true } }
    }

    /** Runs the decode off the main thread (the JVM tests run it at once). */
    @Volatile
    var worker: (Runnable) -> Unit = { r -> serial.execute(r) }

    /** Hands the catalog back to the main thread (the JVM tests run it at once). */
    @Volatile
    var main: (Runnable) -> Unit = { r -> Handler(Looper.getMainLooper()).post(r) }

    /** The catalog when it's decoded already. */
    val current: EmojiCatalog?
        get() = synchronized(lock) { cached }

    /** Calls [done] on the main thread with the catalog (null when it can't be decoded): the cached one, else after a decode. */
    fun load(done: (EmojiCatalog?) -> Unit) {
        try {
            var hit: EmojiCatalog? = null
            var start = false
            var started = 0
            synchronized(lock) {
                val now = cached
                val queue = waiting
                when {
                    now != null -> hit = now
                    queue != null -> queue.add(done)
                    else -> {
                        waiting = mutableListOf(done)
                        start = true
                        started = generation
                    }
                }
            }
            hit?.let { catalog ->
                post { done(catalog) }
                return
            }
            if (!start) return
            try {
                worker(Runnable { finish(decodeFiltered(), started) })
            } catch (_: Throwable) {
                finish(null, started)
            }
        } catch (_: Throwable) {
            post { done(null) }
        }
    }

    private fun decodeFiltered(): EmojiCatalog? = try {
        val keep = drawable
        decoder()?.filtered { emoji ->
            try {
                keep(emoji)
            } catch (_: Throwable) {
                true
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun finish(catalog: EmojiCatalog?, started: Int) {
        val callbacks = try {
            synchronized(lock) {
                // A release came while it decoded: whoever waits gets it, memory doesn't keep it.
                if (started == generation) cached = catalog
                val list = waiting.orEmpty().toList()
                waiting = null
                list
            }
        } catch (_: Throwable) {
            emptyList()
        }
        for (callback in callbacks) post { callback(catalog) }
    }

    /** Drops the catalog from memory (an open picker keeps its own until it closes). */
    fun release() {
        try {
            synchronized(lock) {
                cached = null
                generation++
            }
        } catch (_: Throwable) {
        }
    }

    /** Tests: as at launch (the injected decoder, drawable, worker and main stay). */
    internal fun resetForTests() = synchronized(lock) {
        cached = null
        waiting = null
        generation++
    }

    private inline fun post(crossinline r: () -> Unit) {
        try {
            main(Runnable {
                try {
                    r()
                } catch (_: Throwable) {
                }
            })
        } catch (_: Throwable) {
        }
    }
}
