@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.os.SystemClock
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.net.PintivNetwork

/** Where the feedback flow was, for `step` on `cancelled`, `feedbackDiscardAsked` and `feedbackDiscarded`. */
internal enum class UsageStep(val wire: String) {
    /** The frozen screen, before a pin (or while the screenshot is taken). */
    PIN("pin"),

    /** A pin placed (its comment sheet, lowered or full), text only, review or sign-in for updates. */
    COMMENT("comment"),

    /** The drawing tools are open. */
    DRAW("draw"),

    /** A send is under way. */
    SENDING("sending"),
}

/** What the open feedback is at. [screens]: the screens it covers (1 with a screenshot, 0 text only), null while capturing. */
internal class UsageFlowState(val step: UsageStep, val screens: Int?)

/**
 * Anonymous counts of the feedback flow, sent to pintiv: every `PintivEvent` the app gets is also queued, with only the
 * properties the API's `SdkAnalyticsEvent` lists for it, plus `msSinceOpen`, `entry` and `screenCountBucket` while
 * feedback is open and `step` on a cancel or discard. Never text, screen names, user IDs, the identity token or the
 * context. The network module's uploader batches and sends them, off the main thread.
 *
 * Off with `configure(..., usageAnalytics = false)` and while `isEnabled` is false: nothing is queued, and what waits
 * is dropped. `reset()` and another key or host drop what waits, and the events their own teardown sets off aren't
 * queued. Main thread, except where a member says otherwise.
 */
internal object UsageAnalytics {
    /** What the uploader is told: the network module in the app, a recorder in tests. */
    interface Sink {
        /** Queues [name] with the properties the spec allows of [candidates]; false when it can't be sent. */
        fun record(name: String, candidates: Map<String, Any?>, wallMillis: Long): Boolean
        fun setHolding(hold: Boolean)
        fun flushSoon()
        fun flushNow()
        fun setEnabled(on: Boolean)
        fun reset()
    }

    private object NetworkSink : Sink {
        override fun record(name: String, candidates: Map<String, Any?>, wallMillis: Long): Boolean =
            PintivNetwork.recordUsage(name, candidates, wallMillis)

        override fun setHolding(hold: Boolean) = PintivNetwork.setUsageHolding(hold)
        override fun flushSoon() = PintivNetwork.flushUsage(background = false)
        override fun flushNow() = PintivNetwork.flushUsage(background = true)
        override fun setEnabled(on: Boolean) = PintivNetwork.setUsageEnabled(on)
        override fun reset() = PintivNetwork.resetUsage()
    }

    @Volatile
    var sink: Sink = NetworkSink

    /** `configure`'s `usageAnalytics` and `isEnabled`, both on: events are queued. Any thread. */
    @Volatile
    var allowed: Boolean = true
        private set

    /** Monotonic milliseconds (tests move it by hand). */
    var now: () -> Long = { SystemClock.elapsedRealtime() }

    /** The device's time, for `sentAt`. */
    var wallNow: () -> Long = { System.currentTimeMillis() }

    /** The open flow (`FeedbackFlow.session`), when there is one. */
    var currentSession: () -> Any? = { FeedbackFlow.session }

    /** Whether the network event being delivered now is stale (a retired core's, or a send's from before a reset). */
    var staleEvent: () -> Boolean = { PintivNetwork.isDeliveringStaleEvent }

    /** The open flow's step and screens. */
    var flowState: () -> UsageFlowState? = { FeedbackFlow.session?.let { state(it) } }

    private class Flow(val session: Any?, val entry: String, val openedAt: Long)

    /** The open feedback: its session, entry and when `opened` fired. Null when closed. */
    private var flow: Flow? = null

    /** Whether anything asked feedback to open in this process: until then, timed sends wait (nothing at launch). */
    @Volatile
    var askedToOpen: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) safely("usage") { sink.setHolding(flow != null) }
        }

    /**
     * How the next `opened` came (a shake, the screenshot feedback prompt), and when that was asked: kept through the
     * chooser or the pick-screen pin a shake opened, until feedback opens, they end without it, or the app's own call
     * opens.
     */
    private var entryHint: Pair<String, Long>? = null

    /** While a `reset()` tears down (since then, in [now]'s time): nothing is queued. */
    @Volatile
    private var resettingSince: Long? = null

    /** While another key or host takes over (since then; set on configure's thread): nothing is queued. */
    @Volatile
    private var switchingSince: Long? = null
    private var tearingDown = 0

    /** Until then, the events `reset()` sets off about the user before it aren't queued. */
    private var resetTailUntil = Long.MIN_VALUE

    /** How long after `reset()` its own late events are dropped. */
    const val RESET_TAIL_MILLIS: Long = 5_000

    /** A `reset()` whose teardown never ran stops holding the events back after this. */
    private const val RESET_MAX_MILLIS: Long = 10_000

    /** The events the network module delivers (whose staleness it knows). */
    private val DELIVERED = setOf(
        PintivEvent.SUBMITTED, PintivEvent.SUBMIT_FAILED, PintivEvent.RETRIED,
        PintivEvent.SIGN_IN_STARTED, PintivEvent.SIGN_IN_COMPLETED, PintivEvent.SIGN_IN_FAILED,
        PintivEvent.REPORT_SAVED_OFFLINE, PintivEvent.SAVED_REPORT_SENT, PintivEvent.SAVED_REPORT_DISCARDED,
        PintivEvent.SAVED_REPORT_EXPIRED,
    )

    /** The filters `pinsFiltersApplied`'s `filters` may name, as the spec's yes-or-no properties of that event. */
    val FILTER_NAMES: List<String> = listOf("show", "appVersion", "when", "status", "type")

    /** An entry hint older than this is stale (a shake whose open never happened). */
    private const val HINT_MILLIS: Long = 10 * 60 * 1000

    // --- Events ---

    /** Queues [event] for pintiv (from the SDK's emit, before the app's listeners). Cheap: a few lookups and a short lock. */
    fun record(event: PintivEvent, properties: PintivEventProperties) {
        if (!allowed || tearingDown > 0) return
        // A network or outbox event of the user or project before (a send, a sign-in or a saved report's flush that
        // ended after a reset or a switch): not counted. Only these come from the network module's delivery; an event
        // the app's listener sets off meanwhile (an open) is never taken for one.
        if (event in DELIVERED && staleEvent()) return
        val t = now()
        resettingSince?.let { since -> if (t - since in 0 until RESET_MAX_MILLIS) return }
        switchingSince?.let { since -> if (t - since in 0 until RESET_MAX_MILLIS) return }
        if (isResetTail(event, properties) && t < resetTailUntil) return
        if (event == PintivEvent.OPENED) {
            val hint = entryHint?.takeIf { (_, at) -> t - at in 0..HINT_MILLIS }?.first
            entryHint = null
            flow = Flow(currentSession(), hint?.takeIf { properties.entry == "open" } ?: entry(properties.entry), t)
        }
        val f = flow
        val state = if (f != null) flowState() else null
        // While feedback is open its events wait for the close (one flow, one batch); before anything asked feedback
        // to open, they wait too (no network at launch), unless the app goes to the background.
        sink.setHolding(f != null || !askedToOpen)
        sink.record(event.eventName, candidates(event, properties, f?.entry, f?.openedAt, state, t), wallNow())
        // The chooser or the pick-screen pin ended without feedback opening: a shake's hint is spent.
        if (event == PintivEvent.CHOOSER_DISMISSED || event == PintivEvent.CHOOSER_LINK_OPENED ||
            event == PintivEvent.PICK_SCREEN_CANCELLED
        ) {
            entryHint = null
        }
    }

    /** Feedback closed (FeedbackFlow.close): the flow of [session] ends, and what waits is sent now. */
    fun flowClosed(session: Any?) {
        if (flow != null && flow?.session === session) flow = null
        sink.setHolding(flow != null || !askedToOpen)
        sink.flushSoon()
    }

    /** The next `opened` came from a shake (`shake`) or the screenshot feedback prompt (`other`). Main thread. */
    fun hintEntry(entry: String) {
        entryHint = entry to now()
    }

    /** The app's own `open()`, `pointOut()` or `pinHere()`: a hint left by a shake doesn't apply to it. Main thread. */
    fun clearEntryHint() {
        entryHint = null
    }

    /**
     * `configure` with another key or host (any thread, before the network switches): nothing is queued until the old
     * one's flows are torn down on the main thread ([switchDone]), so none of its events go under the new key.
     */
    fun switchStarted() {
        switchingSince = try {
            now()
        } catch (_: Throwable) {
            null
        }
    }

    /** The switch's teardown ran (main thread). */
    fun switchDone() {
        switchingSince = null
    }

    /** The app went to the background: what waits is sent now. */
    fun appBackgrounded() {
        sink.flushNow()
    }

    /** `configure`'s `usageAnalytics` or `isEnabled` changed. Any thread. */
    fun settingsChanged(usageAnalytics: Boolean, enabled: Boolean) {
        allowed = usageAnalytics && enabled
        sink.setEnabled(allowed)
    }

    /**
     * `Pintiv.reset()` started (any thread): what waits goes before the install ID changes, and nothing is queued until
     * [resetDone] (the teardown's own events are about the user before it).
     */
    fun resetStarted() {
        resettingSince = try {
            now()
        } catch (_: Throwable) {
            null
        }
        sink.reset()
    }

    /** `Pintiv.reset()`'s teardown ran (main thread): the late events it set off (saved reports deleted at sign-out, a
     * sign-in cut short) are dropped for [RESET_TAIL_MILLIS]. */
    fun resetDone() {
        resettingSince = null
        flow = null
        entryHint = null
        resetTailUntil = now() + RESET_TAIL_MILLIS
    }

    /** Runs [block] (main thread: a key or host switch closing the old one's flows) with nothing queued. */
    inline fun dropping(block: () -> Unit) {
        beginTeardown()
        try {
            block()
        } finally {
            endTeardown()
        }
    }

    fun beginTeardown() {
        tearingDown++
    }

    fun endTeardown() {
        if (tearingDown > 0) tearingDown--
    }

    /** The events `reset()` sets off about the user before it, which arrive after its teardown. */
    fun isResetTail(event: PintivEvent, properties: PintivEventProperties): Boolean = when (event) {
        PintivEvent.SAVED_REPORT_EXPIRED -> properties.reason == "signOut"
        PintivEvent.SIGN_IN_FAILED -> true
        else -> false
    }

    /** For tests: no flow, no hint, nothing held back, the given sink and clocks. */
    fun resetForTests(sink: Sink, now: () -> Long, flowState: () -> UsageFlowState? = { null }, currentSession: () -> Any? = { null }) {
        this.sink = sink
        this.now = now
        this.wallNow = { 1_765_000_000_000 }
        this.flowState = flowState
        this.currentSession = currentSession
        flow = null
        entryHint = null
        resettingSince = null
        switchingSince = null
        staleEvent = { false }
        tearingDown = 0
        resetTailUntil = Long.MIN_VALUE
        allowed = true
        askedToOpen = true
    }

    // --- The event as sent ---

    /**
     * The spec's `entry` for the SDK's (`opened`'s): `open()`, `feedback()` without a name and the floating button are
     * `button`; a named button `placement`; anything else `other`. `placementNamed` is never a candidate: the counts
     * don't carry it.
     */
    fun entry(sdkEntry: String?): String = when (sdkEntry) {
        "open" -> "button"
        "point_out" -> "point_out"
        "pin_here" -> "pin_here"
        // A named Send feedback button: `placement`, never its name.
        "placement" -> "placement"
        else -> "other"
    }

    fun bucket(screens: Int): String = when {
        screens <= 0 -> "0"
        screens == 1 -> "1"
        screens <= 3 -> "2-3"
        screens <= 10 -> "4-10"
        else -> "11+"
    }

    /**
     * Every property [event] could carry ([UsageEventSpec] in the network module keeps only those its spec lists): its
     * own, and, while feedback is open, the flow's entry, time since `opened`, screens and step.
     */
    fun candidates(
        event: PintivEvent,
        p: PintivEventProperties,
        flowEntry: String?,
        openedAt: Long?,
        state: UsageFlowState?,
        now: Long,
    ): Map<String, Any?> {
        val c = HashMap<String, Any?>(32)
        c["count"] = p.count
        c["scope"] = p.scope
        c["sent"] = p.sent
        c["tool"] = p.tool
        c["side"] = p.side
        c["tip"] = p.tip
        c["waitSeconds"] = p.waitSeconds
        c["reason"] = p.reason
        c["haptics"] = p.haptics
        c["charsBucket"] = p.charsBucket
        c["screenshot"] = p.screenshot
        c["imagesCount"] = p.imagesCount
        c["drew"] = p.drew
        c["updates"] = p.updates
        c["source"] = p.source
        c["via"] = p.via
        c["emoji"] = p.emoji
        c["from"] = p.from
        c["sample"] = p.sample
        c["size"] = p.size
        // A reaction's target goes as the spec's `on` (as the iOS SDK sends it); `updatesToggled`'s own `on` (a
        // boolean) is the only other. No event carries both.
        c["on"] = p.target ?: p.on
        // `pinsFiltersApplied`: which filters differ, each as true or false (never a value).
        p.filters?.let { filters -> for (name in FILTER_NAMES) c[name] = name in filters }
        c["answer"] = p.answer
        c["axis"] = p.axis
        // `commentSheetClosed`'s `kept` and `pinModeOn`, `discardPromptAnswered`'s `answer`: for the usage counts only
        // (never the app's listeners).
        c.putAll(p.usageOnly)
        if (flowEntry != null && openedAt != null) {
            c["entry"] = flowEntry
            c["msSinceOpen"] = (now - openedAt).coerceAtLeast(0)
            state?.screens?.let { c["screenCountBucket"] = bucket(it) }
        } else if (p.entry != null) {
            c["entry"] = entry(p.entry)
        }
        if (event == PintivEvent.OPENED && flowEntry == null) c["entry"] = entry(p.entry)
        c["step"] = (state?.step ?: UsageStep.PIN).wire
        return c
    }

    /** [s]'s step and screens. */
    fun state(s: Session): UsageFlowState = state(
        sending = s.send?.isBusy == true,
        toolboxOpen = s.toolboxOpen,
        stage = s.stage,
        mode = s.mode,
        hasPin = s.pins?.hasPin == true,
        hasScreenshot = s.draft?.hasScreenshot == true,
    )

    /**
     * The step: `sending` while a send runs; `draw` while the drawing tools are open on the frozen screen (before a
     * pin); `pin` on the frozen screen before a pin (or while the screenshot is taken); else `comment` (a pin placed,
     * text only, review, sign-in). The screens: 1 with a screenshot, 0 text only, null while it's taken.
     */
    fun state(sending: Boolean, toolboxOpen: Boolean, stage: Stage, mode: OverlayMode?, hasPin: Boolean, hasScreenshot: Boolean): UsageFlowState {
        val step = when {
            sending -> UsageStep.SENDING
            toolboxOpen && stage == Stage.PLACING && !hasPin && mode == OverlayMode.SCREENSHOT -> UsageStep.DRAW
            mode == OverlayMode.TEXT_ONLY -> UsageStep.COMMENT
            stage == Stage.PLACING -> UsageStep.PIN
            else -> UsageStep.COMMENT
        }
        val screens = when {
            mode == OverlayMode.SCREENSHOT || hasScreenshot -> 1
            mode == OverlayMode.TEXT_ONLY -> 0
            else -> null
        }
        return UsageFlowState(step, screens)
    }
}
