@file:OptIn(dev.pintiv.feedback.core.PintivCaptureInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * Scrolling the app in pin mode: the rules, as pure functions and a small state machine, for the JVM tests. A drag (a
 * finger past the touch slop) scrolls whatever scrolls under it in the app, pin mode staying on; when the finger is up
 * and the scroll has settled, pin mode freezes the screen again where it now is. The stepper and the edge markers
 * scroll the app themselves to bring a pin near the middle of the screen. Nothing here throws.
 */
internal object PinScrollRules {
    /** The scroll has settled once nothing moved for this long with the finger up (ms). */
    const val SETTLE_MILLIS: Long = 150

    /**
     * A scroll whose content keeps moving after the finger lifted (a long fling, an app that animates on its own) is
     * taken as settled this long after the lift, so pin mode always comes back (ms).
     */
    const val TAIL_MILLIS: Long = 3_000

    /** pintiv's own scroll (the stepper, a marker): one stroke's length, as a share of the band it scrolls in. */
    const val STROKE_SHARE: Float = 0.6f

    /** The most strokes one of pintiv's own scrolls takes (a pin far away comes nearer each time). */
    const val MAX_STROKES: Int = 12

    /** How long one stroke of pintiv's own scroll moves, when motion is on (ms). */
    const val STROKE_MILLIS: Long = 240

    /** How long the stroke's finger rests before it lifts, so the app sees no fling (ms). */
    const val REST_MILLIS: Long = 120

    /** A pin this close to the middle (as a share of the band's height) isn't scrolled to. */
    const val CENTERED_SHARE: Float = 0.08f

    /**
     * Whether a drag in pin mode scrolls the app: while placing, before a pin drops (a waiting pin's sheet is open:
     * no), with the drawing tools closed and nothing drawn or hidden on the frozen screen, and no thread, filters or
     * sample card open over it.
     */
    fun canScroll(stage: Stage, hasPin: Boolean, toolboxOpen: Boolean, hasMarks: Boolean, hasMasks: Boolean, panelOpen: Boolean): Boolean =
        stage == Stage.PLACING && !hasPin && !toolboxOpen && !hasMarks && !hasMasks && !panelOpen

    /** The axis a scroll mostly went: `x` (across) or `y` (up and down; a tie is `y`). */
    fun axisOf(dx: Float, dy: Float): String = if (abs(dx) > abs(dy)) "x" else "y"

    /** How far the content moves (pixels, positive down) to bring [pinY] to the middle of [top] to [bottom]. */
    fun toMiddle(pinY: Float, top: Float, bottom: Float): Float = (top + bottom) / 2f - pinY

    /** Whether [pinY] is near enough the middle of [top] to [bottom] already. */
    fun isCentered(pinY: Float, top: Float, bottom: Float): Boolean =
        bottom > top && abs(toMiddle(pinY, top, bottom)) <= (bottom - top) * CENTERED_SHARE

    /**
     * The finger's strokes (pixels, positive down) that move the content by [distance] in a band [band] pixels high:
     * each at most [STROKE_SHARE] of it, at most [MAX_STROKES]; none under [minimum] (the app's touch slop would make
     * it a tap).
     */
    fun strokes(distance: Float, band: Float, minimum: Float): List<Float> {
        if (!distance.isFinite() || !band.isFinite() || band <= 0f || abs(distance) < minimum) return emptyList()
        val most = band * STROKE_SHARE
        if (most < minimum) return emptyList()
        val out = ArrayList<Float>()
        var left = distance
        while (abs(left) >= minimum && out.size < MAX_STROKES) {
            val step = if (abs(left) > most) most * Math.signum(left) else left
            out.add(step)
            left -= step
        }
        return out
    }

    /** Where a stroke's finger is at [t] (0 to 1 of its time): eased in and out. */
    fun ease(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    /**
     * A pin's place for the order: above the screen (-1), on it (0, at [y] then [x]) or below it (1); off screen, [y] is
     * where it is in the content when known (its list row, or its y), else 0.
     */
    class Slot(val number: Int, val where: Int, val x: Double = 0.0, val y: Double = 0.0)

    /**
     * The pins in screen order, top to bottom: those above the screen, then those on it (by height, then across), then
     * those below (each by where it is in the content, when known); the pin's number breaks ties. Returns the indexes of [slots] in that order.
     */
    fun screenOrder(slots: List<Slot>): IntArray {
        val cmp = Comparator<Int> { a, b ->
            val sa = slots[a]
            val sb = slots[b]
            when {
                sa.where != sb.where -> sa.where.compareTo(sb.where)
                sa.y != sb.y -> sa.y.compareTo(sb.y)
                sa.where == 0 && sa.x != sb.x -> sa.x.compareTo(sb.x)
                else -> sa.number.compareTo(sb.number)
            }
        }
        return slots.indices.sortedWith(cmp).toIntArray()
    }

    /** The stepper's place at rest: the topmost pin on screen's place in [order], or -1 when none is on screen. */
    fun restPlace(order: IntArray, slots: List<Slot>): Int = order.indexOfFirst { slots.getOrNull(it)?.where == 0 }

    /** The pin an edge marker leads to: the nearest above the screen (the last above), or below it (the first below). */
    fun nearest(order: IntArray, slots: List<Slot>, above: Boolean): Int {
        val wanted = if (above) -1 else 1
        val inDir = order.filter { slots.getOrNull(it)?.where == wanted }
        return (if (above) inDir.lastOrNull() else inDir.firstOrNull()) ?: -1
    }
}

/**
 * When a scroll has settled: the finger is up and nothing moved for [PinScrollRules.SETTLE_MILLIS] (by the frames'
 * signatures, when they ever changed; else by the app's frames themselves, as Compose content has no view that
 * moves), or [PinScrollRules.TAIL_MILLIS] after the lift. Main thread.
 */
internal class ScrollSettle(private val scheduler: Scheduler, private val clock: Clock, private val onSettled: () -> Unit) {
    var isActive: Boolean = false
        private set
    var isFingerDown: Boolean = false
        private set
    private var upAt = 0L
    private var lastFrame = 0L
    private var lastChange = 0L
    private var lastSignature: Long? = null
    private var signatureMoved = false
    private val check = Runnable { evaluate() }

    /** A scroll began (the finger is down, or pintiv's own scroll started with [fingerDown] false). */
    fun start(fingerDown: Boolean) {
        val now = clock.nowMillis()
        isActive = true
        isFingerDown = fingerDown
        upAt = now
        lastFrame = now
        lastChange = now
        lastSignature = null
        signatureMoved = false
        scheduler.cancel(check)
        if (!fingerDown) schedule(PinScrollRules.SETTLE_MILLIS)
    }

    fun fingerDown() {
        if (!isActive) return
        isFingerDown = true
        scheduler.cancel(check)
    }

    fun fingerUp() {
        if (!isActive) return
        isFingerDown = false
        upAt = clock.nowMillis()
        schedule(PinScrollRules.SETTLE_MILLIS)
    }

    /**
     * The app drew a frame; [signature] sums up where the content is now. [reliable]: the signature comes from the
     * scrolling views under the finger, so frames that change nothing (a scrollbar fading) don't count as motion;
     * else (a Compose screen, pintiv's own scroll) every frame does.
     */
    fun frame(signature: Long, reliable: Boolean = true) {
        if (!isActive) return
        val now = clock.nowMillis()
        lastFrame = now
        if (!reliable) {
            signatureMoved = true
            lastChange = now
            lastSignature = signature
            return
        }
        val last = lastSignature
        if (last != null && last != signature) {
            signatureMoved = true
            lastChange = now
        }
        lastSignature = signature
    }

    /** Ends it without settling (pin mode closed). */
    fun cancel() {
        isActive = false
        isFingerDown = false
        scheduler.cancel(check)
    }

    private fun schedule(ms: Long) {
        scheduler.cancel(check)
        scheduler.postDelayed(check, ms.coerceAtLeast(16))
    }

    private fun evaluate() {
        if (!isActive || isFingerDown) return
        val now = clock.nowMillis()
        val moved = maxOf(if (signatureMoved) lastChange else lastFrame, upAt)
        val quiet = now - moved
        if (quiet >= PinScrollRules.SETTLE_MILLIS || now - upAt >= PinScrollRules.TAIL_MILLIS) {
            isActive = false
            onSettled()
        } else {
            schedule(minOf(PinScrollRules.SETTLE_MILLIS - quiet, PinScrollRules.TAIL_MILLIS - (now - upAt)))
        }
    }
}

/**
 * A point in the app followed while it scrolls: the deepest view shown under it when the scroll began, and how far that
 * view has moved since (window pixels). When the view goes (a list reused its row for another, or it was removed), the
 * point goes on with its scroll containers (the scrolling views it was in): by as much as their scroll offsets
 * changed. Views only (a Compose screen is one view: its points don't move by this).
 */
internal class ViewPoint private constructor(view: View?, private val row: View?, private val list: View?, private val position: Int, scrollers: List<View>) {
    private val ref = view?.let { WeakReference(it) }
    private val scrollers = scrollers.map { WeakReference(it) }
    private val start = IntArray(2).also { view?.getLocationInWindow(it) }
    private val now = IntArray(2)
    var dx: Int = 0
        private set
    var dy: Int = 0
        private set

    /** The view itself went: the point follows its scroll containers from here. */
    var lost: Boolean = view == null
        private set
    private var lostDx = 0
    private var lostDy = 0
    private var lostOffset: LongArray? = if (view == null) offsets() else null

    /** Whether it's in a scrolling view (so its scroll offsets say whether the content still moves). */
    val hasScroller: Boolean = scrollers.isNotEmpty()

    /** Reads where the point is now; false when neither its view nor a scroll container of it can say. */
    fun update(): Boolean {
        if (!lost) {
            val v = ref?.get()
            if (v != null && v.isAttachedToWindow && v.isShown && (row == null || list == null || rowPosition(list, row) == position)) {
                v.getLocationInWindow(now)
                dx = now[0] - start[0]
                dy = now[1] - start[1]
                return true
            }
            lost = true
            lostDx = dx
            lostDy = dy
            lostOffset = offsets()
        }
        val base = lostOffset ?: return false
        val off = offsets() ?: return false
        // The content moves the other way from the scroll offset.
        dx = lostDx - (off[0] - base[0]).toInt()
        dy = lostDy - (off[1] - base[1]).toInt()
        return true
    }

    /** Where the point's scroll containers are scrolled to, summed ([x, y], pixels), or null when none is left. */
    private fun offsets(): LongArray? {
        if (scrollers.isEmpty()) return null
        var x = 0L
        var y = 0L
        var any = false
        for (r in scrollers) {
            val v = r.get() ?: continue
            if (!v.isAttachedToWindow) continue
            any = true
            val o = scrollOffset(v)
            x += o[0]
            y += o[1]
        }
        return if (any) longArrayOf(x, y) else null
    }

    /** A signature of where the point and its scroll containers are now (it changes while the content moves). */
    fun signature(): Long {
        update()
        val off = offsets()
        return ((dx.toLong() * 31 + dy) * 31 + (off?.get(0) ?: 0)) * 31 + (off?.get(1) ?: 0)
    }

    companion object {
        /** The deepest shown view at ([x], [y]) (window pixels) in [root], or null when it's only [root] itself. */
        fun at(root: View, x: Float, y: Float): ViewPoint? = hit(root, x, y, keepView = true)

        /**
         * Only the scroll containers at ([x], [y]): a point that isn't on screen (a pin scrolled away) moves by as much
         * as they scroll. Null when there's none.
         */
        fun scrollersAt(root: View, x: Float, y: Float): ViewPoint? = hit(root, x, y, keepView = false)?.takeIf { it.hasScroller }

        private fun hit(root: View, x: Float, y: Float, keepView: Boolean): ViewPoint? = try {
            var v: View = root
            var row: View? = null
            var list: View? = null
            val scrollers = ArrayList<View>()
            val loc = IntArray(2)
            while (v is ViewGroup) {
                if (v !== root && isScroller(v) && scrollers.size < MAX_SCROLLERS) scrollers.add(v)
                var next: View? = null
                for (i in v.childCount - 1 downTo 0) {
                    val c = v.getChildAt(i) ?: continue
                    if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
                    c.getLocationInWindow(loc)
                    if (x >= loc[0] && x < loc[0] + c.width && y >= loc[1] && y < loc[1] + c.height) {
                        next = c
                        break
                    }
                }
                if (next == null) break
                if (rowPosition(v, next) >= 0) {
                    row = next
                    list = v
                }
                v = next
            }
            when {
                !keepView -> ViewPoint(null, null, null, -1, scrollers)
                v === root -> null
                else -> ViewPoint(v, row, list, if (row != null && list != null) rowPosition(list, row) else -1, scrollers)
            }
        } catch (_: Throwable) {
            null
        }

        /**
         * Whether something at ([x], [y]) (window pixels) in [root] may scroll: a scrolling view, or a Compose screen
         * (its scrollables aren't views). False on a screen with nothing to scroll there.
         */
        fun scrollsAt(root: View, x: Float, y: Float): Boolean = try {
            var v: View = root
            val loc = IntArray(2)
            var found = false
            while (!found) {
                if (v !== root && (isScroller(v) || dev.pintiv.feedback.core.PintivTapSources.isComposeHost(v))) found = true
                val g = v as? ViewGroup ?: break
                var next: View? = null
                for (i in g.childCount - 1 downTo 0) {
                    val c = g.getChildAt(i) ?: continue
                    if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
                    c.getLocationInWindow(loc)
                    if (x >= loc[0] && x < loc[0] + c.width && y >= loc[1] && y < loc[1] + c.height) {
                        next = c
                        break
                    }
                }
                v = next ?: break
            }
            found
        } catch (_: Throwable) {
            true
        }

        /** The most scroll containers followed for one point (nested lists). */
        private const val MAX_SCROLLERS = 6

        /** A view that scrolls its content: the platform's and AndroidX's scrolling views, or one that can scroll now. */
        private fun isScroller(v: View): Boolean = v is android.widget.ScrollView || v is android.widget.HorizontalScrollView ||
            dev.pintiv.feedback.core.PintivTapSources.isRecyclerView(v) ||
            v.canScrollVertically(1) || v.canScrollVertically(-1) || v.canScrollHorizontally(1) || v.canScrollHorizontally(-1)

        /** [v]'s scroll offset ([x, y], pixels): a RecyclerView's computed one (it never sets scrollX/Y), else scrollX/Y. */
        private fun scrollOffset(v: View): LongArray = try {
            if (dev.pintiv.feedback.core.PintivTapSources.isRecyclerView(v)) {
                val c = v.javaClass
                val ox = (c.getMethod("computeHorizontalScrollOffset").invoke(v) as? Int) ?: 0
                val oy = (c.getMethod("computeVerticalScrollOffset").invoke(v) as? Int) ?: 0
                longArrayOf(ox.toLong(), oy.toLong())
            } else {
                longArrayOf(v.scrollX.toLong(), v.scrollY.toLong())
            }
        } catch (_: Throwable) {
            longArrayOf(v.scrollX.toLong(), v.scrollY.toLong())
        }

        /** [child]'s adapter position when [list] is a RecyclerView (read by reflection), else -1. */
        private fun rowPosition(list: View, child: View): Int = try {
            if (!dev.pintiv.feedback.core.PintivTapSources.isRecyclerView(list)) {
                -1
            } else {
                (list.javaClass.getMethod("getChildAdapterPosition", View::class.java).invoke(list, child) as? Int) ?: -1
            }
        } catch (_: Throwable) {
            -1
        }
    }
}

/**
 * Pin mode's scrolls of the app, on the main thread. A drag on the frozen screen goes on to the app's window (its first
 * touch replayed, then each move), so whatever scrolls under the finger scrolls, nested scrolling included; the app's
 * frames are followed while it moves (pins move with their content) until it settles, and [Host.onSettled] freezes
 * the screen again. pintiv's own scroll (the stepper, a marker) is a slow drag of its own, so a View list and a Compose
 * list scroll the same way and stop at their ends. Touches never reach pintiv's own Window.Callback proxies (they go
 * straight to the app's views). Every failure is caught and dropped.
 */
internal class PinModeScroll(activity: Activity, private val host: Host, scheduler: Scheduler, clock: Clock) {
    interface Host {
        /** The scroll began: the frozen screen gives way to the live app under the tint. */
        fun onLiveStarted()

        /** The app drew a frame while it moves: the pins follow; returns a signature of where they and the content are. */
        fun onLiveFrame(): Long

        /** A scroll of the person's ended (it settled, or another drag began): counted, with the way it mostly went. */
        fun onCounted(axis: String)

        /** It settled: the screen freezes again. */
        fun onSettled()
    }

    private val activityRef = WeakReference(activity)
    private val settle = ScrollSettle(scheduler, clock) { safely("pin scroll settled") { settled() } }
    private var listening: ViewTreeObserver? = null
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        safely("pin scroll frame") {
            if (settle.isActive) {
                val pins = host.onLiveFrame()
                val t = touched
                // The scrolling views under the finger say when the content stops; without one, the app's frames do.
                if (t != null && t.hasScroller) settle.frame(t.signature()) else settle.frame(pins, reliable = false)
            }
        }
        true
    }

    /** The scroll is the person's (a drag): counted once it settles, with its axis. */
    private var userScroll = false
    private var axisDx = 0f
    private var axisDy = 0f
    private var forwarding = false
    private var released = false

    /** pintiv's own scroll running now: its strokes, and what runs once it settled. */
    private var own: OwnScroll? = null

    /** The scroll's touched views (the deepest under the finger and its parents): their scroll offsets sum up motion. */
    private var touched: ViewPoint? = null

    /** A scroll is running (the finger down, a fling, or pintiv's own) and the screen isn't frozen. */
    val isLive: Boolean get() = settle.isActive || own != null

    val isFingerDown: Boolean get() = forwarding

    private fun window() = activityRef.get()?.window

    private fun decor(): View? = try {
        window()?.peekDecorView()
    } catch (_: Throwable) {
        null
    }

    /**
     * The person's drag crossed the slop: [down] (the gesture's first touch) and [move] go on to the app, in the
     * overlay's view coordinates of [from]. False when the app's window can't take them.
     */
    fun beginDrag(from: View, down: MotionEvent, move: MotionEvent): Boolean {
        if (released || own != null) return false
        val d = decor() ?: return false
        // A drag during the last one's fling: that one is counted now (one count per drag).
        if (settle.isActive && userScroll) {
            userScroll = false
            host.onCounted(axis())
        }
        if (!send(from, down)) return false
        forwarding = true
        userScroll = true
        axisDx = 0f
        axisDy = 0f
        touched = ViewPoint.at(d, down.rawX - originX(d), down.rawY - originY(d))
        startLive(fingerDown = true)
        forward(from, move)
        return true
    }

    /** Each later touch of the drag goes on to the app; the lift (or a cancel) lets the scroll settle. */
    fun forward(from: View, ev: MotionEvent) {
        if (!forwarding) return
        if (ev.actionMasked == MotionEvent.ACTION_MOVE && ev.pointerCount == 1) {
            axisDx = ev.rawX
            axisDy = ev.rawY
        }
        send(from, ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            forwarding = false
            settle.fingerUp()
        }
    }

    private var downRawX = 0f
    private var downRawY = 0f

    /** Where the drag mostly went, from its first touch to its last (`x` or `y`). */
    private fun axis(): String = PinScrollRules.axisOf(axisDx - downRawX, axisDy - downRawY)

    private fun send(from: View, ev: MotionEvent): Boolean {
        val w = window() ?: return false
        val d = w.peekDecorView() ?: return false
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            downRawX = ev.rawX
            downRawY = ev.rawY
            axisDx = ev.rawX
            axisDy = ev.rawY
        }
        val copy = MotionEvent.obtain(ev)
        return try {
            // From the overlay view's coordinates to the app's window: the same screen point.
            val loc = IntArray(2)
            from.getLocationOnScreen(loc)
            copy.offsetLocation(loc[0] - originX(d), loc[1] - originY(d))
            w.superDispatchTouchEvent(copy)
            true
        } catch (t: Throwable) {
            UiLog.d("pin scroll touch: ${t.javaClass.simpleName}")
            false
        } finally {
            copy.recycle()
        }
    }

    private fun originX(d: View): Float = IntArray(2).also { d.getLocationOnScreen(it) }[0].toFloat()
    private fun originY(d: View): Float = IntArray(2).also { d.getLocationOnScreen(it) }[1].toFloat()

    private fun startLive(fingerDown: Boolean) {
        val wasLive = settle.isActive
        settle.start(fingerDown)
        if (listening == null) {
            try {
                val vto = decor()?.viewTreeObserver
                if (vto != null && vto.isAlive) {
                    vto.addOnPreDrawListener(preDraw)
                    listening = vto
                }
            } catch (_: Throwable) {
                listening = null
            }
        }
        if (!wasLive) host.onLiveStarted()
    }

    private fun stopListening() {
        try {
            listening?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
            decor()?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
        } catch (_: Throwable) {
        }
        listening = null
    }

    private fun settled() {
        stopListening()
        touched = null
        val o = own
        if (o != null && !o.done && o.index < o.strokes.size && !released) {
            // pintiv's own scroll: its next stroke.
            startLive(fingerDown = true)
            o.next()
            return
        }
        val counted = userScroll
        userScroll = false
        own = null
        if (counted) host.onCounted(axis())
        host.onSettled()
        o?.then?.invoke()
    }

    // ---- pintiv's own scroll ----

    /**
     * Scrolls the app by [distance] pixels down (the content; negative brings what's below up), by drags at ([x], from
     * the middle of [top] to [bottom]) window pixels of the app's; [then] runs once it settled and the screen froze again
     * (also when nothing could scroll). [animate]: false for Remove animations (each stroke at once).
     */
    fun scrollBy(
        x: Float,
        top: Float,
        bottom: Float,
        distance: Float,
        minimum: Float,
        animate: Boolean,
        user: Boolean,
        then: () -> Unit,
    ): Boolean {
        if (released || forwarding || settle.isActive || own != null) return false
        val strokes = PinScrollRules.strokes(distance, bottom - top, minimum * 2f)
        if (strokes.isEmpty()) return false
        val o = OwnScroll(x, (top + bottom) / 2f, strokes, animate, then)
        own = o
        // TalkBack's scroll is the person's (counted, up and down); the stepper's and the markers' are pintiv's.
        userScroll = user
        downRawX = 0f
        downRawY = 0f
        axisDx = 0f
        axisDy = distance
        startLive(fingerDown = true)
        o.next()
        return true
    }

    private inner class OwnScroll(
        val x: Float,
        val middle: Float,
        val strokes: List<Float>,
        val animate: Boolean,
        val then: () -> Unit,
    ) {
        var index = 0
        var done = false

        /** A stroke's finger is down in the app (its DOWN sent, its UP not yet). */
        var fingerInApp = false
            private set
        var downTime = 0L
            private set
        private var startedAt = 0L
        private var fromY = 0f
        private var toY = 0f
        private val frame = Choreographer.FrameCallback { safely("pin own scroll frame") { tick() } }

        fun next() {
            val dist = strokes.getOrNull(index)
            if (dist == null || released) {
                done = true
                settle.fingerUp()
                return
            }
            index++
            // The finger moves the content: from half a stroke before the middle to half a stroke past it.
            fromY = middle - dist / 2f
            toY = middle + dist / 2f
            downTime = SystemClock.uptimeMillis()
            startedAt = downTime
            settle.fingerDown()
            if (!inject(MotionEvent.ACTION_DOWN, fromY, downTime)) {
                done = true
                settle.fingerUp()
                return
            }
            if (!animate) {
                // Remove animations: the whole stroke in one move, then the rest.
                inject(MotionEvent.ACTION_MOVE, fromY + Math.signum(dist) * minOf(abs(dist), 1f), downTime + 8)
                inject(MotionEvent.ACTION_MOVE, toY, downTime + 16)
                rest(downTime + 16)
                return
            }
            Choreographer.getInstance().postFrameCallback(frame)
        }

        private fun tick() {
            if (released) return
            val now = SystemClock.uptimeMillis()
            val t = (now - startedAt).toFloat() / PinScrollRules.STROKE_MILLIS
            val y = fromY + (toY - fromY) * PinScrollRules.ease(t)
            inject(MotionEvent.ACTION_MOVE, y, now)
            if (t < 1f) {
                Choreographer.getInstance().postFrameCallback(frame)
            } else {
                rest(now)
            }
        }

        /** The finger rests at the end, then lifts: no fling. */
        private fun rest(at: Long) {
            inject(MotionEvent.ACTION_MOVE, toY, at + PinScrollRules.REST_MILLIS / 2)
            inject(MotionEvent.ACTION_MOVE, toY, at + PinScrollRules.REST_MILLIS)
            inject(MotionEvent.ACTION_UP, toY, at + PinScrollRules.REST_MILLIS)
            settle.fingerUp()
        }

        /** Stops it; a stroke's finger still down in the app is cancelled there, so the app's list isn't left mid-drag. */
        fun cancel() {
            done = true
            try {
                Choreographer.getInstance().removeFrameCallback(frame)
            } catch (_: Throwable) {
            }
            if (fingerInApp) inject(MotionEvent.ACTION_CANCEL, toY, SystemClock.uptimeMillis())
        }

        private fun inject(action: Int, y: Float, time: Long): Boolean {
            val w = window() ?: return false
            val ev = MotionEvent.obtain(downTime, time, action, x, y, 0)
            return try {
                ev.source = InputDevice.SOURCE_TOUCHSCREEN
                w.superDispatchTouchEvent(ev)
                when (action) {
                    MotionEvent.ACTION_DOWN -> fingerInApp = true
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> fingerInApp = false
                }
                true
            } catch (t: Throwable) {
                UiLog.d("pin own scroll touch: ${t.javaClass.simpleName}")
                false
            } finally {
                ev.recycle()
            }
        }
    }

    /** pintiv's own scroll ends after the stroke under way (what it scrolls to came on screen). */
    fun stopAfterStroke() {
        own?.let { it.index = it.strokes.size }
    }

    /** Pin mode closed: nothing more is sent or followed (a drag under way is cancelled in the app). */
    fun release() {
        if (released) return
        if (forwarding) {
            try {
                val now = SystemClock.uptimeMillis()
                val ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                window()?.superDispatchTouchEvent(ev)
                ev.recycle()
            } catch (_: Throwable) {
            }
        }
        released = true
        forwarding = false
        own?.cancel()
        own = null
        settle.cancel()
        stopListening()
    }
}

/** The status bar's icon color over pin mode's frozen screen. Pure, for the JVM tests. */
internal object BarIcons {
    /** The samples taken across and down the bar's rows of the screenshot. */
    const val COLUMNS: Int = 16
    const val ROWS: Int = 3

    /** Above this average luminance (0 to 1, the screenshot's pixels under the tint), the icons are dark. */
    const val LIGHT_ABOVE: Double = 0.6

    /** Whether the icons should be dark over [pixels] (ARGB) with [tint] (ARGB, its alpha its strength) drawn on them. */
    fun darkIcons(pixels: IntArray, tint: Int): Boolean {
        if (pixels.isEmpty()) return false
        val a = ((tint ushr 24) and 0xFF) / 255.0
        var sum = 0.0
        for (p in pixels) {
            fun ch(shift: Int, of: Int) = (((p shr shift) and 0xFF) * (1 - a) + ((of shr shift) and 0xFF) * a) / 255.0
            sum += 0.2126 * ch(16, tint) + 0.7152 * ch(8, tint) + 0.0722 * ch(0, tint)
        }
        return sum / pixels.size > LIGHT_ABOVE
    }
}
