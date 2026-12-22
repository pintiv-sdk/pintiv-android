package dev.pintiv.feedback.net

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A signed-in session: the token (secret) and who signed in. */
internal class StoredSession(
    val token: String,
    val method: SignInMethod,
    val email: String?,
)

/** Where the SDK keeps what must survive a restart: the session (encrypted) and the installation's ID. */
internal interface SecureStore {
    /** The session saved under [scope] (the project key and API base URL), or null; one saved under another is cleared. */
    fun loadSession(scope: String): StoredSession?
    fun saveSession(session: StoredSession, scope: String): Boolean
    fun clearSession()

    /** The installation's random ID, made on first use and kept. */
    fun installId(): String

    /** The installation's ID when one was made already, else null: never makes one. */
    fun peekInstallId(): String? = null

    /** Replaces the installation's ID (after `reset()`). */
    fun replaceInstallId(id: String)

    /**
     * `reset()`: forgets the sessions and installation IDs kept for the other hosts, locally (another host's session is
     * never sent to this one, so it isn't revoked). Their next use makes a new ID. A store with one host does nothing.
     */
    fun forgetOtherHosts() = Unit
}

/** For tests and as a fallback: memory only. */
internal class MemoryStore(private var id: String = UUID.randomUUID().toString()) : SecureStore {
    @Volatile
    var session: StoredSession? = null

    @Volatile
    var scope: String? = null

    override fun loadSession(scope: String): StoredSession? {
        if (session != null && this.scope != scope) clearSession()
        return session
    }

    override fun saveSession(session: StoredSession, scope: String): Boolean {
        this.session = session
        this.scope = scope
        return true
    }

    override fun clearSession() {
        session = null
        scope = null
    }

    override fun installId(): String = id

    override fun peekInstallId(): String? = id

    override fun replaceInstallId(id: String) {
        this.id = id
    }

}

/**
 * The SDK's one file: a private `SharedPreferences` file, `pintiv_sdk.xml`, holding the installation's ID and the
 * session encrypted with AES-GCM under an Android Keystore key that never leaves the Keystore. The token itself is
 * never written in clear. Hosts should exclude the file from backups (see the README); a restored copy can't be read
 * anyway (the key stays on the device), and is then cleared.
 *
 * Each API host ([slot]) has its own session and ID in the file, under its own names ([keys]): a store reads and
 * writes its slot's only, so switching hosts never mixes them.
 *
 * Called on the SDK's executor only (the Keystore and the file are slow). Making one does no work.
 */
internal class KeystoreStore(context: Context, private val slot: StoreSlot = StoreSlot.PRODUCTION) : SecureStore {
    private val app = context.applicationContext ?: context
    private val prefs: SharedPreferences by lazy { app.getSharedPreferences(FILE, Context.MODE_PRIVATE) }

    /** One lock for the file, shared by every slot's store (a retired core's work may still be running). */
    private val lock = FILE_LOCK
    private val keySession = keys(slot).first
    private val keyInstall = keys(slot).second

    override fun peekInstallId(): String? = synchronized(lock) {
        try {
            prefs.getString(keyInstall, null)?.takeIf { INSTALL_ID.matches(it) }
        } catch (_: Throwable) {
            null
        }
    }

    override fun installId(): String = synchronized(lock) {
        val existing = try {
            prefs.getString(keyInstall, null)
        } catch (_: Throwable) {
            null
        }
        if (existing != null && INSTALL_ID.matches(existing)) return existing
        val id = UUID.randomUUID().toString()
        // (peekInstallId below reads the same name and never writes.)
        try {
            prefs.edit().putString(keyInstall, id).commit()
        } catch (_: Throwable) {
        }
        id
    }

    override fun replaceInstallId(id: String) {
        synchronized(lock) {
            if (!INSTALL_ID.matches(id)) return
            try {
                prefs.edit().putString(keyInstall, id).commit()
            } catch (_: Throwable) {
            }
        }
    }

    override fun loadSession(scope: String): StoredSession? = synchronized(lock) {
        val stored = try {
            prefs.getString(keySession, null)
        } catch (_: Throwable) {
            null
        } ?: return null
        try {
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            if (raw.size <= IV_BYTES) throw Damaged()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(create = false) ?: throw MissingKey(), GCMParameterSpec(128, raw, 0, IV_BYTES))
            val clear = cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES)
            val o = JSONObject(String(clear, Charsets.UTF_8))
            val method = SignInMethod.fromWire(o.optString("m")) ?: throw Damaged()
            if (o.optString("s") != scope) {
                // Another project key or server: never sent there. Drop it.
                NetLog.d("session of another project: cleared")
                clearLocked()
                return null
            }
            StoredSession(o.getString("t"), method, if (o.isNull("e")) null else o.optString("e").takeIf { it.isNotEmpty() })
        } catch (t: Throwable) {
            if (isPermanentFailure(t)) {
                // Restored from a backup on another device, the key lost, or the file damaged: it can't ever be read.
                NetLog.d("session unreadable (${t.javaClass.simpleName}): cleared")
                clearLocked()
            } else {
                // The Keystore can fail for a moment (busy, restarting): keep the file for the next read.
                NetLog.d("session not readable now (${t.javaClass.simpleName})")
            }
            null
        }
    }

    override fun saveSession(session: StoredSession, scope: String): Boolean = synchronized(lock) {
        try {
            val clear = JSONObject().put("t", session.token).put("m", session.method.wireName).put("e", session.email ?: JSONObject.NULL)
                .put("s", scope)
                .toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key(create = true) ?: throw IllegalStateException("no key"))
            val iv = cipher.iv
            if (iv.size != IV_BYTES) throw IllegalStateException("iv")
            val sealed = cipher.doFinal(clear)
            val encoded = Base64.encodeToString(iv + sealed, Base64.NO_WRAP)
            prefs.edit().putString(keySession, encoded).commit()
        } catch (t: Throwable) {
            NetLog.d("session not saved (${t.javaClass.simpleName})")
            false
        }
    }

    override fun clearSession() {
        synchronized(lock) { clearLocked() }
    }

    private fun clearLocked() {
        try {
            prefs.edit().remove(keySession).commit()
        } catch (_: Throwable) {
        }
    }

    override fun forgetOtherHosts() {
        synchronized(lock) {
            try {
                val edit = prefs.edit()
                for (other in StoreSlot.entries) {
                    if (other == slot) continue
                    val (session, install) = keys(other)
                    edit.remove(session).remove(install)
                }
                edit.commit()
            } catch (_: Throwable) {
            }
        }
    }

    private fun key(create: Boolean): SecretKey? {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    internal class MissingKey : Exception()
    internal class Damaged : Exception()

    companion object {
        /**
         * Whether a failed read can never succeed (then the session is cleared): no key, a tag that doesn't match (a
         * restored backup or another key), damaged Base64 or JSON. Any other Keystore or provider error may be brief.
         */
        fun isPermanentFailure(t: Throwable): Boolean = t is MissingKey || t is Damaged ||
            t is javax.crypto.AEADBadTagException || t is IllegalArgumentException || t is org.json.JSONException

        /** The file's name, without `.xml`, under `shared_prefs/`. */
        const val FILE: String = "pintiv_sdk"
        private const val KEY_SESSION = "session"
        private const val KEY_INSTALL = "install_id"
        private val FILE_LOCK = Any()

        /** A slot's names in the file: its session, then its installation ID. */
        fun keys(slot: StoreSlot): Pair<String, String> = (KEY_SESSION + slot.suffix) to (KEY_INSTALL + slot.suffix)
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "dev.pintiv.session"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private val INSTALL_ID = Regex("^[A-Za-z0-9._-]{1,128}$")
    }
}

/**
 * The feedback UI's settings for the install (the pintiv pin's side and height), in the SDK's one file
 * (`pintiv_sdk.xml`), under `ui_` names: short values, never personal data. Call off the main thread only (the file is
 * read and written here); never throws.
 */
@PintivInternalApi
public object PintivUiSettings {
    private const val PREFIX = "ui_"

    /** The value of [key], or null. Off the main thread. */
    @JvmStatic
    public fun read(context: Context, key: String): String? = try {
        (context.applicationContext ?: context).getSharedPreferences(KeystoreStore.FILE, Context.MODE_PRIVATE)
            .getString(PREFIX + key, null)
    } catch (_: Throwable) {
        null
    }

    /** Saves [value] (at most 64 characters) under [key]; null removes it. Off the main thread. */
    @JvmStatic
    public fun write(context: Context, key: String, value: String?): Boolean = write(context, key, value, 64)

    /** The most characters [write] keeps for one value (the intro tour's state, a few hundred in practice). */
    public const val MAX_VALUE_CHARS: Int = 4096

    /**
     * Saves [value] under [key] when it's at most [maxChars] characters (at most [MAX_VALUE_CHARS]); a longer one is
     * cut to [maxChars]. Null removes it. Off the main thread.
     */
    @JvmStatic
    public fun write(context: Context, key: String, value: String?, maxChars: Int): Boolean = try {
        val edit = (context.applicationContext ?: context).getSharedPreferences(KeystoreStore.FILE, Context.MODE_PRIVATE).edit()
        if (value == null) edit.remove(PREFIX + key) else edit.putString(PREFIX + key, value.take(maxChars.coerceIn(0, MAX_VALUE_CHARS)))
        edit.commit()
    } catch (_: Throwable) {
        false
    }
}

/** `reset()`'s one boolean ([ResetState.KEY]) in the SDK's file. Off the main thread only; never throws. */
internal object ResetFlagFile {
    /** The stored value, or null when there is none or it can't be read. */
    fun read(context: Context): Boolean? = try {
        val prefs = (context.applicationContext ?: context).getSharedPreferences(KeystoreStore.FILE, Context.MODE_PRIVATE)
        if (prefs.contains(ResetState.KEY)) prefs.getBoolean(ResetState.KEY, false) else null
    } catch (_: Throwable) {
        null
    }

    fun write(context: Context, clean: Boolean): Boolean = try {
        (context.applicationContext ?: context).getSharedPreferences(KeystoreStore.FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(ResetState.KEY, clean).commit()
    } catch (_: Throwable) {
        false
    }
}
