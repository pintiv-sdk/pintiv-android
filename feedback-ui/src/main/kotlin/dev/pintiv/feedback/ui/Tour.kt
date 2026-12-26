package dev.pintiv.feedback.ui

import org.json.JSONArray
import org.json.JSONObject

// The intro tour, built into the SDK, as the iOS SDK's. Every tip uses the dark tip bubble, shows once per install
// (`Pintiv.reset()` starts over) and is counted, never its text. The pure parts (the visit rule, each tip's gate, the
// state's encoding, the events) are here, with no Android class, so the JVM tests run them; the bubbles are in
// TourViews.kt.
//
// Nothing here touches the network at launch. At `configure` it reads and writes its small state (visits, tips seen)
// in the SDK's one settings file, off the main thread; the where-to-find tips check the screen once a second, and only
// while one of them is due (from the third visit, until it showed).

/** The tour's tips, by the name their events carry (`tip`). */
internal enum class TourTip(val wire: String) {
    /**
     * The anchored where-to-find tip: a bubble pointing at the app's own Send feedback row
     * (`Pintiv.tour.anchor(view)`), the app dimmed around it.
     */
    WHERE_TO_FIND("where_to_find"),

    /** The unanchored where-to-find tip: no anchor, the config's `whereToFindText`: a bubble at the bottom. */
    WHERE_TO_FIND_TEXT("where_to_find_text"),

    /** The pin-mode tip: pin mode's first opening ("Tap the spot your feedback is about…"). */
    TAP("tap"),

    /** The comment-box tip: the comment box's first opening ("Drag the pin to move it."). */
    ADJUST("adjust"),

    /** The after-send tip: the pintiv pin back after the first send ("Sent! You're still giving feedback…"). */
    AFTER_SEND("after_send"),
    ;

    /** The pin-mode tips: "Skip tips" ends them (not the where-to-find tips). */
    val isPinModeTip: Boolean get() = this == TAP || this == ADJUST || this == AFTER_SEND

    /** The step a pin mode tip is (1 to 3 of 3, its dots); null for the where-to-find tips, which have none. */
    val step: Int?
        get() = when (this) {
            TAP -> 1
            ADJUST -> 2
            AFTER_SEND -> 3
            else -> null
        }

    companion object {
        fun fromWire(name: String?): TourTip? = entries.firstOrNull { it.wire == name }

        /** The pin mode tips' count (the dots). */
        const val STEPS: Int = 3
    }
}

/** The config's `tour`, as the UI reads it (feedback-net's `SdkTourConfig`, or a kept copy). */
internal data class TourSettings(
    val tips: Boolean = true,
    val whereToFind: Boolean = true,
    val whereToFindText: String? = null,
) {
    // Never the text in logs.
    override fun toString(): String = "TourSettings(tips=$tips, whereToFind=$whereToFind, hasText=${whereToFindText != null})"

    companion object {
        val DEFAULTS = TourSettings()
    }
}

/** The last config's `tour` (or its off switch), kept across launches for the project and host it was read for. */
internal data class KeptTourConfig(
    /** The project and host it was read for (`key|baseUrl`): used only while they're the configured ones. */
    val scope: String?,
    /** False when the config turned feedback off (the remote off switch): no tips. */
    val enabled: Boolean = true,
    val settings: TourSettings = TourSettings.DEFAULTS,
    /** When it was read (wall clock, milliseconds), or null: a day later the unanchored tip's fetch reads it again. */
    val fetchedAtMillis: Long? = null,
)

/** What the tour keeps per install. */
internal data class TourState(
    /** Visits counted on this install: launches, and returns after 30 minutes or more in the background. */
    val visits: Int = 0,
    /** The tips already shown. */
    val seen: Set<TourTip> = emptySet(),
    /** "Skip tips" was tapped: the pin-mode tips are over (until `Pintiv.tour.show()` or `reset()`). */
    val skipped: Boolean = false,
    /** The last config's `tour` (null until a config was read). */
    val config: KeptTourConfig? = null,
    /** The last config's `features.shake` let this install shake to open feedback (the unanchored tip's 2nd line). */
    val shakeOn: Boolean = false,
)

/** The state as the settings file keeps it: JSON, each field read on its own. Pure (org.json only). */
internal object TourStateCodec {
    /** The most characters of saved state written or read back (a few hundred in practice). */
    const val MAX_CHARS: Int = 4_096

    fun encode(state: TourState): String? = try {
        val o = JSONObject()
        o.put("v", 1)
        o.put("visits", state.visits)
        o.put("seen", JSONArray(state.seen.map { it.wire }.sorted()))
        o.put("skipped", state.skipped)
        o.put("shakeOn", state.shakeOn)
        state.config?.let { c ->
            val k = JSONObject()
            c.scope?.let { k.put("scope", it) }
            k.put("enabled", c.enabled)
            k.put("tips", c.settings.tips)
            k.put("whereToFind", c.settings.whereToFind)
            c.settings.whereToFindText?.let { k.put("whereToFindText", it) }
            c.fetchedAtMillis?.let { k.put("fetchedAt", it) }
            o.put("config", k)
        }
        o.toString().takeIf { it.length <= MAX_CHARS }
    } catch (_: Throwable) {
        null
    }

    /** A missing or unreadable field takes its default (an unknown tip is dropped), so the rest is never lost. */
    fun decode(raw: String?): TourState {
        if (raw == null || raw.length > MAX_CHARS) return TourState()
        val o = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return TourState()
        }
        val visits = (o.opt("visits") as? Number)?.toInt()?.coerceIn(0, TourRules.MAX_VISITS) ?: 0
        val seen = HashSet<TourTip>()
        (o.opt("seen") as? JSONArray)?.let { a ->
            for (i in 0 until minOf(a.length(), 16)) TourTip.fromWire(a.opt(i) as? String)?.let { seen.add(it) }
        }
        val config = (o.opt("config") as? JSONObject)?.let { k ->
            try {
                KeptTourConfig(
                    scope = k.opt("scope") as? String,
                    enabled = k.opt("enabled") as? Boolean ?: true,
                    settings = TourSettings(
                        tips = k.opt("tips") as? Boolean ?: true,
                        whereToFind = k.opt("whereToFind") as? Boolean ?: true,
                        whereToFindText = cleanText(k.opt("whereToFindText") as? String),
                    ),
                    fetchedAtMillis = (k.opt("fetchedAt") as? Number)?.toLong(),
                )
            } catch (_: Throwable) {
                null
            }
        }
        return TourState(
            visits = visits,
            seen = seen,
            skipped = o.opt("skipped") as? Boolean ?: false,
            config = config,
            shakeOn = o.opt("shakeOn") as? Boolean ?: false,
        )
    }

    @OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
    private fun cleanText(text: String?): String? = dev.pintiv.feedback.net.TourParser.cleanText(text)
}

/** The tour's rules: pure, unit-tested. Times are milliseconds. */
internal object TourRules {
    /** A return to the foreground after this long in the background is a new visit. */
    const val VISIT_GAP_MILLIS: Long = 30L * 60 * 1000

    /** The where-to-find tips show from this visit on. */
    const val WHERE_TO_FIND_FROM_VISIT: Int = 3

    /** The unanchored where-to-find tip shows this long after the app comes to the foreground. */
    const val TEXT_DELAY_MILLIS: Long = 5_000

    /** The anchored view must be at least this much on screen for the anchored tip. */
    const val MIN_VISIBLE_FRACTION: Float = 0.5f

    /** The most visits counted (the count only needs to reach 3). */
    const val MAX_VISITS: Int = 1_000

    /** How old a kept config may get before the unanchored tip's fetch reads it again. */
    const val KEPT_CONFIG_LIFETIME_MILLIS: Long = 24L * 60 * 60 * 1000

    /** The fetch for the unanchored where-to-find tip starts from this visit. */
    const val CONFIG_FETCH_FROM_VISIT: Int = 2

    /**
     * Whether a return to the foreground is a new visit: after [VISIT_GAP_MILLIS] or more in the background, on the
     * monotonic clock (elapsed time since boot, sleep included). No background time known: not a new visit.
     */
    fun isNewVisit(backgroundedAt: Long?, now: Long): Boolean {
        if (backgroundedAt == null) return false
        val away = now - backgroundedAt
        return away >= VISIT_GAP_MILLIS
    }

    /**
     * Whether the activity `configure` was called from counts as started when the tour starts (a main-queue turn after
     * `configure`, when an activity that goes on has started): one that is finishing or destroyed by then never started
     * (an activity that calls `finish()` in its `onCreate` gets no `onStart` and no `onStop`), so it doesn't bring the
     * app to the foreground.
     */
    fun countsAsStarted(finishing: Boolean, destroyed: Boolean): Boolean = !finishing && !destroyed

    /** An activity as the tour's start sees it: its identity, and whether it's finishing or destroyed. */
    class StartCandidate(val id: Int, val finishing: Boolean, val destroyed: Boolean)

    /**
     * The activity the tour's start counts as in the foreground: the activity `configure` was called from, else the
     * resumed one, each only when it [countsAsStarted]; null when neither does (the app's first started activity then
     * brings it to the foreground).
     */
    fun startedActivity(fromConfigure: StartCandidate?, resumed: StartCandidate?): Int? =
        listOfNotNull(fromConfigure, resumed).firstOrNull { countsAsStarted(it.finishing, it.destroyed) }?.id

    fun addingVisit(state: TourState): TourState = state.copy(visits = (maxOf(0, state.visits) + 1).coerceAtMost(MAX_VISITS))

    /**
     * The where-to-find tip due now, if any: the anchored one with an anchor, else the unanchored one with the config's
     * text. Neither an anchor nor text: none.
     */
    /**
     * Whether a where-to-find [tip] on show goes when the config changes from [before] to [after]: feedback turned off
     * ([remotelyOff]), the where-to-find tips off, or (the unanchored tip) its words removed or changed.
     */
    fun tipEndsWithConfig(tip: TourTip?, before: TourSettings, after: TourSettings, remotelyOff: Boolean): Boolean {
        if (tip == null) return false
        if (remotelyOff || !after.whereToFind) return true
        return tip == TourTip.WHERE_TO_FIND_TEXT && after.whereToFindText != before.whereToFindText
    }

    fun whereToFindTip(state: TourState, settings: TourSettings, hasAnchor: Boolean): TourTip? {
        if (!settings.whereToFind || state.visits < WHERE_TO_FIND_FROM_VISIT) return null
        if (hasAnchor) return if (TourTip.WHERE_TO_FIND in state.seen) null else TourTip.WHERE_TO_FIND
        if (settings.whereToFindText == null || TourTip.WHERE_TO_FIND_TEXT in state.seen) return null
        return TourTip.WHERE_TO_FIND_TEXT
    }

    /**
     * Whether to fetch the config for the unanchored where-to-find tip: from the 2nd visit, no anchor, that tip not
     * seen yet, and no config kept for this project and host ([kept]), or one a day old or more (or from a clock that
     * went back).
     */
    fun needsConfigFetch(state: TourState, kept: KeptTourConfig?, hasAnchor: Boolean, nowWallMillis: Long): Boolean {
        if (hasAnchor || state.visits < CONFIG_FETCH_FROM_VISIT || TourTip.WHERE_TO_FIND_TEXT in state.seen) return false
        val fetchedAt = kept?.fetchedAtMillis ?: return true
        val age = nowWallMillis - fetchedAt
        return age < 0 || age >= KEPT_CONFIG_LIFETIME_MILLIS
    }

    /** Whether a pin-mode tip may show: `tips` on, not skipped, not seen. */
    fun showsPinModeTip(tip: TourTip, state: TourState, settings: TourSettings): Boolean =
        tip.isPinModeTip && settings.tips && !state.skipped && tip !in state.seen

    /** `Pintiv.tour.show()`: the pin-mode tips show again (seen and skipped forgotten); where-to-find tips are kept. */
    fun showingAgain(state: TourState): TourState =
        state.copy(seen = state.seen.filterTo(HashSet()) { !it.isPinModeTip }, skipped = false)

    /** How much of a rectangle lies inside the visible one (0 to 1); 0 for an empty or broken one. */
    fun visibleFraction(
        left: Float, top: Float, right: Float, bottom: Float,
        visLeft: Float, visTop: Float, visRight: Float, visBottom: Float,
    ): Float {
        if (!(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())) return 0f
        val w = right - left
        val h = bottom - top
        if (w <= 0f || h <= 0f) return 0f
        val ow = minOf(right, visRight) - maxOf(left, visLeft)
        val oh = minOf(bottom, visBottom) - maxOf(top, visTop)
        if (ow <= 0f || oh <= 0f) return 0f
        return ((ow * oh) / (w * h)).coerceIn(0f, 1f)
    }
}

/** The tour's events, counts only (the tip's name, never its text). */
internal sealed class TourEvent {
    abstract val tip: TourTip

    data class Shown(override val tip: TourTip) : TourEvent()
    data class Done(override val tip: TourTip) : TourEvent()
    data class Skipped(override val tip: TourTip) : TourEvent()

    /** The public event and its properties (`tip` only). */
    fun mapped(): Pair<dev.pintiv.feedback.PintivEvent, dev.pintiv.feedback.PintivEventProperties> {
        val event = when (this) {
            is Shown -> dev.pintiv.feedback.PintivEvent.TOUR_TIP_SHOWN
            is Done -> dev.pintiv.feedback.PintivEvent.TOUR_TIP_DONE
            is Skipped -> dev.pintiv.feedback.PintivEvent.TOUR_SKIPPED
        }
        return event to dev.pintiv.feedback.PintivEventProperties(tip = tip.wire)
    }
}

/** What the config in memory says about the tour. */
internal sealed class TourConfigReading {
    /** No config yet (nothing is kept). */
    object None : TourConfigReading()

    /** The config turned feedback off (the remote off switch). */
    object Off : TourConfigReading()

    /** The config's `tour`, and whether shake opens feedback for this install. */
    data class On(val settings: TourSettings, val shakeOn: Boolean) : TourConfigReading()
}

/** The anchored tip's spotlight: the anchored view's bounds on screen (pixels) and its corner radius (pixels). */
internal data class TourSpotlight(val left: Float, val top: Float, val right: Float, val bottom: Float, val cornerRadius: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** The tour's anchor: the app's View, or feedback-compose's node. */
internal interface TourAnchor {
    /** Whether the anchor still exists (a freed View or a disposed node counts as none). */
    val isAlive: Boolean

    /** Its spotlight when it's at least half on screen in the resumed activity, with no keyboard; else null. */
    fun spotlightIfVisible(): TourSpotlight?

    /** Whether it's this View or Compose target. */
    fun holds(thing: Any): Boolean
}

/** Keeps the tour's state. The live one is the SDK's settings file, read and written off the main thread. */
internal interface TourStore {
    /** Reads the state off the main thread and calls back on it. */
    fun load(done: (TourState) -> Unit)
    fun save(state: TourState)
    fun clear()
}

/** Shows the where-to-find tips over the app. The live one is a pair of panel windows; tests give a fake. */
internal interface TourPresenter {
    /**
     * Shows [tip]'s bubble: for the anchored tip under the spotlit anchor ([spotlight]) with the app dimmed around it;
     * for the unanchored one at the bottom. [onGotIt]: "Got it". [onAnchorTouched]: (anchored tip) a touch on the
     * anchor; [onTouchedOutside]: (anchored tip) a touch anywhere else. Both touches go on to the app. False when it
     * can't (no resumed activity with a window).
     */
    fun show(
        tip: TourTip,
        message: String,
        secondLine: String?,
        spotlight: TourSpotlight?,
        onGotIt: () -> Unit,
        onAnchorTouched: () -> Unit,
        onTouchedOutside: () -> Unit,
    ): Boolean

    /** Moves the anchored tip's spotlight (and its tip) to the anchor's bounds now. */
    fun retarget(spotlight: TourSpotlight)
    fun hide()

    /** A fresh config's Branding: the tip on show takes its colors now. */
    fun restyle() {}
}

/** A scheduled check, cancellable. */
internal fun interface TourCancellable {
    fun cancel()
}

/** The tour's view of the rest of the SDK and the app. The live one is [LiveTourEnvironment]; tests give a fake. */
internal interface TourEnvironment {
    /** pintiv is configured and enabled (and the remote off switch isn't on). */
    fun allowed(): Boolean

    /**
     * pintiv's own UI is up or about to be: feedback mode, the chooser, the waiting pin, My feedback, the screenshot
     * feedback prompt.
     */
    fun pintivUiShowing(): Boolean

    /** The project and host now (`key|baseUrl`), which a kept config must match. */
    fun currentScope(): String?

    /** What the config in memory says (memory only, no network). */
    fun readConfig(): TourConfigReading

    /** The keyboard shows over the resumed activity. */
    fun keyboardShowing(): Boolean

    /** The app holds pintiv's own prompts (`Pintiv.holdsPrompts`): no tip shows on its own. */
    fun promptsHeld(): Boolean = false

    /** The app shows a dialog or a bottom sheet over the resumed activity (a window of its own with the focus). */
    fun appUiOver(): Boolean = false

    /** Whether the unanchored tip's fetch may run in this process (never in a unit-test process). */
    fun canFetchConfig(): Boolean

    /** Fetches the config (the open's own request, off the main thread); [done] runs on the main thread after it. */
    fun fetchConfig(done: () -> Unit)

    /** The words: the where-to-find tips (the unanchored one with the place) and the shake line. */
    fun text(id: TourText, arg: String? = null): String
}

/** The tour's words, from the library's strings. */
internal enum class TourText { WHERE_TO_FIND, WHERE_TO_FIND_TEXT, OR_SHAKE }

/**
 * The tour: counts visits, keeps the state, and decides when each tip shows. Main thread only. Every entry point is
 * guarded: a failure is dropped (logged in debug builds), never thrown into the app.
 */
internal object Tour {
    // Seams for the tests. The live ones are set by `start` (the settings file, windows, the clocks, the SDK).
    var store: TourStore? = null
    var presenterProvider: () -> TourPresenter? = { null }
    var environment: TourEnvironment? = null
    var elapsedNow: () -> Long = { System.nanoTime() / 1_000_000 }
    var wallNow: () -> Long = { System.currentTimeMillis() }
    var schedule: (Long, () -> Unit) -> TourCancellable = { _, _ -> TourCancellable { } }

    /** The tour's events go here (the `Pintiv` object's listeners). */
    var emitter: ((TourEvent) -> Unit)? = null

    /** Nil until the saved state is read (then the tips can show). */
    var state: TourState? = null
        private set
    private var started = false

    /** Started activities now (the app is in the foreground while one is). */
    private var startedActivities = 0

    /** The activities counted as started (identity hashes), so a stop whose start wasn't seen isn't counted. */
    private val startedIds = HashSet<Int>()
    private var backgroundedAt: Long? = null
    private var activeSince: Long? = null
    private var foreground = false

    /** This process started in the background (or before any activity): its first foreground is the launch's visit. */
    private var launchVisitPending = false
    private var anchor: TourAnchor? = null
    private val hasAnchor: Boolean get() = anchor?.isAlive == true

    /** The where-to-find checks since the app last came to the foreground. */
    private var checksThisActivation = 0
    const val MAX_CHECKS_PER_ACTIVATION: Int = 600
    private var check: TourCancellable? = null
    private var presenter: TourPresenter? = null

    /** The where-to-find tip on show (anchored or not), if any. */
    var showingTip: TourTip? = null
        private set

    /** Bumped on every reset, so a load or fetch that started before it is dropped. */
    private var generation = 0

    /** Calls that came before the state was read, applied once it is (bounded flags). */
    private var pendingShowAgain = false
    private var pendingVisits = 0

    // ---- Start and the app's visits ----

    /**
     * `configure`'s first call: reads the saved state (off the main thread) and counts this launch as a visit once
     * the app is in the foreground ([foregroundNow]: an activity is already started). Later calls do nothing.
     */
    fun start(foregroundNow: Boolean, activityId: Int? = null): Unit = guard("tour start") {
        if (started) return@guard
        started = true
        // An activity that started before (the lifecycle callbacks came first) counts too.
        val foregroundNow = foregroundNow || foreground
        if (foregroundNow) {
            foreground = true
            // The activity configure was called from (its start came before the callbacks): its stop counts.
            if (activityId != null) startedIds.add(activityId)
            startedActivities = startedIds.size
            activeSince = elapsedNow()
        }
        launchVisitPending = !foregroundNow
        val countsLaunch = foregroundNow
        loadState {
            if (countsLaunch) update(TourRules::addingVisit)
            evaluate()
            scheduleConfigFetchIfNeeded()
        }
    }

    private fun loadState(then: () -> Unit) {
        val generationAtStart = generation
        val s = store
        if (s == null) {
            if (state == null) state = TourState()
            then()
            return
        }
        s.load { loaded ->
            guard("tour load") {
                if (generation != generationAtStart) return@guard
                if (state == null) state = loaded
                then()
                repeat(pendingVisits) { update(TourRules::addingVisit) }
                if (pendingShowAgain) update(TourRules::showingAgain)
                val hadPending = pendingVisits > 0
                pendingVisits = 0
                pendingShowAgain = false
                if (hadPending) {
                    evaluate()
                    scheduleConfigFetchIfNeeded()
                }
            }
        }
    }

    private fun update(change: (TourState) -> TourState) {
        val current = state ?: return
        val changed = change(current)
        if (changed == current) return
        state = changed
        store?.save(changed)
    }

    /** An activity started ([id]: its identity): the first one brings the app to the foreground. */
    fun onActivityStarted(id: Int): Unit = guard("tour started") {
        // Bounded: an app has a handful of started activities at most.
        if (startedIds.size >= 64 || !startedIds.add(id)) return@guard
        startedActivities = startedIds.size
        if (startedActivities == 1) onForeground()
    }

    /**
     * An activity stopped; [changingConfig]: it's being recreated (a rotation), which isn't leaving the app. A stop
     * whose start wasn't counted (an activity started before `configure`) is ignored.
     */
    fun onActivityStopped(id: Int, changingConfig: Boolean): Unit = guard("tour stopped") {
        if (!startedIds.remove(id)) return@guard
        startedActivities = startedIds.size
        if (startedActivities == 0 && !changingConfig) onBackground()
    }

    /**
     * The tip hidden by a rotation: it comes back on the recreated activity in this activation, not counted shown
     * again. It stays seen on disk all along (as on iOS, a tip counts as seen once it has shown), so when it can't
     * come back (its anchor isn't on the new screen, or the app leaves first) it never shows on a later visit.
     */
    private var reshowAfterRecreate: TourTip? = null

    /**
     * An activity paused: a tip on show goes with it (it was seen). When the activity is only being recreated (a
     * rotation, [changingConfig]), the tip comes back on the new one; any other pause ends that.
     */
    fun onActivityPaused(changingConfig: Boolean = false): Unit = guard("tour paused") {
        val tip = showingTip
        hideWhereToFind()
        reshowAfterRecreate = if (changingConfig) tip ?: reshowAfterRecreate else null
    }

    /** `configure` switched to another key or host: a tip on show (the old project's words) goes, and the tour looks again. */
    fun onScopeChanged(): Unit = guard("tour scope") {
        hideWhereToFind()
        reshowAfterRecreate = null
        cancelCheck()
        checksThisActivation = 0
        evaluate()
    }

    /** An activity resumed: a due tip is looked for again. */
    fun onActivityResumed(): Unit = guard("tour resumed") {
        if (!foreground) return@guard
        evaluate()
    }

    private fun onForeground() {
        if (foreground) return
        foreground = true
        var isNew = TourRules.isNewVisit(backgroundedAt, elapsedNow())
        if (launchVisitPending) {
            launchVisitPending = false
            isNew = true
        }
        backgroundedAt = null
        activeSince = elapsedNow()
        checksThisActivation = 0
        if (!started) return
        if (isNew) {
            if (state != null) update(TourRules::addingVisit) else pendingVisits = minOf(2, pendingVisits + 1)
        }
        evaluate()
        scheduleConfigFetchIfNeeded()
    }

    private fun onBackground() {
        if (!foreground) return
        foreground = false
        backgroundedAt = elapsedNow()
        activeSince = null
        configFetchTimer?.cancel()
        configFetchTimer = null
        cancelCheck()
        // A tip on show goes with the app (it was seen), and one hidden by a rotation doesn't come back.
        hideWhereToFind()
        reshowAfterRecreate = null
    }

    /** The keyboard came up: a where-to-find tip on show goes. */
    fun onKeyboardShown(): Unit = guard("tour keyboard") { hideWhereToFind() }

    // ---- The config ----

    /** The kept config, when it was read for this project and host. */
    private val keptConfig: KeptTourConfig?
        get() {
            val kept = state?.config ?: return null
            return if (kept.scope == environment?.currentScope()) kept else null
        }

    /** The tour's settings now: the last read for this project and host (kept across launches), else the defaults. */
    val settings: TourSettings get() = keptConfig?.settings ?: TourSettings.DEFAULTS

    /** The project's config turned feedback off (the remote off switch): no tips at all. */
    private val isRemotelyOff: Boolean get() = keptConfig?.enabled == false

    /** Never while a wrapper's development build owns the shake (React Native's dev menu), where it doesn't open pintiv. */
    private val shakeOn: Boolean get() = if (keptConfig == null || WrapperShake.ownedByHost) false else state?.shakeOn ?: false

    /** Feedback is opening with a config (or a fetch ended): its `tour` (or off switch) and shake are kept. */
    fun rememberConfig(): Unit = guard("tour config") {
        val env = environment ?: return@guard
        val reading = env.readConfig()
        val scope = env.currentScope()
        update { s ->
            when (reading) {
                TourConfigReading.None -> s
                TourConfigReading.Off -> s.copy(config = KeptTourConfig(scope, enabled = false, fetchedAtMillis = wallNow()), shakeOn = false)
                is TourConfigReading.On -> s.copy(config = KeptTourConfig(scope, settings = reading.settings, fetchedAtMillis = wallNow()), shakeOn = reading.shakeOn)
            }
        }
    }

    /**
     * A fetched config changed what shows: its `tour` (or off switch) is kept when it changed ([tourChanged]), and the
     * tip on show takes its colors now; a tip the config no longer allows goes at the next check.
     */
    fun freshConfig(tourChanged: Boolean): Unit = guard("tour fresh config") {
        if (tourChanged && state != null) {
            val before = settings
            rememberConfig()
            // A tip on show that the config no longer allows (feedback off, the tip off, its words gone or changed)
            // goes now; the next check decides what shows.
            if (showingTip != null && TourRules.tipEndsWithConfig(showingTip, before, settings, isRemotelyOff)) hideWhereToFind()
            evaluate()
        }
        if (showingTip != null) presenter?.restyle()
    }

    // ---- The unanchored tip's config before the first open ----

    /** The fetch waits this long after the app comes to the foreground (launch has settled). */
    const val CONFIG_FETCH_DELAY_MILLIS: Long = 3_000

    /** One fetch per process at most. */
    var configFetchStarted: Boolean = false
        private set
    private var configFetchTimer: TourCancellable? = null

    /**
     * From the 2nd visit, with no anchor and no config kept for this project (or one a day old), the config is fetched
     * once, in the background, 3 s after the app comes to the foreground, so the 3rd visit's unanchored
     * where-to-find tip has the team's words. An app with an anchor never fetches.
     */
    private fun scheduleConfigFetchIfNeeded() {
        if (configFetchStarted || configFetchTimer != null || !started || !foreground || !wantsConfigFetch()) return
        configFetchTimer = schedule(CONFIG_FETCH_DELAY_MILLIS) {
            guard("tour fetch timer") {
                configFetchTimer = null
                startConfigFetchIfStillNeeded()
            }
        }
    }

    private fun wantsConfigFetch(): Boolean {
        val s = state ?: return false
        val env = environment ?: return false
        if (!env.allowed() || !env.canFetchConfig()) return false
        val kept = s.config?.takeIf { it.scope == env.currentScope() }
        return TourRules.needsConfigFetch(s, kept, hasAnchor, wallNow())
    }

    private fun startConfigFetchIfStillNeeded() {
        if (configFetchStarted || !foreground || !wantsConfigFetch()) return
        val env = environment ?: return
        configFetchStarted = true
        val generationAtStart = generation
        env.fetchConfig {
            guard("tour fetched") {
                if (generation != generationAtStart) return@guard
                rememberConfig()
                evaluate()
            }
        }
    }

    // ---- Public API ----

    /** `Pintiv.tour.anchor(view)` and `Modifier.pintivTourAnchor()`. Null clears it. */
    fun setAnchor(next: TourAnchor?): Unit = guard("tour anchor") {
        anchor = next
        checksThisActivation = 0
        if (showingTip == TourTip.WHERE_TO_FIND && next == null) hideWhereToFind()
        // The tip due may change (anchored ⇄ unanchored): the check starts again for it.
        if (showingTip == null) cancelCheck()
        evaluate()
    }

    /** An anchor went away: cleared when it is the current one. */
    fun clearAnchor(ifHolds: Any): Unit = guard("tour anchor") {
        if (anchor?.holds(ifHolds) == true) setAnchor(null)
    }

    /** The anchor now (tests and the debug API). */
    val currentAnchor: TourAnchor? get() = anchor

    /** `Pintiv.tour.show()`: the pin-mode tips show again the next time pin mode opens. */
    fun showAgain(): Unit = guard("tour show") {
        if (state != null) update(TourRules::showingAgain) else pendingShowAgain = true
    }

    /** `Pintiv.reset()`: the tour starts over (no visits, nothing seen, no config kept); this visit counts as the first. */
    fun reset(): Unit = guard("tour reset") {
        generation++
        pendingShowAgain = false
        pendingVisits = 0
        anchorTouchedAt = null
        configFetchTimer?.cancel()
        configFetchTimer = null
        hideWhereToFind()
        reshowAfterRecreate = null
        cancelCheck()
        store?.clear()
        if (!started) {
            state = null
            return@guard
        }
        val fresh = TourRules.addingVisit(TourState(seen = if (debugSeenOnReset) TourTip.entries.toSet() else emptySet()))
        state = fresh
        store?.save(fresh)
        evaluate()
    }

    // ---- The where-to-find tips ----

    /** A touch on the anchored tip's anchor counts as done when feedback opens within this long. */
    const val ANCHOR_TAP_WINDOW_MILLIS: Long = 1_000
    private var anchorTouchedAt: Long? = null

    /** Feedback is opening: a where-to-find tip on show goes (it was seen). */
    fun feedbackWillOpen(): Unit = guard("tour open") {
        val touched = anchorTouchedAt
        anchorTouchedAt = null
        if (touched != null) {
            val since = elapsedNow() - touched
            // The tip's anchor was touched just before: the tap on it opened feedback, so the tip is done.
            if (since in 0..ANCHOR_TAP_WINDOW_MILLIS) emit(TourEvent.Done(TourTip.WHERE_TO_FIND))
        }
        hideWhereToFind()
        reshowAfterRecreate = null
        cancelCheck()
    }

    /** The app turned pintiv off (`isEnabled` false): the tip on show goes now, and none is checked for meanwhile. */
    fun turnedOff(): Unit = guard("tour off") { hideWhereToFind() }

    /** Feedback closed: a due tip may show again later. */
    fun feedbackDidClose(): Unit = guard("tour close") {
        checksThisActivation = 0
        evaluate()
    }

    private fun anchorTouched(tip: TourTip) {
        if (showingTip != tip) return
        anchorTouchedAt = elapsedNow()
        hideWhereToFind()
    }

    private fun touchedOutside(tip: TourTip) {
        if (showingTip != tip) return
        anchorTouchedAt = null
        hideWhereToFind()
    }

    /** Starts the check for the where-to-find tip due now, if any. */
    fun evaluate(): Unit = guard("tour evaluate") {
        val s = state ?: return@guard
        val env = environment ?: return@guard
        if (!started || showingTip != null || !foreground || !env.allowed() || isRemotelyOff) return@guard
        val tip = dueTip(s)
        if (tip == null) {
            cancelCheck()
            return@guard
        }
        if (check != null) return@guard
        val delay = if (tip == TourTip.WHERE_TO_FIND_TEXT) {
            val since = activeSince ?: elapsedNow()
            (TourRules.TEXT_DELAY_MILLIS - (elapsedNow() - since)).coerceAtLeast(0)
        } else {
            1_000L
        }
        check = schedule(delay) {
            check = null
            tick()
        }
    }

    /**
     * The where-to-find tip due now: the one a rotation hid (seen, but due again in this activation while its rule
     * still picks it), else the rules' own.
     */
    private fun dueTip(s: TourState): TourTip? {
        val back = reshowAfterRecreate
        if (back != null && TourRules.whereToFindTip(s.copy(seen = s.seen - back), settings, hasAnchor) == back) return back
        return TourRules.whereToFindTip(s, settings, hasAnchor)
    }

    private fun cancelCheck() {
        check?.cancel()
        check = null
    }

    /** One check: shows the tip when its moment is right, else looks again in a second (bounded). */
    fun tick(): Unit = guard("tour tick") {
        val s = state ?: return@guard
        val env = environment ?: return@guard
        if (showingTip != null || !foreground || !env.allowed() || isRemotelyOff) return@guard
        val tip = dueTip(s) ?: return@guard
        // Held by the app: never polled (and no look counted); setting `holdsPrompts` back to false looks again.
        if (env.promptsHeld()) return@guard
        var wait = 1_000L
        var early = false
        if (tip == TourTip.WHERE_TO_FIND_TEXT) {
            val elapsed = elapsedNow() - (activeSince ?: elapsedNow())
            if (elapsed < TourRules.TEXT_DELAY_MILLIS) {
                wait = TourRules.TEXT_DELAY_MILLIS - elapsed
                early = true
            }
        }
        if (!early && !env.pintivUiShowing() && !env.keyboardShowing() && !env.appUiOver() && show(tip, env)) return@guard
        // Bounded: at most MAX_CHECKS_PER_ACTIVATION looks per foreground (10 minutes); the next foreground, anchor or
        // close of feedback starts again.
        checksThisActivation++
        if (check != null || checksThisActivation > MAX_CHECKS_PER_ACTIVATION) return@guard
        check = schedule(wait) {
            check = null
            tick()
        }
    }

    private fun show(tip: TourTip, env: TourEnvironment): Boolean {
        var spotlight: TourSpotlight? = null
        val message: String
        var second: String? = null
        when (tip) {
            TourTip.WHERE_TO_FIND -> {
                spotlight = anchor?.spotlightIfVisible() ?: return false
                message = env.text(TourText.WHERE_TO_FIND)
            }
            TourTip.WHERE_TO_FIND_TEXT -> {
                val place = settings.whereToFindText ?: return false
                message = env.text(TourText.WHERE_TO_FIND_TEXT, place)
                if (shakeOn) second = env.text(TourText.OR_SHAKE)
            }
            else -> return false
        }
        val p = presenterProvider() ?: return false
        val shown = p.show(
            tip, message, second, spotlight,
            onGotIt = { guard("tour got it") { gotIt(tip) } },
            onAnchorTouched = { guard("tour anchor touch") { anchorTouched(tip) } },
            onTouchedOutside = { guard("tour outside touch") { touchedOutside(tip) } },
        )
        if (!shown) return false
        presenter = p
        showingTip = tip
        if (reshowAfterRecreate == tip) {
            // Back after a rotation: still seen, and counted shown once.
            reshowAfterRecreate = null
        } else {
            markShown(tip)
        }
        follow()
        return true
    }

    /**
     * While a where-to-find tip shows, it's checked once a second: it goes when pintiv's UI opens or the keyboard
     * shows, and the anchored one follows its anchor (and goes when it leaves the screen).
     */
    private fun follow() {
        check = schedule(1_000) {
            check = null
            val tip = showingTip ?: return@schedule
            val env = environment
            if (env == null || env.pintivUiShowing() || env.keyboardShowing()) {
                hideWhereToFind()
                return@schedule
            }
            if (tip == TourTip.WHERE_TO_FIND) {
                val found = anchor?.spotlightIfVisible()
                if (found == null) {
                    hideWhereToFind()
                    return@schedule
                }
                presenter?.retarget(found)
            }
            follow()
        }
    }

    private fun gotIt(tip: TourTip) {
        if (showingTip != tip) return
        hideWhereToFind()
        emit(TourEvent.Done(tip))
    }

    private fun hideWhereToFind() {
        if (showingTip == null && presenter == null) return
        try {
            presenter?.hide()
        } catch (_: Throwable) {
        }
        presenter = null
        showingTip = null
        cancelCheck()
    }

    // ---- The pin-mode tips (pin mode and the waiting pin) ----

    /** Whether a pin-mode tip shows now. False until the saved state is read, and with pintiv off. */
    fun shouldShow(tip: TourTip): Boolean = try {
        val s = state
        val env = environment
        s != null && env != null && env.allowed() && !isRemotelyOff && TourRules.showsPinModeTip(tip, s, settings)
    } catch (_: Throwable) {
        false
    }

    /** A tip showed: seen from now on, and counted. */
    fun markShown(tip: TourTip): Unit = guard("tour shown") {
        update { it.copy(seen = it.seen + tip) }
        emit(TourEvent.Shown(tip))
    }

    /** A tip's button, or the step it asks for: counted. */
    fun done(tip: TourTip): Unit = guard("tour done") { emit(TourEvent.Done(tip)) }

    /** "Skip tips": the pin-mode tips are over. */
    fun skip(from: TourTip): Unit = guard("tour skip") {
        update { it.copy(skipped = true) }
        emit(TourEvent.Skipped(from))
    }

    private fun emit(event: TourEvent) {
        try {
            emitter?.invoke(event)
        } catch (t: Throwable) {
            // The app's own listener threw (inside `PintivFailSafe.host`): that is the app's, and goes on to it.
            if (dev.pintiv.feedback.core.PintivFailSafe.isHost(t)) throw t
        }
    }

    // ---- Tests and the debug API ----

    /** Back to a fresh tour (tests): nothing started, no state, no seams. */
    fun resetForTests() {
        try {
            presenter?.hide()
        } catch (_: Throwable) {
        }
        presenter = null
        showingTip = null
        check?.cancel()
        check = null
        configFetchTimer?.cancel()
        configFetchTimer = null
        started = false
        state = null
        generation++
        pendingShowAgain = false
        pendingVisits = 0
        launchVisitPending = false
        checksThisActivation = 0
        anchorTouchedAt = null
        configFetchStarted = false
        startedActivities = 0
        startedIds.clear()
        reshowAfterRecreate = null
        backgroundedAt = null
        activeSince = null
        foreground = false
        anchor = null
        store = null
        presenterProvider = { null }
        environment = null
        elapsedNow = { System.nanoTime() / 1_000_000 }
        wallNow = { System.currentTimeMillis() }
        schedule = { _, _ -> TourCancellable { } }
        emitter = null
    }

    /**
     * Debug API: replaces the state (saved), for the samples' device tests; [allowFetchAgain] lets the unanchored tip's
     * fetch run again.
     */
    fun replaceStateForDebug(next: TourState, allowFetchAgain: Boolean): Unit = guard("tour debug") {
        generation++
        hideWhereToFind()
        cancelCheck()
        configFetchTimer?.cancel()
        configFetchTimer = null
        if (allowFetchAgain) configFetchStarted = false
        pendingVisits = 0
        pendingShowAgain = false
        state = next
        store?.save(next)
    }

    /** Debug API: a return to the foreground after the visit gap, as the app's lifecycle would count it. */
    fun simulateNewVisitForDebug(): Unit = guard("tour debug") {
        if (!started) return@guard
        hideWhereToFind()
        cancelCheck()
        update(TourRules::addingVisit)
        activeSince = elapsedNow()
        checksThisActivation = 0
        foreground = true
        evaluate()
        scheduleConfigFetchIfNeeded()
    }

    /** Debug API (the samples' older device suites): `reset()` starts the tour over with every tip seen. */
    @Volatile
    var debugSeenOnReset: Boolean = false

    /** Debug API and tests: whether a scheduled check or fetch is waiting. */
    val isCheckScheduled: Boolean get() = check != null
    val isConfigFetchScheduled: Boolean get() = configFetchTimer != null

    private inline fun guard(what: String, block: () -> Unit) {
        safely(what, block)
    }
}
