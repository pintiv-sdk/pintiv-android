@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class, dev.pintiv.feedback.core.PintivCaptureInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.ActionMode
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.SearchEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.AbsListView
import android.widget.Checkable
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import dev.pintiv.feedback.core.PintivTapNode
import dev.pintiv.feedback.core.PintivTapSources
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.StuckSendEvents
import dev.pintiv.feedback.net.StuckSignal
import dev.pintiv.feedback.net.StuckSignalRules
import dev.pintiv.feedback.net.StuckSignalsDetector
import dev.pintiv.feedback.net.StuckSignalsSender
import dev.pintiv.feedback.net.StuckSignalsStore
import dev.pintiv.feedback.net.StuckTap
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// Where users may get stuck on Android: per screen and app version, the SDK counts rage taps, taps that do nothing and
// going back and forth between two screens, and sends the counts once a day. Counts only: no screenshot, recording,
// text, position or user. It counts only while the app's `usageAnalytics` and `isEnabled` are on and the project's
// config says `stuckSignals: true`; nothing of it runs at launch (it starts with the saved reports' look, once the app
// has been in the foreground 3 s). See "Where users may get stuck" in the install guide.

/** What the coordinator needs of the `Pintiv` object. Main thread unless said otherwise. */
internal interface StuckHost {
    /** `usageAnalytics` and `isEnabled` (any thread). */
    fun consent(): Pair<Boolean, Boolean>

    fun isConfigured(): Boolean

    fun resumedActivity(): Activity?

    /** The screen [activity] shows, as feedback names it (`setScreen`, else the activity's class name). */
    fun screenName(activity: Activity): String

    /** The app's own excluded screens (`excludeScreens`): any thread. */
    fun appExcludedScreens(): Set<String>

    /** pintiv's own UI is on show or opening (feedback, the chooser, the screenshot prompt). */
    fun isFeedbackBusy(): Boolean

    fun isAppInFront(): Boolean

    fun appContext(): Context?
}

/**
 * One tap as the hook saw it before the app handled it: what the 600 ms check compares with. [before] is null when the
 * tapped view doesn't look tappable or the state couldn't be taken (no dead-tap check then).
 */
internal class StuckPendingTap(
    val tap: StuckTap,
    val before: StuckChangeProbe.Snapshot?,
    val activity: WeakReference<Activity>,
    val callback: WeakReference<StuckWindowCallback>,
    /** The packets the app had sent as the finger went down: [StuckDeadTapRule.UNREAD] until read (off the main thread). */
    val packetsAtDown: java.util.concurrent.atomic.AtomicLong,
)

/** Whether a tap did nothing: pure, so its rule is tested on its own. */
internal object StuckDeadTapRule {
    /** The packet count wasn't read yet. */
    const val UNREAD = -2L

    /**
     * A tap did nothing when the state 600 ms later is the state as the finger went down (the same activity, screen,
     * views and window focus, no focus change between), and the app's sent packets were read both times (the device
     * counts them) and didn't change.
     */
    fun isDeadTap(before: StuckChangeProbe.Snapshot?, after: StuckChangeProbe.Snapshot?, packetsAtDown: Long, packetsNow: Long): Boolean =
        before != null && after != null && before == after && packetsAtDown >= 0 && packetsNow >= 0 && packetsAtDown == packetsNow
}

/**
 * What "something changed" means for a tap: another activity or screen, the window's views changed (shown, hidden,
 * faded, moved, scrolled, resized, turned, selected, checked, enabled, their text, image or background replaced, added,
 * removed), a Compose host's semantics changed (a node added, removed, moved or resized, its text, toggle, selection,
 * enabled state, progress or scroll: read by `feedback-compose`, [PintivTapSources]), or the app sent network traffic
 * ([StuckTraffic]). Main thread; bounded ([MAX_VIEWS], [MAX_COMPOSE_NODES]).
 */
internal object StuckChangeProbe {
    /** The most views looked at: past it the state is unknown (no dead tap). */
    const val MAX_VIEWS = 4000

    /** The most Compose semantics nodes looked at, across the window's Compose hosts: past it the state is unknown. */
    const val MAX_COMPOSE_NODES = 4000

    /** A text this long or shorter is compared by its hash too (in memory, never kept). */
    const val SHORT_TEXT = 64

    /**
     * [focus]: whether the activity's window has the focus, and how many times its focus changed ([StuckWindowCallback]):
     * a dialog, a popup menu or a dropdown opens in a window of its own and takes it.
     */
    data class Snapshot(val activity: Int, val screen: String, val views: Long, val focus: Boolean, val focusChanges: Int)

    /** The state of [activity]'s window now, or null when it can't be told within the bounds. */
    fun snapshot(activity: Activity, screen: String, focusChanges: Int): Snapshot? = try {
        val decor = activity.window?.peekDecorView()
        if (decor == null) null else hashViews(decor)?.let { Snapshot(System.identityHashCode(activity), screen, it, decor.hasWindowFocus(), focusChanges) }
    } catch (_: Throwable) {
        null
    }

    /**
     * [root]'s view tree folded into one number (depth first, the views' own properties: never kept, never sent); null
     * past [MAX_VIEWS]. A text or image is folded in as its identity (and a text's length), compared in memory and dropped.
     * A Compose host's content is folded in from its semantics ([composeState]); null past [MAX_COMPOSE_NODES].
     */
    fun hashViews(root: View, composeState: (View, Int) -> LongArray? = ::composeState): Long? {
        var h = 17L
        fun mix(v: Long) {
            h = h * 31 + v
        }
        fun mix(v: Float) = mix(java.lang.Float.floatToIntBits(v).toLong())
        fun mix(v: Boolean) = mix(if (v) 1L else 0L)
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        var count = 0
        var composeNodes = 0
        while (stack.isNotEmpty()) {
            val v = stack.removeLast()
            if (++count > MAX_VIEWS) return null
            mix(System.identityHashCode(v).toLong())
            mix(v.visibility.toLong())
            // To the nearest 5 %: a dimmed or faded view is a change.
            mix(Math.round(v.alpha * 20).toLong())
            mix(v.left.toLong()); mix(v.top.toLong()); mix(v.right.toLong()); mix(v.bottom.toLong())
            mix(v.scrollX.toLong()); mix(v.scrollY.toLong())
            mix(v.translationX); mix(v.translationY); mix(v.scaleX); mix(v.scaleY); mix(v.rotation)
            mix(v.isSelected); mix(v.isActivated); mix(v.isEnabled)
            if (v is Checkable) mix(v.isChecked)
            mix(System.identityHashCode(v.background).toLong())
            // A text by its identity and length only (setText makes a new one; typing changes the length): never its
            // characters, which would copy a long text on the main thread.
            // A short text (a label, a digit typed in place) also by its hash: cheap at that length.
            if (v is TextView) {
                val text = v.text
                mix(System.identityHashCode(text).toLong())
                val length = text?.length ?: -1
                mix(length.toLong())
                if (text != null && length <= SHORT_TEXT) mix(text.hashCode().toLong())
            }
            if (v is ImageView) mix(System.identityHashCode(v.drawable).toLong())
            if (v.visibility != View.VISIBLE) continue
            val g = v as? ViewGroup ?: continue
            // A Compose host draws its nodes itself: its semantics stand for them (when the app has feedback-compose),
            // and its child views aren't walked: Compose's ripple adds views of its own there on a first press, and
            // moves them to each pressed control, which would read as a change on every tap.
            if (PintivTapSources.isComposeHost(g)) {
                val state = composeState(g, MAX_COMPOSE_NODES - composeNodes)
                if (state != null) {
                    // [hash, nodes]; a host whose nodes can't be told (over the cap) makes the whole state unknown.
                    if (state.size < 2 || state[1] < 0) return null
                    mix(state[0])
                    composeNodes += state[1].toInt()
                    continue
                }
            }
            mix(g.childCount.toLong())
            for (i in g.childCount - 1 downTo 0) g.getChildAt(i)?.let { stack.addLast(it) }
        }
        return h
    }

    /**
     * A Compose host's semantics state as [hashViews] folds it in: [hash, nodes looked at], [0, -1] when it can't be told
     * within [maxNodes] (or the source failed), null when the app hasn't `feedback-compose` (nothing to read: the host
     * counts as a view, as before).
     */
    fun composeState(host: View, maxNodes: Int): LongArray? {
        val source = PintivTapSources.forView(host) ?: return null
        if (maxNodes <= 0) return longArrayOf(0, -1)
        // pintiv's own Compose reader: an error there is reported (feedback turns off); the state is unknown then.
        return safelyOr("stuck tap state source", longArrayOf(0, -1)) {
            source.stateHash(host, maxNodes)?.takeIf { it.size >= 2 } ?: longArrayOf(0, -1)
        }
    }
}

/**
 * The app's own network traffic, as the system counts it for this app (`TrafficStats`): a request started shows as
 * packets sent. Read on the coordinator's background thread only. -1 when the device doesn't count it (no dead taps
 * are counted then).
 */
internal object StuckTraffic {
    fun sentPackets(): Long = try {
        android.net.TrafficStats.getUidTxPackets(Process.myUid())
    } catch (_: Throwable) {
        -1L
    }
}

/** The window wrapper's hooks ([StuckWindowCallback]): pintiv's part around a touch event, guarded there. */
internal object StuckTouchHooks : StuckWindowCallback.Hooks {
    override fun isCounting(): Boolean = StuckSignals.isCounting

    override fun before(callback: StuckWindowCallback, event: MotionEvent): Any? = StuckSignals.touchEvent(callback, event)

    override fun after(pending: Any) {
        (pending as? StuckPendingTap)?.let { StuckSignals.tapHandled(it) }
    }
}

/** What a tap hit: its element ID (or null) and whether it looks tappable. Reads IDs and class names, never text. */
internal object StuckTargets {
    /** The most views looked at walking up from the touched one. */
    const val MAX_ANCESTORS = 16

    /** The most levels walked down to find the touched view. */
    const val MAX_DEPTH = 64

    class Target(val element: String?, val looksTappable: Boolean)

    /** The deepest visible view under ([x], [y]) (window pixels) in [root], the topmost first; null when none. */
    fun viewAt(root: View, x: Float, y: Float): View? {
        var current: View = root
        var depth = 0
        val loc = IntArray(2)
        outer@ while (depth++ < MAX_DEPTH) {
            val g = current as? ViewGroup ?: return current
            for (i in g.childCount - 1 downTo 0) {
                val c = g.getChildAt(i) ?: continue
                if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
                c.getLocationInWindow(loc)
                if (x >= loc[0] && x < loc[0] + c.width * c.scaleX && y >= loc[1] && y < loc[1] + c.height * c.scaleY) {
                    current = c
                    continue@outer
                }
            }
            return current
        }
        return current
    }

    /**
     * What a tap on [view] hit: its element (its resource entry name, up to the nearest control, else that control's
     * class, else its own), and whether it looks tappable: a control (a button, a checkbox or switch, or an enabled view
     * with a click listener, but not one as large as most of the window: a root that only blocks clicks; not a text
     * field or selectable text: they react by showing the keyboard or a selection), an image, or a label in a list row.
     * Inside a Compose host, its semantics node under ([x], [y]) (window pixels) by the same rules ([composeTarget]),
     * when the app has `feedback-compose`; without it, a Compose host never looks tappable and gives no element. Never
     * its text or content description.
     */
    fun target(view: View?, windowArea: Long = Long.MAX_VALUE, x: Float = Float.NaN, y: Float = Float.NaN): Target {
        if (view == null) return Target(null, false)
        // Inside Compose: its own nodes by Compose's rules; an Android view inside Compose (`AndroidView`, a ComposeView
        // nested in one) never looks tappable, since the change probe reads Compose's semantics there, not its views.
        composeHostOf(view)?.let { (host, nested) ->
            return if (nested) Target(null, false) else composeTarget(host, x, y, windowArea)
        }
        var resourceName: String? = null
        // The touched view's own name: the only one used when no control is found above it.
        val ownName = entryName(view)?.takeIf { StuckSignalRules.isValidElement(it) }
        var clickable: View? = null
        var inList = false
        var current: View? = view
        var steps = 0
        while (current != null && steps < MAX_ANCESTORS) {
            if (current is EditText || (current is TextView && current.isTextSelectable)) {
                return Target(StuckSignalRules.elementId(resourceName ?: entryName(current), className(current)), false)
            }
            // Names come from the touched view up to the nearest clickable one only: a container's ID (the content
            // frame, the action bar's root) never names what was tapped.
            if (clickable == null) {
                if (resourceName == null) resourceName = entryName(current)?.takeIf { StuckSignalRules.isValidElement(it) }
                if (isControl(current, windowArea)) clickable = current
            }
            val parent = current.parent
            if (parent is AbsListView || isRecycler(parent)) {
                inList = true
                break
            }
            current = parent as? View
            steps++
        }
        val tappable = clickable != null || view is ImageView || (inList && (view is TextView || view is ImageView))
        val element = StuckSignalRules.elementId(if (clickable != null) resourceName else ownName, className(clickable ?: view))
        return Target(element, tappable)
    }

    /** A control: a button, checkbox or switch, or an enabled view with a click listener smaller than most of the window. */
    private fun isControl(v: View, windowArea: Long): Boolean {
        if (!v.isEnabled || !v.isClickable) return false
        if (v is android.widget.Button || v is android.widget.ImageButton || v is android.widget.CompoundButton) return true
        if (!v.hasOnClickListeners()) return false
        return v.width.toLong() * v.height.toLong() < windowArea * 8 / 10
    }

    private fun className(v: View): String {
        var c: Class<*>? = v.javaClass
        var steps = 0
        // An anonymous or local class has no simple name: its nearest named superclass.
        while (c != null && c.simpleName.isEmpty() && steps++ < 8) c = c.superclass
        return c?.simpleName ?: "View"
    }

    private fun entryName(v: View): String? {
        val id = v.id
        if (id == View.NO_ID || id <= 0 || (id ushr 24) == 0x01) return null
        return try {
            v.resources?.getResourceEntryName(id)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isRecycler(parent: Any?): Boolean = PintivTapSources.isRecyclerView(parent)

    private fun isComposeHost(v: View): Boolean = PintivTapSources.isComposeHost(v)

    /** The most levels walked up looking for a Compose host. */
    const val MAX_HOST_LEVELS = 64

    /**
     * The nearest Compose host [view] is in, and whether the tap is inside an Android view within it (deeper than the
     * host's own child views) or within a Compose host nested in another; null outside Compose. Bounded
     * ([MAX_HOST_LEVELS]); past it, taken as nested (not looked at).
     */
    fun composeHostOf(view: View): Pair<View, Boolean>? {
        var host: View? = null
        var nested = false
        var child: View? = null
        var current: View? = view
        var steps = 0
        while (current != null) {
            if (steps++ >= MAX_HOST_LEVELS) return host?.let { it to true }
            if (isComposeHost(current)) {
                if (host == null) {
                    host = current
                    // The host itself, or one of its own child views (the interop container, the ripple's): its nodes.
                    nested = !(current === view || child === view)
                } else {
                    nested = true
                    break
                }
            }
            child = current
            current = current.parent as? View
        }
        return host?.let { it to nested }
    }

    /** The semantics nodes under ([x], [y]) in [host] by [composeTarget]'s rules; nothing without `feedback-compose`. */
    private fun composeTarget(host: View, x: Float, y: Float, windowArea: Long): Target {
        if (x.isNaN() || y.isNaN()) return Target(null, false)
        val source = PintivTapSources.forView(host) ?: return Target(null, false)
        // pintiv's own Compose reader: an error there is reported (feedback turns off); no target then.
        val nodes = safelyOr<List<PintivTapNode>?>("stuck tap source", null) { source.nodesAt(host, x, y, MAX_ANCESTORS + 1) }
        return composeTarget(nodes, windowArea)
    }

    /** The roles that make a node a control whatever its size, as a Button, CheckBox or Switch view is. */
    private val CONTROL_ROLES = setOf("Button", "Checkbox", "Switch", "RadioButton", "Tab", "DropdownList")

    /**
     * The views' rules, for Compose's semantics nodes under a tap ([nodes]: the touched node first, then its parents).
     * Its element: the first valid test tag from the touched node up to the nearest control, else that control's role;
     * with no control, the touched node's own tag, else its role; null when none (counted on the screen only). It looks
     * tappable on a control (an enabled node with a click action: a button, a checkbox, a switch, a clickable row; one
     * with no control role only when smaller than most of the window, as a scrim that only blocks clicks isn't), an
     * image, or a label in a list row (a node with a text whose parent is a lazy list's row). Never on a text field
     * (it reacts with the keyboard). Pure.
     */
    fun composeTarget(nodes: List<PintivTapNode>?, windowArea: Long): Target {
        val touched = nodes?.firstOrNull() ?: return Target(null, false)
        val ownTag = touched.tag?.takeIf { StuckSignalRules.isValidElement(it) }
        var tag: String? = null
        var control: PintivTapNode? = null
        var inList = false
        val last = minOf(nodes.size, MAX_ANCESTORS)
        for (i in 0 until last) {
            val n = nodes[i]
            // A text field shows the keyboard; a control inside one (a clear or show-password button) is that control.
            if (n.textField && control == null) return Target(StuckSignalRules.elementId(tag ?: n.tag, n.role), false)
            if (control == null) {
                if (tag == null) tag = n.tag?.takeIf { StuckSignalRules.isValidElement(it) }
                if (isComposeControl(n, windowArea)) control = n
            }
            // A list's direct children are its rows: the walk stops at the row, as for a RecyclerView.
            if (nodes.getOrNull(i + 1)?.list == true) {
                inList = true
                break
            }
        }
        val image = touched.role == "Image"
        val tappable = control != null || image || (inList && touched.hasText)
        val element = if (control != null) StuckSignalRules.elementId(tag, control.role) else StuckSignalRules.elementId(ownTag, touched.role)
        return Target(element, tappable)
    }

    private fun isComposeControl(n: PintivTapNode, windowArea: Long): Boolean {
        if (!n.enabled || !n.clickable) return false
        if (n.role in CONTROL_ROLES) return true
        return n.area < windowArea * 8 / 10
    }
}

/**
 * Runs Where users may get stuck on the device: turns counting on and off, feeds the taps, screens and sessions to
 * [StuckSignalsDetector], keeps the counts in [StuckSignalsStore] and sends the finished days ([StuckSignalsSender]).
 * Main thread; the disk and the network on its own background thread.
 */
@OptIn(PintivInternalApi::class)
internal object StuckSignals {
    /** How long after a tap on something that looks tappable the app has to change something. */
    const val DEAD_TAP_WAIT_MILLIS = 600L

    /** After a tap that changed nothing in 600 ms: how much longer the screen must stay before it counts. */
    const val CONFIRM_WAIT_MILLIS = 1_000L

    /** The longest a tap may move (dp) and still be a tap. */
    const val TAP_SLOP_DP = 12f

    /** The longest a tap may last. */
    const val TAP_DURATION_MILLIS = 800L

    /** How soon new counts are written after they change. */
    const val SAVE_DELAY_MILLIS = 30_000L

    /** How long a look waits for a config it asked for. */
    const val CONFIG_WAIT_MILLIS = 12_000L

    /** Read by the hook on every touch event: whether counting is on. */
    @Volatile
    var isCounting: Boolean = false
        private set

    // Seams (tests replace them).
    var host: StuckHost? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    var postDelayed: (Long, Runnable) -> Unit = { d, r -> main.postDelayed(r, d) }
    var postMain: (Runnable) -> Unit = { r -> main.post(r) }
    var background: (Runnable) -> Unit = { r ->
        try {
            executor.execute { safely("stuck signals") { r.run() } }
        } catch (_: Throwable) {
        }
    }
    var uptime: () -> Long = { SystemClock.uptimeMillis() }
    var wallNow: () -> Long = { System.currentTimeMillis() }

    /** Whether a config fetched since said false (or a batch was refused). Debug builds' samples replace it. */
    var offInMemory: () -> Boolean = { PintivNetwork.stuckSignalsOffInMemory() }

    /** Unit tests set it to run the look (the real process never sees it false). */
    var lookAllowed: () -> Boolean = { android.os.Build.FINGERPRINT != "robolectric" }

    private val executor by lazy {
        ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, LinkedBlockingQueue(64)) { r ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                r.run()
            }, "pintiv-stuck").apply { isDaemon = true }
        }.apply { rejectedExecutionHandler = ThreadPoolExecutor.DiscardPolicy() }
    }

    @Volatile
    private var storeInstance: StuckSignalsStore? = null

    /** The counts (made with the first look, its folder only then). Tests set their own. */
    var store: StuckSignalsStore
        get() = storeInstance ?: synchronized(this) {
            storeInstance ?: StuckSignalsStore.forApp(host?.appContext()).also { storeInstance = it }
        }
        set(value) {
            storeInstance = value
        }

    private var detector = StuckSignalsDetector()

    /** The project and API the counts are kept for (set when counting turns on). */
    private var countingScope: String? = null

    /** The app's version and build (read once, on the background thread). */
    @Volatile
    private var versions: Pair<String?, String?>? = null

    private val wrapped = ArrayList<WeakReference<StuckWindowCallback>>()

    private class TouchStart(
        val x: Float,
        val y: Float,
        val timeMillis: Long,
        val screen: String?,
        val element: String?,
        val before: StuckChangeProbe.Snapshot?,
        val packets: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong(StuckDeadTapRule.UNREAD),
    )

    private var touchStart: TouchStart? = null
    private var multiTouch = false
    private var saveScheduled = false

    /** Bumped whenever counting turns off: a check scheduled before it does nothing. */
    private var generation = 0

    /** A look (load, config, send) is running. */
    private var looking = false

    /** What the last finger going down and the last 600 ms check cost on the main thread, in microseconds (debug logs). */
    @Volatile
    var lastDownMicros: Long = 0
        private set

    @Volatile
    var lastCheckMicros: Long = 0
        private set

    /**
     * Counts dropped (consent withdrawn, `reset()`, another project) before this process read its file: the next look
     * deletes the file before reading it, so an earlier launch's counts never come back. Main thread.
     */
    private var dropPending = false

    /** The project's excluded screens as the last look found them (the config in memory, else the kept one). */
    @Volatile
    private var projectExcluded: Set<String> = emptySet()

    /** Reads the app's sent packets for the dead-tap checks: its own thread, never behind a look's waits. Tests replace it. */
    var probe: (Runnable) -> Unit = { r ->
        try {
            probeExecutor.execute { safely("stuck signals") { r.run() } }
        } catch (_: Throwable) {
        }
    }

    private val probeExecutor by lazy {
        ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, LinkedBlockingQueue(32)) { r ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                r.run()
            }, "pintiv-stuck-probe").apply { isDaemon = true }
        }.apply { rejectedExecutionHandler = ThreadPoolExecutor.DiscardPolicy() }
    }

    // --- Turning on and off ---

    /**
     * The saved reports' look (the app in the foreground 3 s, or feedback opening): the counts are read, the config
     * asked for once a day, finished days sent, and counting turned on or off. Main thread.
     */
    fun gateLooked() {
        val h = host ?: return
        if (looking || !lookAllowed()) return
        val (usage, enabled) = h.consent()
        if (!usage || !enabled || !h.isConfigured()) {
            stop(dropping = true, fromLook = true)
            return
        }
        looking = true
        val store = store
        // Dropped before this process read the file: it's deleted, never read (the save below writes the deletion).
        if (dropPending) store.dropAll()
        dropPending = false
        val lookScope = PintivNetwork.stuckScopeId()
        val context = h.appContext()
        background(Runnable {
            var on = false
            try {
                if (versions == null) versions = readVersions(context)
                store.load()
                store.save()
                projectExcluded = PintivNetwork.stuckExcludedScreens()
                if (!PintivNetwork.stuckSignalsState().fresh) PintivNetwork.fetchConfigForStuckSignals(CONFIG_WAIT_MILLIS)
                on = PintivNetwork.stuckSignalsState().on
                if (on) {
                    val scope = PintivNetwork.stuckScopeId()
                    val result = StuckSignalsSender.sendDue(
                        store = store,
                        scope = scope,
                        poster = PintivNetwork.stuckPoster(),
                        nowMillis = wallNow,
                        isCurrent = { PintivNetwork.stuckScopeId() == scope },
                        consent = { h.consent() },
                        excluded = { h.appExcludedScreens() + PintivNetwork.stuckExcludedScreens() },
                        isNetworkUsable = { isNetworkUsable(context) },
                        events = usageEvents,
                    )
                    if (result == StuckSignalsSender.Result.STOP && scope != null) {
                        PintivNetwork.stuckSignalsRefused(scope)
                        on = false
                    }
                }
            } finally {
                val turnOn = on
                postMain(Runnable {
                    safely("stuck signals") {
                        looking = false
                        apply(turnOn, lookScope)
                    }
                })
            }
        })
    }

    /** pintiv's usage counts of the sends (`stuckSignalsSent`, `stuckSignalsDropped`): counts only. */
    private val usageEvents = object : StuckSendEvents {
        override fun sent(screens: Int) {
            PintivNetwork.recordUsage("stuckSignalsSent", mapOf("count" to screens), wallNow())
        }

        override fun dropped(reason: String) {
            PintivNetwork.recordUsage("stuckSignalsDropped", mapOf("reason" to reason), wallNow())
        }
    }

    /**
     * `configure`'s `usageAnalytics` or `isEnabled` changed: off at once (and what was counted dropped) when the consent
     * is gone. Turning it back on waits for the next look. Main thread.
     */
    fun settingsChanged() {
        val (usage, enabled) = host?.consent() ?: return
        if (!usage || !enabled) {
            stop(dropping = true)
            dropPending = true
        }
    }

    /** Another project or API, or `reset()`: the counts were the old one's (or the person's before). Main thread. */
    fun projectChanged() {
        stop(dropping = true)
        dropPending = true
        // reset() or another project, asked for by the app: the file goes now too (on the disk thread), so a process
        // ended before the next look never brings the counts back. Making the store touches no disk.
        if (storeInstance == null && host?.appContext() != null) {
            val s = store
            s.dropAll()
            background(Runnable { s.save() })
        }
    }

    /** Deletes the kept settings (`pintiv_stuck_signals.xml`): run on the disk thread. Tests replace it. */
    var clearSettings: () -> Unit = { PintivNetwork.clearStuckSignalSettings() }

    /**
     * A full `Pintiv.reset()`: counting stops, what was counted goes (the file too: [projectChanged]) and so do the kept
     * settings (on the disk thread, after the counts' file), so nothing of Where users may get stuck is left on the
     * device. The next look asks the API again. Main thread.
     */
    fun reset() {
        projectChanged()
        background(Runnable { safely("stuck signals settings") { clearSettings() } })
    }

    /** Turns counting on when the look found it on for [lookScope], still the current project and API. */
    private fun apply(on: Boolean, lookScope: String?) {
        val h = host ?: return
        val (usage, enabled) = h.consent()
        if (!on || !usage || !enabled || !h.isConfigured()) {
            // The config said false (or consent went meanwhile): counting stops, unsent counts go.
            stop(dropping = true, fromLook = true)
            return
        }
        // pintiv turned off after an error of its own while the look ran: counting stays off.
        if (UiFailSafe.isTripped) return
        // Another project or API configured during the look: its own look decides.
        val scope = PintivNetwork.stuckScopeId()
        if (isCounting || scope == null || scope != lookScope) return
        isCounting = true
        countingScope = scope
        detector = StuckSignalsDetector()
        h.resumedActivity()?.let { activityResumed(it) }
        UiLog.d("stuck signals: counting")
    }

    /**
     * Stops counting; [dropping] also forgets every count not sent (in memory and on disk). [fromLook]: the look decided
     * it, so a file from an earlier launch is deleted too even when this process never read it (never at `configure`:
     * nothing of this runs at launch). Main thread.
     */
    fun stop(dropping: Boolean, fromLook: Boolean = false) {
        val was = isCounting
        isCounting = false
        generation++
        touchStart = null
        detector.endSession()
        unwrapAll()
        if (dropping) {
            val s = storeInstance ?: if (fromLook && host?.appContext() != null) store else null
            if (s != null) {
                s.dropAll()
                background(Runnable { s.save() })
            }
        } else {
            saveSoon(immediately = true)
        }
        if (was) UiLog.d("stuck signals: stopped")
    }

    // --- Activities and the app ---

    /** An activity resumed (main thread): its window's touches are seen, and its screen. */
    fun activityResumed(activity: Activity) {
        if (!isCounting) return
        wrap(activity)
        // On the main thread's next turn: an app that calls setScreen in its own onResume (after this callback) has
        // named the screen by then, so the activity's class name is never counted as a screen of its own between them.
        val ref = WeakReference(activity)
        val gen = generation
        postMain(Runnable {
            safely("stuck signals") {
                val a = ref.get() ?: return@safely
                if (gen == generation && isCounting && host?.resumedActivity() === a) screenSeen(a)
            }
        })
    }

    /** The app named the screen on show (`setScreen`). Main thread. */
    fun screenNamed() {
        if (!isCounting) return
        host?.resumedActivity()?.let { screenSeen(it) }
    }

    private fun screenSeen(activity: Activity) {
        val h = host ?: return
        if (h.isFeedbackBusy()) return
        val screen = currentScreen(activity) ?: return
        record(detector.screenShown(screen, uptime(), today()))
    }

    /** The app went to the background (main thread). */
    fun appBackgrounded() {
        if (!isCounting) return
        // The wall clock: the gap includes the time the device slept.
        detector.enteredBackground(wallNow())
        touchStart = null
        saveSoon(immediately = true)
    }

    /** The app came back to the foreground (main thread). */
    fun appForegrounded() {
        if (!isCounting) return
        detector.becameActive(wallNow())
    }

    /** The screen on [activity] as counted: null when excluded (by the app or the project) or not a name the API takes. */
    private fun currentScreen(activity: Activity): String? {
        val h = host ?: return null
        val name = h.screenName(activity)
        if (name in h.appExcludedScreens() || name in projectExcluded) return null
        // The project's list: the config in memory's, else (until this launch's arrives) the one kept from the last.
        if (LastSettings.projectExcludes(name, PintivNetwork.config?.excludedScreenIds)) return null
        return name.takeIf { StuckSignalRules.isValidScreen(it) }
    }

    private fun wrap(activity: Activity) {
        safely("stuck tap wrap") {
            val window = activity.window ?: return
            val current = window.callback ?: return
            // Ours already in the chain (on top, or under a wrapper another part, App Review's tap watch or another
            // library, put on top since): turned back on, never a second one.
            wrapped.firstOrNull { r -> r.get()?.let { it.callback === current || it.activity?.get() === activity } == true }?.get()?.let {
                it.active = true
                return
            }
            val w = StuckWindowCallback(current, StuckTouchHooks)
            w.activity = WeakReference(activity)
            window.callback = w.callback
            wrapped.removeAll { it.get() == null }
            wrapped.add(WeakReference(w))
        }
    }

    private fun unwrapAll() {
        for (ref in wrapped) {
            val w = ref.get() ?: continue
            w.active = false
            try {
                val window = w.activity?.get()?.window
                // Only when it's still on top: a callback put over it since keeps it (as a pass-through).
                if (window != null && window.callback === w.callback) window.callback = w.app
            } catch (_: Throwable) {
            }
        }
        // Kept: the ones still in a chain (a callback over them), to be turned back on rather than wrapped again.
        wrapped.removeAll { r ->
            val w = r.get()
            val window = w?.activity?.get()?.window
            w == null || window == null || window.callback === w.app
        }
    }

    // --- Taps ---

    /**
     * Before the app handles a touch event (main thread): follows the first finger going down, and for a finger lifted
     * after a tap, returns what the 600 ms check needs. A few reads per event; a view walk only when a finger goes down.
     */
    fun touchEvent(callback: StuckWindowCallback, event: MotionEvent): StuckPendingTap? {
        val h = host ?: return null
        val activity = callback.activity?.get() ?: return null
        val density = activity.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 1f
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouch = false
                touchStart = null
                if (h.isFeedbackBusy()) return null
                touchStart = began(activity, callback, event, density)
            }
            MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
            MotionEvent.ACTION_CANCEL -> touchStart = null
            MotionEvent.ACTION_UP -> {
                val start = touchStart ?: return null
                touchStart = null
                if (multiTouch || start.screen == null || h.isFeedbackBusy()) return null
                val x = event.x / density
                val y = event.y / density
                val time = uptime()
                if (StuckSignalsDetector.distance(x, y, start.x, start.y) > TAP_SLOP_DP || time - start.timeMillis > TAP_DURATION_MILLIS) return null
                return StuckPendingTap(StuckTap(time, x, y, start.screen, start.element), start.before, WeakReference(activity), WeakReference(callback), start.packets)
            }
        }
        return null
    }

    /**
     * A finger went down, before the app sees it: the screen it's on is seen, and on something that looks tappable the
     * state the 600 ms check compares with is taken now, before the app (or a pressed state) changes anything.
     */
    private fun began(activity: Activity, callback: StuckWindowCallback, event: MotionEvent, density: Float): TouchStart {
        val started = System.nanoTime()
        try {
            return beganTimed(activity, callback, event, density)
        } finally {
            lastDownMicros = (System.nanoTime() - started) / 1000
        }
    }

    private fun beganTimed(activity: Activity, callback: StuckWindowCallback, event: MotionEvent, density: Float): TouchStart {
        val time = uptime()
        val screen = currentScreen(activity) ?: return TouchStart(event.x / density, event.y / density, time, null, null, null)
        record(detector.screenShown(screen, time, today()))
        val decor = activity.window?.peekDecorView()
        val target = if (decor == null) {
            StuckTargets.Target(null, false)
        } else {
            StuckTargets.target(StuckTargets.viewAt(decor, event.x, event.y), decor.width.toLong() * decor.height.toLong(), event.x, event.y)
        }
        var before: StuckChangeProbe.Snapshot? = null
        val packets = java.util.concurrent.atomic.AtomicLong(StuckDeadTapRule.UNREAD)
        if (target.looksTappable) {
            before = StuckChangeProbe.snapshot(activity, screen, callback.focusChanges)
            // This tap's own baseline, on the probe's thread (a system call, never on the main thread).
            if (before != null) probe(Runnable { packets.compareAndSet(StuckDeadTapRule.UNREAD, StuckTraffic.sentPackets()) })
        }
        return TouchStart(event.x / density, event.y / density, time, screen, target.element, before, packets)
    }

    /** After the app handled the tap: counted, and a dead-tap check scheduled for a tap on something that looks tappable. */
    fun tapHandled(pending: StuckPendingTap) {
        if (!isCounting) return
        if (offInMemory()) {
            // A config fetched since said false (or a batch was refused): counting stops, unsent counts go.
            stop(dropping = true)
            return
        }
        val result = detector.tap(pending.tap, today())
        record(result.signals)
        val before = pending.before ?: return
        if (result.inBurst) return
        val gen = generation
        postDelayed(DEAD_TAP_WAIT_MILLIS, Runnable { safely("stuck signals") { checkDeadTap(pending, before, gen) } })
    }

    /** 600 ms after a tap: a dead tap when nothing changed, and the app sent nothing. */
    private fun checkDeadTap(pending: StuckPendingTap, before: StuckChangeProbe.Snapshot, gen: Int) {
        val h = host ?: return
        if (gen != generation || !isCounting || !h.isAppInFront() || h.isFeedbackBusy() || detector.isBurst(pending.tap)) return
        val activity = h.resumedActivity() ?: return
        if (activity !== pending.activity.get()) return
        val screen = currentScreen(activity) ?: return
        // The screen on show is seen at the check too.
        record(detector.screenShown(screen, uptime(), today()))
        val started = System.nanoTime()
        val after = StuckChangeProbe.snapshot(activity, screen, pending.callback.get()?.focusChanges ?: -1)
        lastCheckMicros = (System.nanoTime() - started) / 1000
        UiLog.d("stuck signals: tap costs $lastDownMicros µs down, $lastCheckMicros µs at the check")
        if (after == null || after != before) {
            // Debug builds: which part changed (never what).
            if (UiLog.isDebuggable) {
                val part = when {
                    after == null -> "unknown"
                    after.activity != before.activity || after.screen != before.screen -> "screen"
                    after.focus != before.focus || after.focusChanges != before.focusChanges -> "focus"
                    else -> "views"
                }
                UiLog.d("stuck signals: tap changed $part")
            }
            return
        }
        val scope = countingScope
        val signal = StuckSignal.DeadTap(pending.tap.screen, pending.tap.element)
        val day = today()
        val (version, build) = versions ?: (null to null)
        val packets = pending.packetsAtDown
        probe(Runnable {
            // The app sent something (a request started), the baseline wasn't read in time, or the device doesn't say:
            // not a tap that did nothing.
            if (!StuckDeadTapRule.isDeadTap(before, after, packets.get(), StuckTraffic.sentPackets())) {
                UiLog.d("stuck signals: tap changed traffic")
                return@Runnable
            }
            // Confirmed a little later on the main thread: a new activity slow to start (its window not shown yet at
            // 600 ms) has paused this one or taken the focus by then, and the tap isn't counted.
            postDelayed(CONFIRM_WAIT_MILLIS, Runnable {
                safely("stuck signals") {
                    val stillHere = h.resumedActivity() === pending.activity.get() && pending.callback.get()?.focusChanges == before.focusChanges
                    if (stillHere && gen == generation && isCounting && scope == countingScope) {
                        UiLog.d("stuck signals: counted DeadTap")
                        store.record(listOf(signal), day, version, build, scope)
                        saveSoon(immediately = false)
                    }
                }
            })
        })
    }

    // --- Counts ---

    private fun today(): String = StuckSignalRules.utcDay(wallNow())

    private fun record(signals: List<StuckSignal>) {
        if (signals.isEmpty() || !isCounting) return
        val (version, build) = versions ?: (null to null)
        store.record(signals, today(), version, build, countingScope)
        // Debug builds: the kinds only (never a screen or element).
        if (UiLog.isDebuggable) UiLog.d("stuck signals: counted ${signals.joinToString { it.javaClass.simpleName }}")
        saveSoon(immediately = false)
    }

    /** Writes the counts off the main thread: within [SAVE_DELAY_MILLIS], or at once (the background). */
    private fun saveSoon(immediately: Boolean) {
        val s = storeInstance ?: return
        if (immediately) {
            background(Runnable { s.save() })
            return
        }
        if (saveScheduled) return
        saveScheduled = true
        postDelayed(SAVE_DELAY_MILLIS, safeRunnable("stuck counts store") {
            saveScheduled = false
            background(Runnable { s.save() })
        })
    }

    /** The app's version name and version code, as a batch takes them (background thread). */
    private fun readVersions(context: Context?): Pair<String?, String?> = try {
        val ctx = context ?: return null to null
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode.toString() else @Suppress("DEPRECATION") info.versionCode.toString()
        StuckSignalRules.versionText(info.versionName) to StuckSignalRules.versionText(code)
    } catch (_: Throwable) {
        null to null
    }

    /**
     * Whether the network can take a batch now (background thread): a validated network, and not Data Saver on a
     * metered one (the app isn't on Data Saver's allowlist). False when it can't tell.
     */
    private fun isNetworkUsable(context: Context?): Boolean = try {
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        when {
            cm == null || caps == null -> false
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> false
            cm.isActiveNetworkMetered && cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> false
            else -> true
        }
    } catch (_: Throwable) {
        false
    }

    // --- Tests ---

    internal fun resetForTests() {
        isCounting = false
        looking = false
        saveScheduled = false
        generation++
        touchStart = null
        detector = StuckSignalsDetector()
        countingScope = null
        versions = null
        wrapped.clear()
        clearSettings = { PintivNetwork.clearStuckSignalSettings() }
    }

    internal fun forceCountingForTests(scope: String?) {
        isCounting = true
        countingScope = scope
        detector = StuckSignalsDetector()
    }
}
