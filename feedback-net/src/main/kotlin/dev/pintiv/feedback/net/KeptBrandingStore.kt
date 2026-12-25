package dev.pintiv.feedback.net

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences

/**
 * The last config's Branding (`theme`, `accentColor`, `accentColorDark`), kept in the SDK's own preferences
 * (`pintiv_branding`) so the next launch shows pintiv's button in the project's colors before any config is fetched.
 * For one project and API at a time (a SHA-256 of the scope, never the key itself); a config for another replaces it; a
 * full `Pintiv.reset()` deletes the file ([clear]). A project setting, never personal data. Worker thread only.
 */
internal class KeptBrandingStore(
    private val prefs: () -> SharedPreferences?,
    /** Deletes the preferences file itself (`Context.deleteSharedPreferences`); false when it couldn't be. */
    private val deletePrefs: () -> Boolean = { false },
) {
    class Entry(val scopeId: String, val theme: String, val accentColor: String?, val accentColorDark: String?)

    /** What is kept, for whichever scope it is, or null (nothing, or not valid). */
    fun load(): Entry? = try {
        val p = prefs()
        val scope = p?.getString(KEY_SCOPE, null)
        if (p == null || scope == null || scope.length != 64) {
            null
        } else {
            Entry(
                scope,
                BrandingThemeValue.parse(p.getString(KEY_THEME, null)),
                BrandingThemeValue.color(p.getString(KEY_ACCENT, null)),
                BrandingThemeValue.color(p.getString(KEY_ACCENT_DARK, null)),
            )
        }
    } catch (_: Throwable) {
        null
    }

    /** Keeps [e], replacing what was kept (nothing is written when it's the same). */
    fun save(e: Entry) {
        try {
            val p = prefs() ?: return
            if (p.getString(KEY_SCOPE, null) == e.scopeId && p.getString(KEY_THEME, null) == e.theme &&
                p.getString(KEY_ACCENT, null) == e.accentColor && p.getString(KEY_ACCENT_DARK, null) == e.accentColorDark
            ) {
                return
            }
            p.edit().putString(KEY_SCOPE, e.scopeId).putString(KEY_THEME, e.theme)
                .putString(KEY_ACCENT, e.accentColor).putString(KEY_ACCENT_DARK, e.accentColorDark).apply()
        } catch (_: Throwable) {
        }
    }

    /** Forgets what is kept, file and all (cleared and written first, so a pending write never brings it back). */
    @SuppressLint("ApplySharedPref")
    fun clear() {
        try {
            prefs()?.edit()?.clear()?.commit()
        } catch (_: Throwable) {
        }
        try {
            deletePrefs()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val PREFS = "pintiv_branding"
        private const val KEY_SCOPE = "scope"
        private const val KEY_THEME = "theme"
        private const val KEY_ACCENT = "accentColor"
        private const val KEY_ACCENT_DARK = "accentColorDark"

        fun of(context: Context): KeptBrandingStore {
            val app = context.applicationContext ?: context
            val prefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
            return KeptBrandingStore(
                prefs = { try { prefs } catch (_: Throwable) { null } },
                deletePrefs = { app.deleteSharedPreferences(PREFS) },
            )
        }
    }
}

/**
 * The kept Branding in memory and on disk ([store]): [current] reads memory only (any thread); [load] reads the file on
 * [worker] and calls back on [main]; each `200` config replaces both ([fetched], on the worker it arrived on); [reset]
 * forgets both. Free of Android classes so the JVM tests run it. Never throws.
 */
internal class KeptBrandingKeeper(
    private val store: () -> KeptBrandingStore?,
    private val worker: Scheduler,
    private val main: MainThread,
) {
    private val lock = Any()

    /** What is kept, in memory (null until loaded or fetched). Under [lock]. */
    private var memory: KeptBrandingStore.Entry? = null

    /** Bumped by [reset] and each [fetched]: a load that began before never replaces what came after. Under [lock]. */
    private var epoch = 0

    /** What is kept for [scopeId], from memory: null until loaded, or when it's another scope's. */
    fun current(scopeId: String): PintivNetwork.KeptBranding? {
        val e = synchronized(lock) { memory } ?: return null
        if (e.scopeId != scopeId) return null
        return PintivNetwork.KeptBranding(e.theme, e.accentColor, e.accentColorDark)
    }

    /** Worker only: a `200` config for [scopeId]: kept in memory at once, and in the file (replacing what was kept). */
    fun fetched(scopeId: String, config: SdkConfig) {
        try {
            val e = KeptBrandingStore.Entry(
                scopeId,
                BrandingThemeValue.parse(config.theme),
                BrandingThemeValue.color(config.accentColor),
                BrandingThemeValue.color(config.accentColorDark),
            )
            synchronized(lock) {
                memory = e
                epoch++
            }
            store()?.save(e)
        } catch (_: Throwable) {
        }
    }

    /** Reads the file on [worker] (unless memory has it), then calls [callback] on [main] with what's kept for [scopeId]. */
    fun load(scopeId: String, callback: (PintivNetwork.KeptBranding?) -> Unit) {
        val reply = {
            val value = try {
                current(scopeId)
            } catch (_: Throwable) {
                null
            }
            main.post(guarded(Runnable { callback(value) }))
        }
        try {
            // A reset (or a config) after this call wins over what the file holds now.
            val began = synchronized(lock) { epoch }
            worker.execute(Runnable {
                try {
                    val known = synchronized(lock) { memory != null }
                    if (!known) {
                        val loaded = store()?.load()
                        synchronized(lock) { if (epoch == began && memory == null) memory = loaded }
                    }
                } catch (_: Throwable) {
                }
                reply()
            })
        } catch (_: Throwable) {
            reply()
        }
    }

    /** `Pintiv.reset()`: forgotten in memory at once, and the file deleted on [worker]. */
    fun reset() {
        synchronized(lock) {
            memory = null
            epoch++
        }
        try {
            worker.execute(Runnable { store()?.clear() })
        } catch (_: Throwable) {
        }
    }
}
