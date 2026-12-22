package dev.pintiv.feedback.net

/**
 * One tap the app's window received, as Where users may get stuck sees it: when (monotonic milliseconds), where (in
 * dp, for the 40 dp rule only: never kept or sent), the screen it was on and the element it hit (an ID from
 * [StuckSignalRules.elementId], or null).
 */
@PintivInternalApi
public class StuckTap(
    public val timeMillis: Long,
    public val x: Float,
    public val y: Float,
    public val screen: String,
    public val element: String?,
)

/** What the detector found, to add to the day's counts. */
@PintivInternalApi
public sealed class StuckSignal {
    /** A new session (the day's `sessions`). */
    public object Session : StuckSignal()

    /** A screen showed for the first time in this session (its `sessions`). */
    public data class ScreenSession(val screen: String) : StuckSignal()

    /** A rage tap: 3 or more taps within a second within 40 dp of each other, once per burst. */
    public data class RageTap(val screen: String, val element: String?) : StuckSignal()

    /** A tap on something that looks tappable where nothing changed within 600 ms. */
    public data class DeadTap(val screen: String, val element: String?) : StuckSignal()

    /** The same two screens 3 or more times within 60 s (counted on the screen the moves began on). */
    public data class BackAndForth(val screen: String) : StuckSignal()

    override fun toString(): String = javaClass.simpleName
}

/**
 * The three detectors' rules, as pure logic on times and screen names: no Android API, no clock of its own, no disk.
 * Held and called by one owner at a time (the coordinator, on the main thread); everything it keeps is bounded.
 *
 * - **Rage taps:** a tap joins the taps of the last [RAGE_WINDOW_MILLIS] (1 s) on the same screen that are within
 *   [RAGE_DISTANCE_DP] (40 dp) of it. When 3 taps each within 40 dp of the others are in the window, one rage tap is
 *   counted; taps that join a group already counted add nothing. A tap that joined any group (a double tap too) is
 *   never checked as a tap that did nothing.
 * - **Back and forth:** each move between two screens is kept with its time (at most [MAX_MOVES]). When the moves
 *   between the same two screens within [BACK_AND_FORTH_WINDOW_MILLIS] (60 s) reach [BACK_AND_FORTH_MOVES] (3), one is
 *   counted, on the screen the first of them left, and those moves are forgotten (3 more count again).
 * - **Sessions:** a session starts at the first activity, and again after the app was in the background
 *   [SESSION_GAP_MILLIS] (30 minutes) or more. The day's `sessions` counts each session once per UTC day it was active
 *   in; a screen's, each session that showed it, once per day.
 */
@PintivInternalApi
public class StuckSignalsDetector {
    public companion object {
        public const val RAGE_WINDOW_MILLIS: Long = 1_000
        public const val RAGE_DISTANCE_DP: Float = 40f
        public const val RAGE_TAPS: Int = 3
        public const val BACK_AND_FORTH_WINDOW_MILLIS: Long = 60_000
        public const val BACK_AND_FORTH_MOVES: Int = 3
        public const val MAX_MOVES: Int = 16
        public const val SESSION_GAP_MILLIS: Long = 30 * 60 * 1000L

        /** The most screens remembered as seen in one session (past it, a new screen's sessions aren't counted). */
        public const val MAX_SESSION_SCREENS: Int = 200

        /** The most recent taps kept (a second's worth, at most). */
        public const val MAX_RECENT_TAPS: Int = 12

        public fun distance(ax: Float, ay: Float, bx: Float, by: Float): Float {
            val dx = ax - bx
            val dy = ay - by
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }
    }

    private class RecentTap(val tap: StuckTap, var counted: Boolean, var grouped: Boolean)

    private class Move(val from: String, val to: String, val timeMillis: Long)

    private val recent = ArrayList<RecentTap>()
    private val moves = ArrayList<Move>()
    private var currentScreen: String? = null
    private var sessionActive = false
    private val sessionDays = HashSet<String>()
    private val sessionScreens = HashSet<String>()

    /** When the app went to the background, in wall-clock milliseconds (null while in front). */
    private var backgroundedAt: Long? = null

    // --- Sessions ---

    /** The app went to the background at [wallMillis]. A tap burst or a back and forth never spans it. */
    public fun enteredBackground(wallMillis: Long) {
        backgroundedAt = wallMillis
        recent.clear()
        moves.clear()
    }

    /** The app came to the front at [wallMillis]: after [SESSION_GAP_MILLIS] or more away, a new session starts. */
    public fun becameActive(wallMillis: Long) {
        val away = backgroundedAt
        backgroundedAt = null
        if (away == null) return
        if (wallMillis - away >= SESSION_GAP_MILLIS || wallMillis < away) endSession()
    }

    /** Ends the session (the next activity starts another): counting turned off, or the counts dropped. */
    public fun endSession() {
        sessionActive = false
        sessionDays.clear()
        sessionScreens.clear()
        currentScreen = null
        moves.clear()
        recent.clear()
    }

    private fun touchSession(day: String, out: MutableList<StuckSignal>) {
        if (!sessionActive) {
            sessionActive = true
            sessionDays.clear()
            sessionScreens.clear()
        }
        if (sessionDays.add(day)) out.add(StuckSignal.Session)
    }

    // --- Screens ---

    /**
     * The screen on show is [screen] (seen at a tap, a check, or the app naming it), at [timeMillis] (monotonic) on UTC
     * day [day]. Returns its session signals, and a back and forth when this move makes three between the same two
     * screens within 60 s.
     */
    public fun screenShown(screen: String, timeMillis: Long, day: String): List<StuckSignal> {
        val out = ArrayList<StuckSignal>(2)
        touchSession(day, out)
        val key = day + "\u001F" + screen
        if (key !in sessionScreens && sessionScreens.size < MAX_SESSION_SCREENS) {
            sessionScreens.add(key)
            out.add(StuckSignal.ScreenSession(screen))
        }
        val previous = currentScreen
        currentScreen = screen
        if (previous == null || previous == screen) return out
        moves.add(Move(previous, screen, timeMillis))
        moves.removeAll { timeMillis - it.timeMillis > BACK_AND_FORTH_WINDOW_MILLIS || it.timeMillis > timeMillis }
        while (moves.size > MAX_MOVES) moves.removeAt(0)
        fun between(m: Move) = (m.from == previous && m.to == screen) || (m.from == screen && m.to == previous)
        var count = 0
        var firstFrom: String? = null
        for (m in moves) {
            if (!between(m)) continue
            count++
            if (firstFrom == null) firstFrom = m.from
        }
        if (count >= BACK_AND_FORTH_MOVES && firstFrom != null) {
            out.add(StuckSignal.BackAndForth(firstFrom))
            moves.removeAll { between(it) }
        }
        return out
    }

    // --- Taps ---

    /** What a tap found: its signals, and whether it joined a group of two or more taps (no dead-tap check then). */
    public class TapResult(public val signals: List<StuckSignal>, public val inBurst: Boolean)

    /** A tap on UTC day [day]. */
    public fun tap(tap: StuckTap, day: String): TapResult {
        val signals = ArrayList(screenShown(tap.screen, tap.timeMillis, day))
        recent.removeAll { it.tap.screen != tap.screen || tap.timeMillis - it.tap.timeMillis > RAGE_WINDOW_MILLIS || it.tap.timeMillis > tap.timeMillis }
        val near = recent.filter { distance(it.tap.x, it.tap.y, tap.x, tap.y) <= RAGE_DISTANCE_DP }
        val entry = RecentTap(tap, counted = false, grouped = near.isNotEmpty())
        for (r in near) r.grouped = true
        if (near.any { it.counted }) {
            // More taps of a burst already counted.
            entry.counted = true
        } else {
            val pair = closePair(near)
            if (pair != null) {
                // Two of them within 40 dp of each other too: 3 taps, each within 40 dp of the others.
                pair.first.counted = true
                pair.second.counted = true
                entry.counted = true
                val first = if (pair.first.tap.timeMillis <= pair.second.tap.timeMillis) pair.first.tap else pair.second.tap
                signals.add(StuckSignal.RageTap(first.screen, first.element))
            }
        }
        recent.add(entry)
        while (recent.size > MAX_RECENT_TAPS) recent.removeAt(0)
        return TapResult(signals, entry.grouped)
    }

    /** Two of [near] within 40 dp of each other (the earliest such pair by time), or null. */
    private fun closePair(near: List<RecentTap>): Pair<RecentTap, RecentTap>? {
        val byTime = near.sortedBy { it.tap.timeMillis }
        for (i in byTime.indices) {
            for (j in i + 1 until byTime.size) {
                val a = byTime[i].tap
                val b = byTime[j].tap
                if (distance(a.x, a.y, b.x, b.y) <= RAGE_DISTANCE_DP) return byTime[i] to byTime[j]
            }
        }
        return null
    }

    /**
     * Whether the tap [tap] has joined a group of two or more taps since (its pending dead-tap check is dropped then).
     * Taps older than a second are forgotten: by the 600 ms check, a tap is still kept unless another screen or the
     * background came between.
     */
    public fun isBurst(tap: StuckTap): Boolean = recent.firstOrNull { it.tap === tap }?.grouped ?: false
}
