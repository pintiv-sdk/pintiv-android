package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.PinPlacement

/**
 * Pin mode with pins on: the pins already left on this
 * screen, numbered, over the frozen screenshot; tapping one opens its thread under it; ‹ n of N › steps through them; the
 * filter button with its badge in the top strip opens the filters sheet. Controls slide clear of pins (pins win) and
 * fade while a finger is down. A `403 feature_off` quietly turns all of it off (pins-off pin mode). Main thread only;
 * every failure is caught and dropped.
 */
internal class PinsLayer(
    private val root: OverlayRootView,
    private val shot: ScreenshotView,
    /** The comment sheet's theme (light or dark): the thread card and the filters sheet. */
    private val sheetTheme: PintivTheme,
    /** The app's theme: the pins, the filter button and the stepper over the frozen screen. */
    private val screenTheme: PintivTheme,
    private val setup: PinsSetup,
    private val screen: String,
    /** The app's version (read off the main thread when feedback opened), or null while unknown. */
    private val runningVersion: () -> String?,
    private val emit: (PintivEvent, PintivEventProperties) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * On a dialog or bottom sheet with no name of its own: the screen's key under it, where every sheet's pins went
     * before sheets had keys of their own. Its pins show on the sheet only where their view is found on it by its
     * identifier ([SheetPinRules]). Null: none.
     */
    private val sharedScreen: String? = null,
    /** The screen under the sheet on show (its own window's views), for [SheetPinRules]; read on the main thread. */
    private val anchorsUnderSheet: () -> dev.pintiv.feedback.core.AnchorSnapshot? = { null },
) {
    private val context: Context = root.context

    /** The IDs of the pins shown that came under [sharedScreen]. */
    private var sharedIds: Set<String> = emptySet()
    private var filters: PinFilters = PinFilters.initial(null)
    private var pins: List<PinItem> = emptyList()
    private var versionsSeen: List<String> = emptyList()
    private var markers: List<PinMarkerView> = emptyList()

    /** Where each pin goes now: on screen, or off screen as an edge marker. Same order as [pins]. */
    private var placements: List<PinPlacement> = emptyList()
    private var placedFor: Pair<Int, Int>? = null
    private val edgeAbove = EdgeMarkerView(context, screenTheme, above = true) { safely("pins edge above") { openEdge(above = true) } }
    private val edgeBelow = EdgeMarkerView(context, screenTheme, above = false) { safely("pins edge below") { openEdge(above = false) } }
    private var selected: Int = -1
    private var thread: PinThreadCard? = null

    /** The comment sent in this pin mode whose thread is open (its pin is the sent marker, not in [pins]), or null. */
    private var openSent: SentComment? = null

    /** The first few threads on screen, fetched when pin mode opens, so they open with their replies at once. */
    private val prefetch = ThreadPrefetch(clock)
    private var filtersSheet: PinFiltersSheet? = null

    /** `pinsShown` was counted (a rebuilt overlay's layer carries it over, so it's counted once a pin mode). */
    var shownCounted = false

    /** A thread, its menu or delete question, or the filters sheet is open: a fresh config waits for it to close. */
    val isBusy: Boolean get() = thread != null || filtersSheet != null || menu != null || deleteDialog != null
    private var request = 0
    private var active = true
    private var visible = true
    /**
     * Whether the markers show: with [visible] (placing), and also while someone writes a comment (others' pins stay in
     * sight then, taking no taps; the filter, the stepper and the edge markers wait).
     */
    private var markersShown = true

    /** This screen's pins aren't known yet: the first answer (or failure) hasn't come. Sample feedback waits for it. */
    var isLoading: Boolean = true
        private set

    /** The pins on this screen changed, or a fetch ended (the overlay rechecks Sample feedback). */
    var onContentChanged: (() -> Unit)? = null

    val filterButton = FilterButton(context, screenTheme) { safely("pins filters open") { openFilters() } }

    /** A thread or the filters are about to open: App Review's thread closes (one thread at a time). */
    var onThreadOpening: (() -> Unit)? = null

    /** App Review's thread opens: this one closes. */
    fun closeThreadForReview() = closeThread()

    private val ownTap: (Float, Float) -> Boolean = { _, _ -> onEmptyTap() }
    val stepper = StepperView(context, screenTheme, { safely("pins step back") { step(false) } }, { safely("pins step next") { step(true) } })

    init {
        root.stripFilter = filterButton
        root.addView(stepper, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        stepper.visibility = View.GONE
        for (e in listOf(edgeAbove, edgeBelow)) {
            e.visibility = View.GONE
            root.addView(e, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        }
        root.extraFadeViews = {
            listOfNotNull(root.stripFilter, stepper.takeIf { it.visibility == View.VISIBLE }) +
                listOf(edgeAbove, edgeBelow).filter { it.visibility == View.VISIBLE }
        }
        shot.tapInterceptor = ownTap
        filterButton.setCount(filters.badgeCount)
        // The session's choices (memory, restored from saved state after process death), then the pins. Posted, so
        // the app's version (read on the background thread at open) is usually known by then.
        FeedbackFlow.offMain(Runnable { FeedbackFlow.onMain(Runnable { start() }) })
    }

    private fun start() {
        if (!active) return
        run {
            // Only this project's and server's choices (never another key's or host's, after a restore).
            val kept = PinsSessionStore.currentFor(FeedbackFlow.scope)
            val running = runningVersion()
            filters = kept?.copy(runningVersion = running)?.keepingStatuses(setup.statuses.map { it.id }) ?: PinFilters.initial(running)
            filterButton.setCount(filters.badgeCount)
            val carried = adopted
            adopted = null
            if (carried != null && carried.filters == filters) {
                // A rebuild for a fresh config: the pins the old layer showed, drawn at once in the new colors, where
                // they were after the scrolls of this pin mode.
                isLoading = false
                versionsSeen = carried.versions
                shownFor = carried.filters
                shiftOf.putAll(carried.shifts)
                showPins(carried.pins)
                contentChanged()
            } else {
                load()
            }
        }
    }

    /** The old layer's pins, carried over by a rebuilt overlay: their filters, the pins, the versions seen and their shifts. */
    private class Carried(
        val filters: PinFilters,
        val pins: List<PinItem>,
        val versions: List<String>,
        val shifts: Map<String, Pair<Double, Double>>,
    )

    private var adopted: Carried? = null

    /** The filters the pins shown now answered (null before the first answer, or after a failed one only). */
    private var shownFor: PinFilters? = null

    /**
     * A rebuilt overlay (a fresh config) takes the old layer's pins, so they show at once in the new colors instead of
     * going until a new fetch answers (or for good, offline). Nothing carried when the old layer's pins don't answer its
     * filters now (none yet, a fetch for new filters still under way, or a failed one): this one fetches them. Before
     * [start] runs (it's posted).
     */
    fun adopt(old: PinsLayer) {
        if (old.isLoading || !old.active || old.shownFor != old.filters) return
        adopted = Carried(old.filters, old.pins, old.versionsSeen, HashMap(old.shiftOf))
    }

    /**
     * Whether the pins' markers take taps. Off while the comment's pin waits to drop again (after the comment sheet's ×): the
     * pins stay in sight, a tap on one goes through to the frozen screen and drops the comment's pin there.
     */
    fun setMarkersTouchable(on: Boolean) {
        if (markersTouchable == on) return
        markersTouchable = on
        markers.forEach { applyTouchable(it) }
    }

    private var markersTouchable = true

    private fun applyTouchable(m: View) {
        m.isClickable = markersTouchable
        m.importantForAccessibility = if (markersTouchable) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * The overlay's stage changed: the pins and their controls show while placing ([show]); with [markers] alone, the
     * markers stay in sight (while a comment is written) and the stepper waits. The filter button shows with [filter]:
     * while placing, and while a comment is written too (Filters opens over the waiting pin, which stays).
     */
    fun setVisible(show: Boolean, markers: Boolean = show, filter: Boolean = show) {
        if (!active) return
        visible = show
        markersShown = show || markers
        this.markers.forEach { it.visibility = if (markersShown) View.VISIBLE else View.GONE }
        filterButton.visibility = if (show || filter) View.VISIBLE else View.GONE
        stepper.visibility = if (show && pins.isNotEmpty() && filtersSheet == null) View.VISIBLE else View.GONE
        if (!show) closeThread()
        if (!show && !filter) closeFilters(apply = false)
        reposition()
    }

    /** Everything goes (pin mode closes, or `feature_off`). */
    fun release() {
        active = false
        // Closing or rebuilding the overlay never brings the comment's keyboard back.
        keyboardBeforeFilters = false
        request++
        prefetch.clear()
        countRunnable?.let { root.removeCallbacks(it) }
        closeThread()
        hideSnackbar()
        closeFilters(apply = false)
        markers.forEach { root.removeView(it) }
        markers = emptyList()
        root.removeView(stepper)
        root.removeView(edgeAbove)
        root.removeView(edgeBelow)
        root.stripFilter = null
        root.stripObstacles = emptyList()
        root.extraFadeViews = { listOfNotNull(root.stripFilter) }
        // App Review's layer may wrap it: only this layer's own goes (the wrapper then finds this one inactive).
        if (shot.tapInterceptor === ownTap) shot.tapInterceptor = null
    }

    // ---- Loading ----

    private fun load() {
        val id = ++request
        val asked = filters
        val req = PinsRequest.of(screen, asked, clock())
        // On an unnamed sheet, the screen's key too: both answers are shown together (a failed one of the screen's
        // key: none of its pins).
        val shared = sharedScreen
        var own: PinsAnswer<PinsPage>? = null
        var old: PinsAnswer<PinsPage>? = if (shared == null) PinsAnswer.Failed(PinsFailure.FAILED) else null
        val both = {
            val o = own
            val s = old
            if (o != null && s != null && active && id == request) onPins(o, asked, ((s as? PinsAnswer.Ok)?.value?.pins).orEmpty())
        }
        try {
            setup.client.pins(req) { answer -> safely("pins answer shown") { if (active && id == request) { own = answer; both() } } }
        } catch (t: Throwable) {
            UiLog.d("pins failed: ${t.javaClass.simpleName}")
        }
        if (shared != null) {
            try {
                setup.client.pins(PinsRequest.of(shared, asked, clock())) { answer ->
                    safely("shared pins answer shown") { if (active && id == request) { old = answer; both() } }
                }
            } catch (t: Throwable) {
                UiLog.d("shared pins failed: ${t.javaClass.simpleName}")
                old = PinsAnswer.Failed(PinsFailure.FAILED)
                both()
            }
        }
    }

    private fun onPins(answer: PinsAnswer<PinsPage>, asked: PinFilters, shared: List<PinItem> = emptyList()) {
        isLoading = false
        when (answer) {
            is PinsAnswer.Ok -> {
                shownFor = asked
                versionsSeen = answer.value.versions
                val (all, ids) = SheetPinRules.merge(answer.value.pins, shared, MAX_PINS)
                sharedIds = ids
                showPins(all)
            }
            is PinsAnswer.Failed -> if (answer.failure == PinsFailure.FEATURE_OFF) featureOff() else UiLog.d("pins: ${answer.failure}")
        }
        if (active) contentChanged()
    }

    private fun contentChanged() {
        safely("pins content") { onContentChanged?.invoke() }
    }

    private fun featureOff() {
        PinsEnvironment.recordFeatureOff(setup.level)
        release()
        root.onPinsOff()
    }

    private fun showPins(list: List<PinItem>, keepThread: Boolean = false) {
        // An answer that only adds or takes away another pin (Undo, an archive or delete answered later) keeps the
        // thread that's open now, and its menu or dialog.
        val openId = pins.getOrNull(selected)?.id
        // A sent pin's thread isn't one of these pins: a new list never closes it.
        val keep = (openSent != null && thread != null) ||
            (keepThread && thread != null && openId != null && list.take(MAX_PINS).any { it.id == openId })
        if (!keep) closeThread()
        markers.forEach { root.removeView(it) }
        pins = onlyHere(list.take(MAX_PINS)).sortedBy { it.number }
        markers = pins.mapIndexed { i, p ->
            PinMarkerView(context, screenTheme, p, setup.statuses).also { m ->
                m.setOnClickListener { safely("pin marker tap") { openThread(i) } }
                m.onOpenAction = { safely("pin marker open action") { openThread(i) } }
                applyTouchable(m)
                m.halo = p.id == haloId
                m.visibility = if (markersShown) View.VISIBLE else View.GONE
                // Under the strip and the stepper, over the screenshot.
                root.addView(m, root.indexOfChild(shot) + 1 + i, FrameLayout.LayoutParams(m.targetPx, m.targetPx, Gravity.TOP or Gravity.LEFT))
            }
        }
        selected = if (keep) pins.indexOfFirst { it.id == openId } else -1
        stepper.visibility = if (visible && pins.isNotEmpty()) View.VISIBLE else View.GONE
        // Pins that followed their content in an earlier scroll keep where it took them (others' are gone).
        shiftOf.keys.retainAll(pins.map { it.id }.toSet())
        resolvePlacements()
        showStepper()
        reposition()
        if (!shownCounted) {
            shownCounted = true
            emit(PintivEvent.PINS_SHOWN, PintivEventProperties(count = pins.size))
            // Pin mode opened on these pins: the first few on screen have their threads fetched ahead.
            fetchAhead()
        }
        if (!isLoading) contentChanged()
    }

    /**
     * On a dialog or bottom sheet (the frozen screen's view tree is the sheet's), only the pins that belong on it
     * ([SheetPinRules]): the others are never drawn, behind an edge marker or counted. Elsewhere, all of them.
     */
    private fun onlyHere(list: List<PinItem>): List<PinItem> {
        val snapshot = root.anchorSnapshot()
        if (snapshot == null || !snapshot.isSheet || list.isEmpty()) return list
        return try {
            val lookup = snapshot.lookup()
            val shared = sharedIds
            val under = if (list.any { it.id in shared }) anchorsUnderSheet()?.lookup() else null
            list.filter { SheetPinRules.isHere(it, it.id in shared, lookup, snapshot::isIdentified, under) }
        } catch (t: Throwable) {
            UiLog.d("sheet pins failed: ${t.javaClass.simpleName}")
            list
        }
    }

    /** The pin shown with a halo (feedback just upvoted instead of a comment), or null. */
    private var haloId: String? = null

    /** Shows a halo on the pin of feedback [id] (when it's on this screen); null takes it away. */
    fun highlightPin(id: String?) {
        haloId = id
        for (m in markers) m.halo = id != null && m.pin.id == id
    }

    /** Feedback [id]'s upvotes changed from elsewhere (Upvote instead, or its Undo): its thread opens with them. */
    fun noteUpvotes(id: String, upvotes: Int, upvoted: Boolean) {
        if (pins.none { it.id == id }) return
        pins = pins.map { if (it.id == id) it.copy(upvotes = upvotes.coerceAtLeast(0), upvoted = upvoted) else it }
    }

    /** Fetches the threads of the first [InstantPins.PREFETCH_COUNT] pins on screen (quietly; a failure keeps nothing). */
    private fun fetchAhead() {
        val ids = InstantPins.prefetchIds(pins) { i -> placements.getOrNull(i).let { it == null || it is PinPlacement.OnScreen } }
        for (id in prefetch.begin(ids)) {
            try {
                setup.client.thread(id) { answer -> safely("thread ahead") { if (active) prefetch.arrived(id, answer) } }
            } catch (t: Throwable) {
                UiLog.d("thread ahead failed: ${t.javaClass.simpleName}")
                prefetch.arrived(id, PinsAnswer.Failed(PinsFailure.FAILED))
            }
        }
    }

    /** The pins and the controls follow the screenshot (zoom, pan, the sheet's shift, a size change). */
    fun reposition() {
        if (!active) return
        // Filters follows the window's insets (a rotation, the navigation bar), never the keyboard's.
        filtersSheet?.setInsets(FilterSheetInsets.of(root.safeInsets, root.stableBottomInset()))
        // App Review's tip steps aside while this layer's thread or filters are open (before the stepper reads its top).
        root.reviewLayer?.updateAsk()
        // A size change (rotation, a resize) places the pins again from the view tree.
        val size = root.width to root.height
        if (placedFor != null && placedFor != size && pins.isNotEmpty()) resolvePlacements()
        val obstacles = ArrayList<Box>(markers.size)
        // App Review's team pins: the strip, the stepper and the edge markers keep clear of them too.
        root.reviewLayer?.let { obstacles.addAll(it.obstacles) }
        for ((i, m) in markers.withIndex()) {
            val at = pointOf(i)
            if (at == null) {
                m.visibility = View.GONE
                continue
            }
            m.visibility = if (markersShown) View.VISIBLE else View.GONE
            m.translationX = at.first - m.targetPx / 2f
            m.translationY = at.second - m.targetPx / 2f
            m.isSelectedPin = i == selected
            if (markersShown) obstacles.add(m.visualBox(at.first, at.second))
        }
        root.stripObstacles = obstacles
        placeStepper(obstacles)
        placeEdges(obstacles)
        thread?.let { placeThread(it) }
        // "Your comment is kept" follows the stepper and the marker below (also once they hide).
        root.stepperPlaced()
    }

    /** The top (in the overlay) of the lowest of the stepper and the "below" marker showing at the bottom, or null. */
    fun bottomControlsTop(): Float? {
        val tops = ArrayList<Float>(2)
        if (stepper.visibility == View.VISIBLE && stepper.measuredHeight > 0) tops.add(stepper.translationY)
        if (edgeBelow.visibility == View.VISIBLE && edgeBelow.measuredHeight > 0) tops.add(edgeBelow.translationY)
        return tops.minOrNull()
    }

    /**
     * Places the pins again (in order): the anchor's target on screen at its frame plus the offset; the target
     * off screen, as an edge marker; by the scroll offset; else the screenshot's x and y. Against the view tree as the
     * frozen screen shows it (taken with the capture); a pin without an anchor goes by its x and y.
     */
    private fun resolvePlacements() {
        val list = pins
        placedFor = root.width to root.height
        val lookup = if (list.none { it.anchor != null }) null else root.anchorSnapshot()?.lookup()
        placements = list.map { place(it, lookup) }
        counted()
    }

    /**
     * Pin [p]'s place by its anchor (when the view tree has it), else by its x and y, moved by as much as the content
     * under it moved in the scrolls of this pin mode: off the top or the bottom, an edge marker.
     */
    private fun place(p: PinItem, lookup: dev.pintiv.feedback.core.AnchorLookup?): PinPlacement {
        val sh = shiftOf[p.id]
        val x = p.x + (sh?.first ?: 0.0)
        val y = p.y + (sh?.second ?: 0.0)
        val placed = dev.pintiv.feedback.core.AnchorPlacement.place(x, y, p.anchor, lookup)
        return if (placed is PinPlacement.OnScreen && placed.step == 4) followed(x, y) else placed
    }

    /** A pin placed by its x and y ([x], [y], 0 to 1, maybe past the screen's edges). */
    private fun followed(x: Double, y: Double): PinPlacement = when {
        !x.isFinite() || !y.isFinite() -> PinPlacement.OnScreen(0.5, 0.5, 4)
        y < 0.0 -> PinPlacement.Above(4)
        y > 1.0 -> PinPlacement.Below(4)
        else -> PinPlacement.OnScreen(x, y, 4)
    }

    /** The edge markers' counts and the pins' screen order, for the placements now. */
    private fun counted() {
        lastAbove = placements.count { it is PinPlacement.Above }
        lastBelow = placements.count { it is PinPlacement.Below }
        slots = pins.mapIndexed { i, p ->
            when (val pl = placements.getOrNull(i)) {
                is PinPlacement.Above -> PinScrollRules.Slot(p.number, -1, y = offScreenKey(p))
                is PinPlacement.Below -> PinScrollRules.Slot(p.number, 1, y = offScreenKey(p))
                is PinPlacement.OnScreen -> PinScrollRules.Slot(p.number, 0, pl.x, pl.y)
                null -> PinScrollRules.Slot(p.number, 0, p.x, p.y)
            }
        }
        order = PinScrollRules.screenOrder(slots)
        showStepper()
    }

    /**
     * Where an off-screen pin is, for the order: its list row's position when its anchor names one (`row[12]`), else its
     * y (with how far its content scrolled).
     */
    private fun offScreenKey(p: PinItem): Double {
        val target = p.anchor?.target
        if (target != null) {
            val m = ROW_INDEX.find(target)
            m?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it.toDouble() }
        }
        return p.y + (shiftOf[p.id]?.second ?: 0.0)
    }

    /** The pins in screen order (top to bottom; indexes of [pins]), and each one's place for it. */
    private var order: IntArray = IntArray(0)
    private var slots: List<PinScrollRules.Slot> = emptyList()

    /**
     * The stepper's "n of N": the open pin's place in screen order; at rest, the topmost pin on screen's ("1 of 5"),
     * and "–" only when no pin is on screen.
     */
    private fun showStepper() {
        stepper.set(stepperPlace(), pins.size)
    }

    /** The place in screen order the stepper shows and steps from (see [showStepper]), or -1. */
    private fun stepperPlace(): Int =
        if (selected >= 0) order.indexOf(selected) else PinScrollRules.restPlace(order, slots)

    /** Debug API and tests: the pins' numbers in screen order (the stepper's order). */
    val screenOrderNumbers: List<Int> get() = order.toList().mapNotNull { pins.getOrNull(it)?.number }

    // ---- The app scrolling under pin mode ----

    /** How far each pin placed by its x and y has moved with its content in this pin mode's scrolls (0 to 1). */
    private val shiftOf = HashMap<String, Pair<Double, Double>>()

    /** The pins followed by the view under them while the app scrolls (placed by x and y): where each started. */
    private var tracks: Array<Track?> = emptyArray()
    private var liveW = 0
    private var liveH = 0

    private class Track(val x: Double, val y: Double, val view: ViewPoint) {
        /** It was followed at least once (its view or scroll containers said where it is). */
        var moved = false
    }

    /** The app began to scroll: each pin on screen placed by its x and y is followed by the view under it. */
    fun beginLive(decor: View?, appOffsetX: Float, appOffsetY: Float) {
        if (!active) return
        // The stepper's own scroll keeps its "n of N" (its thread closed already).
        if (thread != null) closeThread()
        if (filtersSheet != null) closeFilters(apply = false)
        // Once per frozen screen (pintiv's own scroll starts again for each of its strokes).
        if (live) return
        live = true
        shiftBefore = HashMap(shiftOf)
        liveW = decor?.width ?: 0
        liveH = decor?.height ?: 0
        val w = liveW.toDouble()
        val h = liveH.toDouble()
        tracks = Array(pins.size) { i ->
            val p = pins[i]
            val pl = placements.getOrNull(i)
            val at = pointOf(i)
            when {
                decor == null || w <= 0 || h <= 0 -> null
                // On screen by its x and y: the view under it.
                pl is PinPlacement.OnScreen && pl.step == 4 && at != null ->
                    ViewPoint.at(decor, at.first - appOffsetX, at.second - appOffsetY)?.let { Track(pl.x, pl.y, it) }
                // Off screen by its x and y: the scrolling views at the middle of the screen bring it back.
                (pl is PinPlacement.Above && pl.step == 4) || (pl is PinPlacement.Below && pl.step == 4) -> {
                    val sh = shiftOf[p.id]
                    ViewPoint.scrollersAt(decor, decor.width / 2f, decor.height / 2f)
                        ?.let { Track(p.x + (sh?.first ?: 0.0), p.y + (sh?.second ?: 0.0), it) }
                }
                else -> null
            }
        }
    }

    /**
     * Pin [i]'s place by its anchor in the live view tree. The tree is walked once per frame; when a walk takes longer
     * than [LIVE_WALK_MICROS], the anchored pins keep their places for a frame or more in between.
     */
    private fun placeLive(i: Int, p: PinItem, lookup: dev.pintiv.feedback.core.AnchorLookup?): PinPlacement =
        if (p.anchor != null && lookup == null) placements.getOrNull(i) ?: place(p, null) else place(p, lookup)

    /** Frames left before the next walk of the live view tree, when walks are slow. */
    private var anchoredLive: Int? = null

    /** The app's frames followed in this scroll (a catch-up runs only when none came after a skipped walk). */
    private var liveFrames = 0L
    private var catchUp: Runnable? = null

    /** After a frame that skipped its walk: a moment later, with no frame since, a walk places the pins where they are. */
    private fun scheduleCatchUp(activity: android.app.Activity?, decor: View?) {
        catchUp?.let { root.removeCallbacks(it) }
        val seen = liveFrames + 1
        val activityRef = java.lang.ref.WeakReference(activity)
        val decorRef = java.lang.ref.WeakReference(decor)
        val r = Runnable {
            safely("pins catch up") {
                if (!active || !live || liveFrames != seen) return@safely
                anchoredLive = 0
                liveFrame(activityRef.get(), decorRef.get())
            }
        }
        catchUp = r
        root.postDelayed(r, CATCH_UP_MILLIS)
    }

    /** The app has been live since the last frozen screen. */
    private var live = false

    /** The pins' shifts before this scroll: put back when the screen can't be frozen again. */
    private var shiftBefore: Map<String, Pair<Double, Double>> = emptyMap()

    /**
     * A frame of the app while it scrolls: every pin is placed again from the live view tree (its anchor), or by the
     * view under it; the edge markers count again. Returns a signature of the placements (it changes as they move).
     */
    fun liveFrame(activity: android.app.Activity?, decor: View?): Long {
        if (!active || pins.isEmpty()) return 0
        val wait = anchoredLive ?: 0
        val lookup = if (activity != null && pins.any { it.anchor != null } && wait <= 0) {
            // The sheet's windows are looked up only when pin mode is on a sheet (not on every frame of a screen's).
            val onSheet = root.anchorSnapshot()?.isSheet == true
            val l = dev.pintiv.feedback.core.AnchorCapture.snapshot(activity, sheets = onSheet)?.lookup()
            // A slow walk (a very large view tree) runs every few frames instead of every one.
            anchoredLive = (dev.pintiv.feedback.core.AnchorCapture.lastSnapshotMicros / LIVE_WALK_MICROS).toInt().coerceIn(0, 3)
            l
        } else {
            anchoredLive = wait - 1
            // If the app draws no frame after this one (the finger stopped), the anchored pins catch up anyway.
            scheduleCatchUp(activity, decor)
            null
        }
        liveFrames++
        liveW = decor?.width ?: liveW
        liveH = decor?.height ?: liveH
        val w = liveW.toDouble()
        val h = liveH.toDouble()
        placements = pins.mapIndexed { i, p ->
            val t = tracks.getOrNull(i)
            when {
                t == null || w <= 0 || h <= 0 -> placeLive(i, p, lookup)
                t.view.update() -> {
                    t.moved = true
                    followed(t.x + t.view.dx / w, t.y + t.view.dy / h)
                }
                // Nothing left to follow it by: where it was.
                else -> placements.getOrNull(i) ?: place(p, lookup)
            }
        }
        counted()
        reposition()
        // The pin the stepper scrolls to came on screen: its scroll ends after this stroke (it's centered next).
        val goal = goingTo
        if (goal != null) {
            val i = pins.indexOfFirst { it.id == goal }
            val at = if (i >= 0) pointOf(i) else null
            val (top, bottom) = root.scrollBand()
            if (at != null && at.second in top..bottom) root.stopOwnScroll()
        }
        var sig = 17L
        for (pl in placements) {
            sig = sig * 31 + when (pl) {
                is PinPlacement.OnScreen -> (pl.x * 10_000).toLong() * 7 + (pl.y * 10_000).toLong()
                is PinPlacement.Above -> 1
                is PinPlacement.Below -> 2
            }
        }
        return sig
    }

    /** The screen froze again: the pins followed keep where they went, and all are placed for the new screenshot. */
    fun endLive(ok: Boolean = true) {
        if (!active) return
        live = false
        if (!ok) {
            // The last screenshot shows again: the pins go back where they were on it.
            shiftOf.clear()
            shiftOf.putAll(shiftBefore)
        } else {
            val w = liveW.toDouble()
            val h = liveH.toDouble()
            for ((i, t) in tracks.withIndex()) {
                val p = pins.getOrNull(i) ?: continue
                if (t == null || !t.moved || w <= 0 || h <= 0) continue
                // From its own x and y to where it is now.
                shiftOf[p.id] = (t.x + t.view.dx / w - p.x) to (t.y + t.view.dy / h - p.y)
            }
        }
        tracks = emptyArray()
        anchoredLive = null
        catchUp?.let { root.removeCallbacks(it) }
        catchUp = null
        resolvePlacements()
        reposition()
    }

    /** Debug API and tests: the pins counted in each edge marker. */
    var lastAbove: Int = 0
        private set
    var lastBelow: Int = 0
        private set

    /** Pin [i]'s point in the view, or null when it's off screen (an edge marker) or the screenshot can't show it. */
    private fun pointOf(i: Int): Pair<Float, Float>? {
        val p = pins.getOrNull(i) ?: return null
        return when (val pl = placements.getOrNull(i)) {
            is PinPlacement.OnScreen -> shot.normalizedToView(pl.x, pl.y)
            is PinPlacement.Above, is PinPlacement.Below -> null
            null -> shot.normalizedToView(p.x, p.y)
        }
    }

    /** "↑ n above" under the strip and "↓ n below" above the stepper, inside the insets, sliding clear of pins. */
    private fun placeEdges(obstacles: List<Box>) {
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val safe = root.safeInsets
        val above = placements.count { it is PinPlacement.Above }
        val below = placements.count { it is PinPlacement.Below }
        edgeAbove.setCount(above)
        edgeBelow.setCount(below)
        edgeAbove.visibility = if (visible && above > 0 && filtersSheet == null) View.VISIBLE else View.GONE
        edgeBelow.visibility = if (visible && below > 0 && filtersSheet == null) View.VISIBLE else View.GONE
        val bounds = { y: Float, eh: Int -> Box((safe.left + root.dp(8)).toFloat(), y, (w - safe.right - root.dp(8)).toFloat(), y + eh) }
        if (edgeAbove.visibility == View.VISIBLE) {
            edgeAbove.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val ew = edgeAbove.measuredWidth
            val eh = edgeAbove.measuredHeight
            // Under the strip (× and the filter button, clear of the cutout), never above the safe area.
            val top = maxOf(root.stripBottom() + root.dp(8), (safe.top + root.dp(8)).toFloat())
            val left = (w - ew) / 2f
            val placed = PinsWin.slide(Box(left, top, left + ew, top + eh), obstacles, bounds(top, eh), PinsWin.Axis.HORIZONTAL)
            edgeAbove.translationX = placed.left
            edgeAbove.translationY = placed.top
        }
        if (edgeBelow.visibility == View.VISIBLE) {
            edgeBelow.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val ew = edgeBelow.measuredWidth
            val eh = edgeBelow.measuredHeight
            // Above the stepper when it shows, else 16 dp above the safe area's bottom.
            val floor = minOf((h - safe.bottom - root.dp(8)).toFloat(), root.reviewLayer?.askTop?.let { it - root.dp(8) } ?: Float.MAX_VALUE)
            val stepperTop = if (stepper.visibility == View.VISIBLE && stepper.measuredHeight > 0) stepper.translationY else floor
            val top = stepperTop - root.dp(8) - eh
            val left = (w - ew) / 2f
            val placed = PinsWin.slide(Box(left, top, left + ew, top + eh), obstacles, bounds(top, eh), PinsWin.Axis.HORIZONTAL)
            edgeBelow.translationX = placed.left
            edgeBelow.translationY = placed.top
        }
    }

    /** A tap on an edge marker brings the nearest pin that way to the middle of the screen, and opens it. */
    private fun openEdge(above: Boolean) {
        // Not while the app scrolls: once the screen froze again, the marker counts what's there.
        if (root.isScrolling) return
        val i = PinScrollRules.nearest(order, slots, above)
        if (i < 0) return
        Haptics.tick(if (above) edgeAbove else edgeBelow)
        goTo(i, counted = true)
    }

    /** Where an open thread points: the pin, or the edge marker that holds it. */
    private fun threadPoint(i: Int): Pair<Float, Float>? {
        pointOf(i)?.let { return it }
        return when (placements.getOrNull(i)) {
            is PinPlacement.Above -> edgeAbove.translationX + edgeAbove.width / 2f to edgeAbove.translationY + edgeAbove.height
            is PinPlacement.Below -> edgeBelow.translationX + edgeBelow.width / 2f to edgeBelow.translationY
            else -> null
        }
    }

    private fun placeStepper(obstacles: List<Box>) {
        if (stepper.visibility != View.VISIBLE) return
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val sw = stepper.measuredWidth.takeIf { it > 0 } ?: run {
            stepper.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            stepper.measuredWidth
        }
        val sh = stepper.measuredHeight
        val safe = root.safeInsets
        // Above App Review's tip while it shows.
        val floor = root.reviewLayer?.askTop ?: (h - safe.bottom).toFloat()
        val top = minOf((h - safe.bottom).toFloat(), floor) - root.dp(16) - sh
        val left = (w - sw) / 2f
        val box = Box(left, top, left + sw, top + sh)
        // Pins win: the stepper slides along the bottom edge to the nearest clear spot.
        val bounds = Box((safe.left + root.dp(8)).toFloat(), top, (w - safe.right - root.dp(8)).toFloat(), top + sh)
        val placed = PinsWin.slide(box, obstacles, bounds, PinsWin.Axis.HORIZONTAL)
        stepper.translationX = placed.left
        stepper.translationY = placed.top
    }

    // ---- Taps and stepping ----

    /** A tap on empty screenshot: with a thread open, it only closes the thread; otherwise your own pin drops. */
    private fun onEmptyTap(): Boolean {
        if (!active || !visible) return false
        if (filtersSheet != null) return true
        if (thread != null) {
            closeThread()
            return true
        }
        return false
    }

    private fun step(forward: Boolean) {
        if (pins.isEmpty()) return
        // While the person scrolls the app, the stepper waits; during its own scroll, a tap goes on to the next pin.
        val retarget = root.isScrolling
        if (retarget && goingTo == null) return
        // In screen order, top to bottom.
        val at = PinStepper.next(stepperPlace(), pins.size, forward)
        val next = order.getOrNull(at) ?: return
        emit(PintivEvent.PINS_STEPPED, PintivEventProperties.NONE)
        Haptics.tick(if (forward) stepper.next else stepper.previous)
        if (retarget) {
            // The scroll under way stops after its stroke, then goes to this pin instead.
            selected = next
            showStepper()
            goNext = pins[next].id
            root.stopOwnScroll()
            return
        }
        goTo(next, counted = false)
    }

    /** A stepper tap during its own scroll: the pin (by ID) it goes to once that scroll settled. */
    private var goNext: String? = null

    /**
     * Brings pin [index] near the middle of the screen (as near as the content lets it), scrolling the app smoothly
     * (at once with Remove animations), then opens its thread. A pin off screen comes nearer each time, a few times at
     * most; one that can't come (another screen's part, a view that went) opens at its edge marker.
     */
    /** The pin the stepper (or a marker) is scrolling to, by ID, while it scrolls. */
    private var goingTo: String? = null

    /** Which way the last scroll toward an off-screen pin went (-1 up, 1 down), and how far (it halves on a turn). */
    private var farWay = 0
    private var farScale = 1f

    private fun goTo(index: Int, counted: Boolean, attempt: Int = 0, lastDistance: Float? = null) {
        if (!active) return
        goingTo = null
        val pin = pins.getOrNull(index) ?: return
        if (attempt == 0) {
            farWay = 0
            farScale = 1f
        }
        closeThread()
        selected = index
        showStepper()
        reposition()
        val (top, bottom) = root.scrollBand()
        val at = pointOf(index)
        val far = (bottom - top) * PinScrollRules.STROKE_SHARE * FAR_STROKES
        val distance: Float? = when {
            attempt >= MAX_GO_ATTEMPTS -> null
            at != null -> when {
                PinScrollRules.isCentered(at.second, top, bottom) -> null
                // The content went as far as it goes: the last scroll brought it no nearer.
                lastDistance != null && Math.abs(PinScrollRules.toMiddle(at.second, top, bottom)) >= Math.abs(lastDistance) - root.dpF(8f) -> null
                else -> PinScrollRules.toMiddle(at.second, top, bottom)
            }
            placements.getOrNull(index) is PinPlacement.Above -> farToward(1, far)
            placements.getOrNull(index) is PinPlacement.Below -> farToward(-1, far)
            else -> null
        }
        // Off screen, each scroll's distance is the same: only the pin coming on screen ends it (or the attempts).
        val progress = if (at != null) distance else null
        val moving = distance != null && root.scrollAppBy(at?.first ?: root.width / 2f, distance) {
            if (!active) return@scrollAppBy
            // A stepper tap meanwhile: on to its pin, from the start.
            val again = goNext
            goNext = null
            if (again != null) {
                val j = pins.indexOfFirst { it.id == again }
                if (j >= 0) {
                    goTo(j, counted = false)
                    return@scrollAppBy
                }
            }
            // The pins may have changed meanwhile: the same pin, by its ID.
            val i = pins.indexOfFirst { it.id == pin.id }
            if (i >= 0) goTo(i, counted, attempt + 1, progress) else selected = -1
        }
        if (moving) goingTo = pin.id else openThread(index, counted)
    }

    /** The distance toward an off-screen pin [way] (content down: 1, up: -1): it halves each time the way turns. */
    private fun farToward(way: Int, far: Float): Float {
        if (farWay != 0 && farWay != way) farScale = (farScale / 2f).coerceAtLeast(0.15f)
        farWay = way
        return way * far * farScale
    }

    private fun openThread(index: Int, counted: Boolean = true) {
        val pin = pins.getOrNull(index) ?: return
        onThreadOpening?.invoke()
        closeThread()
        selected = index
        showStepper()
        // pinOpened counts a pin opened from pin mode, not a step; threadOpened counts every thread shown (as the web
        // and iOS count it).
        if (counted) emit(PintivEvent.PIN_OPENED, PintivEventProperties.NONE)
        emit(PintivEvent.THREAD_OPENED, PintivEventProperties(from = "pin_mode"))
        val card = showCard(pin, null)
        loadThread(card, pin.id, attempt = 1, sent = null)
    }

    /**
     * A comment sent in this pin mode was tapped (its marker): its thread opens at once from its own words, with ⋮
     * (Archive, Delete), during its hold, its upload or after; once it has landed, the server's copy fills in quietly.
     * Counted as any pin opened from pin mode.
     */
    fun openSent(sent: SentComment) {
        if (!active || !visible || !InstantPins.opens(sent)) return
        val pin = InstantPins.pinOf(sent) ?: return
        onThreadOpening?.invoke()
        closeThread()
        openSent = sent
        emit(PintivEvent.PIN_OPENED, PintivEventProperties.NONE)
        emit(PintivEvent.THREAD_OPENED, PintivEventProperties(from = "pin_mode"))
        val card = showCard(pin, sent)
        card.bindThread(InstantPins.threadOf(sent, pin.id))
        // Its server copy (replies, reactions, status) once it has landed: now, or when it lands while this is open.
        InstantPins.withServerId(sent) { id ->
            if (id != null && thread === card && active) loadThread(card, id, attempt = 1, sent = sent)
        }
    }

    /** The thread card for [pin] ([sent]: a comment sent in this pin mode), added and placed. */
    private fun showCard(pin: PinItem, sent: SentComment?): PinThreadCard {
        // Each action stays with the card it was made on (a sent pin's may wait for its ID after the card closed).
        var self: PinThreadCard? = null
        val mine: () -> PinThreadCard? = { self?.takeIf { thread === it } }
        val card = PinThreadCard(context, sheetTheme, pin, setup.statuses, PinThreadCard.Actions(
            reply = { text, done -> withId(pin, sent, { if (mine() != null) done(null) }) { p -> reply(p, text, done, self) } },
            close = { closeThread() },
            // A reaction always hears back (its chip waits for it): refused, put back, when a sent pin never lands.
            react = { key, emoji, on, from, done -> withId(pin, sent, { done(null) }) { p -> react(p, key, emoji, on, from, done, self) } },
            openPicker = { key -> openPicker(pin, key) },
            // The upvote box always hears back too (it waits for it): refused, put back, when a sent pin never lands.
            upvote = { on, done -> withId(pin, sent, { done(null) }) { p -> upvote(p, on, done) } },
            image = { url, done ->
                val local = InstantPins.localImageIndex(url)
                if (local != null) {
                    done(sent?.images?.getOrNull(local))
                } else {
                    setup.client.image(url) { bytes -> safely("thread photo answer") { if (active) done(bytes) } }
                }
            },
            more = { anchor, replyId -> openMenu(pin, anchor, replyId) },
            // Save in the comment's editor: on the server's ID (a sent pin's once it lands; refused when it never does).
            save = { text -> withId(pin, sent, { mine()?.editRefused(PinsFailure.FAILED) }) { p -> saveEdit(p, text, self) } },
        ))
        self = card
        thread = card
        // Above the pins, the stepper and the hint (they have elevation of their own).
        card.translationZ = card.dpF(16f)
        root.setTapHintSuppressed(true)
        root.addView(card, FrameLayout.LayoutParams(card.cardWidth(root.width), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        card.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            safely("thread layout") { if (b - t != ob - ot) card.post { safely("thread place") { placeThread(card) } } }
        }
        reposition()
        card.post { safely("thread a11y") { card.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) } }
        return card
    }

    /**
     * Runs [action] with [pin] as the server knows it: as it is, or for a comment sent in this pin mode, with its server
     * ID (now, or once it lands; [failed] when it never does).
     */
    private fun withId(pin: PinItem, sent: SentComment?, failed: () -> Unit, action: (PinItem) -> Unit) {
        if (sent == null) return action(pin)
        InstantPins.withServerId(sent) { id ->
            safely("sent pin action") { if (id == null || !active) failed() else action(pin.copy(id = id)) }
        }
    }

    /**
     * Fills [card] with the thread [id] (the copy fetched ahead, at once, or the server's): nothing shows while it
     * loads; a first failure shows nothing and tries again quietly at the person's next touch on the card; a second
     * shows today's line. A comment sent in this pin mode ([sent]) keeps its own words on any failure.
     */
    private fun loadThread(card: PinThreadCard, id: String, attempt: Int, sent: SentComment?) {
        val answered: (PinsAnswer<PinThread>) -> Unit = { answer ->
            safely("thread answer") {
                if (thread === card && active) onThreadAnswer(card, id, answer, attempt, sent)
            }
        }
        if (attempt == 1 && sent == null) {
            when (val o = prefetch.open(id, answered)) {
                is ThreadPrefetch.Opened.Ready -> return card.bindThread(o.thread)
                ThreadPrefetch.Opened.Waiting -> return card.speakLoadingSoon()
                ThreadPrefetch.Opened.Miss -> Unit
            }
        }
        if (!card.isLoaded) card.speakLoadingSoon()
        try {
            setup.client.thread(id, answered)
        } catch (t: Throwable) {
            UiLog.d("thread failed: ${t.javaClass.simpleName}")
            answered(PinsAnswer.Failed(PinsFailure.FAILED))
        }
    }

    private fun onThreadAnswer(card: PinThreadCard, id: String, answer: PinsAnswer<PinThread>, attempt: Int, sent: SentComment?) {
        when (answer) {
            is PinsAnswer.Ok -> card.bindThread(answer.value)
            is PinsAnswer.Failed -> when {
                answer.failure == PinsFailure.FEATURE_OFF -> featureOff()
                // Just landed (the server may not list it yet), or gone: its own words stay; nothing more.
                sent != null -> UiLog.d("sent pin thread: ${answer.failure}")
                answer.failure == PinsFailure.NOT_FOUND -> removePin(id)
                InstantPins.loadFailed(attempt) == InstantPins.LoadFailed.QUIET -> {
                    UiLog.d("thread: failed once, quiet")
                    card.onActed = { safely("thread retry") { if (thread === card && active) loadThread(card, id, attempt + 1, null) } }
                }
                else -> card.showLoadFailed()
            }
        }
    }

    private fun placeThread(card: PinThreadCard) {
        val sent = openSent
        val at = if (sent != null) {
            sentPoint(sent) ?: return
        } else {
            if (pins.getOrNull(selected) == null) return
            threadPoint(selected) ?: return
        }
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val safe = root.safeInsets
        val cw = card.width.takeIf { it > 0 } ?: card.cardWidth(w)
        val ch = card.height.takeIf { it > 0 } ?: root.dp(200)
        val gap = root.dp(18)
        val side = root.dp(16)
        val left = (at.first - cw / 2f).coerceIn((safe.left + side).toFloat(), (w - safe.right - side - cw).toFloat().coerceAtLeast((safe.left + side).toFloat()))
        val below = at.second + gap
        // Above the stepper when it shows (it steps from thread to thread, so it stays reachable: a thread with replies,
        // each with its reactions row, reaches lower than before), else 8 dp above the safe area's bottom.
        val floor = (h - safe.bottom - root.dp(8)).toFloat()
        val stepperTop = if (stepper.visibility == View.VISIBLE && stepper.measuredHeight > 0) stepper.translationY - root.dp(8) else floor
        val maxBottom = ThreadPlacement.maxBottom(floor, stepperTop, at.second + gap + root.dp(160))
        val top = if (below + ch <= maxBottom || at.second < h / 2f) below else at.second - gap - ch
        card.translationX = left
        card.translationY = top.coerceAtLeast((safe.top + root.dp(8)).toFloat())
        card.pointerX = at.first - left
        card.pointerUp = top >= at.second
        card.maxHeightPx = ((if (top >= at.second) maxBottom - top else at.second - gap - safe.top - root.dp(8)).toInt()).coerceAtLeast(root.dp(160))
    }

    /** Where a sent comment's marker is drawn (its circle's center, above the tip), or null. */
    private fun sentPoint(sent: SentComment): Pair<Float, Float>? {
        val p = sent.pin ?: return null
        val at = shot.normalizedToView(p.x, p.y) ?: return null
        return at.first to at.second - root.dpF(14f)
    }

    /** Whether the thread open now is [sent]'s. */
    fun isSentOpen(sent: SentComment): Boolean = thread != null && openSent === sent

    /** [sent] went back into the field (Undo, a failure): its thread, if open, closes. */
    fun closeSentThread(sent: SentComment) {
        if (openSent === sent) closeThread()
    }

    private fun closeThread() {
        picker.close()
        closeMenu()
        closeDeleteDialog()
        val card = thread ?: return
        thread = null
        openSent = null
        // The pin keeps the feedback's reactions as the thread left them, so it opens with them next time.
        if (card.isLoaded) {
            val given = card.given(MessageReactions.FEEDBACK)
            pins = pins.map { if (it.id == card.pinId) it.copy(reactions = given) else it }
        }
        card.hideKeyboard()
        root.removeView(card)
        root.setTapHintSuppressed(filtersSheet != null)
        if (selected >= 0) {
            selected = -1
            showStepper()
            reposition()
        }
    }

    private fun removePin(id: String) {
        // Its own thread closes; another pin's, opened meanwhile, stays.
        if (pins.getOrNull(selected)?.id == id) closeThread()
        showPinsQuietly(pins.filter { it.id != id }, keepThread = true)
    }

    private fun showPinsQuietly(list: List<PinItem>, keepThread: Boolean = false) {
        val counted = shownCounted
        shownCounted = true
        showPins(list, keepThread)
        shownCounted = counted || shownCounted
    }

    /**
     * A reaction on the pin's feedback ([key] [MessageReactions.FEEDBACK]) or one of its replies, added ([on]) or taken
     * back: the card shows it at once, [done] gets the message's reactions the server answered (null: refused, put back).
     * 👍 is an ordinary reaction on the feedback too, never the upvote (the card's upvote box,
     * [upvote]): it goes by the emoji itself, as any other emoji and every reply's do; the other four of the five on the
     * feedback go by their old keys. Counted only once the server took it, as `reactionAdded` / `reactionRemoved`: the
     * five's keys (👍 `thumbs_up`), any other emoji itself, with `target` and `from`.
     */
    private fun react(
        pin: PinItem, key: String, emoji: String, on: Boolean, from: String?, done: (List<ReviewReactionUi>?) -> Unit,
        owner: PinThreadCard? = thread,
    ) {
        // The card it was made on (a sent pin's may answer after its card closed: still sent, still counted).
        val card = owner ?: return done(null)
        val replyId = key.takeIf { it != MessageReactions.FEEDBACK }
        val target = if (replyId == null) PinsUiEvent.REACTION_TARGET_FEEDBACK else ReviewReactions.target(card.replyAuthor(replyId) ?: ThreadAuthor.TESTER)
        // 👍 by the emoji route: its answer lists every emoji on the feedback (the key route's, the five only).
        val five = MessageReactions.keyRoute(key, emoji)
        fun failed(f: PinsFailure) {
            done(null)
            when (f) {
                PinsFailure.NOT_FOUND -> removePin(pin.id)
                PinsFailure.FEATURE_OFF -> featureOff()
                PinsFailure.FAILED, PinsFailure.EDIT_CLOSED -> Unit
            }
        }
        when {
            five != null -> setup.client.react(pin.id, five, on) { answer ->
                safely("thread reaction answer") {
                    if (!active) return@safely done(null)
                    when (answer) {
                        is PinsAnswer.Ok -> {
                            val (event, properties) = PinsUiEvent.mapped(PinsUiEvent.Reacted(five, on, target, from))
                            emit(event, properties)
                            val v = answer.value
                            // A reaction never changes the upvotes: its answer's copy of them (perhaps older than an
                            // upvote answered since) is left alone. The five's route answers with the five only: the other emoji stay as they were.
                            val answered = v.emoji.ifEmpty { ReactionRules.emojiOf(v.reactions) }
                            done(MessageReactions.mergedFive(card.given(key), answered))
                        }
                        is PinsAnswer.Failed -> failed(answer.failure)
                    }
                }
            }
            else -> setup.client.reactEmoji(pin.id, replyId, emoji, on, from) { answer ->
                safely("thread reaction emoji answer") {
                    if (!active) return@safely done(null)
                    when (answer) {
                        is PinsAnswer.Ok -> {
                            val (event, properties) = PinsUiEvent.mapped(PinsUiEvent.Reacted(ReviewReactions.eventEmoji(emoji), on, target, from))
                            emit(event, properties)
                            done(answer.value.emoji)
                        }
                        is PinsAnswer.Failed -> failed(answer.failure)
                    }
                }
            }
        }
    }

    /**
     * The feedback's upvote box, on ([on]) or taken back: the only route that upvotes
     * (`.../upvote`), counted as `pinUpvoted` / `pinUnupvoted` once the server took it, never as a reaction. [done] gets
     * the upvotes now (null: refused, put back).
     */
    private fun upvote(pin: PinItem, on: Boolean, done: (UpvoteState?) -> Unit) {
        setup.client.upvote(pin.id, on) { answer ->
            safely("pin upvote answer") {
                if (!active) return@safely done(null)
                when (answer) {
                    is PinsAnswer.Ok -> {
                        // The box hears first: it never stays waiting, whatever comes after.
                        done(answer.value)
                        pins = pins.map { if (it.id == pin.id) it.copy(upvotes = answer.value.upvotes, upvoted = answer.value.upvoted) else it }
                        val (event, properties) = PinsUiEvent.mapped(if (on) PinsUiEvent.Upvoted() else PinsUiEvent.Unupvoted())
                        emit(event, properties)
                    }
                    is PinsAnswer.Failed -> {
                        done(null)
                        when (answer.failure) {
                            PinsFailure.NOT_FOUND -> removePin(pin.id)
                            PinsFailure.FEATURE_OFF -> featureOff()
                            PinsFailure.FAILED, PinsFailure.EDIT_CLOSED -> Unit
                        }
                    }
                }
            }
        }
    }

    /** A message's + : `emojiPickerOpened`, then the full picker; a pick there reacts as a chip would. */
    private fun openPicker(pin: PinItem, key: String) {
        val card = thread ?: return
        if (!active) return
        val target = if (key == MessageReactions.FEEDBACK) PinsUiEvent.REACTION_TARGET_FEEDBACK else ReviewReactions.target(card.replyAuthor(key) ?: ThreadAuthor.TESTER)
        emit(PintivEvent.EMOJI_PICKER_OPENED, PintivEventProperties(target = target))
        card.hideKeyboard()
        picker.open(
            isMine = { emoji -> card.isMine(key, emoji) },
            onPick = { emoji, from -> safely("thread reaction emoji pick") { if (active && thread === card && pins.any { it.id == pin.id }) card.pickFromPicker(key, emoji, from) } },
            onSearched = { count -> if (active) emit(PintivEvent.EMOJI_SEARCHED, PintivEventProperties(count = count)) },
        )
    }

    private val picker by lazy { EmojiPickerHost(root, sheetTheme) { root.safeInsets } }

    /** The full emoji picker open now (debug API and device tests). */
    val emojiPicker: EmojiPickerSheet? get() = picker.current

    private fun reply(pin: PinItem, text: String, done: (PinReply?) -> Unit, from: PinThreadCard? = thread) {
        val card = from
        setup.client.reply(pin.id, text) { answer ->
            safely("thread reply answer") {
                if (!active) return@safely
                when (answer) {
                    is PinsAnswer.Ok -> {
                        emit(PintivEvent.PIN_REPLY_SENT, PintivEventProperties.NONE)
                        pins = pins.map { if (it.id == pin.id) it.copy(replies = it.replies + 1) else it }
                        if (thread === card) done(answer.value)
                    }
                    is PinsAnswer.Failed -> when (answer.failure) {
                        PinsFailure.NOT_FOUND -> removePin(pin.id)
                        PinsFailure.FEATURE_OFF -> featureOff()
                        PinsFailure.FAILED, PinsFailure.EDIT_CLOSED -> if (thread === card) done(null)
                    }
                }
            }
        }
    }

    // ---- Archive and Delete on your own feedback ----

    private var menu: OwnMenuView? = null
    private var deleteDialog: DeleteDialogView? = null
    private var snackbar: SentToastView? = null
    private var snackbarHide: Runnable? = null

    /** An archive or delete waiting for the server: the menu takes no other pick meanwhile (Delete goes once). */
    private var ownBusy = false

    /** The pin archived last, while its Undo can still bring it back. */
    private var archived: PinItem? = null

    /** The comment sent in this pin mode archived last (from its marker's thread), while its Undo can bring it back. */
    private var archivedSent: SentComment? = null

    /**
     * The ⋮ on [pin]'s feedback (reply ID null) or on one of your replies: the menu under it. On the feedback, Edit
     * while it can still be edited, and Archive only while the project's My feedback is on (its Archived list is the
     * only way to bring it back).
     */
    private fun openMenu(pin: PinItem, anchor: View, replyId: String?) {
        if (!active || menu != null || deleteDialog != null || ownBusy) return
        val card = thread ?: return
        if (card.isEditing) return
        val items = OwnActions.items(mine = true, reply = replyId != null, editable = replyId == null && card.canEdit, archive = myFeedbackOn())
        card.showActionFailed(null)
        replyId?.let { card.showReplyDeleteFailed(it, false) }
        val m = OwnMenuView(context, sheetTheme, items, onPick = { item ->
            closeMenu()
            when (item) {
                OwnActions.Item.EDIT -> card.takeIf { thread === it }?.startEdit()
                OwnActions.Item.ARCHIVE -> archive(pin)
                OwnActions.Item.DELETE -> askDelete(pin, replyId)
            }
        }, onDismiss = { closeMenu() })
        menu = m
        m.translationZ = m.dpF(28f)
        hideBehind()
        root.addView(m, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        m.post { safely("thread own menu place") { if (menu === m) { m.placeUnder(anchor, root.dp(8)); m.focusFirst() } } }
    }

    /** Whether the project's My feedback is on for this person (Archive's only way back); off when it can't be read. */
    private fun myFeedbackOn(): Boolean = try {
        OwnActions.archiveAllowed(FeaturesEnvironment.setup())
    } catch (_: Throwable) {
        false
    }

    /**
     * Save in [card]'s editor: `PATCH` the comment. Done, the comment shows the server's text and `commentEdited` is
     * counted (never the text); refused because the team has replied since, the text stays with that line and Edit
     * leaves the menu; any other failure keeps the text and says "Couldn't save. Try again.".
     */
    private fun saveEdit(pin: PinItem, text: String, card: PinThreadCard?) {
        setup.client.editFeedback(pin.id, text) { answer ->
            safely("pin edit answer") {
                // Counted once the server took it, even when pin mode closed meanwhile.
                if (answer is PinsAnswer.Ok) emit(PintivEvent.COMMENT_EDITED, PintivEventProperties.NONE)
                if (!active || card == null || thread !== card) return@safely
                when (answer) {
                    is PinsAnswer.Ok -> {
                        val preview = OwnActions.preview(answer.value)
                        pins = pins.map { if (it.id == pin.id) it.copy(preview = preview) else it }
                        card.editSaved(answer.value)
                    }
                    is PinsAnswer.Failed -> card.editRefused(answer.failure)
                }
            }
        }
    }

    private fun closeMenu() {
        val m = menu ?: return
        menu = null
        root.removeView(m)
        if (deleteDialog == null) showBehind()
    }

    /** While the menu or Delete's question shows, TalkBack reaches only it (as a Material menu or dialog). */
    private var hiddenBehind: List<Pair<View, Int>> = emptyList()

    private fun hideBehind() {
        if (hiddenBehind.isNotEmpty()) return
        hiddenBehind = (0 until root.childCount).map { root.getChildAt(it) }
            .filter { it.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
            .map { it to it.importantForAccessibility }
        for ((v, _) in hiddenBehind) v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun showBehind() {
        for ((v, mode) in hiddenBehind) v.importantForAccessibility = mode
        hiddenBehind = emptyList()
    }

    /** Archive: hidden for you only. The thread closes, your pin leaves your screen, and the snackbar offers Undo. */
    private fun archive(pin: PinItem) {
        val card = thread ?: return
        if (ownBusy) return
        openSent?.let { return archiveSent(it, card) }
        ownBusy = true
        setup.client.archive(pin.id, true, OwnActions.FROM_MENU) { answer ->
            safely("pin archive answer") {
                ownBusy = false
                // Counted once the server took it, even when pin mode closed meanwhile.
                if (answer is PinsAnswer.Ok) emit(PintivEvent.FEEDBACK_ARCHIVED, PintivEventProperties(from = OwnActions.FROM_MENU))
                if (!active) return@safely
                when (answer) {
                    is PinsAnswer.Ok -> {
                        archived = pin
                        archivedSent = null
                        removePin(pin.id)
                        root.announceForAccessibility(context.getString(R.string.pintiv_archived_spoken))
                        showSnackbar()
                    }
                    // Any failure, or no connection: the thread stays, with the line under the comment.
                    is PinsAnswer.Failed -> if (thread === card) card.showActionFailed(archive = true)
                }
            }
        }
    }

    /**
     * Archive on a comment sent in this pin mode: its pin leaves your screen at once and the snackbar offers Undo, as
     * any of your pins; the archive itself goes once it has landed (counted then, as ever). A refusal brings the pin
     * back quietly.
     */
    private fun archiveSent(sent: SentComment, card: PinThreadCard) {
        if (sent.serverId != null) {
            ownBusy = true
            val id = sent.serverId ?: return
            setup.client.archive(id, true, OwnActions.FROM_MENU) { answer ->
                safely("instant pin archive answer") {
                    ownBusy = false
                    if (answer is PinsAnswer.Ok) emit(PintivEvent.FEEDBACK_ARCHIVED, PintivEventProperties(from = OwnActions.FROM_MENU))
                    if (!active) return@safely
                    if (answer is PinsAnswer.Ok) {
                        sent.archived = true
                        sentArchivedShown(sent)
                    } else if (thread === card) {
                        card.showActionFailed(archive = true)
                    }
                }
            }
            return
        }
        // Saved on the device (or landed without an ID): it can't be archived from here; today's failure line.
        if (!InstantPins.mayLand(sent.state)) return card.showActionFailed(archive = true)
        // Not landed yet: hidden now, archived once it lands.
        sent.archivePending = true
        sentArchivedShown(sent)
        InstantPins.withServerId(sent) { id ->
            safely("instant pin archive landed") {
                if (!sent.archivePending) return@safely
                sent.archivePending = false
                if (id == null) {
                    // It never landed (saved on the device, or refused): back on the screen as it was.
                    FeedbackFlow.sentChanged(sent)
                    return@safely
                }
                setup.client.archive(id, true, OwnActions.FROM_MENU) { answer ->
                    safely("instant pin archive later") {
                        if (answer is PinsAnswer.Ok) {
                            emit(PintivEvent.FEEDBACK_ARCHIVED, PintivEventProperties(from = OwnActions.FROM_MENU))
                            sent.archived = true
                        }
                        FeedbackFlow.sentChanged(sent)
                    }
                }
            }
        }
    }

    /** A sent comment's pin left the screen for an archive: the thread closes, TalkBack says so, the snackbar shows. */
    private fun sentArchivedShown(sent: SentComment) {
        if (openSent === sent) closeThread()
        archived = null
        archivedSent = sent
        FeedbackFlow.sentChanged(sent)
        root.announceForAccessibility(context.getString(R.string.pintiv_archived_spoken))
        showSnackbar()
    }

    /** Undo on a sent comment's archive: before it landed, the archive never goes; after, it's taken back (as ever). */
    private fun undoArchiveSent(sent: SentComment) {
        hideSnackbar()
        archivedSent = null
        if (sent.archivePending) {
            sent.archivePending = false
            FeedbackFlow.sentChanged(sent)
            return
        }
        val id = sent.serverId ?: return
        setup.client.archive(id, false, OwnActions.FROM_TOAST) { answer ->
            safely("instant pin undo archive answer") {
                if (answer is PinsAnswer.Ok) {
                    emit(PintivEvent.FEEDBACK_RESTORED, PintivEventProperties(from = OwnActions.FROM_TOAST))
                    sent.archived = false
                    FeedbackFlow.sentChanged(sent)
                } else if (active && archivedSent == null && archived == null && snackbar == null) {
                    archivedSent = sent
                    showSnackbar()
                }
            }
        }
    }

    /** "Archived. It's in My feedback › Archived." with Undo, for 5 seconds (as a Material snackbar). */
    private fun showSnackbar() {
        hideSnackbar()
        val t = SentToastView(context, screenTheme, onUndo = { undoArchive() }, onDismiss = { hideSnackbar() })
        t.message.setText(R.string.pintiv_archived_snackbar)
        t.undo.contentDescription = context.getString(R.string.pintiv_archived_undo_description)
        t.dismiss.visibility = View.GONE
        // Undo is accent-colored text on the dark bar (no filled chip), the accent lightened until it reads on it.
        t.undo.background = ripple(null, rounded(Color.BLACK, t.dpF(10f)), 0x33FFFFFF)
        t.undo.setTextColor(OwnActions.undoColor(screenTheme.primary, screenTheme.inverseSurface))
        // The message takes what's left beside Undo (it wraps at large font sizes; Undo keeps its 64 × 48 dp).
        t.message.layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = t.dp(8) }
        t.translationZ = t.dpF(20f)
        snackbar = t
        val safe = root.safeInsets
        root.addView(t, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = safe.bottom + root.dp(80)
            leftMargin = safe.left + root.dp(16)
            rightMargin = safe.right + root.dp(16)
        })
        val hide = Runnable { safely("pin archived snackbar hide") { hideSnackbar() } }
        snackbarHide = hide
        root.postDelayed(hide, OwnActions.snackbarMillis(accessibilityOn()))
    }

    private fun hideSnackbar() {
        snackbarHide?.let { root.removeCallbacks(it) }
        snackbarHide = null
        val t = snackbar ?: return
        snackbar = null
        root.removeView(t)
    }

    private fun accessibilityOn(): Boolean = try {
        (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager)?.isTouchExplorationEnabled == true
    } catch (_: Throwable) {
        false
    }

    /**
     * Undo: the archive is taken back (`DELETE …/archive`) and the pin comes back. When that fails (no connection),
     * the snackbar comes back with Undo for another try; the feedback stays archived meanwhile.
     */
    private fun undoArchive() {
        archivedSent?.let { return undoArchiveSent(it) }
        val pin = archived ?: return hideSnackbar()
        hideSnackbar()
        archived = null
        setup.client.archive(pin.id, false, OwnActions.FROM_TOAST) { answer ->
            safely("pin undo archive answer") {
                if (answer is PinsAnswer.Ok) emit(PintivEvent.FEEDBACK_RESTORED, PintivEventProperties(from = OwnActions.FROM_TOAST))
                if (!active) return@safely
                if (answer is PinsAnswer.Ok) {
                    showPinsQuietly(OwnActions.withPin(pins, pin), keepThread = true)
                } else {
                    UiLog.d("undo archive: ${(answer as PinsAnswer.Failed).failure}")
                    if (archived == null && snackbar == null) {
                        archived = pin
                        showSnackbar()
                    }
                }
            }
        }
    }

    /** Delete asks first (a dialog): the feedback ([replyId] null) or your reply. */
    private fun askDelete(pin: PinItem, replyId: String?) {
        if (!active || deleteDialog != null) return
        val d = DeleteDialogView(context, sheetTheme, reply = replyId != null) { yes ->
            closeDeleteDialog()
            if (yes) delete(pin, replyId)
        }
        deleteDialog = d
        d.translationZ = d.dpF(32f)
        hideBehind()
        root.addView(d, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        d.focusTitle()
    }

    private fun closeDeleteDialog() {
        val d = deleteDialog ?: return
        deleteDialog = null
        root.removeView(d)
        if (menu == null) showBehind()
    }

    /**
     * Delete, for everyone, before or after a team reply. The feedback: the thread closes and the pin goes, and
     * TalkBack says "Deleted". A reply: it leaves the thread. A failure leaves everything and says so.
     */
    private fun delete(pin: PinItem, replyId: String?) {
        val card = thread ?: return
        if (ownBusy) return
        val sent = openSent
        if (sent != null && replyId == null) return deleteSent(sent, card)
        if (sent != null) {
            // A reply on a landed sent pin: on its server ID.
            val id = sent.serverId ?: return card.showReplyDeleteFailed(replyId ?: return, true)
            return delete(pin.copy(id = id), replyId, card)
        }
        delete(pin, replyId, card)
    }

    /**
     * Delete on a comment sent in this pin mode: landed, it's deleted on the server as any of your pins; before, it
     * goes from the screen at once and [FeedbackFlow.deleteSent] makes sure it's never sent (or, if it lands anyway,
     * deleted then).
     */
    private fun deleteSent(sent: SentComment, card: PinThreadCard) {
        val id = sent.serverId
        if (id == null) {
            if (!FeedbackFlow.deleteSent(sent)) return card.showActionFailed(archive = false)
            closeThread()
            root.announceForAccessibility(context.getString(R.string.pintiv_deleted_spoken))
            return
        }
        ownBusy = true
        setup.client.deleteFeedback(id) { answer ->
            safely("instant pin delete answer") {
                ownBusy = false
                if (answer is PinsAnswer.Ok) emit(PintivEvent.COMMENT_DELETED, PintivEventProperties.NONE)
                if (answer is PinsAnswer.Ok || (answer as? PinsAnswer.Failed)?.failure == PinsFailure.NOT_FOUND) {
                    sent.deleted = true
                    FeedbackFlow.sentChanged(sent)
                }
                if (!active) return@safely
                if (answer is PinsAnswer.Ok) {
                    if (openSent === sent) closeThread()
                    root.announceForAccessibility(context.getString(R.string.pintiv_deleted_spoken))
                } else if (thread === card && (answer as? PinsAnswer.Failed)?.failure != PinsFailure.NOT_FOUND) {
                    card.showActionFailed(archive = false)
                } else if (openSent === sent) {
                    closeThread()
                }
            }
        }
    }

    private fun delete(pin: PinItem, replyId: String?, card: PinThreadCard) {
        ownBusy = true
        val done: (PinsAnswer<Unit>) -> Unit = { answer ->
            safely("pin delete answer") {
                ownBusy = false
                // Counted once the server took it, even when pin mode closed meanwhile.
                if (answer is PinsAnswer.Ok) emit(PintivEvent.COMMENT_DELETED, PintivEventProperties.NONE)
                if (!active) return@safely
                when (answer) {
                    is PinsAnswer.Ok -> {
                        if (replyId == null) {
                            removePin(pin.id)
                            root.announceForAccessibility(context.getString(R.string.pintiv_deleted_spoken))
                        } else {
                            pins = pins.map { if (it.id == pin.id) it.copy(replies = (it.replies - 1).coerceAtLeast(0)) else it }
                            if (thread === card) card.removeReply(replyId)
                        }
                    }
                    is PinsAnswer.Failed -> if (thread === card) {
                        if (replyId == null) {
                            card.showActionFailed(archive = false)
                        } else {
                            card.showReplyDeleteFailed(replyId, true, OwnActions.replyDeleteFailureLine(answer.failure))
                            // Closed for good (the team acted since: 409 edit_closed; or it's gone): its ⋮ goes, so the
                            // line isn't an invitation to retry what will be refused again.
                            if (OwnActions.replyDeleteClosed(answer.failure)) card.closeReply(replyId)
                        }
                    }
                }
            }
        }
        if (replyId == null) setup.client.deleteFeedback(pin.id, done) else setup.client.deleteReply(pin.id, replyId, done)
    }

    /** Back: the emoji picker, the dialog (as Cancel) or the menu closes first. True when one was open. */
    fun onBack(): Boolean {
        if (picker.close()) return true
        if (deleteDialog != null) {
            closeDeleteDialog()
            return true
        }
        if (menu != null) {
            closeMenu()
            return true
        }
        // The comment's editor: back is Cancel.
        if (thread?.cancelEdit() == true) return true
        // Filters open (also over a comment being written): back closes it as a tap outside does, nothing applied.
        if (filtersSheet != null) {
            closeFilters(apply = false)
            return true
        }
        return false
    }

    // ---- Filters ----

    private fun openFilters() {
        if (filtersSheet != null || !active) return
        onThreadOpening?.invoke()
        closeThread()
        // A Sample feedback card (a screen with no pins) closes too: the sheet takes the screen.
        root.samplesLayer?.closeCard()
        PinsUiEvent.mapped(PinsUiEvent.FiltersOpened).let { (event, properties) -> emit(event, properties) }
        val sheet = PinFiltersSheet(context, sheetTheme, filters, versionsSeen, setup.statuses, object : PinFiltersSheet.Listener {
            override fun onChanged(draft: PinFilters, done: (Int?) -> Unit) = count(draft, done)
            override fun onApply(draft: PinFilters) = closeFilters(apply = true, draft = draft)
            override fun onDismiss() = closeFilters(apply = false)
        })
        filtersSheet = sheet
        // Over a comment being written: the keyboard goes down; the pin, the sheet and the text stay under Filters, and
        // the keyboard comes back with Filters closed if it was up.
        keyboardBeforeFilters = root.isCommentKeyboardUp()
        root.hideKeyboard()
        // Filters has no text field: it never keeps room for a keyboard (one going down as it opens included).
        sheet.setInsets(FilterSheetInsets.of(root.safeInsets, root.stableBottomInset()))
        // Over everything in pin mode: the pins, the stepper and the hint stay under its scrim.
        sheet.translationZ = sheet.dpF(24f)
        stepper.visibility = View.GONE
        root.setTapHintSuppressed(true)
        root.addView(sheet, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        sheet.start()
        // The edge markers hide under the sheet (and TalkBack skips them).
        reposition()
    }

    private var countRequest = 0

    /** Whether the comment's keyboard was up when Filters opened (it comes back when Filters closes). */
    private var keyboardBeforeFilters = false

    /** Filters is open over a comment whose keyboard was up (a rebuild keeps the keyboard for it). */
    val keyboardWaitsForFilters: Boolean get() = filtersSheet != null && keyboardBeforeFilters

    /** "Show N pins": the count for the sheet's choices (the server filters scope and time; the rest here). */
    private fun count(draft: PinFilters, done: (Int?) -> Unit) {
        val id = ++countRequest
        // Debounced: a run of chip taps asks once (300 ms after the last), never one request per tap.
        root.removeCallbacks(countRunnable)
        countRunnable = Runnable { safely("pins count wait") { if (active && id == countRequest) countNow(id, draft, done) } }
        root.postDelayed(countRunnable, COUNT_DEBOUNCE_MILLIS)
    }

    private var countRunnable: Runnable? = null

    private fun countNow(id: Int, draft: PinFilters, done: (Int?) -> Unit) {
        setup.client.pins(PinsRequest.of(screen, draft, clock())) { answer ->
            safely("pins count answer") {
                if (!active || id != countRequest) return@safely
                when (answer) {
                    is PinsAnswer.Ok -> {
                        lastDraftPage = draft to answer.value
                        filtersSheet?.setVersions(answer.value.versions)
                        done(answer.value.pins.size)
                    }
                    is PinsAnswer.Failed -> if (answer.failure == PinsFailure.FEATURE_OFF) featureOff() else done(null)
                }
            }
        }
    }

    private var lastDraftPage: Pair<PinFilters, PinsPage>? = null

    private fun closeFilters(apply: Boolean, draft: PinFilters? = null) {
        val sheet = filtersSheet ?: return
        filtersSheet = null
        sheet.hideKeyboard()
        root.removeView(sheet)
        // The comment being written gets its keyboard back, as it was before Filters opened.
        if (keyboardBeforeFilters) root.restoreCommentKeyboard()
        keyboardBeforeFilters = false
        stepper.visibility = if (visible && pins.isNotEmpty()) View.VISIBLE else View.GONE
        root.setTapHintSuppressed(thread != null)
        // The edge markers come back.
        reposition()
        if (!apply || draft == null) return
        val before = filters
        filters = draft
        PinsSessionStore.save(draft, clock(), FeedbackFlow.scope)
        filterButton.setCount(draft.badgeCount)
        if (draft.scope != before.scope) emit(PintivEvent.PINS_SCOPE_CHANGED, PintivEventProperties(scope = draft.scope.wire))
        val (event, properties) = PinsUiEvent.mapped(PinsUiEvent.FiltersApplied(draft.badgeCount, draft.changedFilters))
        emit(event, properties)
        val cached = lastDraftPage
        if (cached != null && cached.first == draft) {
            request++
            shownFor = draft
            versionsSeen = cached.second.versions
            showPinsQuietly(cached.second.pins)
        } else {
            load()
        }
    }

    // ---- Debug API ----

    val pinCount: Int get() = pins.size
    val isThreadOpen: Boolean get() = thread != null
    val isFiltersOpen: Boolean get() = filtersSheet != null

    /** The room Filters keeps under its content (px), or -1 when it's closed. */
    val filtersBottomRoom: Int get() = filtersSheet?.bottomRoom ?: -1
    val isReplyFailed: Boolean get() = thread?.isReplyFailed == true
    val isMenuOpen: Boolean get() = menu != null
    val isDeleteAsking: Boolean get() = deleteDialog != null
    val snackbarText: String? get() = snackbar?.message?.text?.toString()
    val threadFailureText: String? get() = thread?.actionFailureText
    val threadReplyCount: Int get() = thread?.replyCount ?: -1

    /** The open thread's status line ("Couldn't load this thread."), or null when none shows (never "Loading…"). */
    val threadStatusText: String? get() = thread?.statusText

    /** The open thread's comment as shown, or null. */
    val threadCommentText: String? get() = thread?.commentText
    val threadIsEditing: Boolean get() = thread?.isEditing == true
    val threadEditText: String? get() = thread?.takeIf { it.isEditing }?.editText
    val threadEditFailureText: String? get() = thread?.editFailureText
    fun typeEdit(text: String): Boolean = thread?.typeEdit(text) ?: false

    /** Whether the open thread is a comment sent in this pin mode (its marker's). */
    val isSentThreadOpen: Boolean get() = thread != null && openSent != null

    /** How many threads were fetched ahead and are kept now. */
    val prefetchedCount: Int get() = prefetch.size
    fun threadReplyFailure(index: Int): String? = thread?.replyFailureText(index)
    fun threadReplyHasMore(index: Int): Boolean = thread?.replyHasMore(index) == true
    val threadHasMore: Boolean get() = thread?.hasMore == true
    val pinIds: List<String> get() = pins.map { it.id }

    fun controlCenterOnScreen(name: String): IntArray? {
        val v: View = when {
            name == "edgeAbove" -> edgeAbove
            name == "edgeBelow" -> edgeBelow
            name == "filters" -> filterButton
            name == "stepPrevious" -> stepper.previous
            name == "stepNext" -> stepper.next
            name.startsWith("pin") && name.removePrefix("pin").toIntOrNull() != null -> {
                val n = name.removePrefix("pin").toInt()
                markers.firstOrNull { it.pin.number == n }
            }
            name.startsWith("filters") -> filtersSheet?.control(name.removePrefix("filters"))
            name.startsWith("thread") -> thread?.control(name.removePrefix("thread"))
            name == "menuEdit" -> menu?.row(OwnActions.Item.EDIT)
            name == "menuArchive" -> menu?.row(OwnActions.Item.ARCHIVE)
            name == "menuDelete" -> menu?.row(OwnActions.Item.DELETE)
            name == "editField" -> thread?.control("EditField")
            name == "editSave" -> thread?.control("EditSave")
            name == "editCancel" -> thread?.control("EditCancel")
            name == "deleteCancel" -> deleteDialog?.cancel
            name == "deleteConfirm" -> deleteDialog?.delete
            name == "snackbarUndo" -> snackbar?.undo
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /** Debug API: types a reply into the open thread's field. */
    fun typeReply(text: String): Boolean = thread?.typeReply(text) ?: false

    /** Debug API: the open thread's nth reply's reactions shown, as "key:count:mine". */
    fun threadReplyReactions(index: Int): List<String> = thread?.let { t -> t.replyId(index)?.let { t.reactionsShown(it) } }.orEmpty()

    /** Debug API: the open thread's reactions shown, as "key:count:mine". */
    val threadReactions: List<String> get() = thread?.reactionsShown.orEmpty()

    /** Debug API: a reaction chip's TalkBack label in the open thread. */
    fun threadChipDescription(key: String): String? = thread?.chipDescription(key)

    /** The open thread's authors as shown (debug API). */
    fun threadAuthors(): List<String> = thread?.authorsShown.orEmpty()

    companion object {
        const val MAX_PINS: Int = 50

        /** The first (outermost) adapter position in an anchor's path (`…/row[12]/…`). */
        private val ROW_INDEX = Regex("\\[([0-9]+)]")

        /** A pin off screen is scrolled toward this many strokes at a time (it stops once the pin shows). */
        const val FAR_STROKES: Float = 8f

        /** How long after a frame that skipped its walk the pins catch up when no other frame came (ms). */
        const val CATCH_UP_MILLIS: Long = 48

        /** The longest a walk of the live view tree may take before it runs every other frame or less (µs). */
        const val LIVE_WALK_MICROS: Long = 4_000

        /** The most scrolls toward one pin before its thread opens wherever it is. */
        const val MAX_GO_ATTEMPTS: Int = 8
        const val COUNT_DEBOUNCE_MILLIS: Long = 300
    }
}

/** One pin on the screen: a numbered 24 dp circle (filled when its thread is open) in a 48 dp touch target. */
@SuppressLint("ViewConstructor")
internal class PinMarkerView(
    context: Context,
    private val theme: PintivTheme,
    val pin: PinItem,
    statuses: List<PinStatus>,
) : View(context) {
    val targetPx: Int = dp(48)
    private val radius = dpF(12f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpF(2f) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        // Scales with the font size, within the circle.
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics).coerceAtMost(dpF(15f))
    }
    var onOpenAction: (() -> Unit)? = null
    /** Your pin's disc: the pin color. */
    private val mineFill = SheetTheme.pinColor(theme)
    /** The pin visibility rule for your disc's own color (its "Y" and ring are the edge of the color they're drawn on). */
    private val mineLook = PinMarkerLook(mineFill)
    // The pin visibility rule's colors, worked out once (the theme doesn't change while the view lives).
    private val look = PinMarkerLook(theme.primary)
    private val plainText = if (look.dark) theme.primary else BrandingEnvironment.onWhite(theme.primary)
    /** The 1 dp line in the edge color just outside your open pin's selection ring. */
    private val selectedEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpF(1f); color = look.edge }

    var isSelectedPin: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** A soft disc around the pin, 40 dp across in the pin color at 14%: feedback just upvoted instead of a comment. */
    var halo: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = withAlpha(theme.primary, 0.14f) }

    init {
        isClickable = true
        isFocusable = true
        elevation = dpF(2f)
        val status = statuses.firstOrNull { it.id == pin.statusId }?.name
        val about = listOfNotNull(status, pin.preview.takeIf { it.isNotBlank() }).joinToString(". ")
        contentDescription = if (pin.mine) {
            context.getString(R.string.pintiv_your_pin_description, about)
        } else {
            context.getString(R.string.pintiv_pin_number_description, pin.number, about)
        }
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) = safely("pin marker outline") {
                val c = targetPx / 2
                val r = Math.round(radius)
                outline.setOval(c - r, c - r, c + r, c + r)
            }
        }
    }

    /** The drawn circle's box (view pixels) when centered at ([cx], [cy]): what the controls keep clear of. */
    fun visualBox(cx: Float, cy: Float): Box = Box(cx - radius - dpF(2f), cy - radius - dpF(2f), cx + radius + dpF(2f), cy + radius + dpF(2f))

    override fun onDraw(canvas: Canvas) {
        safely("pin marker draw") {
            val c = width / 2f
            val cy = height / 2f
            if (halo) canvas.drawCircle(c, cy, dpF(20f), haloPaint)
            // The pin visibility rule: what would be white on the pin is its edge color (dark ink on a light pin color).
            if (isSelectedPin) {
                fill.color = theme.primary
                text.color = look.edge
                ring.color = look.edge
            } else {
                // White with the pin color's ring; on a light pin color, the rule turned around: an ink disc, so the
                // ring and the number (the color itself) stand out on it.
                fill.color = look.plainFill
                text.color = plainText
                ring.color = theme.primary
            }
            if (pin.mine) {
                // Yours: "Y" in the edge color on a disc of the pin color, ringed in the edge color (as on iPhone and
                // the approved frames); selected, a ring in the pin color around that, with a line in the edge color
                // outside it so it shows on any screen.
                fill.color = mineFill
                canvas.drawCircle(c, cy, radius, fill)
                ring.color = mineLook.edge
                canvas.drawCircle(c, cy, radius - ring.strokeWidth / 2f, ring)
                text.color = mineLook.edge
                canvas.drawText(YOUR_PIN_MARK, c, cy - (text.descent() + text.ascent()) / 2f, text)
                if (isSelectedPin) {
                    ring.color = mineFill
                    canvas.drawCircle(c, cy, radius + ring.strokeWidth, ring)
                    selectedEdge.color = mineLook.edge
                    canvas.drawCircle(c, cy, radius + ring.strokeWidth * 1.5f + selectedEdge.strokeWidth / 2f, selectedEdge)
                    selectedEdge.color = look.edge
                }
                return@safely
            }
            canvas.drawCircle(c, cy, radius, fill)
            canvas.drawCircle(c, cy, radius - ring.strokeWidth / 2f, ring)
            val label = pin.number.toString()
            canvas.drawText(label, c, cy - (text.descent() + text.ascent()) / 2f, text)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("pin marker a11y") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.pintiv_pin_open_action)))
    }

    companion object {
        /** What your own pins show instead of their number. */
        const val YOUR_PIN_MARK = "Y"
    }
}

/** The strip's filter button: a 36 dp white circle with the filter icon and a count badge, in 48 dp. */
@SuppressLint("ViewConstructor")
internal class FilterButton(context: Context, private val theme: PintivTheme, onClick: () -> Unit) : FrameLayout(context) {
    private val badge = TextView(context)
    private var count = 0

    init {
        clipChildren = false
        val icon = ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.FILTER, 16f, theme.onSurface))
            scaleType = ImageView.ScaleType.CENTER
            val inset = dp(6)
            background = ripple(InsetDrawable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(theme.surface) }, inset),
                InsetDrawable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }, inset))
            elevation = dpF(2f)
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) =
                    safely("pins filter button outline") { outline.setOval(inset, inset, view.width - inset, view.height - inset) }
            }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(icon, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        badge.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(theme.onPrimary)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER
            minWidth = dp(16)
            minHeight = dp(16)
            setPadding(dp(4), 0, dp(4), 0)
            background = rounded(theme.primary, dpF(8f))
            elevation = dpF(3f)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = GONE
        }
        addView(badge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(2)
            marginEnd = dp(2)
        })
        isClickable = true
        isFocusable = true
        setOnClickListener(safeClick("pins filter button tap") { onClick() })
        setCount(0)
    }

    fun setCount(n: Int) {
        count = n.coerceAtLeast(0)
        badge.text = count.toString()
        badge.visibility = if (count > 0) VISIBLE else GONE
        contentDescription = if (count > 0) context.getString(R.string.pintiv_filters_button_count, count) else context.getString(R.string.pintiv_filters_button)
    }

    val badgeCount: Int get() = count
}

/** ‹ n of N ›: a dark pill at the bottom, with 48 dp previous and next buttons. */
@SuppressLint("ViewConstructor")
internal class StepperView(context: Context, theme: PintivTheme, onPrevious: () -> Unit, onNext: () -> Unit) : LinearLayout(context) {
    val previous = arrow(context, theme, "‹", R.string.pintiv_stepper_previous, onPrevious)
    val next = arrow(context, theme, "›", R.string.pintiv_stepper_next, onNext)
    private val label = TextView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = LAYOUT_DIRECTION_LTR
        background = rounded(theme.inverseSurface, dpF(24f))
        elevation = dpF(3f)
        minimumHeight = dp(48)
        setPadding(dp(4), 0, dp(4), 0)
        addView(previous, LayoutParams(dp(40), dp(48)))
        label.apply {
            style(Type.LABEL_LARGE, theme.inverseOnSurface)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(next, LayoutParams(dp(40), dp(48)))
    }

    /** Shows "n of N" ([index] from 0; -1: none open yet, shown as "– of N"). */
    fun set(index: Int, count: Int) {
        val n = if (index in 0 until count) index + 1 else 0
        label.text = if (n > 0) context.getString(R.string.pintiv_stepper, n, count) else context.getString(R.string.pintiv_stepper, 0, count).replaceFirst("0", "–")
        label.contentDescription = context.getString(R.string.pintiv_stepper_description, n, count)
        previous.isEnabled = count > 0
        next.isEnabled = count > 0
    }

    val text: String get() = label.text?.toString() ?: ""

    private companion object {
        fun arrow(context: Context, theme: PintivTheme, glyph: String, desc: Int, onClick: () -> Unit) = TextView(context).apply {
            text = glyph
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(theme.inverseOnSurface)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(desc)
            background = ripple(null, rounded(Color.BLACK, context.dpF(20f)), withAlpha(theme.inverseOnSurface, 0.2f))
            setOnClickListener(safeClick("pins stepper tap") { onClick() })
        }
    }
}

/** TalkBack announces the card as a pane (API 28+). */
private fun View.accessibilityPaneTitleCompat(title: String) {
    if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = title
}

/** The overlay's safe insets (system bars, cutout, keyboard), for placing the pins' controls. */
internal val OverlayRootView.safeInsets: SafeInsets get() = currentSafe

/**
 * An edge marker: a pill in the pin color with an edge ring, "↑ n above" or "↓ n below", for pins whose target is off
 * screen. A tap opens the nearest one's thread at the marker. TalkBack reads it as a button with its count.
 */
@SuppressLint("ViewConstructor")
internal class EdgeMarkerView(context: Context, theme: PintivTheme, private val above: Boolean, onClick: () -> Unit) : TextView(context) {
    private var count = 0

    init {
        // The pin visibility rule: its text and a 2 dp ring in the pin's edge color (dark ink on a light pin color).
        val edge = BrandColors.pinEdge(theme.primary)
        style(Type.LABEL_LARGE, edge)
        background = GradientDrawable().apply {
            cornerRadius = dpF(18f)
            setColor(theme.primary)
            setStroke(dp(2), edge)
        }
        setPadding(dp(14), dp(8), dp(14), dp(8))
        minHeight = dp(36)
        gravity = Gravity.CENTER
        elevation = dpF(3f)
        isClickable = true
        isFocusable = true
        setOnClickListener(safeClick("pins edge marker tap") { onClick() })
    }

    fun setCount(n: Int) {
        if (n == count && text.isNotEmpty()) return
        count = n
        text = context.getString(if (above) R.string.pintiv_edge_above else R.string.pintiv_edge_below, n)
        contentDescription = context.getString(if (above) R.string.pintiv_edge_above_description else R.string.pintiv_edge_below_description, n)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("pins edge marker a11y") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Button::class.java.name
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.pintiv_edge_open)))
    }
}

/** The insets the Filters sheet keeps clear of: the window's bars and cutouts, never a keyboard (it has no field). */
internal object FilterSheetInsets {
    /**
     * [safe] without the keyboard: its own inset dropped (API 30+), and before API 30, where the keyboard is part of the
     * bottom inset, the bottom capped at [stableBottom] (the navigation bar, or the cutout's when taller).
     */
    fun of(safe: SafeInsets, stableBottom: Int? = null): SafeInsets {
        val bottom = if (stableBottom != null && stableBottom >= 0 && safe.bottom > stableBottom) stableBottom else safe.bottom
        return if (safe.ime == 0 && bottom == safe.bottom) safe else safe.copy(bottom = bottom, ime = 0)
    }
}
