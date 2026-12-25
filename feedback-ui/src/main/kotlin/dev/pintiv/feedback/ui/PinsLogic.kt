package dev.pintiv.feedback.ui

import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties

// Pins on the screen: who sees pins, the filters' logic, pins-win placement, the top strip beside the
// cutout, the border's corners, the "Go to the screen" hint and the pins events. Pure logic, for the JVM tests; the
// overlay calls it.

/** `features.pins`'s level, as the UI reads it. */
internal enum class PinsLevel { OFF, TESTERS, EVERYONE }

/** Whether pin mode shows pins: `everyone`, or `testers` and this install is one; `off` never. */
internal object PinsGate {
    fun isOn(level: PinsLevel, tester: Boolean): Boolean = when (level) {
        PinsLevel.OFF -> false
        PinsLevel.TESTERS -> tester
        PinsLevel.EVERYONE -> true
    }
}

/** Mine or All: the filters sheet's Show row. */
internal enum class PinsScope(val wire: String) { ALL("all"), MINE("mine") }

/** The filters sheet's When row. */
internal enum class PinsSince(val days: Int?) {
    LAST_7_DAYS(7),
    LAST_30_DAYS(30),
    ALL_TIME(null),
    ;

    /** The query's `since` (epoch milliseconds) at [nowMillis], or null for all time. */
    fun sinceMillis(nowMillis: Long): Long? = days?.let { nowMillis - it * DAY_MILLIS }

    companion object {
        const val DAY_MILLIS: Long = 24L * 60 * 60 * 1000
    }
}

/** One pin as the overlay shows it: `GET /v1/sdk/pins`'s pin, never a screenshot; its author only as the server's [byline]. */
internal data class PinItem(
    val id: String,
    val number: Int,
    /** 0 to 1 across and down the screenshot. */
    val x: Double,
    val y: Double,
    val statusId: String?,
    val type: FeedbackType?,
    val version: String?,
    val upvotes: Int,
    val replies: Int,
    val mine: Boolean,
    val upvoted: Boolean,
    val preview: String,
    /** What it points at in the view tree, when it was sent with an anchor. */
    val anchor: dev.pintiv.feedback.core.PinAnchor? = null,
    /** Who wrote it, as the server shows it (until its thread is in); null from a server without bylines. */
    val byline: Byline? = null,
    /** When it was sent (its thread's age shows from the first frame); null when the server didn't say. */
    val createdAtMillis: Long? = null,
    /** Its comment's reactions as the pins list gives them (its thread's chips from the first frame), any emoji. */
    val reactions: List<ReviewReactionUi> = emptyList(),
)

/**
 * The filters sheet's choices. Empty sets mean "all". [versions] empty means "All versions". The
 * defaults are All, the running version, all time, every status and every type.
 */
internal data class PinFilters(
    val scope: PinsScope = PinsScope.ALL,
    val versions: Set<String> = emptySet(),
    val since: PinsSince = PinsSince.ALL_TIME,
    val statusIds: Set<String> = emptySet(),
    val types: Set<FeedbackType> = emptySet(),
    /** The running version when the filters were made: the version row's default. */
    val runningVersion: String? = null,
) {
    val isAllVersions: Boolean get() = versions.isEmpty()

    /** The types that filter: both kinds picked is the same as none (all), as on the web. */
    private val typesInEffect: Set<FeedbackType> get() = if (types.containsAll(FeedbackType.values().toList())) emptySet() else types

    /** Ticks or unticks a version: picking one unticks "All versions"; clearing them all means All. */
    fun toggleVersion(version: String): PinFilters {
        if (!isValidVersion(version)) return this
        return when {
            version in versions -> copy(versions = versions - version)
            versions.size < MAX_VERSIONS -> copy(versions = versions + version)
            else -> this
        }
    }

    /** "All versions": every version's box is cleared. */
    fun allVersions(): PinFilters = copy(versions = emptySet())

    fun toggleStatus(id: String): PinFilters = when {
        id in statusIds -> copy(statusIds = statusIds - id)
        statusIds.size < MAX_STATUSES -> copy(statusIds = statusIds + id)
        else -> this
    }

    fun toggleType(type: FeedbackType): PinFilters = copy(types = if (type in types) types - type else types + type)

    /** Reset: every row back to its default (Show: All; the version: the running one). */
    fun reset(): PinFilters = initial(runningVersion)

    private val defaultVersions: Set<String> get() = runningVersion?.takeIf { isValidVersion(it) }?.let { setOf(it) } ?: emptySet()

    /** The badge: how many rows differ from their defaults (Show: Mine counts as one). */
    val badgeCount: Int
        get() = (if (scope != PinsScope.ALL) 1 else 0) +
            (if (versions != defaultVersions) 1 else 0) +
            (if (since != PinsSince.ALL_TIME) 1 else 0) +
            (if (statusIds.isNotEmpty()) 1 else 0) +
            (if (typesInEffect.isNotEmpty()) 1 else 0)

    /**
     * The rows that differ from their defaults, by name, as `pinsFiltersApplied`'s `filters` reports them (the iOS SDK's
     * names and order): `show` (Mine), `appVersion`, `when`, `status`, `type`. As many as [badgeCount]; never a value.
     */
    val changedFilters: List<String>
        get() = buildList {
            if (scope != PinsScope.ALL) add("show")
            if (versions != defaultVersions) add("appVersion")
            if (since != PinsSince.ALL_TIME) add("when")
            if (statusIds.isNotEmpty()) add("status")
            if (typesInEffect.isNotEmpty()) add("type")
        }

    /**
     * Whether a pin passes, by the rules the server applies (for "Show N pins" and a page already loaded). `since` and
     * `scope` aren't checked here: the server filters them. A pin with no version passes only "All versions"; one
     * with no status or type passes only when that row is "all".
     */
    fun matches(pin: PinItem): Boolean {
        if (versions.isNotEmpty() && (pin.version == null || pin.version !in versions)) return false
        if (statusIds.isNotEmpty() && (pin.statusId == null || pin.statusId !in statusIds)) return false
        if (typesInEffect.isNotEmpty() && (pin.type == null || pin.type !in typesInEffect)) return false
        return true
    }

    fun apply(pins: List<PinItem>): List<PinItem> = pins.filter { matches(it) }

    /** The versions for the query, sorted, so the same choices make the same request. */
    val sortedVersions: List<String> get() = versions.sorted()
    val sortedStatusIds: List<String> get() = statusIds.sorted()
    val sortedTypes: List<FeedbackType> get() = typesInEffect.sortedBy { it.apiValue }

    /** Keeps only statuses the config still shows. */
    fun keepingStatuses(shown: Collection<String>): PinFilters = copy(statusIds = statusIds.filter { it in shown }.toSet())

    companion object {
        const val MAX_VERSIONS: Int = 20
        const val MAX_STATUSES: Int = 12

        /** A version the filters take, as the web's: not empty, at most 64 characters, no comma (the query's separator). */
        fun isValidVersion(v: String): Boolean = v.isNotEmpty() && v.length <= 64 && ',' !in v

        /** Where the sheet starts: All, on the running version (All versions without a valid one). */
        fun initial(runningVersion: String?): PinFilters {
            val v = runningVersion?.takeIf { isValidVersion(it) }
            return PinFilters(versions = v?.let { setOf(it) } ?: emptySet(), runningVersion = v)
        }

        /**
         * The version pulldown's rows: the server's versions (newest first, as sent), with the running
         * version first when the server hasn't seen it, and any ticked one added when missing; at most 50.
         */
        fun versionRows(server: List<String>, filters: PinFilters): List<String> {
            val out = LinkedHashSet<String>()
            val running = filters.runningVersion
            if (running != null && running !in server) out.add(running)
            for (v in server) if (v.isNotEmpty()) out.add(v)
            for (v in filters.versions.sorted()) out.add(v)
            return out.take(50)
        }
    }
}

/**
 * Pins win: a control that would cover a pin slides along its edge to the nearest clear spot. Rectangles
 * in view pixels; touching edges count as clear.
 */
internal object PinsWin {
    enum class Axis { HORIZONTAL, VERTICAL }

    /**
     * [controls], in order, each moved along [axis] the least distance so it covers none of [obstacles] (and no control
     * placed before it), staying inside [bounds]. A control already clear stays; one with no clear spot stays where it
     * was. Ties go right (or down).
     */
    fun place(controls: List<Box>, obstacles: List<Box>, bounds: Box, axis: Axis): List<Box> {
        val usable = obstacles.filter { it.isUsable() }
        val placed = ArrayList<Box>(controls.size)
        for (c in controls) {
            if (!c.isUsable() || !bounds.isUsable()) {
                placed.add(c)
                continue
            }
            placed.add(slide(c, usable + placed, bounds, axis))
        }
        return placed
    }

    fun slide(control: Box, obstacles: List<Box>, bounds: Box, axis: Axis): Box {
        val inBand = obstacles.filter { across(it, control, axis) }
        if (inBand.none { overlaps(it, control) }) return control
        val start = if (axis == Axis.HORIZONTAL) control.left else control.top
        val length = if (axis == Axis.HORIZONTAL) control.width else control.height
        val low = if (axis == Axis.HORIZONTAL) bounds.left else bounds.top
        val high = (if (axis == Axis.HORIZONTAL) bounds.right else bounds.bottom) - length
        if (high < low) return control
        val candidates = ArrayList<Float>(2 + inBand.size * 2)
        candidates.add(low)
        candidates.add(high)
        for (o in inBand) {
            candidates.add(if (axis == Axis.HORIZONTAL) o.right else o.bottom)
            candidates.add((if (axis == Axis.HORIZONTAL) o.left else o.top) - length)
        }
        var best: Float? = null
        for (cand in candidates) {
            if (cand < low || cand > high) continue
            val m = moved(control, cand, axis)
            if (inBand.any { overlaps(it, m) }) continue
            val b = best
            if (b == null) {
                best = cand
            } else {
                val d = Math.abs(cand - start)
                val bd = Math.abs(b - start)
                if (d < bd || (d == bd && cand > b)) best = cand
            }
        }
        return best?.let { moved(control, it, axis) } ?: control
    }

    fun overlaps(a: Box, b: Box): Boolean = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    private fun across(a: Box, b: Box, axis: Axis): Boolean =
        if (axis == Axis.HORIZONTAL) a.top < b.bottom && b.top < a.bottom else a.left < b.right && b.left < a.right

    private fun moved(r: Box, pos: Float, axis: Axis): Box = if (axis == Axis.HORIZONTAL) {
        Box(pos, r.top, pos + r.width, r.bottom)
    } else {
        Box(r.left, pos, r.right, pos + r.height)
    }

    private fun Box.isUsable(): Boolean = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() && right >= left && bottom >= top
}

/**
 * The top strip: × at the start and, with pins on, the filter button at the end, on one row in the
 * hidden status bar's strip, beside the camera cutout: never below it. Each control is a 36 dp shape in a 48 dp touch
 * target; it keeps 6 dp from the cutout and 8 dp from the window's edge, and slides sideways along the strip to clear
 * the cutout and any pin (pins win). Pure, for the JVM tests.
 */
internal object StripLayout {
    const val TOP_DP: Float = 8f
    const val SIDE_DP: Float = 16f
    const val CONTROL_DP: Float = 36f
    const val CUTOUT_GAP_DP: Float = 6f
    const val EDGE_DP: Float = 8f

    /** Where the strip's controls go: their visual rectangles (view pixels), × first. */
    class Placement(val cancel: Box, val filter: Box?) {
        /** Whether a control's visual box sits below the top of a cutout's bottom edge (the test for "never below it"). */
        fun anyBelow(cutouts: List<Box>): Boolean = listOfNotNull(cancel, filter).any { c -> cutouts.any { c.top >= it.bottom } }
    }

    /**
     * [width] is the window's; [left]/[right] its side insets; [top] the strip's visual top (pixels); [cutouts] the
     * cutout's rectangles and [pins] the pins' rectangles, in the same coordinates.
     */
    fun place(
        density: Float,
        width: Int,
        left: Int,
        right: Int,
        top: Int,
        withFilter: Boolean,
        rtl: Boolean,
        cutouts: List<Box>,
        pins: List<Box> = emptyList(),
    ): Placement {
        fun dp(v: Float) = v * density
        val size = dp(CONTROL_DP)
        val side = dp(SIDE_DP)
        val t = top.toFloat()
        val startX = if (!rtl) left + side else width - right - side - size
        val endX = if (!rtl) width - right - side - size else left + side
        val cancel = Box(startX, t, startX + size, t + size)
        val filter = if (withFilter) Box(endX, t, endX + size, t + size) else null
        val gap = dp(CUTOUT_GAP_DP)
        val obstacles = cutouts.map { Box(it.left - gap, it.top - gap, it.right + gap, it.bottom + gap) } + pins
        // 8 dp from the window's edge, and inside the side insets (a side navigation bar in landscape).
        val bounds = Box(maxOf(dp(EDGE_DP), left.toFloat()), t, minOf(width - dp(EDGE_DP), (width - right).toFloat()), t + size)
        val placed = PinsWin.place(listOfNotNull(cancel, filter), obstacles, bounds, PinsWin.Axis.HORIZONTAL)
        return Placement(placed[0], if (withFilter) placed.getOrNull(1) else null)
    }
}

/**
 * The border's corners: the display's own radius per corner (top left, top right, bottom right, bottom
 * left), from `WindowInsets.getRoundedCorner` on API 31+; a corner the system doesn't report, or an older API, is
 * square (the display clips it). Pure, for the JVM tests.
 */
internal object BorderCorners {
    /** The four radii in pixels from the reported ones (null: none reported), never negative or unbounded. */
    fun radii(topLeft: Int?, topRight: Int?, bottomRight: Int?, bottomLeft: Int?, apiLevel: Int): FloatArray {
        if (apiLevel < 31) return FloatArray(4)
        fun r(v: Int?) = (v ?: 0).coerceIn(0, MAX_RADIUS_PX).toFloat()
        return floatArrayOf(r(topLeft), r(topRight), r(bottomRight), r(bottomLeft))
    }

    /** The 8 values `Path.addRoundRect` takes (x and y per corner), each inset by [inset] (never below 0). */
    fun pathRadii(radii: FloatArray, inset: Float): FloatArray {
        val out = FloatArray(8)
        for (i in 0 until 4) {
            val v = ((radii.getOrNull(i) ?: 0f) - inset).coerceAtLeast(0f)
            out[i * 2] = v
            out[i * 2 + 1] = v
        }
        return out
    }

    private const val MAX_RADIUS_PX = 2000
}

/**
 * "Go to the screen": the pintiv pin and its × stay until the × is tapped; sends, cancels and
 * the no-jump exit don't end it. The hint shows from the state's start until the first send in it, then stays hidden
 * until the state opens again (process death counts as closed: this is memory only).
 */
internal class GoToScreenState {
    var isOpen: Boolean = false
        private set

    /** Sends made while it's open. */
    var sent: Int = 0
        private set

    /** Whether the hint shows now. */
    val hintVisible: Boolean get() = isOpen && sent == 0

    /** The state opens: the hint shows again. False when it already was open. */
    fun open(): Boolean {
        if (isOpen) return false
        isOpen = true
        sent = 0
        return true
    }

    /** A send succeeded in feedback mode opened from the pin. */
    fun onSent() {
        if (isOpen && sent < Int.MAX_VALUE) sent++
    }

    /** The × ended it (or pintiv was reset, turned off or reconfigured): the count sent while it was open. */
    fun close(): Int? {
        if (!isOpen) return null
        isOpen = false
        val n = sent
        sent = 0
        return n
    }
}

/** Pins' events, counts only: each maps to a public [PintivEvent] and its properties. */
internal sealed class PinsUiEvent {
    data class Shown(val count: Int) : PinsUiEvent()
    object Opened : PinsUiEvent()
    object Stepped : PinsUiEvent()
    /** The upvote box on ([Upvoted]) or taken back; [from] is where: `box`, the thread's upvote box. */
    data class Upvoted(val from: String = FROM_BOX) : PinsUiEvent()
    data class Unupvoted(val from: String = FROM_BOX) : PinsUiEvent()
    /** The filters sheet opened from the filter button. */
    object FiltersOpened : PinsUiEvent()
    object ReplySent : PinsUiEvent()
    data class ScopeChanged(val scope: PinsScope) : PinsUiEvent()
    /** [filters]: the rows that differ from their defaults, by name ([PinFilters.changedFilters]). */
    data class FiltersApplied(val count: Int, val filters: List<String>) : PinsUiEvent()
    object ScreenshotRemoved : PinsUiEvent()

    /**
     * A reaction the server took ([on]: added), 👍 on the feedback included (the upvote box is [Upvoted]): [key], the
     * five's fixed key or any other emoji itself; [target], `feedback`, `reply` or `team_reply`; [from], where it was picked (sent on an
     * added one only, as iOS does).
     */
    data class Reacted(val key: String, val on: Boolean, val target: String = REACTION_TARGET_FEEDBACK, val from: String? = null) : PinsUiEvent()

    companion object {
        /** `target` for a reaction on the feedback itself. */
        const val REACTION_TARGET_FEEDBACK: String = "feedback"

        /** The upvote events' `from` for the thread's upvote box (the spec's value, as on iPhone and the web). */
        const val FROM_BOX: String = "box"

        fun mapped(e: PinsUiEvent): Pair<PintivEvent, PintivEventProperties> = when (e) {
            is Shown -> PintivEvent.PINS_SHOWN to PintivEventProperties(count = e.count.coerceAtLeast(0))
            Opened -> PintivEvent.PIN_OPENED to PintivEventProperties.NONE
            Stepped -> PintivEvent.PINS_STEPPED to PintivEventProperties.NONE
            is Upvoted -> PintivEvent.PIN_UPVOTED to PintivEventProperties(from = e.from)
            is Unupvoted -> PintivEvent.PIN_UNUPVOTED to PintivEventProperties(from = e.from)
            FiltersOpened -> PintivEvent.PINS_FILTERS_OPENED to PintivEventProperties.NONE
            ReplySent -> PintivEvent.PIN_REPLY_SENT to PintivEventProperties.NONE
            is ScopeChanged -> PintivEvent.PINS_SCOPE_CHANGED to PintivEventProperties(scope = e.scope.wire)
            is FiltersApplied -> PintivEvent.PINS_FILTERS_APPLIED to PintivEventProperties(count = e.count.coerceAtLeast(0), filters = e.filters)
            ScreenshotRemoved -> PintivEvent.SCREENSHOT_REMOVED to PintivEventProperties.NONE
            is Reacted -> (if (e.on) PintivEvent.REACTION_ADDED else PintivEvent.REACTION_REMOVED) to
                PintivEventProperties(emoji = e.key, target = e.target, from = if (e.on) e.from else null)
        }
    }
}

/** The thread's author labels: the comment's `tester` is "App user", a reply's "Another app user"; unknown is `tester`. */
internal enum class ThreadAuthor { TESTER, YOU, TEAM }

internal object AuthorLabels {
    fun commentLabel(author: ThreadAuthor): Int = when (author) {
        ThreadAuthor.YOU -> R.string.pintiv_author_you
        // The comment's author is `tester` or `you`; anything else reads as a tester.
        else -> R.string.pintiv_author_a_tester
    }

    /** The comment's author as the server shows it (`byline.name`); from a server without bylines, [commentLabel]. */
    fun commentName(author: ThreadAuthor, byline: Byline?, label: (Int) -> String): String =
        byline?.name ?: label(commentLabel(author))

    /** A reply's author as the server shows it (`byline.name`); from a server without bylines, [replyLabel]. */
    fun replyName(author: ThreadAuthor, byline: Byline?, label: (Int) -> String): String =
        byline?.name ?: label(replyLabel(author))

    fun replyLabel(author: ThreadAuthor): Int = when (author) {
        ThreadAuthor.YOU -> R.string.pintiv_author_you
        ThreadAuthor.TEAM -> R.string.pintiv_author_team
        ThreadAuthor.TESTER -> R.string.pintiv_author_another_tester
    }

    fun fromWire(s: String?): ThreadAuthor = when (s) {
        "you" -> ThreadAuthor.YOU
        "team" -> ThreadAuthor.TEAM
        else -> ThreadAuthor.TESTER
    }
}

/** ‹ n of N ›: the stepper's index after a step, wrapping around. */
internal object PinStepper {
    fun next(current: Int, count: Int, forward: Boolean): Int {
        if (count <= 0) return -1
        if (current !in 0 until count) return if (forward) 0 else count - 1
        return if (forward) (current + 1) % count else (current - 1 + count) % count
    }
}
