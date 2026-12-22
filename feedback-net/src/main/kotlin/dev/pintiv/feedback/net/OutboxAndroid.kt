package dev.pintiv.feedback.net

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Offline: the outbox's hashing key, an HMAC-SHA256 key made in the Android Keystore (it never leaves it), one per
 * install. `reset()` keeps it: the reports saved before a reset are still matched with it.
 */
internal class KeystoreOutboxKey(private val alias: String = ALIAS) : OutboxKeySource {
    override fun key(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE)
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
        return generator.generateKey()
    }

    override fun delete() {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS: String = "dev.pintiv.outbox"
    }
}

/**
 * Where the outbox keeps its files: `noBackupFilesDir/pintiv/<name>`, app-private and never backed up. Worked out from
 * the app's data folder without calling `noBackupFilesDir` (which makes its folder): nothing is created until a report
 * is saved.
 */
internal fun outboxDir(context: Context, name: String = "outbox"): File {
    val data = context.applicationInfo?.dataDir?.let { File(it) }
    val noBackup = if (data != null) File(data, "no_backup") else context.noBackupFilesDir
    return File(File(noBackup, "pintiv"), name)
}

/**
 * Offline outbox, debug builds only (pintiv's samples and device tests, through `PintivFakeNetwork`): an outbox of its own (its
 * own folder, `pintiv/outbox-debug-fake`, and Keystore key), sending through [send] instead of the API. [send] gets the
 * idempotency key, the `meta` JSON and the masked JPEG, on a worker thread, and answers an HTTP status (0: no answer).
 * Never in what apps use: the network's own outbox is [PintivNetwork]'s.
 */
@PintivInternalApi
public class PintivDebugOutbox(context: Context, private val send: (key: String, meta: String, jpeg: ByteArray?) -> Int) {
    /** Fails closed: in an app that isn't debuggable, it saves nothing and lists nothing. */
    private val enabled: Boolean = try {
        ((context.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    } catch (_: Throwable) {
        false
    }

    private val outbox = Outbox(
        OutboxStore({ outboxDir(context.applicationContext ?: context, "outbox-debug-fake") }, System::currentTimeMillis),
        KeystoreOutboxKey("dev.pintiv.outbox.debug"),
        System::currentTimeMillis,
    )
    /** Its installation ID: a new one at each `Pintiv.reset()` ([separate]), as the network's. */
    @Volatile
    private var user = OutboxUser("debug", "debug|fake", "debug-install", null, null, null)
    /** The images each delivered report carried, in order of delivery (the device tests check them). */
    private val delivered = java.util.Collections.synchronizedList(ArrayList<Int>())

    private val deliverer = OutboxDeliverer { item, jpeg, images, _, _ ->
        when (val status = send(item.idempotencyKey, String(item.meta, Charsets.UTF_8), jpeg)) {
            0 -> Delivery.NoNetwork
            in 200..299, 409 -> Delivery.Sent.also { delivered.add(images.size) }
            else -> Delivery.Status(status, null)
        }
    }

    /** Receives the outbox's events on the main thread. */
    public fun setEventSink(sink: ((OutboxEvent) -> Unit)?) {
        outbox.events = sink?.let { s -> { e: OutboxEvent -> AndroidMainThread.post(Runnable { safe { s(e) } }) } }
    }

    /** Saves a report as the network saves one; [done] (main thread) gets whether it was kept. */
    public fun save(idempotencyKey: String, meta: String, jpeg: ByteArray?, comment: String, images: List<ByteArray> = emptyList(), done: (Boolean) -> Unit) {
        val epoch = outbox.currentEpoch
        if (!enabled) {
            AndroidMainThread.post(Runnable { safe { done(false) } })
            return
        }
        NetExecutor.execute {
            val ok = outbox.save(user, idempotencyKey, meta.toByteArray(Charsets.UTF_8), jpeg, comment, epoch, images)
            AndroidMainThread.post(Runnable { safe { done(ok) } })
        }
    }

    public fun flush(done: (Int) -> Unit) {
        if (!enabled) return AndroidMainThread.post(Runnable { safe { done(0) } })
        NetExecutor.execute {
            val n = outbox.flush({ user }, deliverer)
            AndroidMainThread.post(Runnable { safe { done(n) } })
        }
    }

    public fun savedReports(done: (List<SavedReport>) -> Unit) {
        if (!enabled) return AndroidMainThread.post(Runnable { safe { done(emptyList()) } })
        NetExecutor.execute {
            val l = outbox.savedReports(user)
            AndroidMainThread.post(Runnable { safe { done(l) } })
        }
    }

    public fun screenshot(id: String, done: (ByteArray?) -> Unit) {
        if (!enabled) return AndroidMainThread.post(Runnable { safe { done(null) } })
        NetExecutor.execute {
            val b = outbox.screenshot(user, id)
            AndroidMainThread.post(Runnable { safe { done(b) } })
        }
    }

    public fun discard(id: String, done: (Boolean) -> Unit) {
        if (!enabled) return AndroidMainThread.post(Runnable { safe { done(false) } })
        NetExecutor.execute {
            val ok = outbox.discard(user, id)
            AndroidMainThread.post(Runnable { safe { done(ok) } })
        }
    }

    /**
     * The person deleted their just-sent report ([idempotencyKey]), as [PintivNetwork.withdrawSubmission] does for the
     * network's outbox: never kept nor sent again, after a relaunch too. Any thread; returns at once, never throws.
     */
    public fun withdraw(idempotencyKey: String) {
        if (!enabled) return
        try {
            outbox.markWithdrawn(idempotencyKey)
            NetExecutor.execute { outbox.withdraw(idempotencyKey) }
        } catch (t: Throwable) {
            NetLog.d("outbox: withdraw failed (${t.javaClass.simpleName})")
        }
    }

    /** How many images each report delivered so far carried, oldest first. */
    public val deliveredImageCounts: List<Int> get() = synchronized(delivered) { ArrayList(delivered) }

    /** How many images each waiting report holds, oldest first. Worker thread. */
    public fun waitingImageCounts(): List<Int> = if (!enabled) emptyList() else try {
        outbox.waitingImageCounts(user)
    } catch (_: Throwable) {
        emptyList()
    }

    /** Whether anything waits (lists the folder only). Worker thread. */
    public fun hasWaiting(): Boolean = enabled && outbox.hasWaiting()

    /**
     * `Pintiv.reset()`: a new installation ID, as the network's. Nothing is deleted: the reports saved before are never
     * listed again (they were saved under the ID before) and still send, with their own.
     */
    public fun separate() {
        user = OutboxUser("debug", "debug|fake", "debug-install-" + java.util.UUID.randomUUID().toString(), null, null, null)
    }

    /** Deletes everything (the samples' clean start). */
    public fun clear() {
        val e = outbox.markDropped(forgetKey = true)
        NetExecutor.execute { outbox.removeDropped(null, e) }
    }
}

private inline fun safe(block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        NetLog.d("outbox callback failed: ${t.javaClass.simpleName}")
    }
}
