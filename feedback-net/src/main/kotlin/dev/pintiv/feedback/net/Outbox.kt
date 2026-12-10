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

    /** `Pintiv.reset()` (the app's sign-out) or the feedback sign-out, here or in an earlier process. */
    SIGN_OUT("signOut"),

    /** The app was configured for another API host. */
    HOST_CHANGE("hostChange"),

    /** The server refused it on resend, or its screenshot file was gone. */
    REFUSED("refused"),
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
    /** The `X-Install-Id` the first send used. */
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
    /** The process that saved it and its drop epoch: a reset or sign-out deletes by these, never by the clock. */
    val process: String,
    val epoch: Int,
    /** Each image's size in bytes, in order (none: an empty list). */
    val imageBytes: List<Int> = emptyList(),
) {
    val size: Long get() = meta.size.toLong() + screenshotBytes + imageBytes.sumOf { it.toLong() }
    val hasScreenshot: Boolean get() = screenshotBytes > 0

    fun toJson(): String = JSONObject()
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
        .toString()

    companion object {
        fun fromJson(text: String): OutboxItem? = try {
            val o = JSONObject(text)
            fun str(n: String): String = o.get(n) as String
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

    /** Told how many reports were deleted unsent because their screenshot file was gone (or the wrong size). */
    @Volatile
    var onBroken: ((Int) -> Unit)? = null

    /** Resolved on first use (never at configure: `noBackupFilesDir` makes its folder). */
    private val dir: File by lazy(dirOf)

    /** Saves [item], [jpeg] and [images]; then makes room (10 reports, 50 MB), oldest first, never deleting [keeping]. */
    fun add(item: OutboxItem, jpeg: ByteArray?, keeping: Set<String> = emptySet(), images: List<ByteArray> = emptyList()): Pair<Boolean, List<OutboxItem>> = synchronized(lock) {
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

    /** Deletes the whole folder (`Pintiv.reset()` of every project). */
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
                f.delete()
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
            // Not a report we can read (a write cut short, a stray file): deleted, and not counted as one.
            removeFilesLocked(stem)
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

/** The per-install hashing key: made on the first save, forgotten by `reset()`. */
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
 * The outbox: saving, the flush, My feedback's list and Discard, and the drops (reset, host change). Every method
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

    /** In memory: a report that got a 5xx, 408 or 401 waits before it's tried again (30 s, doubling, 1 h at most). */
    private val backoff = HashMap<String, Pair<Int, Long>>()

    @Volatile
    private var cachedKey: SecretKey? = null

    @Volatile
    private var forgetPending = false
    private val keyLock = Any()

    val currentEpoch: Int get() = epoch.get()

    init {
        // A report found broken on disk was deleted unsent: counted as refused (its screenshot file was gone).
        store.onBroken = { n -> emit(OutboxEvent.Expired(OutboxExpiry.REFUSED, n)) }
    }

    fun hasWaiting(): Boolean = !store.isEmpty()

    /** Saves a send that found no connection. False when it can't be kept (the caller shows today's failure). */
    fun save(
        user: OutboxUser,
        idempotencyKey: String,
        meta: ByteArray,
        jpeg: ByteArray?,
        comment: String,
        startedEpoch: Int,
        images: List<ByteArray> = emptyList(),
    ): Boolean = try {
        val k = key(create = true)
        if (k == null || startedEpoch != epoch.get()) {
            false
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
            val (saved, dropped) = synchronized(lock) { store.add(item, jpeg, setOfNotNull(flushingId), images) }
            if (saved && startedEpoch != epoch.get()) {
                // A reset or sign-out came during the write: nothing of it is kept.
                store.remove(item.id)
                false
            } else if (saved) {
                emit(OutboxEvent.Saved)
                if (dropped.isNotEmpty()) emit(OutboxEvent.Expired(OutboxExpiry.LIMIT, dropped.size))
                true
            } else {
                false
            }
        }
    } catch (t: Throwable) {
        NetLog.d("outbox: save failed (${t.javaClass.simpleName})")
        false
    }

    /** How many images each of [user]'s reports holds, oldest first (debug and tests). */
    fun waitingImageCounts(user: OutboxUser): List<Int> {
        val k = key(create = false)
        return store.items().filter { belongs(it, user, k) }.map { it.imageBytes.size }
    }

    /** The current user's saved reports, oldest first. Expired ones are deleted first. */
    fun savedReports(user: OutboxUser?): List<SavedReport> = try {
        expireOld()
        if (user == null) {
            emptyList()
        } else {
            val k = key(create = false)
            store.items().filter { belongs(it, user, k) }.map { SavedReport(it.id, it.comment, it.createdAt, it.hasScreenshot) }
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
                if (flushingId == id) return@synchronized false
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
     * A reset or sign-out, at once (any thread): the reports saved before it stop being listed or sent, a running flush
     * sends nothing more, and a send under way saves nothing. With [forgetKey], the hashing key is forgotten too.
     * Returns the new epoch, for [removeDropped].
     */
    fun markDropped(forgetKey: Boolean): Int {
        // Lock-free: it's called on the main thread (reset, sign-out) while a worker may hold the locks for slow file
        // or Keystore work. The worker applies the rest ([removeDropped], [key]).
        if (forgetKey) {
            forgetPending = true
            cachedKey = null
        }
        if (flushing.get()) stopRequested = true
        return epoch.incrementAndGet()
    }

    /** Worker: deletes the reports [markDropped] covered (by process and epoch, never by the clock). */
    fun removeDropped(reason: OutboxExpiry, dropEpoch: Int) {
        try {
            synchronized(lock) { backoff.clear() }
            key(create = false)
            val gone = store.removeWhere { it.process != PROCESS || it.epoch < dropEpoch }
            if (gone.isNotEmpty()) emit(OutboxEvent.Expired(reason, gone.size))
        } catch (_: Throwable) {
        }
    }

    /** Asks a running flush to stop after the report on its way. */
    fun cancelFlush() {
        if (flushing.get()) stopRequested = true
    }

    fun isFlushing(id: String): Boolean = synchronized(lock) { flushingId == id }

    /**
     * Sends this project's saved reports, oldest first, one at a time, each with its own key, while [user] (read again
     * before each) is the one who made it. Stops on no network, `429`, the project off or an unreadable file; goes past
     * a 5xx, 408 or 401 (that report backs off). Returns the number sent, or -1 when a flush is already running.
     */
    fun flush(
        user: () -> OutboxUser?,
        deliverer: OutboxDeliverer,
        disabled: () -> Boolean = { false },
        /** True once this flush's events are the user's or project's before (a reset or switch came after it began). */
        stale: () -> Boolean = { false },
    ): Int {
        if (!flushing.compareAndSet(false, true)) return -1
        stopRequested = false
        var sent = 0
        flushStale.set(stale)
        try {
            sent = flushLocked(user, deliverer, disabled)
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

    private fun flushLocked(userNow: () -> OutboxUser?, deliverer: OutboxDeliverer, disabled: () -> Boolean): Int {
        val started = epoch.get()
        expireOld()
        val first = userNow() ?: return 0
        // Reports for this project saved for another server: deleted, never sent.
        store.removeWhere { it.projectKey == first.projectKey && it.scope != first.scope }.forEach {
            emit(OutboxEvent.Expired(OutboxExpiry.HOST_CHANGE, 1))
        }
        if (disabled()) return 0
        // A reset in an earlier process gave a new install ID: its reports go.
        store.removeWhere { it.projectKey == first.projectKey && it.scope == first.scope && it.installId != first.installId }.forEach {
            emit(OutboxEvent.Expired(OutboxExpiry.SIGN_OUT, 1))
        }
        val ids = store.items().filter { it.projectKey == first.projectKey && it.scope == first.scope }.map { it.id }
        var sent = 0
        for (id in ids) {
            if (stopRequested || epoch.get() != started) break
            val user = userNow() ?: break
            if (user.scope != first.scope) break
            val k = key(create = false)
            val item = synchronized(lock) {
                if (stopRequested || epoch.get() != started) return sent
                val wait = backoff[id]
                if (wait != null && wait.second > wallClock()) return@synchronized null
                val it = store.item(id) ?: return@synchronized null
                if (!belongs(it, user, k)) return@synchronized null
                flushingId = id
                it
            } ?: continue
            val jpeg = when (val s = store.screenshot(item)) {
                OutboxScreenshot.None -> null
                is OutboxScreenshot.Data -> s.bytes
                OutboxScreenshot.Unreadable -> {
                    unclaim()
                    return sent
                }
                OutboxScreenshot.Missing -> {
                    unclaim()
                    if (store.remove(id)) emit(OutboxEvent.Expired(OutboxExpiry.REFUSED, 1))
                    continue
                }
            }
            // Its images, as saved: one gone or changed, and it can't go as it was (refused, as a missing screenshot).
            val images = store.images(item)
            if (images == null) {
                unclaim()
                if (store.remove(id)) emit(OutboxEvent.Expired(OutboxExpiry.REFUSED, 1))
                continue
            }
            if (epoch.get() != started) {
                unclaim()
                break
            }
            val result = try {
                deliverer.deliver(
                    item,
                    jpeg,
                    images,
                    identityToken = if (item.who == ANON) null else user.identityToken,
                    sessionToken = if (item.customer == null) null else user.sessionToken,
                )
            } catch (_: Throwable) {
                Delivery.Later
            }
            if (result is Delivery.Sent) {
                val removed = synchronized(lock) {
                    backoff.remove(id)
                    flushingId = null
                    store.remove(id)
                }
                if (removed) {
                    sent++
                    emit(OutboxEvent.Sent(maxOf(0L, (wallClock() - item.createdAt) / 1000)))
                }
                continue
            }
            unclaim()
            if (epoch.get() != started) break
            when (result) {
                Delivery.NoNetwork -> return sent
                Delivery.Later -> backOff(id)
                Delivery.Invalid -> if (store.remove(id)) emit(OutboxEvent.Expired(OutboxExpiry.REFUSED, 1))
                is Delivery.Status -> when {
                    result.status == 429 -> return sent
                    result.status == 403 && result.code != PintivError.FEATURE_OFF_CODE -> return sent
                    result.status in 500..599 || result.status == 408 || result.status == 401 -> backOff(id)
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

    private fun backOff(id: String) = synchronized(lock) {
        val failures = (backoff[id]?.first ?: 0) + 1
        val delay = minOf(3_600_000L, 30_000L shl minOf(failures - 1, 7))
        backoff[id] = failures to wallClock() + delay
    }

    private fun expireOld() {
        val gone = synchronized(lock) { store.removeExpired(keeping = setOfNotNull(flushingId)) }
        if (gone.isNotEmpty()) emit(OutboxEvent.Expired(OutboxExpiry.AGE, gone.size))
    }

    /** Whether [item] may be listed and sent for [user] now. */
    private fun belongs(item: OutboxItem, user: OutboxUser, key: SecretKey?): Boolean {
        if (item.projectKey != user.projectKey || item.scope != user.scope || item.installId != user.installId) return false
        if (item.who == UNKNOWN) return false
        // Dropped by a reset or sign-out in this process (its files may not be gone yet).
        val e = epoch.get()
        if (e > 0 && (item.process != PROCESS || item.epoch < e)) return false
        if (key == null) {
            // No hashing key (none made yet, or it can't be read): only a report of nobody, for nobody.
            return item.who == ANON && item.customer == null && user.identityToken == null
        }
        if (item.who != who(user, key)) return false
        if (item.customer != null && item.customer != customer(user, key)) return false
        return true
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
            // A reset's key is never read back: until its delete succeeds, there is no key at all.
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
        // A reset meanwhile: this key is the old one.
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
