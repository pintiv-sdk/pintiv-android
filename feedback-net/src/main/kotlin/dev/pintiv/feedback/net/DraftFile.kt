package dev.pintiv.feedback.net

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// "Continue your comment?": the one comment closed before Send, kept on the device for 24 hours so it survives the app
// being ended. The feedback UI hands it over with its screenshot already masked (the app's masks, the person's own and
// the drawing's hidden areas painted in): never an unmasked image. Its folder is `noBackupFilesDir/pintiv/draft`,
// app-private and never backed up: `draft.json` (the fields, the comment among them), `draft.jpg` (the masked
// screenshot) and `draft.1.img` to `draft.3.img` (the images added, already shrunk and without metadata).

/** Runs [block], dropping whatever it throws (a debug log line). */
private inline fun safe(block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        NetLog.d("draft: ${t.javaClass.simpleName}")
    }
}

/** How a kept draft's screenshot was taken (the submission's `meta.capture`). */
@PintivInternalApi
public class KeptDraftCapture(
    public val landscape: Boolean,
    public val scale: Double,
    public val safeAreaTop: Double,
    public val safeAreaBottom: Double,
    public val keyboardVisible: Boolean,
)

/** A mark of the drawing tools: its tool (the wire name), its color (RGB) and its points (0 to 1). */
@PintivInternalApi
public class KeptDraftMark(public val tool: String, public val rgb: Int, public val xs: FloatArray, public val ys: FloatArray)

/** A box 0 to 1 across and down the screenshot. */
@PintivInternalApi
public class KeptDraftRect(public val left: Float, public val top: Float, public val right: Float, public val bottom: Float)

/**
 * A comment closed before Send, as it's kept on the device. [screenshot] is the masked JPEG (nothing left to paint
 * in): [appMasks] only say where the app hid things (review's "Hidden by the app"), [marks] the drawing's marks to send
 * with it (never its hidden areas, which are in the pixels).
 */
@PintivInternalApi
public class KeptDraft(
    public val idempotencyKey: String,
    /** When it was kept, on the wall clock (epoch milliseconds): its 24 hours start then. */
    public val keptAt: Long,
    public val comment: String,
    public val type: String?,
    public val screenId: String?,
    /** The project key and API server it was written under (`key|baseUrl`): offered and sent under it only. */
    public val scope: String,
    public val screenshot: ByteArray?,
    public val imageWidth: Int,
    public val imageHeight: Int,
    public val screenshotHiding: String?,
    public val capture: KeptDraftCapture?,
    public val pinX: Double?,
    public val pinY: Double?,
    public val anchorJson: String?,
    public val appMasks: List<KeptDraftRect>,
    public val marks: List<KeptDraftMark>,
    public val wantsUpdates: Boolean,
    public val images: List<ByteArray>,
) {
    /** Whose it is (set by the file): `anon`, or a keyed one-way hash of the identified person. Never a token. */
    internal var owner: String? = null

    /** A [KeptDraft] whose screenshot (and so its pin and marks) is left out. */
    internal fun withoutScreenshot(): KeptDraft = KeptDraft(
        idempotencyKey, keptAt, comment, type, screenId, scope, null, 0, 0, null, null, null, null, null, emptyList(),
        emptyList(), wantsUpdates, images,
    ).also { it.owner = owner }
}

/**
 * The kept draft's files, one draft at most. Every write and read runs in order on [executor] (one thread, never the
 * main one); a discard bumps [epoch] at once, so a save handed over before it is never written after it. Failures are
 * dropped (a debug log line), never thrown. [owner] (on the executor) says who is using the app now: a draft is written
 * only with an owner known, and read back only by the same one, under the same scope; anything else is deleted, as are
 * an unreadable, oversized, future-dated or 24-hour-old one.
 */
internal class DraftFile(
    private val dir: () -> File?,
    private val wallClock: () -> Long,
    private val owner: () -> String?,
    private val executor: Executor,
) {
    private val epoch = AtomicInteger()

    /** The discard count now: [save] takes it when the draft is kept. */
    val currentEpoch: Int get() = epoch.get()

    /** Whether this process knows a draft may be on the disk (it wrote or found one): only then does [sweep] look. */
    @Volatile
    var mayHoldDraft: Boolean = false
        private set

    /** Writes [draft] in place of any other (queued), unless a discard came after [keptEpoch]. */
    fun save(draft: KeptDraft, keptEpoch: Int) {
        mayHoldDraft = true
        run("save") { if (keptEpoch == epoch.get()) writeNow(draft) }
    }

    /** Deletes the kept draft (queued); a save handed over before this is skipped. */
    fun discard() {
        epoch.incrementAndGet()
        run("discard") { removeAll() }
    }

    /** The kept draft for [scope] after every write queued before, or null; [done] runs on the executor. */
    fun load(scope: String?, done: (KeptDraft?) -> Unit) {
        val started = epoch.get()
        val posted = run("load") {
            val d = try {
                readNow(scope)
            } catch (_: Throwable) {
                null
            }
            // Discarded while it was read (a reset): it stays gone.
            safe { done(if (started == epoch.get()) d else null) }
        }
        if (!posted) safe { done(null) }
    }

    /** Deletes the kept draft once it's 24 hours old (queued); nothing when this process never saw one. */
    fun sweep() {
        if (!mayHoldDraft) return
        run("sweep") { readNow(null, ownerAndScope = false) }
    }

    /**
     * Once a launch, after the app has stayed in the foreground a moment (never at launch itself): deletes a draft left
     * by an earlier launch that's 24 hours old, dated in the future or unreadable (queued). Never for being another
     * person's or project's: who the app identifies, and the key it settles on, may not be known yet then (those go
     * when pin mode reads it, or with a project switch, a reset or another person).
     */
    fun launchSweep() {
        run("launch sweep") { readNow(null, ownerAndScope = false) }
    }

    /** Waits for what's queued (tests). */
    fun waitForWrites() {
        val latch = CountDownLatch(1)
        if (run("wait") { latch.countDown() }) latch.await(10, TimeUnit.SECONDS)
    }

    private fun run(what: String, work: () -> Unit): Boolean = try {
        executor.execute {
            try {
                work()
            } catch (t: Throwable) {
                NetLog.d("draft: $what failed (${t.javaClass.simpleName})")
            }
        }
        true
    } catch (t: Throwable) {
        NetLog.d("draft: $what not queued (${t.javaClass.simpleName})")
        false
    }

    // ---- On the executor ----

    internal fun writeNow(draft: KeptDraft) {
        val folder = dir()
        val who = try {
            owner()
        } catch (_: Throwable) {
            null
        }
        val jpeg = draft.screenshot
        if (folder == null || who == null || draft.comment.isBlank() || draft.images.size > MAX_IMAGES ||
            (jpeg != null && (jpeg.isEmpty() || jpeg.size > MAX_SCREENSHOT_BYTES)) ||
            draft.images.any { it.isEmpty() || it.size > MAX_IMAGE_BYTES }
        ) {
            NetLog.d("draft: not kept on the device")
            removeAll()
            return
        }
        draft.owner = who
        val json = toJson(draft).toByteArray(Charsets.UTF_8)
        if (json.size > MAX_META_BYTES) {
            // Too big a drawing: kept without its screenshot, pin and marks rather than not at all.
            if (jpeg != null) return writeNow(draft.withoutScreenshot())
            removeAll()
            return
        }
        if (!folder.isDirectory && !folder.mkdirs()) {
            NetLog.d("draft: no folder")
            return
        }
        try {
            // The old JSON goes first: a write cut short leaves no draft rather than a mixed one.
            File(folder, META).delete()
            if (jpeg != null) writeAtomically(folder, File(folder, SHOT), jpeg) else File(folder, SHOT).delete()
            for ((i, image) in draft.images.withIndex()) writeAtomically(folder, File(folder, imageName(i)), image)
            for (i in draft.images.size until MAX_IMAGES) File(folder, imageName(i)).delete()
            writeAtomically(folder, File(folder, META), json)
            mayHoldDraft = true
        } catch (t: Throwable) {
            NetLog.d("draft: not written (${t.javaClass.simpleName})")
            removeAll()
        }
    }

    /**
     * The draft on the disk, or null. Deleted when it can't be read as ours, is too big, is 24 hours old or dated in
     * the future (the wall clock: an elapsed clock doesn't survive a reboot), or (with [ownerAndScope]) is another
     * scope's or another person's.
     */
    internal fun readNow(scope: String?, ownerAndScope: Boolean = true): KeptDraft? {
        val folder = dir() ?: return null
        val meta = File(folder, META)
        if (!meta.isFile) return null
        mayHoldDraft = true
        if (meta.length() > MAX_META_BYTES) return gone("too big")
        val d = try {
            fromJson(String(meta.readBytes(), Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        } ?: return gone("unreadable")
        val age = wallClock() - d.keptAt
        if (age < 0 || age >= TTL_MILLIS) return gone("expired")
        if (!ownerAndScope) return null
        val who = try {
            owner()
        } catch (_: Throwable) {
            null
        }
        if (d.scope != scope || who == null || d.owner != who) return gone("not this person's or project's")
        return d
    }

    private fun gone(why: String): KeptDraft? {
        NetLog.d("draft deleted: $why")
        removeAll()
        return null
    }

    private fun removeAll() {
        val folder = dir() ?: return
        File(folder, META).delete()
        File(folder, SHOT).delete()
        for (i in 0 until MAX_IMAGES) File(folder, imageName(i)).delete()
        // Temporary files a write cut short left behind.
        folder.listFiles()?.forEach { if (it.name.endsWith(".tmp")) it.delete() }
        if (folder.list()?.isEmpty() == true) folder.delete()
        mayHoldDraft = false
    }

    private fun writeAtomically(folder: File, target: File, bytes: ByteArray) {
        val tmp = File(folder, "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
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

    private fun toJson(d: KeptDraft): String {
        val o = JSONObject()
            .put("v", VERSION)
            .put("key", d.idempotencyKey)
            .put("keptAt", d.keptAt)
            .put("comment", d.comment)
            .put("scope", d.scope)
            .put("owner", d.owner)
            .put("wantsUpdates", d.wantsUpdates)
            .put("screenshotBytes", d.screenshot?.size ?: 0)
            .put("imageBytes", JSONArray().apply { d.images.forEach { put(it.size) } })
        d.type?.let { o.put("type", it) }
        d.screenId?.let { o.put("screenId", it) }
        if (d.screenshot != null) {
            o.put("width", d.imageWidth).put("height", d.imageHeight)
            d.screenshotHiding?.let { o.put("screenshotHiding", it) }
            d.capture?.let { c ->
                o.put(
                    "capture",
                    JSONObject().put("landscape", c.landscape).put("scale", c.scale).put("safeAreaTop", c.safeAreaTop)
                        .put("safeAreaBottom", c.safeAreaBottom).put("keyboardVisible", c.keyboardVisible),
                )
            }
            if (d.pinX != null && d.pinY != null) o.put("pin", JSONArray().put(d.pinX).put(d.pinY))
            d.anchorJson?.let { o.put("anchor", it) }
            o.put("appMasks", JSONArray().apply { d.appMasks.forEach { put(JSONArray().put(it.left.toDouble()).put(it.top.toDouble()).put(it.right.toDouble()).put(it.bottom.toDouble())) } })
            o.put(
                "marks",
                JSONArray().apply {
                    d.marks.forEach { m ->
                        val n = minOf(m.xs.size, m.ys.size)
                        put(
                            JSONObject().put("tool", m.tool).put("rgb", m.rgb)
                                .put("xs", JSONArray().apply { for (i in 0 until n) put(m.xs[i].toDouble()) })
                                .put("ys", JSONArray().apply { for (i in 0 until n) put(m.ys[i].toDouble()) }),
                        )
                    }
                },
            )
        }
        return o.toString()
    }

    /** The draft from its JSON, with its screenshot and images read from their files; null when it isn't ours. */
    private fun fromJson(text: String): KeptDraft? {
        val folder = dir() ?: return null
        val o = JSONObject(text)
        if (o.optInt("v", -1) != VERSION) return null
        val key = o.optString("key", "").takeIf { it.isNotEmpty() && it.length <= 64 } ?: return null
        val comment = o.optString("comment", "").takeIf { it.isNotBlank() && it.length <= MAX_COMMENT_CHARS } ?: return null
        val scope = o.optString("scope", "").takeIf { it.isNotEmpty() } ?: return null
        if (!o.has("keptAt")) return null
        val keptAt = o.getLong("keptAt")
        val shotBytes = o.optInt("screenshotBytes", 0)
        if (shotBytes < 0 || shotBytes > MAX_SCREENSHOT_BYTES) return null
        val screenshot = if (shotBytes > 0) readExactly(File(folder, SHOT), shotBytes) ?: return null else null
        val sizes = o.optJSONArray("imageBytes") ?: JSONArray()
        if (sizes.length() > MAX_IMAGES) return null
        val images = ArrayList<ByteArray>()
        for (i in 0 until sizes.length()) {
            val size = sizes.optInt(i, -1)
            if (size !in 1..MAX_IMAGE_BYTES) return null
            images.add(readExactly(File(folder, imageName(i)), size) ?: return null)
        }
        val withShot = screenshot != null
        val pin = o.optJSONArray("pin")
        val pinX = pin?.optDouble(0)?.takeIf { withShot && it.isFinite() && it in 0.0..1.0 }
        val pinY = pin?.optDouble(1)?.takeIf { withShot && it.isFinite() && it in 0.0..1.0 }
        val c = o.optJSONObject("capture")
        val capture = if (withShot && c != null) {
            KeptDraftCapture(
                c.optBoolean("landscape"), c.optDouble("scale", 1.0), c.optDouble("safeAreaTop", 0.0),
                c.optDouble("safeAreaBottom", 0.0), c.optBoolean("keyboardVisible"),
            )
        } else {
            null
        }
        val masks = ArrayList<KeptDraftRect>()
        o.optJSONArray("appMasks")?.let { a ->
            for (i in 0 until minOf(a.length(), MAX_APP_MASKS)) {
                val r = a.optJSONArray(i) ?: continue
                if (r.length() != 4) continue
                val v = FloatArray(4) { r.optDouble(it).toFloat() }
                if (v.all { it.isFinite() && it in 0f..1f }) masks.add(KeptDraftRect(v[0], v[1], v[2], v[3]))
            }
        }
        val marks = ArrayList<KeptDraftMark>()
        o.optJSONArray("marks")?.let { a ->
            for (i in 0 until minOf(a.length(), MAX_MARKS)) {
                val m = a.optJSONObject(i) ?: continue
                val xs = m.optJSONArray("xs") ?: continue
                val ys = m.optJSONArray("ys") ?: continue
                val n = minOf(xs.length(), ys.length(), MAX_POINTS)
                if (n < 1) continue
                val fx = FloatArray(n) { xs.optDouble(it).toFloat() }
                val fy = FloatArray(n) { ys.optDouble(it).toFloat() }
                if (!fx.all { it.isFinite() } || !fy.all { it.isFinite() }) continue
                marks.add(KeptDraftMark(m.optString("tool", ""), m.optInt("rgb", 0), fx, fy))
            }
        }
        fun str(name: String, max: Int): String? = if (o.has(name) && !o.isNull(name)) o.optString(name).takeIf { it.length <= max } else null
        return KeptDraft(
            idempotencyKey = key, keptAt = keptAt, comment = comment, type = str("type", 16), screenId = str("screenId", 256),
            scope = scope, screenshot = screenshot,
            imageWidth = if (withShot) o.optInt("width", 0) else 0, imageHeight = if (withShot) o.optInt("height", 0) else 0,
            screenshotHiding = if (withShot) str("screenshotHiding", 32) else null, capture = capture,
            pinX = if (pinX != null && pinY != null) pinX else null, pinY = if (pinX != null && pinY != null) pinY else null,
            anchorJson = if (withShot) str("anchor", MAX_ANCHOR_CHARS) else null,
            appMasks = if (withShot) masks else emptyList(), marks = if (withShot) marks else emptyList(),
            wantsUpdates = o.optBoolean("wantsUpdates"), images = images,
        ).also { it.owner = str("owner", 128) ?: "" }
    }

    private fun readExactly(f: File, size: Int): ByteArray? {
        if (!f.isFile || f.length() != size.toLong()) return null
        return f.readBytes().takeIf { it.size == size }
    }

    companion object {
        /** The format of `draft.json`. */
        const val VERSION: Int = 1

        /** A kept draft lives this long from when it was kept. */
        const val TTL_MILLIS: Long = 24L * 60 * 60 * 1000

        /** A `draft.json` above this isn't read (it can't be one of ours), and one this big isn't written. */
        const val MAX_META_BYTES: Int = 512 * 1024

        /** The screenshot's largest size kept. */
        const val MAX_SCREENSHOT_BYTES: Int = 10 * 1024 * 1024
        const val MAX_IMAGES: Int = ApiClient.MAX_IMAGES
        const val MAX_IMAGE_BYTES: Int = ApiClient.MAX_IMAGE_BYTES
        const val MAX_COMMENT_CHARS: Int = 4_000
        const val MAX_ANCHOR_CHARS: Int = 16 * 1024
        const val MAX_APP_MASKS: Int = 200
        const val MAX_MARKS: Int = 64
        const val MAX_POINTS: Int = 1_000
        const val META: String = "draft.json"
        const val SHOT: String = "draft.jpg"
        fun imageName(index: Int): String = "draft.${index + 1}.img"
    }
}

/**
 * The feedback UI's way to the kept draft on the device ("Continue your comment?"). Nothing touches the disk at app
 * launch: only when the UI keeps, reads or discards a draft, and once a launch at the outbox's first look (an expired
 * draft deleted). All of it runs on one background thread of its own.
 * Never throws.
 */
@PintivInternalApi
public object PintivKeptDraft {
    @Volatile
    private var instance: DraftFile? = null

    /** Tests: the file to use instead of the app's. */
    @Volatile
    internal var fileForTests: DraftFile? = null

    private val executor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, LinkedBlockingQueue(), ThreadFactory { r ->
            Thread({
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                r.run()
            }, "pintiv-draft").apply { isDaemon = true }
        }).apply { allowCoreThreadTimeOut(true) }
    }

    private fun file(): DraftFile? = fileForTests ?: instance ?: synchronized(this) {
        instance ?: PintivNetwork.draftContext?.let { ctx -> DraftFile({ draftDir(ctx) }, System::currentTimeMillis, ::draftOwner, executor) }
            ?.also { instance = it }
    }

    /** Called (on the main thread) when another person is identified, or nobody any more: their draft was dropped. */
    @Volatile
    public var onPersonChanged: (() -> Unit)? = null

    /** The discard count now, taken when a draft is kept (a discard after it wins over its save). */
    @JvmStatic
    public val epoch: Int get() = try {
        file()?.currentEpoch ?: 0
    } catch (_: Throwable) {
        0
    }

    /** Writes [draft] in place of any other, in the background, unless a [discard] came after [keptEpoch]. */
    @JvmStatic
    public fun save(draft: KeptDraft, keptEpoch: Int) {
        safe { file()?.save(draft, keptEpoch) }
    }

    /** Deletes the kept draft, in the background. */
    @JvmStatic
    public fun discard() {
        safe { file()?.discard() }
    }

    /** Reads the kept draft for [scope] (this person's, within its 24 hours), in the background; [done] gets it there. */
    @JvmStatic
    public fun load(scope: String?, done: (KeptDraft?) -> Unit) {
        val f = try {
            file()
        } catch (_: Throwable) {
            null
        }
        if (f == null) return safe { done(null) }
        safe { f.load(scope, done) }
    }

    /** Deletes a kept draft that's 24 hours old, in the background, if this process wrote or saw one. */
    @JvmStatic
    public fun sweep() {
        safe { file()?.sweep() }
    }

    private val launchSwept = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Once a process: a draft an earlier launch left that's 24 hours old is deleted, in the background, even if
     * feedback never opens. For the app's first moment in the foreground (as the outbox's look), never at launch
     * itself, and only once the app configured pintiv ([configured]).
     */
    @JvmStatic
    public fun launchSweep(configured: Boolean) {
        if (!configured || !launchSwept.compareAndSet(false, true)) return
        safe { file()?.launchSweep() }
    }

    /** The identity token changed from [before] to [now]: someone else (or nobody) drops the draft. */
    internal fun identityChanged(before: String?, now: String?) {
        if (before == null || before == now) return
        val a = IdentityClaims.subject(before)
        if (a != null && a == IdentityClaims.subject(now)) return
        discard()
        onPersonChanged?.let { cb -> AndroidMainThread.post(Runnable { safe { cb() } }) }
    }

    /** `noBackupFilesDir/pintiv/draft`, worked out without making any folder. */
    internal fun draftDir(context: Context): File = outboxDir(context, "draft")

    /**
     * Who is using the app now, as the kept draft records it: `anon` with no identity token, else an HMAC (the outbox's
     * Keystore key) of the project key and the token's `sub`; null (nothing kept on the device) for a token without
     * one, or with no key to be had. Never the token itself. Background thread only.
     */
    internal fun draftOwner(): String? {
        val core = PintivNetwork.core ?: return null
        val token = core.identityToken() ?: return Outbox.ANON
        val sub = IdentityClaims.subject(token) ?: return null
        val key = KeystoreOutboxKey().key(create = true) ?: return null
        return Outbox.hmacHex(key, "draft:${core.projectKey}:$sub")
    }
}
