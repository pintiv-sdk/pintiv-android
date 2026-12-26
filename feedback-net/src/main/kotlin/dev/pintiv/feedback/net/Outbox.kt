package dev.pintiv.feedback.net

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.SecretKey

// Offline: reports sent with no connection are saved on the device (app-private, `noBackupFilesDir/pintiv/outbox`) and
// send themselves when the connection is back. The same rules as the iOS SDK's outbox, with its review:
// the user is matched by an HMAC-SHA256 of the identity token's `sub` with a per-install key in the Android Keystore,
// the end user's sign-in by who signed in (not which session), and no token is ever stored.

/** Why saved reports were deleted unsent: `savedReportExpired`'s `reason`. */
@PintivInternalApi
public enum class OutboxExpiry(public val wire: String) {
    /** Older than 7 days (or dated more than 7 days ahead). */
    AGE("age"),

    /** Room was made for a newer report (10 reports or 50 MB at most). */
    LIMIT("limit"),

    /**
     * No longer sent: neither `Pintiv.reset()` nor the feedback sign-out deletes saved reports. Kept so the reason
     * older versions sent still reads.
     */
    SIGN_OUT("signOut"),

    /** The app was configured for another API host. */
    HOST_CHANGE("hostChange"),

    /** The server refused it on resend (or the request couldn't be made). */
    REFUSED("refused"),

    /**
     * Deleted unread: its file couldn't be decoded (or is a format this SDK doesn't know), its screenshot or an image is
     * gone or the wrong size, or its file name isn't one the SDK writes.
     */
    UNREADABLE("unreadable"),

    /** At 7 days, never sent: it was made by an identified user who wasn't identified again on this install. */
    USER_CHANGED("userChanged"),
}

/** What the outbox did, for the app's events. Delivered on the main thread. Counts only. */
@PintivInternalApi
public sealed class OutboxEvent {
    /** A send with no connection was saved. */
    public object Saved : OutboxEvent()

    /** A saved report was sent, [waitSeconds] after it was saved. */
    public class Sent(public val waitSeconds: Long) : OutboxEvent()

    /** The person discarded a saved report. */
    public object Discarded : OutboxEvent()

    /** [count] saved reports were deleted unsent, for [reason]. */
    public class Expired(public val reason: OutboxExpiry, public val count: Int) : OutboxEvent()

    /** A flush ended having sent [count] (> 0) reports. */
    public class Flushed(public val count: Int) : OutboxEvent()

    /**
     * Who the saved reports are listed to may have changed (a feedback sign-out): My feedback reads them again. Not an
     * app event.
     */
    public object Changed : OutboxEvent()

    /**
     * A report the person deleted before it landed was taken out of the outbox unsent: nothing of it
     * reached the server.
     */
    public object WithdrawnUnsent : OutboxEvent()

    /** A report the person deleted before it landed landed anyway, and was deleted on the server. */
    public object WithdrawnDeleted : OutboxEvent()
}

/** One saved report, as My feedback lists it. */
@PintivInternalApi
public class SavedReport internal constructor(
    public val id: String,
    /** The comment as written (never logged). */
    public val comment: String,
    /** When it was saved (wall clock, epoch milliseconds). */
    public val createdAtMillis: Long,
    public val hasScreenshot: Boolean,
) {
    override fun toString(): String = "SavedReport($id, screenshot=$hasScreenshot)"
}

/**
 * One saved report on disk: `<id>.json` (this), `<id>.jpg` (the masked screenshot, when there is one) and
 * `<id>.img<n>.jpg` (the images added to the comment, up to 3, already shrunk and stripped), all app-private.
 */
internal class OutboxItem(
    /** A random UUID, the files' name: never the idempotency key. */
    val id: String,
    /** The key the first send used: every resend keeps it, so the server never makes it twice. */
    val idempotencyKey: String,
    /** Wall clock, epoch milliseconds. */
    val createdAt: Long,
    val projectKey: String,
    /** `key|baseUrl`: the project and server it belongs to. */
    val scope: String,
    /**
     * The `X-Install-Id` the first send used: every resend keeps it (after a reset too), and only that installation
     * ID lists it.
     */
    val installId: String,
    /** "anon" (nobody identified), "unknown" (a token without `sub`) or the HMAC of `projectKey:sub`. */
    val who: String,
    /** The HMAC of who had signed in (`scope:customer:...`), or null when nobody had. Never the session's token. */
    val customer: String?,
    /** The multipart `meta` JSON exactly as first sent. */
    val meta: ByteArray,
    val screenshotBytes: Int,
    /** A copy of `meta.comment`, for My feedback. */
    val comment: String,
    /** The process that saved it and its drop epoch: a feedback sign-out deletes by these, never by the clock. */
    val process: String,
    val epoch: Int,
    /** Each image's size in bytes, in order (none: an empty list). */
    val imageBytes: List<Int> = emptyList(),
    /** Resends that failed for a reason that passes (5xx, 408, 401, 429): kept on disk, so a relaunch keeps backing off. */
    val failures: Int = 0,
    /** Wall clock, epoch milliseconds: not tried again before it (0: at once). */
    val retryAt: Long = 0,
    /**
     * Wall clock, epoch milliseconds: the API's rate limit (`429`) for this report ends then. While it hasn't, no report
     * of this project and server is sent (they'd only meet the same limit).
     */
    val limitedUntil: Long = 0,
) {
    val size: Long get() = meta.size.toLong() + screenshotBytes + imageBytes.sumOf { it.toLong() }
    val hasScreenshot: Boolean get() = screenshotBytes > 0

    fun toJson(): String = JSONObject()
        .put("version", VERSION)
        .put("id", id)
        .put("idempotencyKey", idempotencyKey)
        .put("createdAt", createdAt)
        .put("projectKey", projectKey)
        .put("scope", scope)
        .put("installId", installId)
        .put("who", who)
        .put("customer", customer ?: JSONObject.NULL)
        .put("meta", String(meta, Charsets.UTF_8))
        .put("screenshotBytes", screenshotBytes)
        .put("comment", comment)
        .put("process", process)
        .put("epoch", epoch)
        .put("imageBytes", org.json.JSONArray(imageBytes))
        .put("failures", failures)
        .put("retryAt", retryAt)
        .put("limitedUntil", limitedUntil)
        .toString()

    fun backedOff(failures: Int, retryAt: Long, limitedUntil: Long = this.limitedUntil): OutboxItem = OutboxItem(
        id, idempotencyKey, createdAt, projectKey, scope, installId, who, customer, meta, screenshotBytes, comment, process,
        epoch, imageBytes, failures, retryAt, limitedUntil,
    )

    companion object {
        /**
         * The file format: 1 (no `version` field: 0.4.0) or 2 (`version`, `failures`, `retryAt`, `limitedUntil`). A newer one (written by a
         * later SDK, then downgraded) isn't read: it's deleted unread.
         */
        const val VERSION: Int = 2

        fun fromJson(text: String): OutboxItem? = try {
            val o = JSONObject(text)
            fun str(n: String): String = o.get(n) as String
            val version = if (o.has("version")) (o.get("version") as Number).toInt() else 1
            if (version < 1 || version > VERSION) throw IllegalArgumentException("outbox format $version")
            OutboxItem(
                id = str("id"),
                idempotencyKey = str("idempotencyKey"),
                createdAt = (o.get("createdAt") as Number).toLong(),
                projectKey = str("projectKey"),
                scope = str("scope"),
                installId = str("installId"),
                who = str("who"),
                customer = o.opt("customer") as? String,
                meta = str("meta").toByteArray(Charsets.UTF_8),
                screenshotBytes = (o.get("screenshotBytes") as Number).toInt(),
                comment = str("comment"),
                process = str("process"),
                epoch = (o.get("epoch") as Number).toInt(),
                // Reports saved before images were kept have none.
                imageBytes = (o.optJSONArray("imageBytes"))?.let { a -> (0 until a.length()).map { (a.get(it) as Number).toInt() } }.orEmpty(),
                // Version 1 kept its back-off in memory only.
                failures = (o.opt("failures") as? Number)?.toInt()?.coerceIn(0, 1_000) ?: 0,
                retryAt = (o.opt("retryAt") as? Number)?.toLong() ?: 0,
                limitedUntil = (o.opt("limitedUntil") as? Number)?.toLong() ?: 0,
            )
        } catch (_: Throwable) {
            null
        }
    }
}

/** A saved report's screenshot, as read from disk. */
internal sealed class OutboxScreenshot {
    object None : OutboxScreenshot()
    object Missing : OutboxScreenshot()
    object Unreadable : OutboxScreenshot()
    class Data(val bytes: ByteArray) : OutboxScreenshot()
}

/**
 * The files: one folder, app-private and never backed up. Every method does file work (never on the main thread),
 * is serialised by one lock, and never throws.
 */
internal class OutboxStore(dirOf: () -> File, private val now: () -> Long) {
    constructor(dir: File, now: () -> Long) : this({ dir }, now)

    private val lock = Any()

    /**
     * Told how many reports were deleted unread: a JSON that can't be decoded or has a name the SDK never writes, or a
     * screenshot or image file gone or the wrong size.
     */
    @Volatile
    var onBroken: ((Int) -> Unit)? = null

    /** Resolved on first use (never at configure: `noBackupFilesDir` makes its folder). */
    private val dir: File by lazy(dirOf)

    /**
     * The idempotency keys the person withdrew (deleted their just-sent report): `<folder>.withdrawn`, beside the
     * folder (never in it, so the listing never sees it).
     */
    val withdrawn: WithdrawnKeys = WithdrawnKeys({ File(dir.path + ".withdrawn") }, now)

    /**
     * Saves [item], [jpeg] and [images]; then makes room (10 reports, 50 MB), oldest first, never deleting [keeping].
     * Without [makeRoom], nothing else is deleted: when there's no room, [item] isn't kept (false).
     */
    fun add(
        item: OutboxItem,
        jpeg: ByteArray?,
        keeping: Set<String> = emptySet(),
        images: List<ByteArray> = emptyList(),
        makeRoom: Boolean = true,
    ): Pair<Boolean, List<OutboxItem>> = synchronized(lock) {
        val bytes = jpeg?.takeIf { it.isNotEmpty() }
        val sized = if ((bytes?.size ?: 0) == item.screenshotBytes) item else return@synchronized false to emptyList()
        if (images.size > MAX_IMAGES || images.map { it.size } != item.imageBytes || images.any { it.isEmpty() }) return@synchronized false to emptyList()
        if (sized.size > MAX_BYTES || !isSafeName(sized.id) || sized.meta.size > MAX_META_BYTES) return@synchronized false to emptyList()
        try {
            if (!dir.isDirectory && !dir.mkdirs()) {
                NetLog.d("outbox: no folder")
                return@synchronized false to emptyList()
            }
            if (bytes != null) writeAtomically(File(dir, "${sized.id}.jpg"), bytes)
            images.forEachIndexed { i, img -> writeAtomically(File(dir, imageName(sized.id, i)), img) }
            writeAtomically(File(dir, "${sized.id}.json"), sized.toJson().toByteArray(Charsets.UTF_8))
        } catch (t: Throwable) {
            NetLog.d("outbox: couldn't save a report (${t.javaClass.simpleName})")
            removeFilesLocked(sized.id)
            return@synchronized false to emptyList()
        }
        val dropped = ArrayList<OutboxItem>()
        while (true) {
            val listed = itemsLocked().mapNotNull { it.item }
            if (listed.size <= MAX_ITEMS && listed.sumOf { it.size } <= MAX_BYTES) break
            if (!makeRoom) {
                removeFilesLocked(sized.id)
                return@synchronized false to emptyList()
            }
            val oldest = listed.firstOrNull { it.id != sized.id && it.id !in keeping } ?: break
            removeFilesLocked(oldest.id)
            dropped.add(oldest)
        }
        true to dropped
    }

    /** Every readable report, oldest first. Half-written or broken files are deleted; unreadable ones are kept. */
    fun items(): List<OutboxItem> = synchronized(lock) { itemsLocked().mapNotNull { it.item } }

    /** The report [id], read again from disk, or null. */
    fun item(id: String): OutboxItem? = synchronized(lock) {
        if (!isSafeName(id)) return@synchronized null
        readLocked(File(dir, "$id.json"))?.item
    }

    fun screenshot(item: OutboxItem): OutboxScreenshot = synchronized(lock) {
        if (!item.hasScreenshot) return@synchronized OutboxScreenshot.None
        val f = File(dir, "${item.id}.jpg")
        if (!f.isFile || f.length() != item.screenshotBytes.toLong()) return@synchronized OutboxScreenshot.Missing
        try {
            val b = f.readBytes()
            if (b.size == item.screenshotBytes) OutboxScreenshot.Data(b) else OutboxScreenshot.Missing
        } catch (_: Throwable) {
            OutboxScreenshot.Unreadable
        }
    }

    /** [item]'s images, in order; null when one is gone or the wrong size (the report can't go as it was saved). */
    fun images(item: OutboxItem): List<ByteArray>? = synchronized(lock) {
        try {
            item.imageBytes.mapIndexed { i, n ->
                val f = File(dir, imageName(item.id, i))
                if (!f.isFile || f.length() != n.toLong()) return@synchronized null
                f.readBytes().takeIf { it.size == n } ?: return@synchronized null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Writes [item]'s JSON again (its back-off), only while the report is still there. */
    fun update(item: OutboxItem): Boolean = synchronized(lock) {
        if (!isSafeName(item.id)) return@synchronized false
        val f = File(dir, "${item.id}.json")
        if (!f.isFile) return@synchronized false
        try {
            writeAtomically(f, item.toJson().toByteArray(Charsets.UTF_8))
            true
        } catch (t: Throwable) {
            NetLog.d("outbox: couldn't update a report (${t.javaClass.simpleName})")
            false
        }
    }

    /** Deletes report [id]; true when it was there. */
    fun remove(id: String): Boolean = synchronized(lock) {
        if (!isSafeName(id)) return@synchronized false
        val was = File(dir, "$id.json").exists()
        removeFilesLocked(id)
        was
    }

    /** Deletes every report [drop] says, and returns them. */
    fun removeWhere(drop: (OutboxItem) -> Boolean): List<OutboxItem> = synchronized(lock) {
        val gone = itemsLocked().mapNotNull { it.item }.filter { drop(it) }
        gone.forEach { removeFilesLocked(it.id) }
        gone
    }

    /** Deletes the reports older than 7 days (or dated more than 7 days ahead), and returns them. */
    fun removeExpired(keeping: Set<String> = emptySet()): List<OutboxItem> {
        val t = now()
        return removeWhere { it.id !in keeping && (t - it.createdAt > MAX_AGE_MILLIS || it.createdAt - t > MAX_AGE_MILLIS) }
    }

    /** Whether nothing waits: lists the folder only, reads no file. */
    fun isEmpty(): Boolean = try {
        dir.list()?.none { it.endsWith(".json") } ?: true
    } catch (_: Throwable) {
        true
    }

    /** Deletes the whole folder (debug builds' clean start). */
    fun removeAll(): Int = synchronized(lock) {
        val n = itemsLocked().size
        try {
            dir.listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
        n
    }

    private class Listed(val stem: String, val item: OutboxItem?)

    private fun itemsLocked(): List<Listed> {
        val files = try {
            dir.listFiles()?.toList()
        } catch (_: Throwable) {
            null
        } ?: return emptyList()
        val out = ArrayList<Listed>()
        val stems = HashSet<String>()
        for (f in files) {
            val name = f.name
            if (!name.endsWith(".json")) continue
            val stem = name.removeSuffix(".json")
            if (!isSafeName(stem)) {
                // A name the SDK never writes: deleted unread.
                if (f.delete()) broken()
                continue
            }
            val read = readLocked(f) ?: continue
            stems.add(stem)
            if (read.item == null) {
                out.add(read)
                continue
            }
            val item = read.item
            val imagesOk = item.imageBytes.size <= MAX_IMAGES && item.imageBytes.withIndex().all { (i, n) ->
                File(dir, imageName(stem, i)).let { f -> f.isFile && f.length() == n.toLong() }
            }
            if (!imagesOk) {
                removeFilesLocked(stem)
                stems.remove(stem)
                broken()
                continue
            }
            if (item.hasScreenshot) {
                val jpg = File(dir, "$stem.jpg")
                if (!jpg.isFile || jpg.length() != item.screenshotBytes.toLong()) {
                    removeFilesLocked(stem)
                    stems.remove(stem)
                    broken()
                    continue
                }
            }
            out.add(read)
        }
        // Leftovers: a screenshot without its report, a write cut short.
        for (f in files) {
            val name = f.name
            if (name.endsWith(".json")) continue
            // A report's files share its ID up to the first dot (IDs have none): `<id>.jpg`, `<id>.img0.jpg`.
            val stem = name.substringBefore('.')
            if (name.endsWith(".jpg") && stem in stems && (name == "$stem.jpg" || IMAGE_FILE.matches(name.removePrefix(stem)))) continue
            f.delete()
        }
        return out.filter { it.item != null }.sortedWith(compareBy<Listed>({ it.item?.createdAt }, { it.stem })) +
            out.filter { it.item == null }
    }

    /** Null when the file is broken (deleted); an entry without an item when it can't be read yet (kept). */
    private fun readLocked(f: File): Listed? {
        val stem = f.name.removeSuffix(".json")
        if (!f.exists()) return null
        val text = try {
            if (f.length() > 2L * MAX_META_BYTES + 64 * 1024) null else String(f.readBytes(), Charsets.UTF_8)
        } catch (_: IOException) {
            return Listed(stem, null)
        } catch (_: Throwable) {
            return Listed(stem, null)
        }
        val item = text?.let { OutboxItem.fromJson(it) }
        if (item == null || item.id != stem || item.meta.size > MAX_META_BYTES || item.screenshotBytes < 0) {
            // Not a report we can read (it can't be decoded, a format this SDK doesn't know, a stray file): deleted
            // unread. Writes are atomic (a temporary file, then a rename), so a write cut short leaves no JSON.
            removeFilesLocked(stem)
            broken()
            return null
        }
        return Listed(stem, item)
    }

    private fun broken() {
        try {
            onBroken?.invoke(1)
        } catch (_: Throwable) {
        }
    }

    private fun removeFilesLocked(id: String) {
        if (!isSafeName(id)) return
        try {
            File(dir, "$id.json").delete()
            File(dir, "$id.jpg").delete()
            for (i in 0 until MAX_IMAGES) File(dir, imageName(id, i)).delete()
        } catch (_: Throwable) {
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(dir, "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) throw IOException("rename")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        const val MAX_ITEMS: Int = 10
        const val MAX_BYTES: Long = 50L * 1024 * 1024
        const val MAX_AGE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
        const val MAX_META_BYTES: Int = 256 * 1024

        /** A report's images: at most 3, as on the server. */
        const val MAX_IMAGES: Int = 3
        private val IMAGE_FILE = Regex("^\\.img[0-2]\\.jpg$")

        fun imageName(id: String, index: Int): String = "$id.img$index.jpg"

        fun isSafeName(s: String): Boolean = s.isNotEmpty() && s.length <= 64 && s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
    }
}

/**
 * The idempotency keys of the reports the person deleted while they were on their way or waiting:
 * such a report is never kept nor sent again, after a relaunch too. One small app-private file of keys and times (no
 * text): 50 keys at most (the oldest go first), each for 7 days. [mark] is memory only (any thread, the main one
 * included); the rest reads or writes the file (worker only). Never throws.
 */
internal class WithdrawnKeys(fileOf: () -> File, private val now: () -> Long) {
    private val file: File by lazy(fileOf)

    /** Guards [keys] only: never held for disk work, so [mark] never waits on it. */
    private val lock = Any()

    /** Guards the file. */
    private val diskLock = Any()

    /** Key to when it was withdrawn (wall clock), oldest first. Under [lock]. */
    private val keys = LinkedHashMap<String, Long>()

    /**
     * A withdrawn key whose report landed anyway: the feedback's ID and the scope (`key|baseUrl`) it landed in, until
     * the server deleted it. Kept in the same file, so a relaunch deletes it too. Under [lock].
     */
    private val landed = HashMap<String, Pair<String, String>>()

    @Volatile
    private var loaded = false

    /** Memory only, at once (any thread): from now on, [contains] is true for [key] in this process. */
    fun mark(key: String) {
        if (!OutboxStore.isSafeName(key)) return
        try {
            synchronized(lock) {
                keys.remove(key)
                keys[key] = now()
                pruneLocked()
            }
        } catch (_: Throwable) {
        }
    }

    /** [mark], then written to the file (worker): it holds after a relaunch. */
    fun add(key: String) {
        if (!OutboxStore.isSafeName(key)) return
        mark(key)
        try {
            synchronized(diskLock) {
                load()
                val snapshot = synchronized(lock) {
                    pruneLocked()
                    keys.entries.map { it.key to it.value }
                }
                write(snapshot)
            }
        } catch (t: Throwable) {
            NetLog.d("outbox: couldn't keep a withdrawal (${t.javaClass.simpleName})")
        }
    }

    /** [key]'s report landed as [id] in [scope] after it was withdrawn: kept (on disk) until [deleted]. Worker. */
    fun landed(key: String, id: String, scope: String) {
        if (!OutboxStore.isSafeName(key)) return
        try {
            synchronized(diskLock) {
                load()
                val snapshot = synchronized(lock) {
                    if (!keys.containsKey(key)) return
                    landed[key] = id to scope
                    pruneLocked()
                    keys.entries.map { it.key to it.value }
                }
                write(snapshot)
            }
        } catch (t: Throwable) {
            NetLog.d("outbox: couldn't keep a landed withdrawal (${t.javaClass.simpleName})")
        }
    }

    /** [key]'s landed report was deleted on the server (or is gone): nothing more to do for it. Worker. */
    fun deleted(key: String) {
        try {
            synchronized(diskLock) {
                load()
                val snapshot = synchronized(lock) {
                    if (landed.remove(key) == null) return
                    keys.entries.map { it.key to it.value }
                }
                write(snapshot)
            }
        } catch (t: Throwable) {
            NetLog.d("outbox: couldn't note a deleted withdrawal (${t.javaClass.simpleName})")
        }
    }

    /** The withdrawn reports that landed in [scope] and still wait for their delete: key to feedback ID. Worker. */
    fun landedIn(scope: String): List<Pair<String, String>> = try {
        synchronized(diskLock) { load() }
        synchronized(lock) {
            pruneLocked()
            landed.entries.filter { it.value.second == scope }.map { it.key to it.value.first }
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** Whether [key] was withdrawn (in the last 7 days, among the newest 50). Worker: may read the file once. */
    fun contains(key: String): Boolean = try {
        synchronized(diskLock) { load() }
        synchronized(lock) {
            pruneLocked()
            keys.containsKey(key)
        }
    } catch (_: Throwable) {
        false
    }

    /** Under [diskLock]: reads the file once, keeping what was marked meanwhile (newer). */
    private fun load() {
        if (loaded) return
        val read = readAll()
        synchronized(lock) {
            val marked = LinkedHashMap(keys)
            keys.clear()
            read.sortedBy { it.second }.forEach { (k, at, got) ->
                keys[k] = at
                if (got != null && !landed.containsKey(k)) landed[k] = got
            }
            marked.forEach { (k, at) ->
                keys.remove(k)
                keys[k] = at
            }
            pruneLocked()
        }
        loaded = true
    }

    private fun read(): List<Pair<String, Long>> = readAll().map { it.first to it.second }

    /** The file's entries: key, time, and the landed ID and scope when there are. */
    private fun readAll(): List<Triple<String, Long, Pair<String, String>?>> = try {
        val f = file
        if (!f.isFile || f.length() > MAX_FILE_BYTES) {
            emptyList()
        } else {
            val a = org.json.JSONArray(String(f.readBytes(), Charsets.UTF_8))
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val k = o.opt("key") as? String ?: return@mapNotNull null
                val at = (o.opt("at") as? Number)?.toLong() ?: return@mapNotNull null
                val id = o.opt("id") as? String
                val scope = o.opt("scope") as? String
                val got = if (id != null && scope != null && id.length <= 64 && scope.length <= 512) id to scope else null
                if (OutboxStore.isSafeName(k)) Triple(k, at, got) else null
            }
        }
    } catch (_: Throwable) {
        // Unreadable: as if nothing were withdrawn (the next withdrawal writes it again).
        emptyList()
    }

    private fun write(entries: List<Pair<String, Long>>) {
        val f = file
        if (entries.isEmpty()) {
            f.delete()
            return
        }
        val parent = f.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw IOException("no folder")
        val a = org.json.JSONArray()
        val ids = synchronized(lock) { HashMap(landed) }
        entries.forEach { (k, at) ->
            val o = JSONObject().put("key", k).put("at", at)
            ids[k]?.let { (id, scope) -> o.put("id", id).put("scope", scope) }
            a.put(o)
        }
        val tmp = File(f.path + "." + UUID.randomUUID().toString().take(8) + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(a.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) throw IOException("rename")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** Under [lock]: drops the keys older than 7 days (or dated more than 7 days ahead), then the oldest past 50. */
    private fun pruneLocked() {
        val t = now()
        keys.entries.removeAll { t - it.value > MAX_AGE_MILLIS || it.value - t > MAX_AGE_MILLIS }
        while (keys.size > MAX_KEYS) {
            val oldest = keys.keys.firstOrNull() ?: break
            keys.remove(oldest)
        }
        landed.keys.retainAll(keys.keys)
    }

    companion object {
        const val MAX_KEYS: Int = 50
        const val MAX_AGE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
        private const val MAX_FILE_BYTES: Long = 48 * 1024
    }
}

/** The per-install hashing key: made on the first save, kept by `reset()` (the saved reports are matched with it). */
internal interface OutboxKeySource {
    /** The key, made when [create] and there is none; null when there is none or it can't be read. Worker only. */
    fun key(create: Boolean): SecretKey?

    /** Deletes the key. Worker only. */
    fun delete()
}

/** Who is using the app now, as the outbox matches it. Worker only. */
internal class OutboxUser(
    val projectKey: String,
    val scope: String,
    val installId: String,
    /** The identity token now (sent only for a report made by the same `sub`). */
    val identityToken: String?,
    /** Who signed in now (their email, or the session itself when it has none), or null. */
    val customerId: String?,
    /** The sign-in session now (sent only for a report made by the same person signed in). */
    val sessionToken: String?,
)

/** How one resend went. */
internal sealed class Delivery {
    /** A 2xx, or `409` (the key was used already: it arrived). */
    object Sent : Delivery()

    /** No answer at all. */
    object NoNetwork : Delivery()

    /** The request couldn't be made (a refusal before the network). */
    object Invalid : Delivery()

    /** It failed for a reason that isn't the connection nor a refusal (low memory, the HTTP stack): it backs off. */
    object Later : Delivery()

    class Status(val status: Int, val code: String?) : Delivery()
}

/** Sends one saved report, once (no retries), with the credentials given. Worker only. */
internal fun interface OutboxDeliverer {
    fun deliver(item: OutboxItem, jpeg: ByteArray?, images: List<ByteArray>, identityToken: String?, sessionToken: String?): Delivery
}

/**
 * The outbox: saving, the flush, My feedback's list and Discard, and the drops (feedback sign-out, host change). Every method
 * runs on a worker thread (blocking file and network work), never throws, and reports through [events].
 */
internal class Outbox(
    val store: OutboxStore,
    private val keys: OutboxKeySource,
    private val wallClock: () -> Long,
    @Volatile var events: ((OutboxEvent) -> Unit)? = null,
) {
    private val lock = Any()
    private val epoch = AtomicInteger()

    /** The report a flush is sending now: never discarded, nor deleted for room, while it's on its way. */
    private var flushingId: String? = null
    private val flushing = AtomicBoolean(false)

    @Volatile
    private var stopRequested = false

    /**
     * The reports written before their first send ([stage]) while that send is under way: never listed, flushed,
     * discarded nor deleted for room or age. Under [lock].
     */
    private val sending = HashSet<String>()

    @Volatile
    private var cachedKey: SecretKey? = null

    @Volatile
    private var forgetPending = false
    private val keyLock = Any()

    val currentEpoch: Int get() = epoch.get()

    init {
        // A report found broken on disk was deleted unread.
        store.onBroken = { n -> emit(OutboxEvent.Expired(OutboxExpiry.UNREADABLE, n)) }
    }

    /** The report on its way and those staged for their first send: never deleted for room or age. Under [lock]. */
    private fun busyLocked(): Set<String> = HashSet(sending).also { set -> flushingId?.let { set.add(it) } }

    fun hasWaiting(): Boolean = !store.isEmpty()

    /**
     * The person deleted their report sent with [idempotencyKey], in memory at once (any thread, the main one
     * included): from now on a send of it that ends isn't kept, and a flush doesn't send it. [withdraw] does the rest.
     */
    fun markWithdrawn(idempotencyKey: String) = store.withdrawn.mark(idempotencyKey)

    /**
     * Worker, after [markWithdrawn]: the key is written down (a relaunch keeps it), and a saved report of it that isn't on
     * its way is deleted unsent at once ([OutboxEvent.Changed]: My feedback lists again; never counted as a discard). One
     * on its way is left to finish: kept only if it arrived ([settle], [flush]).
     */
    fun withdraw(idempotencyKey: String): Boolean = try {
        store.withdrawn.add(idempotencyKey)
        val gone = synchronized(lock) {
            val busy = busyLocked()
            store.removeWhere { it.idempotencyKey == idempotencyKey && it.id !in busy }
        }
        if (gone.isNotEmpty()) {
            emit(OutboxEvent.Changed)
            // Deleted unsent: nothing of it reached the server.
            emit(OutboxEvent.WithdrawnUnsent)
        }
        gone.isNotEmpty()
    } catch (t: Throwable) {
        NetLog.d("outbox: withdraw failed (${t.javaClass.simpleName})")
        false
    }

    /** Whether [idempotencyKey] was withdrawn. Worker (may read the file once). */
    fun isWithdrawn(idempotencyKey: String): Boolean = store.withdrawn.contains(idempotencyKey)

    /** An event the network core decided (a withdrawn report deleted on the server). */
    fun note(e: OutboxEvent) = emit(e)

    /** Deletes, unsent, the waiting reports the person withdrew ([OutboxEvent.Changed]). */
    private fun removeWithdrawn() {
        val gone = synchronized(lock) {
            val busy = busyLocked()
            store.removeWhere { it.id !in busy && store.withdrawn.contains(it.idempotencyKey) }
        }
        if (gone.isNotEmpty()) emit(OutboxEvent.Changed)
        repeat(gone.size) { emit(OutboxEvent.WithdrawnUnsent) }
    }

    /**
     * Saves a send that found no connection. False when it can't be kept (the caller shows today's failure). With
     * [waitMillis] (the server answered: busy), it isn't tried again before then ([rateLimited]: a `429`).
     */
    fun save(
        user: OutboxUser,
        idempotencyKey: String,
        meta: ByteArray,
        jpeg: ByteArray?,
        comment: String,
        startedEpoch: Int,
        images: List<ByteArray> = emptyList(),
        waitMillis: Long = 0,
        rateLimited: Boolean = false,
        /** No [OutboxEvent.Saved]: a report kept for the person before a reset, never shown to the next one. */
        quiet: Boolean = false,
    ): Boolean {
        val id = write(user, idempotencyKey, meta, jpeg, comment, startedEpoch, images, staged = false, quiet = quiet) ?: return false
        if (waitMillis > 0) waitFirst(id, waitMillis, rateLimited)
        return true
    }

    /** A report kept after its send found the server busy: its first wait, before the next trigger sends it. */
    private fun waitFirst(id: String, waitMillis: Long, rateLimited: Boolean) {
        try {
            synchronized(lock) {
                val item = store.item(id) ?: return
                val until = wallClock() + waitMillis.coerceIn(0, MAX_BACKOFF_MILLIS)
                store.update(item.backedOff(maxOf(1, item.failures), until, if (rateLimited) until else item.limitedUntil))
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Before a send's first try: writes the report as a saved one would be, so it survives the process ending while it's
     * sent (it sends itself from the next launch, with the same key). Until [settle], it isn't listed, flushed,
     * discarded nor deleted for room or age, and nothing is emitted. Nothing else is deleted to make room for it. Its
     * ID, or null when it couldn't be written (the send goes on in memory only, as before).
     */
    fun stage(
        user: OutboxUser,
        idempotencyKey: String,
        meta: ByteArray,
        jpeg: ByteArray?,
        comment: String,
        startedEpoch: Int,
        images: List<ByteArray> = emptyList(),
    ): String? = write(user, idempotencyKey, meta, jpeg, comment, startedEpoch, images, staged = true)

    /**
     * The send [stage] wrote [id] for has ended. With [keep] (it found no connection, the server was busy, or a
     * `reset()` stopped it), it's a saved report from now on ([OutboxEvent.Saved], unless [quiet]: a reset's, never
     * shown to the next person): true, unless a feedback sign-out came since [startedEpoch], the person withdrew it
     * ([markWithdrawn]) or it's gone. Without, it's deleted (sent, or refused: the composer shows that). Never throws.
     */
    fun settle(
        id: String,
        keep: Boolean,
        startedEpoch: Int,
        waitMillis: Long = 0,
        rateLimited: Boolean = false,
        quiet: Boolean = false,
    ): Boolean = try {
        val kept = synchronized(lock) {
            sending.remove(id)
            val item = if (keep) store.item(id) else null
            // Withdrawn while it was on its way: never a saved report, whatever the outcome.
            if (item != null && startedEpoch == epoch.get() && !store.withdrawn.contains(item.idempotencyKey)) {
                if (waitMillis > 0) waitFirst(id, waitMillis, rateLimited)
                true
            } else {
                store.remove(id)
                false
            }
        }
        if (kept && !quiet) emit(OutboxEvent.Saved)
        kept
    } catch (t: Throwable) {
        NetLog.d("outbox: settle failed (${t.javaClass.simpleName})")
        false
    }

    private fun write(
        user: OutboxUser,
        idempotencyKey: String,
        meta: ByteArray,
        jpeg: ByteArray?,
        comment: String,
        startedEpoch: Int,
        images: List<ByteArray>,
        staged: Boolean,
        quiet: Boolean = false,
    ): String? = try {
        val k = key(create = true)
        // Withdrawn by the person: never written (the send goes on in memory only, and nothing is saved).
        if (k == null || startedEpoch != epoch.get() || store.withdrawn.contains(idempotencyKey)) {
            null
        } else {
            val item = OutboxItem(
                id = UUID.randomUUID().toString().lowercase(Locale.ROOT),
                idempotencyKey = idempotencyKey,
                createdAt = wallClock(),
                projectKey = user.projectKey,
                scope = user.scope,
                installId = user.installId,
                who = who(user, k),
                customer = customer(user, k),
                meta = meta,
                screenshotBytes = jpeg?.size ?: 0,
                comment = comment,
                process = PROCESS,
                epoch = startedEpoch,
                imageBytes = images.map { it.size },
            )
            // Staged: marked before its files exist, so no flush ever picks it up.
            val (saved, dropped) = synchronized(lock) {
                if (staged) sending.add(item.id)
                store.add(item, jpeg, busyLocked(), images, makeRoom = !staged)
            }
            if (saved && (startedEpoch != epoch.get() || store.withdrawn.contains(idempotencyKey))) {
                // A feedback sign-out (or the person's withdrawal) came during the write: nothing of it is kept.
                synchronized(lock) {
                    sending.remove(item.id)
                    store.remove(item.id)
                }
                null
            } else if (saved) {
                if (!staged && !quiet) emit(OutboxEvent.Saved)
                if (dropped.isNotEmpty()) emit(OutboxEvent.Expired(OutboxExpiry.LIMIT, dropped.size))
                item.id
            } else {
                if (staged) synchronized(lock) { sending.remove(item.id) }
                null
            }
        }
    } catch (t: Throwable) {
        NetLog.d("outbox: save failed (${t.javaClass.simpleName})")
        null
    }

    /** How many images each of [user]'s reports holds, oldest first (debug and tests). */
    fun waitingImageCounts(user: OutboxUser): List<Int> {
        val k = key(create = false)
        val busy = synchronized(lock) { HashSet(sending) }
        return store.items().filter { it.id !in busy && belongs(it, user, k) }.map { it.imageBytes.size }
    }

    /** The current user's saved reports, oldest first. Expired ones are deleted first. */
    fun savedReports(user: OutboxUser?): List<SavedReport> = try {
        expireOld(user)
        if (user == null) {
            emptyList()
        } else {
            val k = key(create = false)
            // One being sent for the first time isn't "waiting" (it's on its way, and was never saved).
            val busy = synchronized(lock) { HashSet(sending) }
            // One the person withdrew is never listed (the next flush deletes it).
            store.items().filter { it.id !in busy && belongs(it, user, k) && !store.withdrawn.contains(it.idempotencyKey) }
                .map { SavedReport(it.id, it.comment, it.createdAt, it.hasScreenshot) }
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** A saved report's masked screenshot (for its thumbnail, in memory), if it's the user's. */
    fun screenshot(user: OutboxUser?, id: String): ByteArray? = try {
        val item = store.item(id)
        if (user == null || item == null || !belongs(item, user, key(create = false))) null else (store.screenshot(item) as? OutboxScreenshot.Data)?.bytes
    } catch (_: Throwable) {
        null
    }

    /** Discard: false when it isn't the user's, is gone, or is on its way now (it then arrives and counts as sent). */
    fun discard(user: OutboxUser?, id: String): Boolean = try {
        if (user == null) {
            false
        } else {
            val k = key(create = false)
            val removed = synchronized(lock) {
                if (flushingId == id || id in sending) return@synchronized false
                val item = store.item(id) ?: return@synchronized false
                if (!belongs(item, user, k)) return@synchronized false
                store.remove(id)
            }
            if (removed) emit(OutboxEvent.Discarded)
            removed
        }
    } catch (_: Throwable) {
        false
    }

    /**
     * A feedback sign-out (or the debug outbox's clear), at once (any thread): the reports saved before it stop being
     * listed or sent, a running flush sends nothing more, and a send under way saves nothing. With [forgetKey], the
     * hashing key is forgotten too. Never `Pintiv.reset()`: it keeps every saved report. Returns the new epoch, for
     * [removeDropped].
     */
    fun markDropped(forgetKey: Boolean): Int {
        // Lock-free: it's called on the main thread (sign-out) while a worker may hold the locks for slow file
        // or Keystore work. The worker applies the rest ([removeDropped], [key]).
        if (forgetKey) {
            forgetPending = true
            cachedKey = null
        }
        if (flushing.get()) stopRequested = true
        return epoch.incrementAndGet()
    }

    /** Worker: deletes the reports [markDropped] covered (by process and epoch, never by the clock). */
    /** [reason] null: deleted quietly (the samples' debug clean start). */
    fun removeDropped(reason: OutboxExpiry?, dropEpoch: Int) {
        try {
            key(create = false)
            val staged = synchronized(lock) { HashSet(sending) }
            val gone = store.removeWhere { it.process != PROCESS || it.epoch < dropEpoch }
            // One staged for a send under way was never a saved report: deleted, not counted.
            val count = gone.count { it.id !in staged }
            if (count > 0 && reason != null) emit(OutboxEvent.Expired(reason, count))
        } catch (_: Throwable) {
        }
    }

    /** Who is using the app changed (a feedback sign-out): what's listed may differ. Emits [OutboxEvent.Changed]. */
    fun listChanged() = emit(OutboxEvent.Changed)

    /** Asks a running flush to stop after the report on its way. */
    fun cancelFlush() {
        if (flushing.get()) stopRequested = true
    }

    fun isFlushing(id: String): Boolean = synchronized(lock) { flushingId == id }

    /**
     * Whether the report [id] was saved for an identified person (a token with a `sub`), so it only ever goes with a
     * token of that same person. False when it's anonymous, its token had no `sub`, or it's gone. Never throws.
     */
    fun isForPerson(id: String): Boolean = try {
        val who = synchronized(lock) { store.item(id)?.who }
        who != null && who != ANON && who != UNKNOWN
    } catch (_: Throwable) {
        false
    }

    /**
     * Sends this project's saved reports, oldest first, one at a time, each with its own key, while [user] (read again
     * before each) is the one who made it. Stops on no network, `429` (that report backs off), the project off or an
     * unreadable file; goes past a 5xx, 408 or 401 (that report backs off). The back-off is kept in the report's file,
     * so a relaunch doesn't send a failing report again at once. Returns the number sent of the install ID of now
     * (one saved under an earlier one, before a reset, is sent quietly and not counted), or -1 when a flush is
     * already running.
     */
    fun flush(
        user: () -> OutboxUser?,
        deliverer: OutboxDeliverer,
        disabled: () -> Boolean = { false },
        /** True once this flush's events are the user's or project's before (a reset or switch came after it began). */
        stale: () -> Boolean = { false },
        /**
         * The app gave a new identity token since the last flush: the reports of the person identified now go at once,
         * even while they back off (one refused for an expired token waits for exactly this).
         */
        tokenRenewed: Boolean = false,
    ): Int {
        if (!flushing.compareAndSet(false, true)) return -1
        stopRequested = false
        var sent = 0
        flushStale.set(stale)
        try {
            sent = flushLocked(user, deliverer, disabled, tokenRenewed)
        } catch (t: Throwable) {
            NetLog.d("outbox: flush failed (${t.javaClass.simpleName})")
        } finally {
            synchronized(lock) { flushingId = null }
            flushing.set(false)
            if (sent > 0) emit(OutboxEvent.Flushed(sent))
            flushStale.remove()
        }
        return sent
    }

    private fun flushLocked(userNow: () -> OutboxUser?, deliverer: OutboxDeliverer, disabled: () -> Boolean, tokenRenewed: Boolean): Int {
        val started = epoch.get()
        val first = userNow()
        expireOld(first)
        // Withdrawn by the person (in this process or one before): deleted, never sent.
        removeWithdrawn()
        if (first == null) return 0
        val staged = synchronized(lock) { HashSet(sending) }
        // Reports for this project saved for another server: deleted, never sent.
        store.removeWhere { it.id !in staged && it.projectKey == first.projectKey && it.scope != first.scope }.forEach {
            emit(OutboxEvent.Expired(OutboxExpiry.HOST_CHANGE, 1))
        }
        if (disabled()) return 0
        // A report saved under an earlier install ID (a reset came since) stays: it's sent with its own.
        val mine = store.items().filter { it.projectKey == first.projectKey && it.scope == first.scope }
        // The API's limit answered a resend not long ago: nothing goes until it ends (the others would meet it too).
        if (rateLimited(mine)) return 0
        val ids = mine.map { it.id }
        var sent = 0
        for (id in ids) {
            if (stopRequested || epoch.get() != started || disabled()) break
            val user = userNow() ?: break
            if (user.scope != first.scope) break
            val k = key(create = false)
            var withdrawnGone = false
            val item = synchronized(lock) {
                if (stopRequested || epoch.get() != started) return sent
                if (id in sending) return@synchronized null
                val it = store.item(id) ?: return@synchronized null
                // Withdrawn since the flush began: deleted, never sent.
                if (store.withdrawn.contains(it.idempotencyKey)) {
                    withdrawnGone = store.remove(id)
                    return@synchronized null
                }
                // A new token for the person who made it: their report goes now (an anonymous one keeps its wait). Only
                // that same person's token is ever sent with it ([maySend]).
                if (isWaiting(it) && !(tokenRenewed && it.who != ANON)) return@synchronized null
                if (!maySend(it, user, k)) return@synchronized null
                flushingId = id
                it
            }
            if (withdrawnGone) {
                emit(OutboxEvent.Changed)
                emit(OutboxEvent.WithdrawnUnsent)
            }
            if (item == null) continue
            val jpeg = when (val s = store.screenshot(item)) {
                OutboxScreenshot.None -> null
                is OutboxScreenshot.Data -> s.bytes
                OutboxScreenshot.Unreadable -> {
                    unclaim()
                    return sent
                }
                OutboxScreenshot.Missing -> {
                    unclaim()
                    if (store.remove(id)) emit(OutboxEvent.Expired(OutboxExpiry.UNREADABLE, 1))
                    continue
                }
            }
            // Its images, as saved: one gone or changed, and it can't go as it was (deleted unread, as a missing screenshot).
            val images = store.images(item)
            if (images == null) {
                unclaim()
                if (store.remove(id)) emit(OutboxEvent.Expired(OutboxExpiry.UNREADABLE, 1))
                continue
            }
            if (epoch.get() != started) {
                unclaim()
                break
            }
            // The session of now goes only with a report made by the same person signed in; one whose sign-in ended
            // goes without (same identity only: [belongs]).
            val session = if (item.customer != null && k != null && item.customer == customer(user, k)) user.sessionToken else null
            val result = try {
                deliverer.deliver(
                    item,
                    jpeg,
                    images,
                    identityToken = if (item.who == ANON) null else user.identityToken,
                    sessionToken = session,
                )
            } catch (_: Throwable) {
                Delivery.Later
            }
            if (result is Delivery.Sent) {
                val removed = synchronized(lock) {
                    flushingId = null
                    store.remove(id)
                }
                // One saved under an earlier install ID (the person before a reset) goes quietly: the person now never
                // sees "N pieces of saved feedback sent" nor gets an event for it.
                val current = try {
                    userNow()?.installId == item.installId
                } catch (_: Throwable) {
                    false
                }
                if (removed && current) {
                    sent++
                    emit(OutboxEvent.Sent(maxOf(0L, (wallClock() - item.createdAt) / 1000)))
                }
                continue
            }
            unclaim()
            // Withdrawn while it was on its way and it didn't arrive: not kept (what follows finds it gone).
            if (store.withdrawn.contains(item.idempotencyKey) && store.remove(id)) {
                emit(OutboxEvent.Changed)
                emit(OutboxEvent.WithdrawnUnsent)
            }
            if (epoch.get() != started) break
            when (result) {
                Delivery.NoNetwork -> return sent
                Delivery.Later -> backOff(item)
                Delivery.Invalid -> if (store.remove(id)) emit(OutboxEvent.Expired(OutboxExpiry.REFUSED, 1))
                is Delivery.Status -> when {
                    // The API's limit: online, but not now. It waits (and the rest with it) rather than going again at
                    // the next trigger.
                    result.status == 429 -> {
                        backOff(item, rateLimited = true)
                        return sent
                    }
                    result.status == 403 && result.code != PintivError.FEATURE_OFF_CODE -> return sent
                    result.status in 500..599 || result.status == 408 || result.status == 401 -> backOff(item)
                    else -> if (store.remove(id)) emit(OutboxEvent.Expired(OutboxExpiry.REFUSED, 1))
                }
                Delivery.Sent -> Unit
            }
        }
        return sent
    }

    private fun unclaim() {
        synchronized(lock) { flushingId = null }
    }

    /** Whether [item] is backing off now. A time more than the longest back-off ahead (the clock was set back) isn't kept. */
    private fun isWaiting(item: OutboxItem): Boolean {
        val wait = item.retryAt - wallClock()
        return wait in 1..MAX_BACKOFF_MILLIS
    }

    /** 30 s, doubling, 1 h at most; written to the report's file (a relaunch keeps it). */
    private fun backOff(item: OutboxItem, rateLimited: Boolean = false) = synchronized(lock) {
        val current = store.item(item.id) ?: return@synchronized
        val failures = current.failures + 1
        val delay = minOf(MAX_BACKOFF_MILLIS, 30_000L shl minOf(failures - 1, 7))
        val until = wallClock() + delay
        store.update(current.backedOff(failures, until, if (rateLimited) until else current.limitedUntil))
    }

    /** Whether a `429` holds every report of [scope] back now (a time too far ahead, the clock set back, doesn't). */
    private fun rateLimited(items: List<OutboxItem>): Boolean {
        val now = wallClock()
        return items.any { (it.limitedUntil - now) in 1..MAX_BACKOFF_MILLIS }
    }

    /**
     * Deletes the reports older than 7 days: `userChanged` for one made by an identified user who isn't the one
     * identified now ([user]), else `age`.
     */
    private fun expireOld(user: OutboxUser?) {
        val gone = synchronized(lock) { store.removeExpired(keeping = busyLocked()) }
        if (gone.isEmpty()) return
        val k = if (user == null) null else key(create = false)
        val changed = gone.count { it.who != ANON && user != null && it.projectKey == user.projectKey && (k == null || it.who != who(user, k)) }
        if (gone.size - changed > 0) emit(OutboxEvent.Expired(OutboxExpiry.AGE, gone.size - changed))
        if (changed > 0) emit(OutboxEvent.Expired(OutboxExpiry.USER_CHANGED, changed))
    }

    /**
     * Whether [item] is listed for [user] now (My feedback's "Waiting to send", its thumbnail, Discard): saved under the
     * installation ID of now (a `reset()` since gave a new one: never listed to the next person), made by the same
     * identity (or both nobody identified), and, when it was made signed in, by the same person signed in now. A report
     * someone else may have written is never shown.
     */
    private fun belongs(item: OutboxItem, user: OutboxUser, key: SecretKey?): Boolean {
        if (!sameProject(item, user) || item.installId != user.installId) return false
        if (key == null) {
            // No hashing key (none made yet, or it can't be read): only a report of nobody, for nobody.
            return item.who == ANON && item.customer == null && user.identityToken == null
        }
        if (item.who != who(user, key)) return false
        if (item.customer != null && item.customer != customer(user, key)) return false
        return true
    }

    /**
     * Whether [item] may be sent now, wider than [belongs] so a report never gets stuck. It always goes with its own
     * installation ID (a reset since never holds it back). An anonymous one (nobody identified when it was made) goes
     * as it was made, anonymously, whoever is identified now. An identified one waits for the same `sub` (or expires
     * at 7 days as `userChanged`). The sign-in it was made in never holds it back: without the same person signed in
     * now, it goes without a session.
     */
    private fun maySend(item: OutboxItem, user: OutboxUser, key: SecretKey?): Boolean {
        if (!sameProject(item, user)) return false
        if (item.who == ANON) return true
        if (key == null) return false
        return item.who == who(user, key)
    }

    /** The same project and server, not `unknown`, and not dropped by a feedback sign-out in this process. */
    private fun sameProject(item: OutboxItem, user: OutboxUser): Boolean {
        if (item.projectKey != user.projectKey || item.scope != user.scope) return false
        if (item.who == UNKNOWN) return false
        // Dropped by a sign-out in this process (its files may not be gone yet).
        val e = epoch.get()
        return !(e > 0 && (item.process != PROCESS || item.epoch < e))
    }

    private fun who(user: OutboxUser, key: SecretKey): String {
        val token = user.identityToken ?: return ANON
        val sub = IdentityClaims.subject(token) ?: return UNKNOWN
        return hmacHex(key, "${user.projectKey}:$sub")
    }

    private fun customer(user: OutboxUser, key: SecretKey): String? {
        val c = user.customerId?.takeIf { it.isNotEmpty() } ?: return null
        return hmacHex(key, "${user.scope}:customer:$c")
    }

    private fun key(create: Boolean): SecretKey? = synchronized(keyLock) {
        if (forgetPending) {
            // A forgotten key is never read back: until its delete succeeds, there is no key at all.
            val deleted = try {
                keys.delete()
                true
            } catch (_: Throwable) {
                false
            }
            if (!deleted) return@synchronized null
            forgetPending = false
            cachedKey = null
        }
        cachedKey?.let { return@synchronized it }
        val k = try {
            keys.key(create)
        } catch (_: Throwable) {
            null
        }
        // Forgotten meanwhile: this key is the old one.
        if (forgetPending) return@synchronized null
        cachedKey = k
        k
    }

    /** On the flush's thread: whether its events are stale now. */
    private val flushStale = ThreadLocal<(() -> Boolean)?>()
    private val emittingStale = ThreadLocal<Boolean?>()

    /** Inside [events] (synchronously): whether the event being emitted is a stale flush's. */
    val isEmittingStale: Boolean get() = emittingStale.get() == true

    private fun emit(e: OutboxEvent) {
        val stale = try {
            flushStale.get()?.invoke() == true
        } catch (_: Throwable) {
            false
        }
        emittingStale.set(stale)
        try {
            events?.invoke(e)
        } catch (_: Throwable) {
        } finally {
            emittingStale.remove()
        }
    }

    companion object {
        const val ANON: String = "anon"
        const val UNKNOWN: String = "unknown"

        /** The longest back-off between resends of one report. */
        const val MAX_BACKOFF_MILLIS: Long = 3_600_000

        /** This process: a report saved by another one is never "this epoch". */
        val PROCESS: String = UUID.randomUUID().toString()

        fun hmacHex(key: SecretKey, text: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(key)
            val out = mac.doFinal(text.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(out.size * 2)
            for (b in out) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
            return sb.toString()
        }
    }
}
