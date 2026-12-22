package dev.pintiv.feedback.net

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/** An answer waiting in [FixAnswerOutbox]. Never logged with its text. */
internal class FixSavedAnswer(
    val id: String,
    val askId: String,
    val answer: FixAnswer,
    val text: String?,
    /** The masked JPEG's size, 0 without one. */
    val imageBytes: Int,
    /** When it was saved, in epoch milliseconds. */
    val createdAt: Long,
    /** How many times sending it was tried after it was saved. */
    val attempts: Int,
) {
    override fun toString(): String = "FixSavedAnswer($id, $askId, ${answer.wire}, image=$imageBytes, tries=$attempts)"
}

/**
 * Offline answers to "Is this fixed for you?", as reports wait in the report outbox: an answer sent with no connection
 * (or that the server asked to send later) waits here and sends later. In the app's private no-backup folder
 * (`noBackupFilesDir/pintiv/fix-answers`): `<id>.json` (the ask, the answer, its text, when, how many tries, and the
 * project and server as a SHA-256, never the key) and `<id>.jpg` (the attached screen, masked as the app's Screenshot
 * privacy setting says: at "Nothing", the team's choice, it is unmasked).
 *
 * Bounded: [MAX_ITEMS] answers and [MAX_BYTES] at most (the oldest go first), each kept [MAX_AGE_MILLIS] and tried
 * [MAX_ATTEMPTS] times at most; one per ask (a newer answer replaces it). Worker thread only: every method does file
 * work. Never throws.
 */
internal class FixAnswerOutbox(
    private val dir: () -> File,
    /** Wall clock, in epoch milliseconds (an answer's age survives a restart). */
    private val now: () -> Long,
) {
    private val lock = Any()

    /** Saves the answer under [scope] (`key|baseUrl`, kept only as a hash). False when it couldn't be. */
    fun save(scope: String, askId: String, answer: FixAnswer, text: String?, jpeg: ByteArray?): Boolean = synchronized(lock) {
        try {
            if (!PinsParser.isUuid(askId)) return false
            val image = FixAskRequests.image(answer, jpeg)
            val d = dir()
            if (!d.isDirectory && !d.mkdirs()) return false
            val scopeHash = hash(scope)
            val ask = askId.lowercase(java.util.Locale.ROOT)
            // One per ask: the newer answer replaces it (the server keeps the first that reaches it anyway).
            for ((item, s) in readAll(d)) if (s == scopeHash && item.askId == ask) delete(d, item.id)
            val id = UUID.randomUUID().toString()
            val meta = meta(id, scopeHash, ask, answer, FixAskRequests.text(answer, text), image?.size ?: 0, now(), 0)
            if (meta.size > MAX_META_BYTES) return false
            // The image first, then its meta: an image without its meta is an orphan the next read deletes.
            if (image != null && !writeAtomically(File(d, "$id.jpg"), image)) {
                delete(d, id)
                return false
            }
            if (!writeAtomically(File(d, "$id.json"), meta)) {
                delete(d, id)
                return false
            }
            prune(d)
            File(d, "$id.json").exists()
        } catch (_: Throwable) {
            false
        }
    }

    /** [scope]'s waiting answers, oldest first (expired, unreadable and orphaned files are deleted on the way). */
    fun items(scope: String): List<FixSavedAnswer> = synchronized(lock) {
        try {
            val d = dir()
            if (!d.isDirectory) return emptyList()
            prune(d)
            val h = hash(scope)
            readAll(d).filter { it.second == h }.map { it.first }.sortedBy { it.createdAt }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Whether any answer waits (any project): one directory listing. */
    fun hasWaiting(): Boolean = synchronized(lock) {
        try {
            dir().list()?.any { it.endsWith(".json") } == true
        } catch (_: Throwable) {
            false
        }
    }

    /** [item]'s masked JPEG, or null without one or when it's gone (the item is deleted then). */
    fun image(item: FixSavedAnswer): ByteArray? = synchronized(lock) {
        if (item.imageBytes <= 0) return null
        try {
            val d = dir()
            val f = File(d, "${item.id}.jpg")
            val bytes = if (f.isFile && f.length() == item.imageBytes.toLong()) f.readBytes() else null
            if (bytes == null || !BuildReviewRequests.isJpeg(bytes)) {
                delete(d, item.id)
                null
            } else {
                bytes
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** One more try counted for [item]: dropped past [MAX_ATTEMPTS]. */
    fun tried(scope: String, item: FixSavedAnswer) = synchronized(lock) {
        try {
            val d = dir()
            val attempts = item.attempts + 1
            if (attempts >= MAX_ATTEMPTS) {
                delete(d, item.id)
            } else {
                val meta = meta(item.id, hash(scope), item.askId, item.answer, item.text, item.imageBytes, item.createdAt, attempts)
                if (!writeAtomically(File(d, "${item.id}.json"), meta)) delete(d, item.id)
            }
        } catch (_: Throwable) {
        }
    }

    fun delete(id: String) = synchronized(lock) {
        try {
            if (ID.matches(id)) delete(dir(), id)
        } catch (_: Throwable) {
        }
    }

    /** Deletes every waiting answer (`Pintiv.reset()`). */
    fun deleteAll() = synchronized(lock) {
        try {
            dir().listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    /** The number of waiting answers and their images' bytes, for tests and the debug log. */
    fun usage(): Pair<Int, Long> = synchronized(lock) {
        try {
            val all = readAll(dir())
            all.size to all.sumOf { it.first.imageBytes.toLong() }
        } catch (_: Throwable) {
            0 to 0L
        }
    }

    // --- Files ---

    private fun meta(id: String, scopeHash: String, askId: String, answer: FixAnswer, text: String?, imageBytes: Int, createdAt: Long, attempts: Int): ByteArray {
        val o = JSONObject()
            .put("v", 1)
            .put("id", id)
            .put("scope", scopeHash)
            .put("askId", askId)
            .put("answer", answer.wire)
            .put("image", imageBytes)
            .put("createdAt", createdAt)
            .put("attempts", attempts)
        if (text != null) o.put("text", text)
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    /** Every readable item with its scope hash; unreadable metas, images without a meta and unknown files are deleted. */
    private fun readAll(d: File): List<Pair<FixSavedAnswer, String>> {
        val files = d.listFiles() ?: return emptyList()
        val out = ArrayList<Pair<FixSavedAnswer, String>>()
        val ids = HashSet<String>()
        for (f in files) {
            val name = f.name
            val id = name.substringBeforeLast('.')
            val ext = name.substringAfterLast('.', "")
            if (!ID.matches(id) || (ext != "json" && ext != "jpg")) {
                // Not a file this outbox writes (a temporary file left by a crash included).
                f.delete()
                continue
            }
            if (ext != "json") continue
            val item = readMeta(f)
            if (item == null || item.first.id != id || (item.first.imageBytes > 0 && !File(d, "$id.jpg").isFile)) {
                delete(d, id)
                continue
            }
            ids.add(id)
            out.add(item)
        }
        // Images without a meta.
        for (f in files) {
            val id = f.name.substringBeforeLast('.')
            if (f.name.endsWith(".jpg") && id !in ids && f.exists()) f.delete()
        }
        return out
    }

    private fun readMeta(f: File): Pair<FixSavedAnswer, String>? = try {
        if (f.length() > MAX_META_BYTES) {
            null
        } else {
            val o = JSONObject(String(f.readBytes(), Charsets.UTF_8))
            val askId = o.optString("askId", "")
            val answer = FixAnswer.fromWire(o.optString("answer", ""))
            val scope = o.optString("scope", "")
            val created = (o.opt("createdAt") as? Number)?.toLong()
            val image = (o.opt("image") as? Number)?.toInt()
            val attempts = (o.opt("attempts") as? Number)?.toInt()
            val text = (o.opt("text") as? String)?.takeIf { it.isNotEmpty() && it.length <= FixAskRequests.MAX_TEXT }
            if (o.optInt("v") != 1 || !PinsParser.isUuid(askId) || answer == null || scope.length != 64 || created == null ||
                image == null || image < 0 || image > FixAskRequests.MAX_IMAGE_BYTES || attempts == null || attempts < 0 ||
                (image > 0 && answer != FixAnswer.STILL_HAPPENING) || (text != null && answer != FixAnswer.STILL_HAPPENING)
            ) {
                null
            } else {
                FixSavedAnswer(o.optString("id"), askId, answer, text, image, created, attempts) to scope
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** Drops what's too old (or dated ahead), then the oldest past [MAX_ITEMS] or [MAX_BYTES]. */
    private fun prune(d: File) {
        val t = now()
        val all = readAll(d).map { it.first }.sortedBy { it.createdAt }.toMutableList()
        val it = all.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (t - item.createdAt > MAX_AGE_MILLIS || item.createdAt - t > MAX_SKEW_MILLIS) {
                delete(d, item.id)
                it.remove()
            }
        }
        var total = all.sumOf { it.imageBytes.toLong() }
        while (all.isNotEmpty() && (all.size > MAX_ITEMS || total > MAX_BYTES)) {
            val oldest = all.removeAt(0)
            total -= oldest.imageBytes
            delete(d, oldest.id)
        }
    }

    private fun delete(d: File, id: String) {
        File(d, "$id.json").delete()
        File(d, "$id.jpg").delete()
    }

    private fun writeAtomically(target: File, bytes: ByteArray): Boolean {
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            tmp.renameTo(target)
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }

    companion object {
        const val MAX_ITEMS: Int = 10
        const val MAX_BYTES: Long = 10L * 1024 * 1024
        const val MAX_AGE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
        const val MAX_SKEW_MILLIS: Long = 60_000
        const val MAX_ATTEMPTS: Int = 20
        const val MAX_META_BYTES: Int = 16 * 1024

        private val ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        /** The project and server, as the outbox keeps them: a SHA-256, never the key itself. */
        fun hash(scope: String): String =
            MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/**
 * "This install has sent feedback": the mark that lets the SDK ask for the config once a
 * session, about 5 seconds in, so "Is this fixed for you?" can reach someone who reported a problem without them
 * opening feedback again. One empty file per project, server and install ID (named by a SHA-256 of them, never the key
 * or the ID), beside the offline outbox's data (`noBackupFilesDir/pintiv/fix-mark`); `reset()` deletes it (and a reset's
 * new install ID never matches an old one). Worker thread only. Never throws.
 */
internal class FixAskSentMark(private val dir: () -> File) {
    private val lock = Any()

    fun set(scope: String): Boolean = synchronized(lock) {
        try {
            val d = dir()
            if (!d.isDirectory && !d.mkdirs()) return false
            val f = File(d, FixAnswerOutbox.hash(scope))
            if (f.isFile) return true
            // At most a few: one per project, server and install (the oldest go past MAX).
            d.listFiles()?.sortedBy { it.lastModified() }?.let { all -> if (all.size >= MAX) all.take(all.size - MAX + 1).forEach { it.delete() } }
            FileOutputStream(f).use { it.fd.sync() }
            f.isFile
        } catch (_: Throwable) {
            false
        }
    }

    /** Whether any mark is kept (one directory listing; no other read). */
    fun hasAny(): Boolean = synchronized(lock) {
        try {
            dir().list()?.isNotEmpty() == true
        } catch (_: Throwable) {
            false
        }
    }

    fun has(scope: String): Boolean = synchronized(lock) {
        try {
            File(dir(), FixAnswerOutbox.hash(scope)).isFile
        } catch (_: Throwable) {
            false
        }
    }

    fun clear() = synchronized(lock) {
        try {
            dir().listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val MAX: Int = 8
    }
}

/**
 * Worker only (FixAskExecutor): whether "Is this fixed for you?" may ask for the config by itself this session: [core]
 * has an identity token, or [mark] is kept for its project, server and install ID. With neither, nothing more is read:
 * no install ID is made or loaded (the mark's folder is listed first).
 */
internal fun fixAskMayFetch(core: NetCore, mark: FixAskSentMark?): Boolean {
    if (core.hasIdentity) return true
    if (mark == null || !mark.hasAny()) return false
    val scope = core.sentMarkScopeIfAny() ?: return false
    return mark.has(scope)
}
