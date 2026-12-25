@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.net.ReviewAskStore

/**
 * App Review in pin mode: the team's review pins on this screen of this build, each one's
 * thread and the open-a-screen tip. Beside the numbered pins, whatever the app's pins
 * setting: App Review has its own gates (a tester build with the app's App Review setting on). One fetch per pin mode;
 * a failure shows nothing and pin mode goes on. Main thread only; every failure is caught and dropped.
 */
internal class ReviewPinsLayer(
    private val root: OverlayRootView,
    private val shot: ScreenshotView,
    /** The comment sheet's theme (light or dark): the thread card and the tip. */
    private val sheetTheme: PintivTheme,
    /** The app's theme: the pins over the frozen screen. */
    private val screenTheme: PintivTheme,
    private val setup: ReviewSetup,
    private val emit: (PintivEvent, PintivEventProperties) -> Unit,
    /** Where "Got it" is kept (the device's store; a memory one in tests). */
    private val askStore: AskStore = AskStore.Device,
) {
    /** "Got it" per build. */
    interface AskStore {
        fun isDismissed(buildKey: String, done: (Boolean) -> Unit)
        fun dismiss(buildKey: String)

        object Device : AskStore {
            override fun isDismissed(buildKey: String, done: (Boolean) -> Unit) = ReviewAskStore.isDismissed(buildKey, done)
            override fun dismiss(buildKey: String) = ReviewAskStore.dismiss(buildKey)
        }
    }

    private val context = root.context
    private var pins: List<ReviewPin> = emptyList()
    private var markers: List<TeamPinView> = emptyList()
    private var thread: ReviewThreadCard? = null
    private var threadPinId: String? = null
    private var ask: ReviewAskCard? = null

    /** `buildReviewAskShown` went out for this pin mode's tip (it counts when the tip first shows, not when it's made). */
    /** The ask was counted (a rebuilt overlay's layer carries it over, so it's counted once a pin mode). */
    var askCounted = false

    /** A review pin's thread is open: a fresh config waits for it to close. */
    val isBusy: Boolean get() = thread != null
    private var active = true
    private var visible = true

    /** The team pins' drawn boxes now: the top strip, the stepper and the edge markers keep clear of them. */
    var obstacles: List<Box> = emptyList()
        private set

    /** The tip's top while it shows (the stepper and the edge markers sit above it), else null. */
    val askTop: Float? get() = ask?.takeIf { it.visibility == View.VISIBLE && it.height > 0 }?.translationY

    private val previousTap = shot.tapInterceptor

    init {
        // A tap on empty screenshot with a review thread open only closes it; otherwise as before.
        shot.tapInterceptor = { x, y -> onEmptyTap() || (previousTap?.invoke(x, y) ?: false) }
        root.pinsLayer?.onThreadOpening = { safely("review thread close for pin") { closeThread() } }
        // Posted: pin mode's first layout comes first.
        root.post { safely("review pins start") { start() } }
    }

    private fun start() {
        if (!active) return
        showAskIfNeeded()
        val screen = setup.screenKey ?: return
        // A rebuild for a fresh config: the old layer's team pins, at once in the new colors (no fetch).
        adopted?.let { carried ->
            adopted = null
            loaded = true
            showPins(carried)
            return
        }
        try {
            setup.client.pins(screen) { answer -> safely("review pins answer") { if (active) onPins(answer) } }
        } catch (t: Throwable) {
            UiLog.d("review pins failed: ${t.javaClass.simpleName}")
        }
    }

    /** The old layer's team pins, carried over by a rebuilt overlay (a fresh config). */
    private var adopted: List<ReviewPin>? = null

    /** Whether the team pins came: an answer showed them. */
    private var loaded = false

    /** A rebuilt overlay takes the old layer's team pins (when it had them), before [start] runs (it's posted). */
    fun adopt(old: ReviewPinsLayer) {
        if (!old.loaded || !old.active) return
        adopted = old.pins
    }

    private fun onPins(answer: PinsAnswer<List<ReviewPin>>) {
        when (answer) {
            is PinsAnswer.Ok -> {
                loaded = true
                showPins(answer.value)
            }
            // Nothing is shown about it: pin mode goes on without them.
            is PinsAnswer.Failed -> UiLog.d("review pins: ${answer.failure}")
        }
    }

    private fun showPins(list: List<ReviewPin>) {
        markers.forEach { root.removeView(it) }
        pins = list.take(NetworkReviewPins.MAX_PINS)
        markers = pins.map { p ->
            TeamPinView(context, screenTheme, p).also { m ->
                m.setOnClickListener { safely("review pin tap") { tapped(p.id) } }
                m.visibility = if (visible) View.VISIBLE else View.GONE
                // Over the screenshot, beside the numbered pins (its elevation draws it over them).
                root.addView(m, root.indexOfChild(shot) + 1, FrameLayout.LayoutParams(m.targetPx, m.targetPx, Gravity.TOP or Gravity.LEFT))
            }
        }
        reposition()
        // Sample feedback shows only on a screen with nothing else of pin mode's: the team's pins are.
        if (pins.isNotEmpty()) safely("review pins samples") { root.updateSamples() }
    }

    private fun tapped(id: String) {
        if (threadPinId == id) closeThread() else openThread(id)
    }

    /** The overlay's stage changed: the review pins and the tip show only while placing (before your own pin). */
    fun setVisible(show: Boolean) {
        if (!active) return
        visible = show
        val v = if (show) View.VISIBLE else View.GONE
        markers.forEach { it.visibility = v }
        if (!show) closeThread()
        updateAsk()
        reposition()
    }

    /** Everything goes (pin mode closes). Replies and reactions already sent finish; nothing reports after. */
    fun release() {
        if (!active) return
        active = false
        closeThread()
        markers.forEach { root.removeView(it) }
        markers = emptyList()
        ask?.let { root.removeView(it) }
        ask = null
        obstacles = emptyList()
        if (root.pinsLayer?.onThreadOpening != null) root.pinsLayer?.onThreadOpening = null
        shot.tapInterceptor = previousTap
    }

    /**
     * The tip shows while placing with no thread open (a review pin's or a numbered pin's), as on iOS; it's counted
     * (`buildReviewAskShown`) the first time it shows.
     */
    fun updateAsk() {
        val card = ask ?: return
        if (!active) return
        val show = visible && thread == null && root.pinsLayer?.isThreadOpen != true && root.pinsLayer?.isFiltersOpen != true
        card.visibility = if (show) View.VISIBLE else View.GONE
        if (show && !askCounted) {
            askCounted = true
            emit(PintivEvent.BUILD_REVIEW_ASK_SHOWN, PintivEventProperties.NONE)
        }
        // Sample feedback steps aside while the tip shows.
        if (show && root.samplesLayer != null) safely("review tip samples") { root.updateSamples() }
    }

    /** The pins, the thread and the tip follow the screenshot (zoom, pan, the sheet's shift, a size change). */
    fun reposition() {
        if (!active) return
        val boxes = ArrayList<Box>(markers.size)
        for (m in markers) {
            val at = shot.normalizedToView(m.pin.x, m.pin.y)
            if (at == null || !visible) {
                m.visibility = View.GONE
                continue
            }
            m.visibility = View.VISIBLE
            m.translationX = at.first - m.targetPx / 2f
            m.translationY = at.second - m.targetPx / 2f
            boxes.add(m.visualBox(at.first, at.second))
        }
        obstacles = boxes
        placeAsk()
        thread?.let { placeThread(it) }
        root.reviewLayoutChanged()
    }

    // ---- The thread ----

    private fun onEmptyTap(): Boolean {
        if (!active || thread == null) return false
        closeThread()
        return true
    }

    /** Opens a review pin's thread under it (as a tap on it would). */
    fun openThread(id: String) {
        val pin = pins.firstOrNull { it.id == id } ?: return
        if (!active) return
        closeThread()
        // Only one thread at a time: a numbered pin's closes.
        root.pinsLayer?.closeThreadForReview()
        val client = setup.client
        val model = ReviewThreadModel(
            pin,
            send = { text, done ->
                client.reply(id, text) { answer -> safely("review reply answer") { done((answer as? PinsAnswer.Ok)?.value) } }
            },
            react = { replyId, emoji, on, done ->
                client.react(id, replyId, emoji, on) { answer -> safely("review reaction answer") { done((answer as? PinsAnswer.Ok)?.value) } }
            },
        )
        model.onReplied = { reply ->
            if (active) {
                // Counted as any thread reply (`pinReplySent`), never its text.
                emit(PintivEvent.PIN_REPLY_SENT, PintivEventProperties.NONE)
                replied(id, reply)
            }
        }
        model.onReacted = { key, list, emoji, on, target, from ->
            if (active) {
                reacted(id, key, list)
                // The five's keys, any other emoji as itself (iOS's rule); `from` on an added one only.
                emit(
                    if (on) PintivEvent.REACTION_ADDED else PintivEvent.REACTION_REMOVED,
                    PintivEventProperties(emoji = ReviewReactions.eventEmoji(emoji), target = target, from = if (on) from else null),
                )
            }
        }
        model.onRolledBack = { key, list -> if (active) reacted(id, key, list) }
        val card = ReviewThreadCard(
            context, sheetTheme, model,
            onClose = { safely("review thread close") { closeThread() } },
            onMore = { key -> safely("review reaction emoji picker") { openPicker(model, key) } },
        )
        thread = card
        threadPinId = id
        card.translationZ = card.dpF(16f)
        root.setTapHintSuppressed(true)
        root.addView(card, FrameLayout.LayoutParams(card.cardWidth(root.width), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        card.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            safely("review thread layout") { if (b - t != ob - ot) card.post { safely("review thread place") { if (thread === card) placeThread(card) } } }
        }
        placeThread(card)
        emit(PintivEvent.BUILD_REVIEW_TEAM_PIN_OPENED, PintivEventProperties.NONE)
        card.post { safely("review thread a11y") { card.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) } }
        // The tip steps aside while the thread is open.
        updateAsk()
        reviewLayoutAfterAsk()
    }

    /** The tip came or went: the stepper and the edge markers move (the numbered pins' layer places them). */
    private fun reviewLayoutAfterAsk() {
        placeAsk()
        root.reviewLayoutChanged()
    }

    /** Under the pin (18 dp below its center's ring), or above it when there's no room below; inside the insets. */
    private fun placeThread(card: ReviewThreadCard) {
        val pin = pins.firstOrNull { it.id == threadPinId } ?: return
        val at = shot.normalizedToView(pin.x, pin.y) ?: return
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val safe = root.safeInsets
        val cw = card.width.takeIf { it > 0 } ?: card.cardWidth(w)
        val ch = card.height.takeIf { it > 0 } ?: root.dp(200)
        val gap = root.dp(28)
        val side = root.dp(16)
        val left = (at.first - cw / 2f).coerceIn((safe.left + side).toFloat(), (w - safe.right - side - cw).toFloat().coerceAtLeast((safe.left + side).toFloat()))
        val below = at.second + gap
        val maxBottom = (h - safe.bottom - root.dp(8)).toFloat()
        val top = if (below + ch <= maxBottom || at.second < h / 2f) below else at.second - gap - ch
        card.translationX = left
        card.translationY = top.coerceAtLeast((safe.top + root.dp(8)).toFloat())
        card.maxHeightPx = ((if (top >= at.second) maxBottom - top else at.second - gap - safe.top - root.dp(8)).toInt()).coerceAtLeast(root.dp(160))
    }

    /** The full emoji picker for the message [key] of [model]'s thread: `emojiPickerOpened`, then a pick reacts. */
    private fun openPicker(model: ReviewThreadModel, key: String) {
        if (!active || !model.canReact) return
        emit(PintivEvent.EMOJI_PICKER_OPENED, PintivEventProperties(target = model.target(key)))
        picker.open(
            isMine = { emoji -> model.isMine(key, emoji) },
            onPick = { emoji, from -> safely("review reaction emoji pick") { if (active && thread?.model === model) model.toggleReaction(key, emoji, from) } },
            onSearched = { count -> if (active) emit(PintivEvent.EMOJI_SEARCHED, PintivEventProperties(count = count)) },
        )
    }

    private val picker by lazy { EmojiPickerHost(root, sheetTheme) { root.safeInsets } }

    /** The full emoji picker open now (debug API and device tests). */
    val emojiPicker: EmojiPickerSheet? get() = if (thread != null) picker.current else null

    fun closeThread() {
        picker.close()
        val card = thread ?: return
        thread = null
        threadPinId = null
        card.model.close()
        card.hideKeyboard()
        root.removeView(card)
        root.setTapHintSuppressed(root.pinsLayer?.isThreadOpen == true || root.pinsLayer?.isFiltersOpen == true)
        if (active) {
            updateAsk()
            reviewLayoutAfterAsk()
        }
    }

    /** A reply went in: the pin's copy keeps it, so the thread shows it when opened again. */
    private fun replied(id: String, reply: ReviewReply) {
        pins = pins.map {
            if (it.id != id) it else it.copy(replies = (it.replies + reply).takeLast(ReviewThreadModel.MAX_REPLIES), replyCount = it.replyCount + 1)
        }
    }

    /** The server took (or refused) a reaction: the pin's copy keeps the message's reactions. */
    private fun reacted(id: String, key: String, list: List<ReviewReactionUi>) {
        pins = pins.map { p ->
            when {
                p.id != id -> p
                key == ReviewThreadModel.PIN -> p.copy(reactions = list)
                else -> p.copy(replies = p.replies.map { r -> if (r.id == key) r.copy(reactions = list) else r })
            }
        }
    }

    // ---- The tip ----

    /** The tip shows when the team asked for a screen other than this one and "Got it" wasn't tapped for this build. */
    private fun showAskIfNeeded() {
        val screen = ReviewAskLogic.screen(setup.openRequests, setup.screenKey) ?: return
        askStore.isDismissed(setup.buildKey) { dismissed ->
            safely("review tip stored") {
                if (!active || dismissed || ask != null) return@safely
                showAsk(screen)
            }
        }
    }

    private fun showAsk(screen: String) {
        val card = ReviewAskCard(context, sheetTheme, screen) { askDismissed() }
        card.visibility = View.GONE
        card.translationZ = card.dpF(12f)
        ask = card
        root.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        card.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            safely("review tip layout") { if (b - t != ob - ot) card.post { safely("review tip place") { reposition() } } }
        }
        updateAsk()
        reposition()
    }

    /** At the bottom, 16 dp from each side and from the safe area's bottom, at most 560 dp wide. */
    private fun placeAsk() {
        val card = ask ?: return
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val safe = root.safeInsets
        val side = root.dp(16)
        val cw = minOf(root.dp(ReviewAskCard.MAX_WIDTH_DP), w - safe.left - safe.right - 2 * side).coerceAtLeast(root.dp(200))
        if (card.layoutParams.width != cw) {
            card.layoutParams = (card.layoutParams as FrameLayout.LayoutParams).apply { width = cw }
        }
        val ch = card.height.takeIf { it > 0 } ?: run {
            card.measure(View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
            card.measuredHeight
        }
        card.translationX = safe.left + (w - safe.left - safe.right - cw) / 2f
        card.translationY = (h - safe.bottom - side - ch).toFloat()
    }

    /** "Got it": the tip goes, for this build, kept on the device. */
    private fun askDismissed() {
        val card = ask ?: return
        if (!active) return
        askStore.dismiss(setup.buildKey)
        ask = null
        root.removeView(card)
        emit(PintivEvent.BUILD_REVIEW_ASK_DISMISSED, PintivEventProperties.NONE)
        reposition()
    }

    /** Back: an open review thread closes first. True when one was open. */
    fun onBack(): Boolean {
        if (picker.close()) return true
        if (thread == null) return false
        closeThread()
        return true
    }

    // ---- Debug API ----

    val pinCount: Int get() = pins.size
    val isThreadOpen: Boolean get() = thread != null
    val isAskShowing: Boolean get() = ask?.visibility == View.VISIBLE
    val askTitle: String? get() = ask?.title?.text?.toString()
    val threadMessageCount: Int get() = thread?.messageCount ?: -1
    val isReplyFailed: Boolean get() = thread?.isReplyFailed == true
    fun threadReactions(which: String): List<String> = thread?.reactionsShown(which).orEmpty()
    fun typeReply(text: String): Boolean = thread?.let { it.typeReply(text); true } ?: false

    /** "pin<n>" (from 0, the server's order), "gotIt", "thread<Control>" ([ReviewThreadCard.control]). */
    fun controlCenterOnScreen(name: String): IntArray? {
        val v: View = when {
            name == "gotIt" -> ask?.gotIt
            name.startsWith("pin") && name.removePrefix("pin").toIntOrNull() != null -> markers.getOrNull(name.removePrefix("pin").toInt())
            name.startsWith("thread") -> thread?.control(name.removePrefix("thread"))
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }
}
