package dev.pintiv.feedback.net

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences

/**
 * The last config's `stuckSignals`, kept in the SDK's own preferences (`pintiv_stuck_signals`) so a launch knows whether
 * to count without asking the API first: whether it was `true`, for which project and API (a SHA-256 of the scope,
 * never the key itself), the UTC day it was fetched (the SDK asks again once a day), and the project's excluded screens.
 * A project setting, never personal data. One entry; a config for another project or API replaces it; a full
 * `Pintiv.reset()` deletes the file ([clear]). Worker thread only (the first read loads the file).
 */
internal class StuckSignalsFlagStore(
    private val prefs: () -> SharedPreferences?,
    /** Deletes the preferences file itself (`Context.deleteSharedPreferences`); false when it couldn't be. */
    private val deletePrefs: () -> Boolean = { false },
) {
    class Entry(val on: Boolean, val day: String, val excluded: Set<String>)

    private val lock = Any()

    /** The scope a batch was last refused for with `403` in this process, and when (memory only). */
    private var refusedScope: String? = null
    private var refusedAtMillis: Long = 0

    fun entry(scopeId: String): Entry? {
        return try {
            val p = prefs() ?: return null
            if (p.getString("scope", null) != scopeId) return null
            val day = p.getString("day", null) ?: return null
            val excluded = p.getStringSet("excluded", null)?.filter { it.length in 1..200 }?.take(MAX_EXCLUDED)?.toSet() ?: emptySet()
            Entry(p.getBoolean("on", false), day, excluded)
        } catch (_: Throwable) {
            null
        }
    }

    /** Keeps [on] for [scopeId], fetched on UTC day [day], with the project's [excluded] screens (null keeps them). */
    fun save(scopeId: String, on: Boolean, day: String, excluded: Set<String>?) {
        try {
            val p = prefs() ?: return
            val kept = excluded?.filter { it.length in 1..200 }?.sorted()?.take(MAX_EXCLUDED)?.toSet()
                ?: (if (p.getString("scope", null) == scopeId) p.getStringSet("excluded", null)?.toSet() else null) ?: emptySet()
            if (p.getString("scope", null) == scopeId && p.getBoolean("on", !on) == on && p.getString("day", null) == day &&
                p.getStringSet("excluded", null)?.toSet().orEmpty() == kept
            ) {
                return
            }
            p.edit().putString("scope", scopeId).putBoolean("on", on).putString("day", day).putStringSet("excluded", kept).apply()
        } catch (_: Throwable) {
        }
    }

    /** The API refused a batch for [scopeId] with `403`: off until a config says `true` again. */
    fun turnOff(scopeId: String, day: String, nowMillis: Long) {
        synchronized(lock) {
            refusedScope = scopeId
            refusedAtMillis = nowMillis
        }
        save(scopeId, false, day, null)
    }

    /**
     * `Pintiv.reset()`: the kept settings go, and so does the file (`shared_prefs/pintiv_stuck_signals.xml`). Cleared
     * first, and written before the delete, so an earlier write still pending never brings them back. The `403` held
     * in memory for this process stays: it's the project's answer, not the person's. Worker thread only. Never throws.
     */
    @SuppressLint("ApplySharedPref")
    fun clear() {
        try {
            // commit, not apply: the clear is on disk (after any write still pending) before the file is deleted.
            prefs()?.edit()?.clear()?.commit()
        } catch (_: Throwable) {
        }
        try {
            deletePrefs()
        } catch (_: Throwable) {
        }
    }

    /** When the API last refused a batch for [scopeId] with `403` in this process, or null. */
    fun refusedAt(scopeId: String): Long? = synchronized(lock) { if (refusedScope == scopeId) refusedAtMillis else null }

    companion object {
        const val MAX_EXCLUDED = 500
        const val PREFS = "pintiv_stuck_signals"

        fun of(context: Context): StuckSignalsFlagStore {
            val app = context.applicationContext ?: context
            val prefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
            return StuckSignalsFlagStore(
                prefs = { try { prefs } catch (_: Throwable) { null } },
                deletePrefs = { app.deleteSharedPreferences(PREFS) },
            )
        }
    }
}
