package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import dev.pintiv.feedback.core.AnchorCapture
import dev.pintiv.feedback.core.AnchorSnapshot
import kotlin.math.hypot

// Nudge the pin before sending. While the comment is written (the dock up on the keyboard), the dropped pin can be held
// and dragged: the keyboard and the text stay, a dashed outline follows the element under the pin, and letting go keeps
// the new spot (`pinNudged`, a count). TalkBack's "Move pin" steps the pin through the elements nearest it. Only the
// frames the view tree had when the screen was captured are read (as the pin's anchor reads them): never text, labels
// or values.

/** A rectangle 0 to 1 across and down the screenshot (as the pin's position is). */
internal data class NRect(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width: Double get() = right - left
    val height: Double get() = bottom - top
    val centerX: Double get() = (left + right) / 2
    val centerY: Double get() = (top + bottom) / 2

    fun contains(x: Double, y: Double): Boolean = x >= left && x < right && y >= top && y < bottom
}

/** What the pin points at, from the view tree's frames when the screen was captured. Pure but for the snapshot. */
internal object PinElements {
    /** An element this big (of the screen's area) or bigger is the screen itself: no outline, no step to it. */
    const val MAX_AREA_FRACTION: Double = 0.6

    /** "Move pin" steps through this many elements at most, nearest first. */
    const val MAX_CANDIDATES: Int = 12

    /** Smaller than this (screenshot pixels) on either side, an element is left out. */
    const val MIN_PIXELS: Double = 4.0

    /** Two elements whose centers are this close (of the screen) are one step. */
    const val SAME_CENTER: Double = 0.01

    /**
     * A snapshot frame (`[left, top, right, bottom, visTop, visBottom]`, 0 to 1) clipped to the screen and to the band its
     * scroll containers show; null when it isn't finite, is smaller than [MIN_PIXELS] of an [imageW] × [imageH]
     * screenshot, or covers [MAX_AREA_FRACTION] of the screen or more.
     */
    fun normalizedRect(frame: DoubleArray, imageW: Int, imageH: Int): NRect? {
        if (frame.size < 4 || imageW <= 0 || imageH <= 0) return null
        for (i in frame.indices) if (!frame[i].isFinite()) return null
        val bandTop = if (frame.size >= 6) frame[4].coerceIn(0.0, 1.0) else 0.0
        val bandBottom = if (frame.size >= 6) frame[5].coerceIn(0.0, 1.0) else 1.0
        val l = frame[0].coerceAtLeast(0.0)
        val r = frame[2].coerceAtMost(1.0)
        val t = maxOf(frame[1], bandTop, 0.0)
        val b = minOf(frame[3], bandBottom, 1.0)
        if ((r - l) * imageW < MIN_PIXELS || (b - t) * imageH < MIN_PIXELS) return null
        if ((r - l) * (b - t) >= MAX_AREA_FRACTION) return null
        return NRect(l, t, r, b)
    }

    /** The element under the pin at ([nx], [ny]): the view its anchor targets, clipped; null when none or the screen. */
    fun under(snapshot: AnchorSnapshot?, nx: Double, ny: Double, imageW: Int, imageH: Int): NRect? {
        if (snapshot == null || !nx.isFinite() || !ny.isFinite() || nx !in 0.0..1.0 || ny !in 0.0..1.0) return null
        val frame = snapshot.elementFrameAt(nx, ny) ?: return null
        return normalizedRect(frame, imageW, imageH)
    }

    /** The elements nearest ([nx], [ny]) for "Move pin" ([ordered]). The snapshot is bounded, and so is this. */
    fun nearby(snapshot: AnchorSnapshot?, nx: Double, ny: Double, imageW: Int, imageH: Int): List<NRect> {
        if (snapshot == null || !nx.isFinite() || !ny.isFinite()) return emptyList()
        val rects = snapshot.elementFrames(AnchorCapture.MAX_VIEWS).mapNotNull { normalizedRect(it, imageW, imageH) }
        return ordered(rects, nx, ny)
    }

    /**
     * [rects] by their centers' distance from ([x], [y]), nearest first (equal distances keep their order), without the
     * ones holding the point and without near-duplicates of a nearer one, at most [MAX_CANDIDATES].
     */
    fun ordered(rects: List<NRect>, x: Double, y: Double): List<NRect> {
        val sorted = rects.filter { !it.contains(x, y) }.sortedBy { hypot(it.centerX - x, it.centerY - y) }
        val out = ArrayList<NRect>()
        for (r in sorted) {
            if (out.any { hypot(it.centerX - r.centerX, it.centerY - r.centerY) < SAME_CENTER }) continue
            out.add(r)
            if (out.size == MAX_CANDIDATES) break
        }
        return out
    }
}

/**
 * "Move pin"'s steps: the elements nearest the pin when the steps began, then around again. A move of another kind (a
 * drag, a tap, a new pin) starts them over ([reset]).
 */
internal class MovePinSteps(private val find: (Double, Double) -> List<NRect>) {
    private var candidates: List<NRect> = emptyList()
    private var index = -1

    /** The next element's rectangle, or null when there's none near ([x], [y]). */
    fun next(x: Double, y: Double): NRect? {
        if (candidates.isEmpty()) {
            candidates = find(x, y)
            index = -1
        }
        if (candidates.isEmpty()) return null
        index = (index + 1) % candidates.size
        return candidates[index]
    }

    fun reset() {
        candidates = emptyList()
        index = -1
    }
}

/** When the pin can be nudged and when that counts. Pure. */
internal object PinNudgeRules {
    /** A held pin drags (and isn't removed) while the comment is written with the dock up, and never while sending. */
    fun canNudge(stage: Stage, hasPin: Boolean, sending: Boolean, drawingFromDock: Boolean, lowered: Boolean): Boolean =
        stage == Stage.COMPOSING && hasPin && !sending && !drawingFromDock && !lowered

    /** The outline shows with a pin down while its comment is open (not while drawing). */
    fun showsOutline(stage: Stage, hasPin: Boolean, drawingFromDock: Boolean): Boolean =
        hasPin && !drawingFromDock && (stage == Stage.COMPOSING || stage == Stage.PINNED)

    /** A drag's end is a nudge (`pinNudged`, once) when the dock was up and the pin ended somewhere else. */
    fun countsDrag(stage: Stage, lowered: Boolean, dragged: Boolean, before: NormalizedPoint?, after: NormalizedPoint?): Boolean =
        stage == Stage.COMPOSING && !lowered && dragged && before != null && after != null && before != after

    /** "Move pin" works, and counts, with a pin down while its comment is open, and never while sending. */
    fun canStep(stage: Stage, hasPin: Boolean, sending: Boolean, drawingFromDock: Boolean): Boolean =
        hasPin && !sending && !drawingFromDock && (stage == Stage.COMPOSING || stage == Stage.PINNED)
}

/**
 * The nudge on the frozen screen: [catcher] (the layer that takes taps above the dock once there's text) hands a touch
 * that starts on the pin to [shot] (where the pin drags), so a tap anywhere else keeps its meaning; draws the outline,
 * the held pin's halo and arrow under the pin; and gives TalkBack its "Move pin". Never touches the keyboard or the
 * comment field. Main thread.
 */
internal class PinNudge(
    context: Context,
    private val session: Session,
    private val shot: ScreenshotView,
    primary: Int,
    private val catcher: View?,
    /** Whether the keyboard is up: the held pin lifts (as the nudge draws it) only then; with it down, the magnifier. */
    private val keyboardUp: () -> Boolean = { true },
    private val onNudged: () -> Unit,
) {
    private val density = context.resources.displayMetrics.density
    private val minTouch = 48f * density
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = primary
        strokeWidth = 2f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    }
    private val haloFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = withAlpha(Color.BLACK, 0.28f) }
    private val haloRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 1.86f * density
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = primary
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val box = RectF()
    private val corner = FloatArray(2)

    /** The element under the pin and the spot it was found for (found again only when the pin moves). */
    private var outline: NRect? = null
    private var outlineFor: NormalizedPoint? = null
    private var outlineSnapshot: AnchorSnapshot? = null

    /** A drag of the pin was seen since its last change. */
    private var sawDrag = false

    /** The catcher's touch now goes to the pin; whether it dragged it. */
    private var claimed = false
    private var claimedDragged = false

    /** "Move pin" moves the pin now (its own change doesn't start the steps over). */
    private var stepping = false
    private val steps = MovePinSteps { x, y -> PinElements.nearby(session.anchors, x, y, imageW(), imageH()) }

    // The touch listener clicks the layer itself for a tap on the pin that didn't drag it (onCatcherTouch).
    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        shot.underPin = { canvas, x, y, dragging -> safely("pin nudge draw") { draw(canvas, x, y, dragging) } }
        shot.liftsPin = { session.stage == Stage.COMPOSING && !session.lowered && keyboardUp() }
        shot.holdKeepsPin = { claimed }
        shot.pinLocked = { session.send?.isBusy == true }
        shot.movePin = { safelyOr("pin nudge move pin", false) { movePin() } }
        catcher?.setOnTouchListener { v, ev -> safelyOr("pin nudge touch", false) { onCatcherTouch(v, ev) } }
    }

    private fun imageW(): Int = session.pins?.width ?: 0
    private fun imageH(): Int = session.pins?.height ?: 0
    private fun sending(): Boolean = session.send?.isBusy == true

    // ---- Touch ----

    private fun onCatcherTouch(v: View, ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            claimed = false
            claimedDragged = false
            val tip = shot.pinTip()
            val dx = v.left + v.translationX - shot.left - shot.translationX
            val dy = v.top + v.translationY - shot.top - shot.translationY
            val canNudge = PinNudgeRules.canNudge(session.stage, session.pins?.hasPin == true, sending(), session.drawingFromDock, session.lowered)
            if (!canNudge || tip == null ||
                !OverlayGeometry.hitsPin(ev.x + dx, ev.y + dy, tip.first, tip.second, shot.pin.width, shot.pin.height, minTouch)
            ) {
                return false
            }
            claimed = true
        }
        if (!claimed) return false
        val copy = MotionEvent.obtain(ev)
        try {
            copy.offsetLocation(v.left + v.translationX - shot.left - shot.translationX, v.top + v.translationY - shot.top - shot.translationY)
            shot.dispatchTouchEvent(copy)
        } finally {
            copy.recycle()
        }
        if (shot.isDraggingPin) claimedDragged = true
        val end = ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL
        if (end) {
            claimed = false
            // A tap on the pin that didn't drag it does what a tap above the dock does.
            if (ev.actionMasked == MotionEvent.ACTION_UP && !claimedDragged) v.performClick()
        }
        return true
    }

    // ---- The pin's changes (from the overlay's listener) ----

    /** The pin's on-screen spot changed (a drag frame, zoom, pan, shift). */
    fun onPinMoved() {
        if (shot.isDraggingPin) sawDrag = true
    }

    /** The pin was placed or moved: [before] and [after] its normalized spots. Counts a nudge drag. */
    fun onPinChanged(isNew: Boolean, viaAccessibility: Boolean, before: NormalizedPoint?, after: NormalizedPoint?) {
        if (!isNew && !viaAccessibility && PinNudgeRules.countsDrag(session.stage, session.lowered, sawDrag, before, after)) onNudged()
        if (!viaAccessibility) sawDrag = false
        if (!stepping) steps.reset()
    }

    // ---- TalkBack ----

    private fun movePin(): Boolean {
        val p = session.pins?.normalized() ?: return false
        if (!PinNudgeRules.canStep(session.stage, true, sending(), session.drawingFromDock)) return false
        val target = steps.next(p.x, p.y) ?: return false
        stepping = true
        val moved = try {
            shot.movePinTo(target.centerX, target.centerY)
        } finally {
            stepping = false
        }
        if (moved) onNudged()
        return moved
    }

    // ---- Drawing ----

    private fun currentOutline(): NRect? {
        val p = session.pins?.normalized() ?: return null
        val snapshot = session.anchors
        if (p != outlineFor || snapshot !== outlineSnapshot) {
            outlineFor = p
            outlineSnapshot = snapshot
            outline = PinElements.under(snapshot, p.x, p.y, imageW(), imageH())
        }
        return outline
    }

    private fun draw(canvas: Canvas, tipX: Float, tipY: Float, dragging: Boolean) {
        if (PinNudgeRules.showsOutline(session.stage, session.pins?.hasPin == true, session.drawingFromDock)) {
            currentOutline()?.let { r ->
                if (shot.normalizedToViewInto(r.left.toFloat(), r.top.toFloat(), corner)) {
                    val l = corner[0]
                    val t = corner[1]
                    if (shot.normalizedToViewInto(r.right.toFloat(), r.bottom.toFloat(), corner)) {
                        val inset = outlinePaint.strokeWidth / 2f
                        box.set(l + inset, t + inset, corner[0] - inset, corner[1] - inset)
                        if (box.width() > 0f && box.height() > 0f) canvas.drawRoundRect(box, 10f * density, 10f * density, outlinePaint)
                    }
                }
            }
        }
        if (dragging && session.stage == Stage.COMPOSING && !session.lowered) {
            // The held pin is lifted: a soft disc behind its head, and a small arrow down to the spot.
            val headY = tipY - shot.pin.height * HEAD_FROM_TIP
            val radius = 22.5f * density
            canvas.drawCircle(tipX, headY, radius, haloFill)
            canvas.drawCircle(tipX, headY, radius, haloRing)
            val top = tipY + 6f * density
            val bottom = tipY + 20f * density
            val wing = 5f * density
            canvas.drawLine(tipX, top, tipX, bottom, arrowPaint)
            canvas.drawLine(tipX - wing, bottom - wing, tipX, bottom, arrowPaint)
            canvas.drawLine(tipX + wing, bottom - wing, tipX, bottom, arrowPaint)
        }
    }

    private companion object {
        /** The pin's head center above its tip, as a fraction of its height (the glyph's circle). */
        const val HEAD_FROM_TIP = 0.58f
    }
}
