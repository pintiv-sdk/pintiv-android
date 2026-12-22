package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One element's counts on a screen (a resource name, a content description key, or a class). */
@PintivInternalApi
public class StuckElementCounts(public var rageTaps: Int = 0, public var deadTaps: Int = 0) {
    internal val total: Int get() = rageTaps + deadTaps
    internal fun copy() = StuckElementCounts(rageTaps, deadTaps)
}

/** One screen's counts for a day. */
@PintivInternalApi
public class StuckScreenCounts {
    public var rageTaps: Int = 0
    public var deadTaps: Int = 0
    public var backAndForth: Int = 0
    public var sessions: Int = 0
    public val elements: LinkedHashMap<String, StuckElementCounts> = LinkedHashMap()

    internal val activity: Int get() = rageTaps + deadTaps + backAndForth

    internal fun copy(): StuckScreenCounts = StuckScreenCounts().also { c ->
        c.rageTaps = rageTaps
        c.deadTaps = deadTaps
        c.backAndForth = backAndForth
        c.sessions = sessions
        for ((k, v) in elements) c.elements[k] = v.copy()
    }
}

/**
 * One UTC day's counts for one app version and build, and one project and API: what one batch sends. Counts only: no
 * time of day, position, order of screens, text, user, install or device.
 */
@PintivInternalApi
public class StuckDayCounts(
    /** The project and API the counts belong to: a SHA-256 of the scope (`key|baseUrl`), never the key itself. */
    public val scope: String?,
    public val day: String,
    public val appVersion: String?,
    public val appBuild: String?,
) {
    public var sessions: Int = 0
    public val screens: LinkedHashMap<String, StuckScreenCounts> = LinkedHashMap()

    /** Sends that got `429` or a `5xx` (nothing stored). */
    public var failures: Int = 0

    /** Not sent again before this wall-clock time (epoch milliseconds), or null. */
    public var notBefore: Long? = null

    /**
     * Set just before its request goes, and kept until the answer: a batch found with it set (the app ended mid-send) is
     * dropped, never sent twice.
     */
    public var sending: Boolean = false

    internal fun isFor(day: String, appVersion: String?, appBuild: String?, scope: String?): Boolean =
        this.day == day && this.appVersion == appVersion && this.appBuild == appBuild && this.scope == scope

    internal fun isSame(other: StuckDayCounts): Boolean = isFor(other.day, other.appVersion, other.appBuild, other.scope)

    internal fun mayGo(nowMillis: Long): Boolean = (notBefore ?: Long.MIN_VALUE) <= nowMillis

    internal fun copy(): StuckDayCounts = StuckDayCounts(scope, day, appVersion, appBuild).also { c ->
        c.sessions = sessions
        for ((k, v) in screens) c.screens[k] = v.copy()
        c.failures = failures
        c.notBefore = notBefore
        c.sending = sending
    }

    internal fun toJson(): JSONObject {
        val screenObjects = JSONObject()
        for ((name, s) in screens) {
            val elementObjects = JSONObject()
            for ((id, e) in s.elements) elementObjects.put(id, JSONObject().put("rageTaps", e.rageTaps).put("deadTaps", e.deadTaps))
            screenObjects.put(
                name,
                JSONObject().put("rageTaps", s.rageTaps).put("deadTaps", s.deadTaps).put("backAndForth", s.backAndForth)
                    .put("sessions", s.sessions).put("elements", elementObjects),
            )
        }
        val o = JSONObject()
        if (scope != null) o.put("scope", scope)
        o.put("day", day)
        if (appVersion != null) o.put("appVersion", appVersion)
        if (appBuild != null) o.put("appBuild", appBuild)
        o.put("sessions", sessions)
        o.put("screens", screenObjects)
        o.put("failures", failures)
        notBefore?.let { o.put("notBefore", it) }
        o.put("sending", sending)
        return o
    }

    internal companion object {
        /** A day from the counts file, or null when it doesn't read (a count missing, a value of the wrong type). */
        fun fromJson(o: JSONObject): StuckDayCounts? = try {
            fun int(obj: JSONObject, key: String): Int {
                val v = obj.get(key)
                require(v is Int || (v is Long && v in 0..Int.MAX_VALUE.toLong()))
                return (v as Number).toInt().coerceIn(0, StuckSignalsStore.MAX_COUNT)
            }
            fun optString(key: String): String? = if (o.isNull(key)) null else o.get(key) as String
            val day = StuckDayCounts(optString("scope"), o.get("day") as String, optString("appVersion"), optString("appBuild"))
            day.sessions = int(o, "sessions")
            day.failures = int(o, "failures")
            day.notBefore = if (o.isNull("notBefore")) null else (o.get("notBefore") as Number).toLong()
            day.sending = o.get("sending") as Boolean
            val screens = o.getJSONObject("screens")
            for (name in screens.keys()) {
                if (day.screens.size >= StuckSignalsStore.MAX_SCREENS) break
                val s = screens.getJSONObject(name)
                val counts = StuckScreenCounts()
                counts.rageTaps = int(s, "rageTaps")
                counts.deadTaps = int(s, "deadTaps")
                counts.backAndForth = int(s, "backAndForth")
                counts.sessions = int(s, "sessions")
                val elements = s.getJSONObject("elements")
                for (id in elements.keys()) {
                    if (counts.elements.size >= StuckSignalsStore.MAX_ELEMENTS) break
                    val e = elements.getJSONObject(id)
                    counts.elements[id] = StuckElementCounts(int(e, "rageTaps"), int(e, "deadTaps"))
                }
                day.screens[name] = counts
            }
            day
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * The day's counts for Where users may get stuck, kept on the device until sent: in memory while counting (each signal
 * is a lock and a few additions), written to one small file (`noBackupFilesDir/pintiv/stuck-signals/counts.json`, never
 * backed up) off the main thread when asked ([save]), and read once ([load]), off the main thread.
 *
 * Bounded: at most [MAX_DAYS] days (oldest first out), [MAX_SCREENS] screens a day (a new screen past it isn't
 * counted), [MAX_ELEMENTS] elements a screen (the one with the fewest taps goes), and every count at most [MAX_COUNT]
 * (the API's). Nothing is kept past the API's 7 days. Every member may be called from any thread and never throws.
 */
@PintivInternalApi
public class StuckSignalsStore(
    /** The folder for the file, asked for only on the disk thread (null keeps the counts in memory only). */
    private val directory: () -> File?,
) {
    /** A store in [directory] (null: in memory only). */
    public constructor(directory: File?) : this({ directory })

    public companion object {
        public const val MAX_DAYS: Int = 8
        public const val MAX_SCREENS: Int = 100
        public const val MAX_ELEMENTS: Int = 20
        public const val MAX_ELEMENTS_SENT: Int = 5
        public const val MAX_COUNT: Int = 100_000

        /** The API takes a day this many days old at most. */
        public const val MAX_DAY_AGE: Int = 7

        /** The most sends of one day that got `429` or a `5xx`: past it, the day is dropped. */
        public const val MAX_FAILURES: Int = 5

        /** The largest file read back (a full store is far below it). */
        public const val MAX_FILE_BYTES: Long = 1024L * 1024L

        /** The largest batch body the API takes. */
        public const val MAX_BODY_BYTES: Int = 64 * 1024

        /** The store in the app's `noBackupFilesDir/pintiv/stuck-signals` (made only when first written). */
        public fun forApp(context: android.content.Context?): StuckSignalsStore = StuckSignalsStore {
            // Resolved on the disk thread only: noBackupFilesDir checks (and makes) its folder.
            try {
                context?.let { File(it.noBackupFilesDir, "pintiv/stuck-signals") }
            } catch (_: Throwable) {
                null
            }
        }

        private fun bump(v: Int): Int = minOf(MAX_COUNT, v + 1)

        private fun add(a: Int, b: Int): Int = minOf(MAX_COUNT.toLong(), a.toLong() + b.toLong()).toInt()

        /** The element with the fewest taps (then the first ID in order): the one that goes when a screen has too many. */
        private fun smallestElement(elements: Map<String, StuckElementCounts>): String? {
            var best: Pair<Int, String>? = null
            for ((id, c) in elements) {
                val b = best
                if (b == null || c.total < b.first || (c.total == b.first && id < b.second)) best = c.total to id
            }
            return best?.second
        }

        /** Two copies of one day's counts added up (the file's and this launch's). */
        internal fun merged(a: StuckDayCounts, b: StuckDayCounts): StuckDayCounts {
            val out = a.copy()
            out.sessions = add(a.sessions, b.sessions)
            for ((name, s) in b.screens) {
                val mine = out.screens[name] ?: (if (out.screens.size < MAX_SCREENS) StuckScreenCounts() else null) ?: continue
                mine.rageTaps = add(mine.rageTaps, s.rageTaps)
                mine.deadTaps = add(mine.deadTaps, s.deadTaps)
                mine.backAndForth = add(mine.backAndForth, s.backAndForth)
                mine.sessions = add(mine.sessions, s.sessions)
                for ((id, e) in s.elements) {
                    val c = mine.elements[id] ?: StuckElementCounts()
                    c.rageTaps = add(c.rageTaps, e.rageTaps)
                    c.deadTaps = add(c.deadTaps, e.deadTaps)
                    mine.elements[id] = c
                }
                while (mine.elements.size > MAX_ELEMENTS) {
                    val smallest = smallestElement(mine.elements) ?: break
                    mine.elements.remove(smallest)
                }
                out.screens[name] = mine
            }
            out.failures = maxOf(a.failures, b.failures)
            val later = b.notBefore
            if (later != null && (a.notBefore ?: Long.MIN_VALUE) < later) out.notBefore = later
            return out
        }

        /**
         * The day's batch (`SdkStuckSignalBatch`) as JSON bytes, or null when it has no screen to send (it is then
         * dropped). Screens with the most activity (then the most sessions, then by name) first, at most 100, none of
         * [excluded] and none the API would refuse; per screen, the 5 elements with the most taps (an element with none
         * is left out); `sessions` at least any screen's. Counts and identifiers only.
         */
        public fun batchBody(day: StuckDayCounts, usageAnalytics: Boolean, isEnabled: Boolean, excluded: Set<String> = emptySet()): ByteArray? = try {
            val chosen = day.screens.entries
                .filter { StuckSignalRules.isValidScreen(it.key) && it.key !in excluded }
                .sortedWith(compareByDescending<Map.Entry<String, StuckScreenCounts>> { it.value.activity }.thenByDescending { it.value.sessions }.thenBy { it.key })
                .take(MAX_SCREENS)
            if (chosen.isEmpty()) {
                null
            } else {
                var busiest = 0
                val screens = JSONArray()
                for ((name, s) in chosen) {
                    busiest = maxOf(busiest, minOf(MAX_COUNT, s.sessions))
                    val o = JSONObject()
                        .put("screen", name)
                        .put("rageTaps", minOf(MAX_COUNT, s.rageTaps))
                        .put("deadTaps", minOf(MAX_COUNT, s.deadTaps))
                        .put("backAndForth", minOf(MAX_COUNT, s.backAndForth))
                        .put("sessions", minOf(MAX_COUNT, s.sessions))
                    val elements = JSONArray()
                    s.elements.entries
                        .filter { it.value.total > 0 && StuckSignalRules.isValidElement(it.key) }
                        .sortedWith(compareByDescending<Map.Entry<String, StuckElementCounts>> { it.value.total }.thenBy { it.key })
                        .take(MAX_ELEMENTS_SENT)
                        .forEach { (id, e) ->
                            elements.put(JSONObject().put("id", id).put("rageTaps", minOf(MAX_COUNT, e.rageTaps)).put("deadTaps", minOf(MAX_COUNT, e.deadTaps)))
                        }
                    if (elements.length() > 0) o.put("elements", elements)
                    screens.put(o)
                }
                val body = JSONObject()
                body.put("day", day.day)
                body.put("sessions", minOf(MAX_COUNT, maxOf(day.sessions, busiest)))
                body.put("consent", JSONObject().put("usageAnalytics", usageAnalytics).put("isEnabled", isEnabled))
                body.put("screens", screens)
                StuckSignalRules.versionText(day.appVersion)?.let { body.put("appVersion", it) }
                StuckSignalRules.versionText(day.appBuild)?.let { body.put("appBuild", it) }
                body.toString().toByteArray(Charsets.UTF_8).takeIf { it.size <= MAX_BODY_BYTES }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Held across each disk read or write (taken before, never under, [lock]): one at a time. */
    private val ioLock = Any()
    private val lock = Any()

    // Guarded by lock.
    private val days = ArrayList<StuckDayCounts>()
    private var loaded = false
    private var dirty = false

    /** Bumped by [dropAll]: a read that started before it brings nothing back. */
    private var drops = 0

    /** The file, resolved once on the disk thread (under [ioLock]). */
    private var resolved = false
    private var fileValue: File? = null

    private fun file(): File? {
        if (!resolved) {
            resolved = true
            fileValue = try {
                directory()?.let { File(it, "counts.json") }
            } catch (_: Throwable) {
                null
            }
        }
        return fileValue
    }

    // --- Disk (off the main thread) ---

    /**
     * Reads the file once (later calls do nothing). Counts recorded before are kept beside what was read. A day found
     * mid-send (the app ended while it was sending) is dropped: it may have been stored already.
     */
    public fun load() {
        synchronized(ioLock) {
            val dropsBefore = synchronized(lock) {
                if (loaded) return
                loaded = true
                drops
            }
            val f = file() ?: return
            val read = ArrayList<StuckDayCounts>()
            var found = 0
            try {
                if (f.isFile && f.length() <= MAX_FILE_BYTES) {
                    val list = JSONArray(f.readText(Charsets.UTF_8))
                    for (i in 0 until list.length()) {
                        val day = StuckDayCounts.fromJson(list.getJSONObject(i)) ?: throw IllegalStateException("unreadable day")
                        found++
                        if (!day.sending) read.add(day)
                    }
                }
            } catch (_: Throwable) {
                // A file that doesn't read is dropped whole (written over at the next save).
                read.clear()
                found = 1
            }
            synchronized(lock) {
                if (drops != dropsBefore) {
                    dirty = true
                    return
                }
                for (day in read) {
                    val i = days.indexOfFirst { it.isSame(day) }
                    if (i >= 0) days[i] = merged(day, days[i]) else days.add(day)
                }
                trimLocked()
                if (read.size != found) dirty = true
            }
            if (read.size != found) NetLog.d("stuck signals: dropped ${found - read.size} day(s) found mid-send or unreadable")
        }
    }

    /**
     * Writes the counts when they changed since the last write (or deletes the file when none are left). Off the main
     * thread. False when the file couldn't be written (the counts stay in memory, to be written next time).
     */
    public fun save(): Boolean {
        synchronized(ioLock) {
            val f = file() ?: return true
            val snapshot = synchronized(lock) {
                if (!dirty) return true
                dirty = false
                days.map { it.copy() }
            }
            return try {
                if (snapshot.isEmpty()) {
                    // A write cut short (the process ended between the write and the rename) left its copy: it goes too.
                    File(f.parentFile, "counts.json.tmp").let { if (it.exists()) it.delete() }
                    if (f.exists() && !f.delete()) throw IllegalStateException("not deleted")
                } else {
                    val dir = f.parentFile
                    if (dir != null && !dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("no folder")
                    val list = JSONArray()
                    for (d in snapshot) list.put(d.toJson())
                    val tmp = File(f.parentFile, "counts.json.tmp")
                    tmp.writeText(list.toString(), Charsets.UTF_8)
                    if (!tmp.renameTo(f)) {
                        tmp.delete()
                        throw IllegalStateException("not renamed")
                    }
                }
                true
            } catch (_: Throwable) {
                synchronized(lock) { dirty = true }
                NetLog.d("stuck signals: counts not written")
                false
            }
        }
    }

    // --- Counting (cheap: any thread) ---

    /** Adds [signals] to the day's counts for this app version and build, and this project and API ([scope]). */
    public fun record(signals: List<StuckSignal>, day: String, appVersion: String?, appBuild: String?, scope: String?) {
        if (signals.isEmpty()) return
        try {
            synchronized(lock) {
                var target = days.firstOrNull { it.isFor(day, appVersion, appBuild, scope) && !it.sending }
                if (target == null) {
                    val added = StuckDayCounts(scope, day, appVersion, appBuild)
                    days.add(added)
                    trimLocked()
                    target = days.firstOrNull { it === added } ?: return
                }
                for (s in signals) apply(s, target)
                dirty = true
            }
        } catch (_: Throwable) {
        }
    }

    private fun apply(signal: StuckSignal, day: StuckDayCounts) {
        val screen: String
        val element: String?
        val kind: Int
        when (signal) {
            StuckSignal.Session -> {
                day.sessions = bump(day.sessions)
                return
            }
            is StuckSignal.ScreenSession -> { screen = signal.screen; element = null; kind = 0 }
            is StuckSignal.RageTap -> { screen = signal.screen; element = signal.element; kind = 1 }
            is StuckSignal.DeadTap -> { screen = signal.screen; element = signal.element; kind = 2 }
            is StuckSignal.BackAndForth -> { screen = signal.screen; element = null; kind = 3 }
        }
        if (!StuckSignalRules.isValidScreen(screen)) return
        val counts = day.screens[screen] ?: (if (day.screens.size < MAX_SCREENS) StuckScreenCounts() else return)
        when (kind) {
            0 -> counts.sessions = bump(counts.sessions)
            1 -> counts.rageTaps = bump(counts.rageTaps)
            2 -> counts.deadTaps = bump(counts.deadTaps)
            else -> counts.backAndForth = bump(counts.backAndForth)
        }
        if (element != null && (kind == 1 || kind == 2) && StuckSignalRules.isValidElement(element)) {
            var tapped = counts.elements[element]
            if (tapped == null) {
                if (counts.elements.size >= MAX_ELEMENTS) smallestElement(counts.elements)?.let { counts.elements.remove(it) }
                tapped = StuckElementCounts()
            }
            if (kind == 1) tapped.rageTaps = bump(tapped.rageTaps) else tapped.deadTaps = bump(tapped.deadTaps)
            counts.elements[element] = tapped
        }
        day.screens[screen] = counts
    }

    /** At most [MAX_DAYS], the oldest out first (the lock held). */
    private fun trimLocked() {
        if (days.size <= MAX_DAYS) return
        days.sortWith(compareBy<StuckDayCounts> { it.day }.thenBy { it.appVersion.orEmpty() }.thenBy { it.appBuild.orEmpty() }.thenBy { it.scope.orEmpty() })
        while (days.size > MAX_DAYS) days.removeAt(0)
        dirty = true
    }

    // --- Sending ---

    /**
     * Drops every day the API would no longer take (more than 7 days before [today]) or that is another project's or
     * API's ([scope]); returns how many were dropped as too old. Then marks as sending, and returns (as copies), the days
     * ready to send: before [today] (UTC), not backing off at [nowMillis], not sending. Save before the requests go.
     */
    public fun claimDue(today: String, nowMillis: Long, scope: String?, droppedOld: (Int) -> Unit = {}): List<StuckDayCounts> =
        synchronized(lock) {
            val kept = ArrayList<StuckDayCounts>()
            val due = ArrayList<StuckDayCounts>()
            var old = 0
            for (day in days) {
                val age = StuckSignalRules.daysBetween(day.day, today)
                if (day.scope != scope || age == null || age > MAX_DAY_AGE) {
                    if (day.scope == scope) old++
                    dirty = true
                    continue
                }
                if (age >= 1 && !day.sending && day.mayGo(nowMillis)) {
                    day.sending = true
                    due.add(day.copy())
                    dirty = true
                }
                kept.add(day)
            }
            days.clear()
            days.addAll(kept)
            if (old > 0) droppedOld(old)
            due
        }

    /** Whether a day of [scope] waits to be sent: before [today], not sending, not backing off at [nowMillis]. */
    public fun isAnyDue(today: String, nowMillis: Long, scope: String?): Boolean = synchronized(lock) {
        days.any { d ->
            val age = StuckSignalRules.daysBetween(d.day, today)
            d.scope == scope && age != null && age >= 1 && !d.sending && d.mayGo(nowMillis)
        }
    }

    /** Drops every day kept for another project or API than [scope] (they can't be sent here). */
    public fun keepOnly(scope: String) {
        synchronized(lock) {
            if (days.removeAll { it.scope != scope && !it.sending }) dirty = true
        }
    }

    /** What became of a claimed day's send. */
    public sealed class Outcome {
        /** Stored (or refused for good, or lost: never sent again). */
        public object Done : Outcome()

        /** Nothing was stored (`429`, a `5xx`): it may go again from [notBefore] (epoch milliseconds). */
        public class Again(public val notBefore: Long) : Outcome()

        /** Not sent at all (offline, Data Saver, no key): as it was, nothing counted against it. */
        public object NotSent : Outcome()
    }

    /** Whether [day] is still claimed (a drop since takes it back: it isn't sent then). */
    public fun isClaimed(day: StuckDayCounts): Boolean = synchronized(lock) { claimedIndex(day) >= 0 }

    /** Ends a claimed day's send. True when an [Outcome.Again] dropped it for too many failures. */
    public fun finish(day: StuckDayCounts, outcome: Outcome): Boolean = synchronized(lock) {
        val i = claimedIndex(day)
        if (i < 0) return false
        dirty = true
        when (outcome) {
            Outcome.Done -> {
                days.removeAt(i)
                false
            }
            is Outcome.Again -> {
                val d = days[i]
                d.sending = false
                d.failures++
                d.notBefore = outcome.notBefore
                if (d.failures >= MAX_FAILURES) {
                    days.removeAt(i)
                    true
                } else {
                    false
                }
            }
            Outcome.NotSent -> {
                days[i].sending = false
                false
            }
        }
    }

    private fun claimedIndex(day: StuckDayCounts): Int = days.indexOfFirst { it.sending && it.isSame(day) }

    /** Drops every count (consent withdrawn, the config said `false`, another project or API, a reset). */
    public fun dropAll() {
        synchronized(lock) {
            drops++
            // Written (the file deleted) by the next save, whatever a save in progress wrote.
            dirty = true
            days.clear()
            // A file not read yet is dropped too: nothing read later brings it back.
            loaded = true
        }
    }

    /** Copies of the days kept (tests and checks). */
    public val snapshot: List<StuckDayCounts> get() = synchronized(lock) { days.map { it.copy() } }

    /** Whether the file has been read. */
    public val isLoaded: Boolean get() = synchronized(lock) { loaded }
}
