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
) {
    private val context: Context = root.context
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
    private var shownCounted = false
    private var request = 0
    private var active = true
    private var visible = true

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
            load()
        }
    }

    /** The overlay's stage changed: pins and their controls show only while placing (before your own pin). */
    fun setVisible(show: Boolean) {
        if (!active) return
        visible = show
        val v = if (show) View.VISIBLE else View.GONE
        markers.forEach { it.visibility = v }
        filterButton.visibility = v
        stepper.visibility = if (show && pins.isNotEmpty()) View.VISIBLE else View.GONE
        if (!show) {
            closeThread()
            closeFilters(apply = false)
        }
        reposition()
    }

    /** Everything goes (pin mode closes, or `feature_off`). */
    fun release() {
        active = false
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
        val req = PinsRequest.of(screen, filters, clock())
        try {
            setup.client.pins(req) { answer -> safely("pins answer shown") { if (active && id == request) onPins(answer) } }
        } catch (t: Throwable) {
            UiLog.d("pins failed: ${t.javaClass.simpleName}")
        }
    }

    private fun onPins(answer: PinsAnswer<PinsPage>) {
        isLoading = false
        when (answer) {
            is PinsAnswer.Ok -> {
                versionsSeen = answer.value.versions
                showPins(answer.value.pins)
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
        pins = list.take(MAX_PINS).sortedBy { it.number }
        markers = pins.mapIndexed { i, p ->
            PinMarkerView(context, screenTheme, p, setup.statuses).also { m ->
                m.setOnClickListener { safely("pin marker tap") { openThread(i) } }
                m.onOpenAction = { safely("pin marker open action") { openThread(i) } }
                m.visibility = if (visible) View.VISIBLE else View.GONE
                // Under the strip and the stepper, over the screenshot.
                root.addView(m, root.indexOfChild(shot) + 1 + i, FrameLayout.LayoutParams(m.targetPx, m.targetPx, Gravity.TOP or Gravity.LEFT))
            }
        }
        selected = if (keep) pins.indexOfFirst { it.id == openId } else -1
        stepper.visibility = if (visible && pins.isNotEmpty()) View.VISIBLE else View.GONE
        stepper.set(selected, pins.size)
        resolvePlacements()
        reposition()
        if (!shownCounted) {
            shownCounted = true
            emit(PintivEvent.PINS_SHOWN, PintivEventProperties(count = pins.size))
            // Pin mode opened on these pins: the first few on screen have their threads fetched ahead.
            fetchAhead()
        }
        if (!isLoading) contentChanged()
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
            m.visibility = if (visible) View.VISIBLE else View.GONE
            m.translationX = at.first - m.targetPx / 2f
            m.translationY = at.second - m.targetPx / 2f
            m.isSelectedPin = i == selected
            if (visible) obstacles.add(m.visualBox(at.first, at.second))
        }
        root.stripObstacles = obstacles
        placeStepper(obstacles)
        placeEdges(obstacles)
        thread?.let { placeThread(it) }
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
        placements = list.map { dev.pintiv.feedback.core.AnchorPlacement.place(it.x, it.y, it.anchor, lookup) }
        lastAbove = placements.count { it is PinPlacement.Above }
        lastBelow = placements.count { it is PinPlacement.Below }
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

    /** A tap on an edge marker opens the first pin it counts (in number order), its thread at the marker. */
    private fun openEdge(above: Boolean) {
        val i = placements.indexOfFirst { if (above) it is PinPlacement.Above else it is PinPlacement.Below }
        if (i < 0) return
        Haptics.tick(if (above) edgeAbove else edgeBelow)
        openThread(i)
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
        val next = PinStepper.next(selected, pins.size, forward)
        emit(PintivEvent.PINS_STEPPED, PintivEventProperties.NONE)
        Haptics.tick(if (forward) stepper.next else stepper.previous)
        openThread(next, counted = false)
    }

    private fun openThread(index: Int, counted: Boolean = true) {
        val pin = pins.getOrNull(index) ?: return
        onThreadOpening?.invoke()
        closeThread()
        selected = index
        stepper.set(index, pins.size)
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
            image = { url, done ->
                val local = InstantPins.localImageIndex(url)
                if (local != null) {
                    done(sent?.images?.getOrNull(local))
                } else {
                    setup.client.image(url) { bytes -> safely("thread photo answer") { if (active) done(bytes) } }
                }
            },
            more = { anchor, replyId -> openMenu(pin, anchor, replyId) },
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
        card.hideKeyboard()
        root.removeView(card)
        root.setTapHintSuppressed(filtersSheet != null)
        if (selected >= 0) {
            selected = -1
            stepper.set(-1, pins.size)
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
     * The routes stay as they were: 👍 on the feedback is the upvote (`.../upvote`, counted as `pinUpvoted` alone, never
     * as a reaction); the five on the feedback go by their old keys; any other emoji, and every reply's, by the emoji
     * itself. Counted only once the server took it: the five's keys, any other emoji itself, with `target` and `from`.
     */
    private fun react(
        pin: PinItem, key: String, emoji: String, on: Boolean, from: String?, done: (List<ReviewReactionUi>?) -> Unit,
        owner: PinThreadCard? = thread,
    ) {
        // The card it was made on (a sent pin's may answer after its card closed: still sent, still counted).
        val card = owner ?: return done(null)
        val replyId = key.takeIf { it != MessageReactions.FEEDBACK }
        val target = if (replyId == null) PinsUiEvent.REACTION_TARGET_FEEDBACK else ReviewReactions.target(card.replyAuthor(replyId) ?: ThreadAuthor.TESTER)
        val five = if (replyId == null) ReviewReactions.keyOf(emoji) else null
        fun failed(f: PinsFailure) {
            done(null)
            when (f) {
                PinsFailure.NOT_FOUND -> removePin(pin.id)
                PinsFailure.FEATURE_OFF -> featureOff()
                PinsFailure.FAILED -> Unit
            }
        }
        fun upvotes(upvotes: Int, upvoted: Boolean) {
            pins = pins.map { if (it.id == pin.id) it.copy(upvotes = upvotes, upvoted = upvoted) else it }
        }
        when {
            five == ReactionRules.UPVOTE -> setup.client.upvote(pin.id, on) { answer ->
                safely("pin upvote answer") {
                    if (!active) return@safely done(null)
                    when (answer) {
                        is PinsAnswer.Ok -> {
                            emit(if (on) PintivEvent.PIN_UPVOTED else PintivEvent.PIN_UNUPVOTED, PintivEventProperties.NONE)
                            upvotes(answer.value.upvotes, answer.value.upvoted)
                            done(MessageReactions.withUpvotes(card.given(key), answer.value.upvotes, answer.value.upvoted))
                        }
                        is PinsAnswer.Failed -> failed(answer.failure)
                    }
                }
            }
            five != null -> setup.client.react(pin.id, five, on) { answer ->
                safely("thread reaction answer") {
                    if (!active) return@safely done(null)
                    when (answer) {
                        is PinsAnswer.Ok -> {
                            val (event, properties) = PinsUiEvent.mapped(PinsUiEvent.Reacted(five, on, target, from))
                            emit(event, properties)
                            val v = answer.value
                            upvotes(v.upvotes, v.upvoted)
                            // The five's route answers with the five only: the other emoji stay as they were.
                            val answered = v.emoji.ifEmpty { ReactionRules.emojiOf(v.reactions) }
                            done(MessageReactions.withUpvotes(MessageReactions.mergedFive(card.given(key), answered), v.upvotes, v.upvoted))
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
                            val v = answer.value
                            if (replyId == null) {
                                upvotes(v.upvotes, v.upvoted)
                                done(MessageReactions.withUpvotes(v.emoji, v.upvotes, v.upvoted))
                            } else {
                                done(v.emoji)
                            }
                        }
                        is PinsAnswer.Failed -> failed(answer.failure)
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
                        PinsFailure.FAILED -> if (thread === card) done(null)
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

    /** The ⋮ on [pin]'s feedback (reply ID null) or on one of your replies: the menu under it. */
    private fun openMenu(pin: PinItem, anchor: View, replyId: String?) {
        if (!active || menu != null || deleteDialog != null || ownBusy) return
        val items = OwnActions.items(mine = true, reply = replyId != null)
        val card = thread ?: return
        card.showActionFailed(null)
        replyId?.let { card.showReplyDeleteFailed(it, false) }
        val m = OwnMenuView(context, sheetTheme, items, onPick = { item ->
            closeMenu()
            when (item) {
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
                            card.showReplyDeleteFailed(replyId, true)
                            // Closed for good (the team acted since: 409 edit_closed; or it's gone): its ⋮ goes, so the
                            // line isn't an invitation to retry what will be refused again.
                            if (answer.failure == PinsFailure.NOT_FOUND) card.closeReply(replyId)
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
        return false
    }

    // ---- Filters ----

    private fun openFilters() {
        if (filtersSheet != null || !active) return
        onThreadOpening?.invoke()
        closeThread()
        // A Sample feedback card (a screen with no pins) closes too: the sheet takes the screen.
        root.samplesLayer?.closeCard()
        val sheet = PinFiltersSheet(context, sheetTheme, filters, versionsSeen, setup.statuses, object : PinFiltersSheet.Listener {
            override fun onChanged(draft: PinFilters, done: (Int?) -> Unit) = count(draft, done)
            override fun onApply(draft: PinFilters) = closeFilters(apply = true, draft = draft)
            override fun onDismiss() = closeFilters(apply = false)
        })
        filtersSheet = sheet
        sheet.setInsets(root.safeInsets)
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
            name == "menuArchive" -> menu?.row(OwnActions.Item.ARCHIVE)
            name == "menuDelete" -> menu?.row(OwnActions.Item.DELETE)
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
    private val mark = MarkAvatarDrawable.you(context, theme, 24f)

    var isSelectedPin: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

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
            if (isSelectedPin) {
                fill.color = theme.primary
                text.color = theme.onPrimary
            } else {
                fill.color = Color.WHITE
                // A Branding accent as the number on white: made readable (4.5:1); pintiv's blue as it is.
                text.color = BrandingEnvironment.onWhite(theme.primary)
            }
            ring.color = theme.primary
            if (pin.mine) {
                // Yours: pintiv's mark, white on brand blue (the design's rule); selected, a brand ring around it.
                val r = radius.toInt()
                mark.setBounds((c - r).toInt(), (cy - r).toInt(), (c + r).toInt(), (cy + r).toInt())
                mark.draw(canvas)
                if (isSelectedPin) canvas.drawCircle(c, cy, radius + ring.strokeWidth, ring)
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
 * An edge marker: a pintiv-blue pill, "↑ n above" or "↓ n below", for pins whose target is off
 * screen. A tap opens the nearest one's thread at the marker. TalkBack reads it as a button with its count.
 */
@SuppressLint("ViewConstructor")
internal class EdgeMarkerView(context: Context, theme: PintivTheme, private val above: Boolean, onClick: () -> Unit) : TextView(context) {
    private var count = 0

    init {
        style(Type.LABEL_LARGE, theme.onPrimary)
        background = rounded(theme.primary, dpF(18f))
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
