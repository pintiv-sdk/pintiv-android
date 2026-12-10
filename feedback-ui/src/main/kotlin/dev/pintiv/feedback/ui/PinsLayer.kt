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
    private val edgeAbove = EdgeMarkerView(context, screenTheme, above = true) { safely("edge") { openEdge(above = true) } }
    private val edgeBelow = EdgeMarkerView(context, screenTheme, above = false) { safely("edge") { openEdge(above = false) } }
    private var selected: Int = -1
    private var thread: PinThreadCard? = null
    private var filtersSheet: PinFiltersSheet? = null
    private var shownCounted = false
    private var request = 0
    private var active = true
    private var visible = true

    val filterButton = FilterButton(context, screenTheme) { safely("filters") { openFilters() } }
    val stepper = StepperView(context, screenTheme, { safely("step") { step(false) } }, { safely("step") { step(true) } })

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
        shot.tapInterceptor = { _, _ -> onEmptyTap() }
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
        countRunnable?.let { root.removeCallbacks(it) }
        closeThread()
        closeFilters(apply = false)
        markers.forEach { root.removeView(it) }
        markers = emptyList()
        root.removeView(stepper)
        root.removeView(edgeAbove)
        root.removeView(edgeBelow)
        root.stripFilter = null
        root.stripObstacles = emptyList()
        root.extraFadeViews = { listOfNotNull(root.stripFilter) }
        shot.tapInterceptor = null
    }

    // ---- Loading ----

    private fun load() {
        val id = ++request
        val req = PinsRequest.of(screen, filters, clock())
        try {
            setup.client.pins(req) { answer -> safely("pins") { if (active && id == request) onPins(answer) } }
        } catch (t: Throwable) {
            UiLog.d("pins failed: ${t.javaClass.simpleName}")
        }
    }

    private fun onPins(answer: PinsAnswer<PinsPage>) {
        when (answer) {
            is PinsAnswer.Ok -> {
                versionsSeen = answer.value.versions
                showPins(answer.value.pins)
            }
            is PinsAnswer.Failed -> if (answer.failure == PinsFailure.FEATURE_OFF) featureOff() else UiLog.d("pins: ${answer.failure}")
        }
    }

    private fun featureOff() {
        PinsEnvironment.recordFeatureOff(setup.level)
        release()
        root.onPinsOff()
    }

    private fun showPins(list: List<PinItem>) {
        closeThread()
        markers.forEach { root.removeView(it) }
        pins = list.take(MAX_PINS).sortedBy { it.number }
        markers = pins.mapIndexed { i, p ->
            PinMarkerView(context, screenTheme, p, setup.statuses).also { m ->
                m.setOnClickListener { safely("pin") { openThread(i) } }
                m.onOpenAction = { safely("pin") { openThread(i) } }
                m.visibility = if (visible) View.VISIBLE else View.GONE
                // Under the strip and the stepper, over the screenshot.
                root.addView(m, root.indexOfChild(shot) + 1 + i, FrameLayout.LayoutParams(m.targetPx, m.targetPx, Gravity.TOP or Gravity.LEFT))
            }
        }
        selected = -1
        stepper.visibility = if (visible && pins.isNotEmpty()) View.VISIBLE else View.GONE
        stepper.set(-1, pins.size)
        resolvePlacements()
        reposition()
        if (!shownCounted) {
            shownCounted = true
            emit(PintivEvent.PINS_SHOWN, PintivEventProperties(count = pins.size))
        }
    }

    /** The pins and the controls follow the screenshot (zoom, pan, the sheet's shift, a size change). */
    fun reposition() {
        if (!active) return
        // A size change (rotation, a resize) places the pins again from the view tree.
        val size = root.width to root.height
        if (placedFor != null && placedFor != size && pins.isNotEmpty()) resolvePlacements()
        val obstacles = ArrayList<Box>(markers.size)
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
            val stepperTop = if (stepper.visibility == View.VISIBLE && stepper.measuredHeight > 0) stepper.translationY else (h - safe.bottom - root.dp(8)).toFloat()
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
        val top = (h - safe.bottom - root.dp(16) - sh).toFloat()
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
        closeThread()
        selected = index
        stepper.set(index, pins.size)
        // pinOpened counts a pin opened from pin mode, not a step; threadOpened counts every thread shown (as the web
        // and iOS count it).
        if (counted) emit(PintivEvent.PIN_OPENED, PintivEventProperties.NONE)
        emit(PintivEvent.THREAD_OPENED, PintivEventProperties(from = "pin_mode"))
        val card = PinThreadCard(context, sheetTheme, pin, setup.statuses, PinThreadCard.Actions(
            upvote = { up, before -> upvote(pin, up, before) },
            reply = { text, done -> reply(pin, text, done) },
            close = { closeThread() },
            react = { key, on, before -> react(pin, key, on, before) },
            image = { url, done -> setup.client.image(url) { bytes -> safely("thread image") { if (active) done(bytes) } } },
        ))
        thread = card
        // Above the pins, the stepper and the hint (they have elevation of their own).
        card.translationZ = card.dpF(16f)
        root.setTapHintSuppressed(true)
        root.addView(card, FrameLayout.LayoutParams(card.cardWidth(root.width), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        card.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) card.post { safely("thread") { placeThread(card) } } }
        reposition()
        card.post { safely("thread a11y") { card.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) } }
        val id = pin.id
        setup.client.thread(id) { answer ->
            safely("thread") {
                if (thread !== card || !active) return@safely
                when (answer) {
                    is PinsAnswer.Ok -> card.bindThread(answer.value)
                    is PinsAnswer.Failed -> when (answer.failure) {
                        PinsFailure.NOT_FOUND -> removePin(id)
                        PinsFailure.FEATURE_OFF -> featureOff()
                        PinsFailure.FAILED -> card.showLoadFailed()
                    }
                }
            }
        }
    }

    private fun placeThread(card: PinThreadCard) {
        if (pins.getOrNull(selected) == null) return
        val at = threadPoint(selected) ?: return
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val safe = root.safeInsets
        val cw = card.width.takeIf { it > 0 } ?: card.cardWidth(w)
        val ch = card.height.takeIf { it > 0 } ?: root.dp(200)
        val gap = root.dp(18)
        val side = root.dp(16)
        val left = (at.first - cw / 2f).coerceIn((safe.left + side).toFloat(), (w - safe.right - side - cw).toFloat().coerceAtLeast((safe.left + side).toFloat()))
        val below = at.second + gap
        val maxBottom = (h - safe.bottom - root.dp(8)).toFloat()
        val top = if (below + ch <= maxBottom || at.second < h / 2f) below else at.second - gap - ch
        card.translationX = left
        card.translationY = top.coerceAtLeast((safe.top + root.dp(8)).toFloat())
        card.pointerX = at.first - left
        card.pointerUp = top >= at.second
        card.maxHeightPx = ((if (top >= at.second) maxBottom - top else at.second - gap - safe.top - root.dp(8)).toInt()).coerceAtLeast(root.dp(160))
    }

    private fun closeThread() {
        val card = thread ?: return
        thread = null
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
        closeThread()
        showPinsQuietly(pins.filter { it.id != id })
    }

    private fun showPinsQuietly(list: List<PinItem>) {
        val counted = shownCounted
        shownCounted = true
        showPins(list)
        shownCounted = counted || shownCounted
    }

    /**
     * The upvote toggle: the card shows the change at once and takes no other tap until the server answers. The event
     * counts only an upvote the server accepted; a failure puts back the state from before the tap.
     */
    private fun upvote(pin: PinItem, up: Boolean, before: UpvoteState) {
        val card = thread ?: return
        setup.client.upvote(pin.id, up) { answer ->
            safely("upvote") {
                if (!active) return@safely
                if (thread === card) card.upvoteDone()
                when (answer) {
                    is PinsAnswer.Ok -> {
                        emit(if (up) PintivEvent.PIN_UPVOTED else PintivEvent.PIN_UNUPVOTED, PintivEventProperties.NONE)
                        // 👍 is the upvote: counted as pinUpvoted alone, never as a reaction (the API's contract).
                        pins = pins.map { if (it.id == pin.id) it.copy(upvotes = answer.value.upvotes, upvoted = answer.value.upvoted) else it }
                        if (thread === card) card.setUpvote(answer.value.upvotes, answer.value.upvoted)
                    }
                    is PinsAnswer.Failed -> when (answer.failure) {
                        PinsFailure.NOT_FOUND -> removePin(pin.id)
                        PinsFailure.FEATURE_OFF -> featureOff()
                        PinsFailure.FAILED -> if (thread === card) card.setUpvote(before.upvotes, before.upvoted)
                    }
                }
            }
        }
    }

    /** A reaction other than 👍: counted only once the server took it; a refusal puts back the chips from before. */
    private fun react(pin: PinItem, key: String, on: Boolean, before: List<PinReaction>) {
        val card = thread ?: return
        setup.client.react(pin.id, key, on) { answer ->
            safely("reaction") {
                if (!active) return@safely
                when (answer) {
                    is PinsAnswer.Ok -> {
                        emit(if (on) PintivEvent.REACTION_ADDED else PintivEvent.REACTION_REMOVED, PintivEventProperties(emoji = key))
                        pins = pins.map { if (it.id == pin.id) it.copy(upvotes = answer.value.upvotes, upvoted = answer.value.upvoted) else it }
                        if (thread === card) card.reactionDone(answer.value, before)
                    }
                    is PinsAnswer.Failed -> when (answer.failure) {
                        PinsFailure.NOT_FOUND -> removePin(pin.id)
                        PinsFailure.FEATURE_OFF -> featureOff()
                        PinsFailure.FAILED -> if (thread === card) card.reactionDone(null, before)
                    }
                }
            }
        }
    }

    private fun reply(pin: PinItem, text: String, done: (PinReply?) -> Unit) {
        val card = thread
        setup.client.reply(pin.id, text) { answer ->
            safely("reply") {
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

    // ---- Filters ----

    private fun openFilters() {
        if (filtersSheet != null || !active) return
        closeThread()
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
        countRunnable = Runnable { safely("pins count") { if (active && id == countRequest) countNow(id, draft, done) } }
        root.postDelayed(countRunnable, COUNT_DEBOUNCE_MILLIS)
    }

    private var countRunnable: Runnable? = null

    private fun countNow(id: Int, draft: PinFilters, done: (Int?) -> Unit) {
        setup.client.pins(PinsRequest.of(screen, draft, clock())) { answer ->
            safely("pins count") {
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
        emit(PintivEvent.PINS_FILTERS_APPLIED, PintivEventProperties(count = draft.badgeCount))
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
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /** Debug API: types a reply into the open thread's field. */
    fun typeReply(text: String): Boolean = thread?.typeReply(text) ?: false

    /** Debug API: the open thread's reactions shown, as "key:count:mine". */
    val threadReactions: List<String> get() = thread?.reactionsShown.orEmpty()

    /** Debug API: a reaction chip's TalkBack label in the open thread. */
    fun threadChipDescription(key: String): String? = thread?.chipDescription(key)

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
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                val c = targetPx / 2
                val r = Math.round(radius)
                outline.setOval(c - r, c - r, c + r, c + r)
            }
        }
    }

    /** The drawn circle's box (view pixels) when centered at ([cx], [cy]): what the controls keep clear of. */
    fun visualBox(cx: Float, cy: Float): Box = Box(cx - radius - dpF(2f), cy - radius - dpF(2f), cx + radius + dpF(2f), cy + radius + dpF(2f))

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        val cy = height / 2f
        if (isSelectedPin) {
            fill.color = theme.primary
            text.color = theme.onPrimary
        } else {
            fill.color = Color.WHITE
            text.color = theme.primary
        }
        ring.color = theme.primary
        if (pin.mine) {
            // Yours: pintiv's mark, white on brand blue (the design's rule); selected, a brand ring around it.
            val r = radius.toInt()
            mark.setBounds((c - r).toInt(), (cy - r).toInt(), (c + r).toInt(), (cy + r).toInt())
            mark.draw(canvas)
            if (isSelectedPin) canvas.drawCircle(c, cy, radius + ring.strokeWidth, ring)
            return
        }
        canvas.drawCircle(c, cy, radius, fill)
        canvas.drawCircle(c, cy, radius - ring.strokeWidth / 2f, ring)
        val label = pin.number.toString()
        canvas.drawText(label, c, cy - (text.descent() + text.ascent()) / 2f, text)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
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
                    outline.setOval(inset, inset, view.width - inset, view.height - inset)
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
        setOnClickListener { onClick() }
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
            setOnClickListener { onClick() }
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
        setOnClickListener { onClick() }
    }

    fun setCount(n: Int) {
        if (n == count && text.isNotEmpty()) return
        count = n
        text = context.getString(if (above) R.string.pintiv_edge_above else R.string.pintiv_edge_below, n)
        contentDescription = context.getString(if (above) R.string.pintiv_edge_above_description else R.string.pintiv_edge_below_description, n)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Button::class.java.name
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.pintiv_edge_open)))
    }
}
