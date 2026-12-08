package dev.pintiv.feedback.ui

import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/**
 * The filters sheet's choices for the app's session: in memory, and in the resumed activities' saved state (the
 * system's own record of the task, which survives process death and rotation), never in a file: the feedback UI writes
 * nothing to disk. Holds no personal data: a scope, version names, status IDs, types and a time range (under 1 KB).
 * Main thread.
 */
internal object PinsSessionStore {
    /** A test's bound on a copy's age; restoring from saved state takes the copy whatever its age (same session). */
    const val MAX_AGE_MILLIS: Long = 24L * 60 * 60 * 1000

    /** The saved-state key, in the host activity's Bundle. */
    const val KEY = "dev.pintiv.feedback.pins.filters"

    /** The choices in memory, or null before the first apply (or restore). */
    var current: PinFilters? = null
        private set

    /** The project key and API server (`key|baseUrl`) the choices belong to: they never apply under another. */
    var scope: String? = null
        private set

    fun save(filters: PinFilters, nowMillis: Long, scope: String?) {
        current = filters
        this.scope = scope
        lastSavedAt = nowMillis
    }

    /** The choices for [activeScope], or null (none, or another project's or server's). */
    fun currentFor(activeScope: String?): PinFilters? = current?.takeIf { scope != null && scope == activeScope }

    private var lastSavedAt = 0L

    /** An activity saves its state: the choices go with it (only once someone applied filters). */
    fun saveTo(outState: Bundle?) {
        val f = current ?: return
        try {
            outState?.putString(KEY, encode(f, lastSavedAt, scope))
        } catch (_: Throwable) {
        }
    }

    /** An activity is created from saved state (after process death): the choices come back when none are in memory. */
    fun restoreFrom(savedState: Bundle?) {
        if (current != null || savedState == null) return
        try {
            val text = savedState.getString(KEY)
            decode(text, nowMillis = null)?.let {
                current = it
                scope = decodeScope(text)
            }
        } catch (_: Throwable) {
        }
    }

    /** Forgets the choices (`Pintiv.reset()`, another key or host). */
    fun clear() {
        current = null
        scope = null
    }

    fun encode(f: PinFilters, nowMillis: Long, scope: String? = null): String = JSONObject()
        .put("at", nowMillis)
        .put("scope", scope ?: JSONObject.NULL)
        .put("show", f.scope.wire)
        .put("since", f.since.name)
        .put("versions", JSONArray(f.sortedVersions))
        .put("statuses", JSONArray(f.sortedStatusIds))
        .put("types", JSONArray(f.sortedTypes.map { it.apiValue }))
        .put("running", f.runningVersion ?: JSONObject.NULL)
        .toString()

    /** The scope a kept copy was made under, or null. */
    fun decodeScope(text: String?): String? = try {
        val o = JSONObject(text ?: return null)
        if (o.isNull("scope")) null else o.optString("scope").takeIf { it.isNotEmpty() && it.length <= 2_200 }
    } catch (_: Throwable) {
        null
    }

    /** The kept choices, or null when missing or malformed (or, given [nowMillis], older than [MAX_AGE_MILLIS]). */
    fun decode(text: String?, nowMillis: Long?): PinFilters? {
        if (text == null || text.length > 16_384) return null
        return try {
            val o = JSONObject(text)
            val at = o.getLong("at")
            if (nowMillis != null && nowMillis - at !in 0..MAX_AGE_MILLIS) return null
            fun strings(name: String, max: Int): Set<String> {
                val a = o.optJSONArray(name) ?: return emptySet()
                return (0 until minOf(a.length(), max)).mapNotNull { a.optString(it, "").takeIf { s -> s.isNotEmpty() && s.length <= 64 } }.toSet()
            }
            PinFilters(
                scope = PinsScope.entries.firstOrNull { it.wire == o.optString("show") } ?: PinsScope.ALL,
                versions = strings("versions", PinFilters.MAX_VERSIONS),
                since = PinsSince.entries.firstOrNull { it.name == o.optString("since") } ?: PinsSince.ALL_TIME,
                statusIds = strings("statuses", PinFilters.MAX_STATUSES),
                types = strings("types", 2).mapNotNull { t -> FeedbackType.entries.firstOrNull { it.apiValue == t } }.toSet(),
                runningVersion = if (o.isNull("running")) null else o.optString("running").takeIf { it.isNotEmpty() && it.length <= 64 },
            )
        } catch (_: Throwable) {
            null
        }
    }
}
