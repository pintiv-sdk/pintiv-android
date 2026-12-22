package dev.pintiv.feedback.net

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/** A masked screen waiting in App Review's outbox ([BuildReviewOutbox]). */
@PintivInternalApi
public class BuildReviewSavedScreen(
    public val id: String,
    public val ref: BuildReviewRef,
    public val screenKey: String,
    /** When it was saved, in epoch milliseconds. */
    public val createdAt: Long,
    public val bytes: Int,
)

/**
 * App Review's outbox: the masked screens a tester build couldn't send yet (no connection, or the server asked to wait),
 * as reports wait in the report outbox. In the app's private no-backup folder (`noBackupFilesDir/pintiv/build-review`):
 * `<id>.jpg` (the masked JPEG, never an unmasked image) and `<id>.json` (its build, screen key, project hash and date).
 *
 * Bounded: [MAX_ITEMS] screens and [MAX_BYTES] at most (the oldest go first), each kept [MAX_AGE_MILLIS] at most; one per
 * screen of a build (a newer save replaces it). Worker thread only: every method does file work. Never throws.
 */
internal class BuildReviewOutbox(
    private val dir: () -> File,
    /** Wall clock, in epoch milliseconds (an item's age survives a restart). */
    private val now: () -> Long,
) {
    private val lock = Any()

    /** Saves [jpeg] for [screenKey] of [ref] under [scope] (`key|baseUrl`, stored only as a hash). False when it couldn't. */
    fun save(scope: String, ref: BuildReviewRef, screenKey: String, jpeg: ByteArray): Boolean = synchronized(lock) {
        try {
            if (!BuildReviewKey.isValid(screenKey) || !BuildReviewRequests.isJpeg(jpeg) || jpeg.size > MAX_ITEM_BYTES) return false
            val d = dir()
            if (!d.isDirectory && !d.mkdirs()) return false
            val scopeHash = hash(scope)
            // One per screen of a build: the newer replaces it.
            for (item in readAll(d)) {
                if (item.second == scopeHash && item.first.ref == ref && item.first.screenKey == screenKey) delete(d, item.first.id)
            }
            val id = UUID.randomUUID().toString()
            val meta = JSONObject()
                .put("v", 1)
                .put("id", id)
                .put("scope", scopeHash)
                .put("ref", ref.json())
                .put("screenKey", screenKey)
                .put("createdAt", now())
                .put("bytes", jpeg.size)
                .toString().toByteArray(Charsets.UTF_8)
            if (meta.size > MAX_META_BYTES) return false
            // The image first, then its meta: an image without its meta is an orphan the next read deletes.
            if (!writeAtomically(File(d, "$id.jpg"), jpeg) || !writeAtomically(File(d, "$id.json"), meta)) {
                delete(d, id)
                return false
            }
            prune(d)
            File(d, "$id.json").exists()
        } catch (_: Throwable) {
            false
        }
    }

    /** This [scope]'s saved screens, oldest first (expired, unreadable and orphaned files are deleted on the way). */
    fun items(scope: String): List<BuildReviewSavedScreen> = synchronized(lock) {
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

    /** [item]'s JPEG, or null when it's gone or not what was saved (the item is deleted then). */
    fun image(item: BuildReviewSavedScreen): ByteArray? = synchronized(lock) {
        try {
            val d = dir()
            val f = File(d, "${item.id}.jpg")
            val bytes = if (f.isFile && f.length() == item.bytes.toLong()) f.readBytes() else null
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

    fun delete(id: String) = synchronized(lock) {
        try {
            if (ID.matches(id)) delete(dir(), id)
        } catch (_: Throwable) {
        }
    }

    /** Deletes every saved screen (`Pintiv.reset()`). */
    fun deleteAll() = synchronized(lock) {
        try {
            val d = dir()
            d.listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    /** The number of saved screens and their bytes, for tests and the debug log. */
    fun usage(): Pair<Int, Long> = synchronized(lock) {
        try {
            val all = readAll(dir())
            all.size to all.sumOf { it.first.bytes.toLong() }
        } catch (_: Throwable) {
            0 to 0L
        }
    }

    // --- Files ---

    /** Every readable item with its scope hash; unreadable metas, images without a meta and unknown files are deleted. */
    private fun readAll(d: File): List<Pair<BuildReviewSavedScreen, String>> {
        val files = d.listFiles() ?: return emptyList()
        val out = ArrayList<Pair<BuildReviewSavedScreen, String>>()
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
            if (item == null || !File(d, "$id.jpg").isFile || item.first.id != id) {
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

    private fun readMeta(f: File): Pair<BuildReviewSavedScreen, String>? = try {
        if (f.length() > MAX_META_BYTES) {
            null
        } else {
            val o = JSONObject(String(f.readBytes(), Charsets.UTF_8))
            val ref = BuildReviewRef.fromJson(o.optJSONObject("ref"))
            val key = o.optString("screenKey", "")
            val scope = o.optString("scope", "")
            val created = (o.opt("createdAt") as? Number)?.toLong()
            val bytes = (o.opt("bytes") as? Number)?.toInt()
            if (o.optInt("v") != 1 || ref == null || !BuildReviewKey.isValid(key) || scope.length != 64 || created == null ||
                bytes == null || bytes <= 0 || bytes > MAX_ITEM_BYTES
            ) {
                null
            } else {
                BuildReviewSavedScreen(o.optString("id"), ref, key, created, bytes) to scope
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
        var total = all.sumOf { it.bytes.toLong() }
        while (all.isNotEmpty() && (all.size > MAX_ITEMS || total > MAX_BYTES)) {
            val oldest = all.removeAt(0)
            total -= oldest.bytes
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
        const val MAX_ITEMS: Int = 20
        const val MAX_BYTES: Long = 10L * 1024 * 1024
        const val MAX_AGE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
        const val MAX_SKEW_MILLIS: Long = 60_000
        const val MAX_META_BYTES: Int = 8 * 1024
        const val MAX_ITEM_BYTES: Int = BuildReviewRequests.MAX_IMAGE_BYTES

        private val ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        /** The project and server, as the outbox keeps them: a SHA-256, never the key itself. */
        fun hash(scope: String): String =
            MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
