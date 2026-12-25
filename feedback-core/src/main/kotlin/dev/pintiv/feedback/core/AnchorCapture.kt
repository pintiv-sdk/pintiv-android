@file:OptIn(PintivCaptureInternalApi::class, PintivWrapperApi::class)

package dev.pintiv.feedback.core

import android.app.Activity
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ScrollView

/**
 * The view tree's identities and geometry at the moment of capture, so pins are anchored and placed against
 * the very layout the frozen screenshot shows (the app may lay itself out again behind pin mode, when the status bar
 * hides). One walk on the main thread, bounded ([AnchorCapture.MAX_VIEWS] views, 24 levels of path); it reads view
 * identities (resource entry names, Compose test tags, class names, sibling indexes, adapter positions) and frames,
 * never text, labels or values. Kept in memory with the open feedback, dropped with it. pintiv's own, not for apps.
 */
@PintivDebugApi
public class AnchorSnapshot internal constructor(
    private val activityName: String,
    private val width: Double,
    private val height: Double,
    private val nodes: List<Node>,
    private val lists: List<ListRows>,
    private val density: Double,
    /**
     * Under a wrapper that names views (React Native): an identified view at or above the nearest
     * scroll container of the view under the pin isn't its target (it would pin to the scroll view's frame, not its
     * content); the view's structural path inside the container is, with the container's offset, so the pin follows its
     * row through a scroll. The iOS SDK's rule (`PinAnchorCapture`). A native app keeps the deepest identified view.
     */
    private val scrollBoundary: Boolean = false,
    /** The views a wrapper SDK answers for (the content hook), whose elements are read from their last answer. */
    private val contentHosts: List<ContentHost> = emptyList(),
    /**
     * Taken of the dialog or bottom sheet on top of the activity's window ([SheetWindows.top]), its views alone, in
     * place of the screen under it.
     */
    public val isSheet: Boolean = false,
) {
    /**
     * A view the content hook answers for: its node, the view (weakly held), its top-left corner in the decor's pixels
     * and the band of the screen it shows in (0 to 1 down). Its elements come from the hook's last answer for it (the
     * screenshot's), read when a pin is dropped or placed, so the snapshot taken before the capture still has them.
     */
    internal class ContentHost(
        val index: Int,
        val view: java.lang.ref.WeakReference<View>,
        val x: Double,
        val y: Double,
        val visTop: Double,
        val visBottom: Double,
    )

    internal class Node(
        val parent: Int,
        val depth: Int,
        /** The identified path (when this view, or a row, has an identity), else null. */
        val idPath: String?,
        val structPath: String?,
        /** 0 to 1 across and down the screenshot. */
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double,
        /** The visible band (the scroll containers above it), 0 to 1 down. */
        val visTop: Double,
        val visBottom: Double,
        /** A scroll container: [offsetX, offsetY, contentW, contentH] in dp; else null. */
        val scroll: DoubleArray?,
    ) {
        val containerPath: String? get() = idPath ?: structPath
        fun contains(x: Double, y: Double) = x >= left && x < right && y >= top && y < bottom
    }

    /** A list's row prefixes (its identified and structural paths) and the adapter positions laid out. */
    internal class ListRows(val prefixes: List<String>, val first: Int, val last: Int)

    /** The number of views recorded (debug API and tests). */
    public val size: Int get() = nodes.size

    /**
     * Whether [path] is found here by an identifier: a view's identified path (resource entry names, test tags,
     * wrapper identifiers), a row of a list with one, or a wrapper's `content:` target found here; never a path of
     * class names and indexes alone, which another view tree built the same way would have too.
     */
    public fun isIdentified(path: String): Boolean = try {
        when {
            path.startsWith(ContentTargets.PREFIX) -> contentTargets.containsKey(path) || contentScrolls.containsKey(path)
            path in idPaths -> true
            else -> lists.any { l -> l.prefixes.any { it.isNotEmpty() && it in idPaths && path.startsWith("$it/") } }
        }
    } catch (_: Throwable) {
        false
    }

    private val idPaths: Set<String> by lazy { nodes.mapNotNullTo(HashSet()) { it.idPath } }

    /**
     * The anchor for a pin at ([nx], [ny]) (0 to 1 across and down the screenshot): the deepest identified view under
     * it (else the deepest view's structural path), the offset in it, and its nearest scroll container. Null when
     * nothing can be read. Main thread, a few microseconds; never throws.
     */
    public fun anchorAt(nx: Double, ny: Double): PinAnchor? {
        val started = System.nanoTime()
        return try {
            if (!nx.isFinite() || !ny.isFinite() || nodes.isEmpty()) return null
            val hit = BooleanArray(nodes.size)
            var deepest = -1
            var deepestId = -1
            for ((i, n) in nodes.withIndex()) {
                hit[i] = n.contains(nx, ny) && (n.parent < 0 || hit[n.parent])
                if (!hit[i]) continue
                // Later in the walk is drawn later (on top) at the same depth.
                if (deepest < 0 || n.depth >= nodes[deepest].depth) deepest = i
                if (n.idPath != null && (deepestId < 0 || n.depth >= nodes[deepestId].depth)) deepestId = i
            }
            if (deepest >= 0) contentAnchorAt(nx, ny, deepest, hit)?.let { return it }
            var t = if (deepestId >= 0) deepestId else deepest
            if (t < 0) return null
            if (scrollBoundary && t == deepestId && deepest >= 0 && deepest != deepestId && nodes[deepest].structPath != null &&
                isAtOrAboveScroller(deepestId, deepest)
            ) {
                t = deepest
            }
            // The gap (iOS's `isScrollGap`): a pin on a scroll view itself (empty space, a short list) targets the scroll
            // view, as its own container, so it moves with the content; never a named view above it, fixed on screen.
            val gap = scrollBoundary && deepest >= 0 && nodes[deepest].scroll != null && nodes[deepest].containerPath != null &&
                (t == deepest || isAncestor(t, deepest))
            if (gap) t = deepest
            val n = nodes[t]
            val path = (if (gap) n.containerPath else if (t == deepestId) n.idPath else n.structPath) ?: return null
            val w = (n.right - n.left).takeIf { it > 0 } ?: return null
            val h = (n.bottom - n.top).takeIf { it > 0 } ?: return null
            var c = if (gap) t else n.parent
            while (c >= 0 && nodes[c].scroll == null) c = nodes[c].parent
            val scroll = if (c >= 0) {
                val sn = nodes[c]
                val st = sn.scroll
                val cp = sn.containerPath
                if (st != null && cp != null) ScrollAnchor(cp, st[0], st[1], st[2], st[3]) else null
            } else {
                null
            }
            PinAnchor(path, ((nx - n.left) / w).coerceIn(0.0, 1.0), ((ny - n.top) / h).coerceIn(0.0, 1.0), scroll)
        } catch (_: Throwable) {
            null
        } finally {
            AnchorCapture.lastCaptureMicros = (System.nanoTime() - started) / 1000
        }
    }

    /**
     * The frame of the view a pin at ([nx], [ny]) points at, as [anchorAt] picks it (the deepest identified view under
     * it, else the deepest view): `[left, top, right, bottom, visTop, visBottom]`, 0 to 1 across and down the
     * screenshot (the last two: the band its scroll containers show). Null when there's none. Frames only; never throws.
     */
    public fun elementFrameAt(nx: Double, ny: Double): DoubleArray? = try {
        if (!nx.isFinite() || !ny.isFinite() || nodes.isEmpty()) {
            null
        } else {
            val hit = BooleanArray(nodes.size)
            var deepest = -1
            var deepestId = -1
            for ((i, n) in nodes.withIndex()) {
                hit[i] = n.contains(nx, ny) && (n.parent < 0 || hit[n.parent])
                if (!hit[i]) continue
                if (deepest < 0 || n.depth >= nodes[deepest].depth) deepest = i
                if (n.idPath != null && (deepestId < 0 || n.depth >= nodes[deepestId].depth)) deepestId = i
            }
            var t = if (deepestId >= 0) deepestId else deepest
            if (scrollBoundary && t >= 0 && t == deepestId && deepest >= 0 && deepest != deepestId && isAtOrAboveScroller(deepestId, deepest)) {
                t = deepest
            }
            if (t < 0) null else nodes[t].let { doubleArrayOf(it.left, it.top, it.right, it.bottom, it.visTop, it.visBottom) }
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * The frames of the views a pin could point at: the identified views and the views with nothing inside them, in the
     * walk's order, at most [max] (the snapshot itself holds at most [AnchorCapture.MAX_VIEWS]). Each as
     * [elementFrameAt]'s. Frames only; never throws.
     */
    public fun elementFrames(max: Int): List<DoubleArray> = try {
        val hasChild = BooleanArray(nodes.size)
        for (n in nodes) if (n.parent in hasChild.indices) hasChild[n.parent] = true
        val out = ArrayList<DoubleArray>()
        for ((i, n) in nodes.withIndex()) {
            if (out.size >= max) break
            if (n.parent < 0 || (n.idPath == null && hasChild[i])) continue
            out.add(doubleArrayOf(n.left, n.top, n.right, n.bottom, n.visTop, n.visBottom))
        }
        out
    } catch (_: Throwable) {
        emptyList()
    }

    /** Whether node [a] is an ancestor of node [leaf]. */
    private fun isAncestor(a: Int, leaf: Int): Boolean {
        var p = nodes[leaf].parent
        var steps = 0
        while (p >= 0 && steps++ < AnchorPaths.MAX_LEVELS * 8) {
            if (p == a) return true
            p = nodes[p].parent
        }
        return false
    }

    /** Whether node [id] is the nearest scroll container above node [leaf], or one of that container's ancestors. */
    private fun isAtOrAboveScroller(id: Int, leaf: Int): Boolean {
        var s = nodes[leaf].parent
        var steps = 0
        while (s >= 0 && nodes[s].scroll == null && steps++ < AnchorPaths.MAX_LEVELS * 8) s = nodes[s].parent
        if (s < 0) return false
        var a = s
        steps = 0
        while (a >= 0 && steps++ < AnchorPaths.MAX_LEVELS * 8) {
            if (a == id) return true
            a = nodes[a].parent
        }
        return false
    }

    /**
     * The content anchor under ([nx], [ny]) when the deepest view there is a content host or inside one: the smallest
     * visible element of the host's last answer that holds the point. Null otherwise (the native anchor is used then).
     */
    private fun contentAnchorAt(nx: Double, ny: Double, deepest: Int, hit: BooleanArray): PinAnchor? {
        if (contentHosts.isEmpty()) return null
        for (host in contentHosts) {
            if (!hit[host.index] || !isWithin(deepest, host.index)) continue
            // A host whose view went away, or that has no answer yet, is skipped: a later host may still hold the point.
            val view = host.view.get() ?: continue
            val answer = PintivContentHook.lastAnswer(view) ?: continue
            val ratio = answer.devicePixelRatio
            val lx = (nx * width - host.x) / ratio
            val ly = (ny * height - host.y) / ratio
            var best: PintivContentAnchor? = null
            var bestTarget: String? = null
            var bestArea = Double.POSITIVE_INFINITY
            for (candidate in answer.anchors) {
                val b = candidate.box
                if (!candidate.visible || !b.isValid || b.width <= 0 || b.height <= 0 || !b.contains(lx, ly)) continue
                val area = b.width * b.height
                if (area >= bestArea) continue
                val target = ContentTargets.target(candidate.route, candidate.id, candidate.source) ?: continue
                best = candidate
                bestTarget = target
                bestArea = area
            }
            val found = best ?: return null
            val target = bestTarget ?: return null
            val anchor = PinAnchor(
                target,
                ((lx - found.box.left) / found.box.width).coerceIn(0.0, 1.0),
                ((ly - found.box.top) / found.box.height).coerceIn(0.0, 1.0),
                ContentTargets.scroll(found, answer.viewWidth, answer.viewHeight),
            )
            // Within 1 KB: toJson drops the scroll part first, and gives nothing when the target alone is too long.
            return anchor.takeIf { it.toJson() != null }
        }
        return null
    }

    /** Whether node [index] is [ancestor] or inside it. */
    private fun isWithin(index: Int, ancestor: Int): Boolean {
        var i = index
        var steps = 0
        while (i >= 0 && steps++ < 64) {
            if (i == ancestor) return true
            i = nodes[i].parent
        }
        return false
    }

    /** Every `content:` target of the hosts' last answers, in the screenshot's 0-to-1 space (the first of a duplicate). */
    private val contentTargets: Map<String, TargetLocation.Found> by lazy {
        val m = HashMap<String, TargetLocation.Found>()
        for (host in contentHosts) {
            val view = host.view.get() ?: continue
            val answer = PintivContentHook.lastAnswer(view) ?: continue
            val ratio = answer.devicePixelRatio
            for (candidate in answer.anchors) {
                val b = candidate.box
                if (!b.isValid) continue
                val target = ContentTargets.target(candidate.route, candidate.id, candidate.source) ?: continue
                if (m.containsKey(target)) continue
                m[target] = TargetLocation.Found(
                    (host.x + b.left * ratio) / width,
                    (host.y + b.top * ratio) / height,
                    (host.x + (b.left + b.width) * ratio) / width,
                    (host.y + (b.top + b.height) * ratio) / height,
                    host.visTop,
                    host.visBottom,
                )
            }
        }
        m
    }

    /**
     * Every content scroll container of the hosts' last answers (its host's band, offset and the stems of its anchors),
     * leaving out one whose anchors disagree (two lists on one route and axis, scrolled apart, or in two hosts).
     */
    private val contentScrolls: Map<String, Pair<ContainerLocation, Set<String>>> by lazy {
        val m = HashMap<String, Pair<ContainerLocation, Set<String>>>()
        val owner = HashMap<String, Int>()
        val ambiguous = HashSet<String>()
        for ((h, host) in contentHosts.withIndex()) {
            val view = host.view.get() ?: continue
            val answer = PintivContentHook.lastAnswer(view) ?: continue
            for (candidate in answer.anchors) {
                // Vertical only: placement moves a pin by the container's offset down the screen (a horizontal one
                // would place it as if it hadn't moved, so its pins go by where they were dropped instead).
                if (candidate.scrollAxis != "vertical") continue
                val container = ContentTargets.scrollContainer(candidate.route, candidate.scrollAxis) ?: continue
                if (container in ambiguous) continue
                val scroll = ContentTargets.scroll(candidate, answer.viewWidth, answer.viewHeight) ?: continue
                val target = ContentTargets.target(candidate.route, candidate.id, candidate.source) ?: continue
                val kept = m[container]
                if (kept == null) {
                    owner[container] = h
                    m[container] = ContainerLocation(host.visTop, host.visBottom, scroll.offsetX, scroll.offsetY, height / density) to
                        setOf(ContentTargets.stem(target))
                } else if (owner[container] != h || Math.abs(kept.first.offsetX - scroll.offsetX) > 0.5 ||
                    Math.abs(kept.first.offsetY - scroll.offsetY) > 0.5
                ) {
                    m.remove(container)
                    ambiguous.add(container)
                } else {
                    m[container] = kept.first to (kept.second + ContentTargets.stem(target))
                }
            }
        }
        m
    }

    /** A lookup for [AnchorPlacement]: where each recorded path was when the screen was captured. */
    public fun lookup(): AnchorLookup = object : AnchorLookup {
        /**
         * A content scroll container is used only when one of its anchors has the target's stem (`row-` for
         * `row-20`), as the iOS SDK does: another list on the same route and axis never moves the pin.
         */
        override fun container(container: String, target: String): ContainerLocation? {
            if (!container.startsWith(ContentTargets.PREFIX)) return container(container)
            val found = contentScrolls[container] ?: return null
            return found.first.takeIf { ContentTargets.stem(target) in found.second }
        }

        override fun find(target: String): TargetLocation {
            if (target.startsWith(ContentTargets.PREFIX)) return contentTargets[target] ?: TargetLocation.Missing
            byPath[target]?.let { n -> return TargetLocation.Found(n.left, n.top, n.right, n.bottom, n.visTop, n.visBottom) }
            // A row that isn't laid out: above or below the rows that show, by its adapter position.
            for (l in lists) {
                for (prefix in l.prefixes) {
                    if (prefix.isEmpty() || !target.startsWith("$prefix/")) continue
                    val rowSeg = target.removePrefix("$prefix/").substringBefore('/')
                    val pos = rowSeg.substringAfterLast('[', "").removeSuffix("]").toIntOrNull() ?: continue
                    if (pos < l.first) return TargetLocation.RowAbove
                    if (pos > l.last) return TargetLocation.RowBelow
                }
            }
            return TargetLocation.Missing
        }

        override fun container(container: String): ContainerLocation? {
            // A content container only with the pin's target: see container(container, target).
            if (container.startsWith(ContentTargets.PREFIX)) return null
            val n = byContainer[container] ?: return null
            val st = n.scroll ?: return null
            return ContainerLocation(n.top, n.bottom, st[0], st[1], height / density)
        }
    }

    private val byPath: Map<String, Node> by lazy {
        val m = HashMap<String, Node>()
        for (n in nodes) {
            n.idPath?.let { m.putIfAbsent(it, n) }
            n.structPath?.let { m.putIfAbsent(it, n) }
        }
        m
    }

    private val byContainer: Map<String, Node> by lazy {
        val m = HashMap<String, Node>()
        for (n in nodes) {
            if (n.scroll == null) continue
            n.idPath?.let { m.putIfAbsent(it, n) }
            n.structPath?.let { m.putIfAbsent(it, n) }
        }
        m
    }

    override fun toString(): String = "AnchorSnapshot(${nodes.size} views)"
}

/**
 * Takes [AnchorSnapshot]s of an activity's view tree (see there). Main thread; never throws.
 *
 * - **Target:** the deepest view under the point with a resource entry name or a Compose `testTag` (or a RecyclerView
 *   row, by its adapter position and resource name), as the path of the identified views above it; else a structural
 *   path (the activity's class, then view class names with sibling indexes).
 * - **Scroll:** the nearest RecyclerView, ScrollView, NestedScrollView or Compose scrollable above the target: its
 *   identity, content offset and content size, in dp.
 */
@PintivDebugApi
public object AnchorCapture {
    /** The walk's cap: past it, the views beyond aren't recorded (their pins fall back to x and y). */
    public const val MAX_VIEWS: Int = 4000

    /** The time the last anchor read took on the main thread, in microseconds (the 5 ms budget). */
    @Volatile
    public var lastCaptureMicros: Long = 0
        internal set

    /** The time the last snapshot took on the main thread, in microseconds. */
    @Volatile
    public var lastSnapshotMicros: Long = 0
        private set

    private const val RECYCLER = MatchedClassNames.RECYCLER_VIEW
    private const val NESTED_SCROLL = MatchedClassNames.NESTED_SCROLL_VIEW

    /**
     * A snapshot of [activity]'s window now, or null when it isn't laid out. With a dialog or bottom sheet on top of it
     * ([SheetWindows.top]; [sheets] true), of that sheet's views alone, in the same space (the activity window's): pins
     * on a sheet are anchored to it, and placed against it, never against the screen under it.
     */
    public fun snapshot(activity: Activity, sheets: Boolean = true): AnchorSnapshot? {
        val started = SystemClock.elapsedRealtimeNanos()
        return try {
            val decor = activity.window?.peekDecorView() ?: return null
            if (decor.width <= 0 || decor.height <= 0) return null
            val sheet = if (sheets) SheetWindows.top(activity) else null
            walk(decor, activity.javaClass.simpleName, sheet)
        } catch (_: Throwable) {
            null
        } finally {
            lastSnapshotMicros = (SystemClock.elapsedRealtimeNanos() - started) / 1000
        }
    }

    /** [x] and [y]: the view's top-left corner relative to the decor, in pixels (its parent's plus its own offset). */
    private class Pending(
        val v: View,
        val parent: Int,
        val depth: Int,
        val idSegs: List<String>,
        val structSegs: List<String>,
        val visTop: Double,
        val visBottom: Double,
        val x: Float,
        val y: Float,
        /** The row's adapter position, when the parent is a list (read once, with the list's range). */
        val row: Int?,
    )

    /** Per class: whether it's a list or a scroll container (class walks are cached for the walk). */
    private class Kinds {
        private val recycler = HashMap<Class<*>, Boolean>()
        private val nested = HashMap<Class<*>, Boolean>()
        private val positionMethod = HashMap<Class<*>, java.lang.reflect.Method?>()

        fun isRecycler(v: View): Boolean = recycler.getOrPut(v.javaClass) { isA(v, RECYCLER) }
        fun isNested(v: View): Boolean = nested.getOrPut(v.javaClass) { isA(v, NESTED_SCROLL) }
        fun isScroller(v: View): Boolean = v is ScrollView || v is HorizontalScrollView || isNested(v) || isRecycler(v)

        fun position(list: ViewGroup, child: View): Int? = try {
            val m = positionMethod.getOrPut(list.javaClass) {
                try {
                    list.javaClass.getMethod("getChildAdapterPosition", View::class.java)
                } catch (_: Throwable) {
                    null
                }
            }
            (m?.invoke(list, child) as? Int)?.takeIf { it >= 0 }
        } catch (_: Throwable) {
            null
        }
    }

    /** [decor]'s views, or [sheet]'s (a window over it) placed in [decor]'s space when there is one. */
    private fun walk(decor: View, activityName: String, sheet: View? = null): AnchorSnapshot {
        val act = AnchorPaths.segment(activityName) ?: "Screen"
        val w = decor.width.toDouble()
        val h = decor.height.toDouble()
        val density = decor.resources.displayMetrics.density.toDouble().takeIf { it > 0 } ?: 1.0
        val kinds = Kinds()
        val windowOrigin = IntArray(2).also { decor.getLocationInWindow(it) }
        val cache = HashMap<Int, String?>()
        val nodes = ArrayList<AnchorSnapshot.Node>()
        val lists = ArrayList<AnchorSnapshot.ListRows>()
        val root = contentRoot(sheet ?: decor)
        val rootLoc = IntArray(2).also { root.getLocationOnScreen(it) }
        val origin = IntArray(2).also { decor.getLocationOnScreen(it) }
        if (sheet != null) {
            // Compose gives its nodes' bounds in their own window's pixels: the sheet's, moved into the decor's space.
            val sheetLoc = IntArray(2).also { sheet.getLocationOnScreen(it) }
            val sheetInWindow = IntArray(2).also { sheet.getLocationInWindow(it) }
            windowOrigin[0] = origin[0] - sheetLoc[0] + sheetInWindow[0]
            windowOrigin[1] = origin[1] - sheetLoc[1] + sheetInWindow[1]
        }
        val wrapperIds = WrapperAnchors.identifier
        val contentHosts = ArrayList<AnchorSnapshot.ContentHost>()
        val stack = ArrayDeque<Pending>()
        stack.addLast(Pending(root, -1, 0, listOf(act), listOf(act), 0.0, 1.0, (rootLoc[0] - origin[0]).toFloat(), (rootLoc[1] - origin[1]).toFloat(), null))
        while (stack.isNotEmpty()) {
            if (nodes.size >= MAX_VIEWS) break
            val p = stack.removeLast()
            val v = p.v
            val parent = v.parent as? ViewGroup
            val row = p.row
            // A view with no resource name may still be named by the wrapper the app runs under (React Native's
            // `testID` or `nativeID`: its views have no resource IDs).
            val name = entryName(v, cache) ?: wrapperIds?.let { wrapperName(v, it) }
            val isList = kinds.isRecycler(v)
            val ownId = when {
                row != null -> AnchorPaths.segment(name ?: v.javaClass.simpleName.ifEmpty { "Row" }, row)
                name != null -> AnchorPaths.segment(name)
                // A list without a resource name is still named (its class and sibling index), so its rows' paths are
                // its own and never another list's.
                isList && v !== root -> AnchorPaths.segment(v.javaClass.simpleName.ifEmpty { "List" }, parent?.indexOfChild(v) ?: 0)
                else -> null
            }
            val idSegs = if (ownId != null) p.idSegs + ownId else p.idSegs
            val structSegs = if (v === root) p.structSegs else {
                val seg = AnchorPaths.segment(v.javaClass.simpleName.ifEmpty { "View" }, row ?: parent?.indexOfChild(v) ?: 0)
                if (seg != null) p.structSegs + seg else p.structSegs
            }
            val l = p.x / w
            val t = p.y / h
            val r = (p.x + v.width) / w
            val b = (p.y + v.height) / h
            val scroller = kinds.isScroller(v)
            val scroll = if (scroller) scrollState(v, kinds)?.let { doubleArrayOf(it[0] / density, it[1] / density, (it[2] / density).coerceAtLeast(0.01), (it[3] / density).coerceAtLeast(0.01)) } else null
            val index = nodes.size
            nodes.add(
                AnchorSnapshot.Node(
                    p.parent, p.depth,
                    if (ownId != null) AnchorPaths.join(idSegs) else null,
                    AnchorPaths.join(structSegs),
                    l, t, r, b, p.visTop, p.visBottom, scroll,
                ),
            )
            var visTop = p.visTop
            var visBottom = p.visBottom
            if (scroller) {
                visTop = maxOf(visTop, t)
                visBottom = minOf(visBottom, b)
                if (kinds.isRecycler(v) && v is ViewGroup) listRange(v, kinds)?.let { (first, last) ->
                    // The list's own paths only (it always has an identity, see above).
                    val prefixes = listOfNotNull(if (ownId != null) AnchorPaths.join(idSegs) else null, AnchorPaths.join(structSegs)).distinct()
                    lists.add(AnchorSnapshot.ListRows(prefixes, first, last))
                }
            }
            // A view a wrapper SDK answers for (a Capacitor web view): its elements come from the content hook.
            if (contentHosts.size < PintivContentHook.MAX_VIEWS && PintivContentHook.isRegistered(v)) {
                contentHosts.add(
                    AnchorSnapshot.ContentHost(
                        index, java.lang.ref.WeakReference(v), p.x.toDouble(), p.y.toDouble(),
                        maxOf(p.visTop, t), minOf(p.visBottom, b),
                    ),
                )
            }
            // Compose: its tagged nodes, as children of the host.
            val source = AnchorSources.forView(v)
            if (source != null) {
                composeNodes(source, v, index, p.depth + 1, idSegs, visTop, visBottom, w, h, density, windowOrigin, nodes)
                continue
            }
            val g = v as? ViewGroup ?: continue
            if (v.visibility != View.VISIBLE) continue
            val list = kinds.isRecycler(v)
            // Pushed last to first, so the walk visits them first to last (the drawing order).
            for (i in g.childCount - 1 downTo 0) {
                val c = g.getChildAt(i) ?: continue
                if (c.visibility != View.VISIBLE || c.width <= 0 || c.height <= 0) continue
                val cx = p.x + c.left + c.translationX - v.scrollX
                val cy = p.y + c.top + c.translationY - v.scrollY
                stack.addLast(Pending(c, index, p.depth + 1, idSegs, structSegs, visTop, visBottom, cx, cy, if (list) kinds.position(g, c) else null))
            }
        }
        return AnchorSnapshot(act, w, h, nodes, lists, density, scrollBoundary = wrapperIds != null, contentHosts = contentHosts, isSheet = sheet != null)
    }

    private fun composeNodes(
        source: PintivAnchorSource,
        host: View,
        hostIndex: Int,
        baseDepth: Int,
        idSegs: List<String>,
        visTop: Double,
        visBottom: Double,
        w: Double,
        h: Double,
        density: Double,
        windowOrigin: IntArray,
        nodes: ArrayList<AnchorSnapshot.Node>,
    ) {
        val tagged = try {
            source.tagged(host, MAX_VIEWS - nodes.size)
        } catch (_: Throwable) {
            return
        }
        // Each tagged node's parent is its nearest tagged ancestor (sent parents first), else the host. A node under a
        // tagged scrollable shows only inside it (its visible band), so one scrolled away reads as off screen.
        val indexOf = IntArray(tagged.size) { -1 }
        val bandTop = DoubleArray(tagged.size)
        val bandBottom = DoubleArray(tagged.size)
        for ((i, tn) in tagged.withIndex()) {
            if (nodes.size >= MAX_VIEWS) break
            val t = (tn.top - windowOrigin[1]) / h
            val b = (tn.bottom - windowOrigin[1]) / h
            val pIdx = tn.parent.takeIf { it in 0 until i }
            var vTop = if (pIdx != null) bandTop[pIdx] else visTop
            var vBottom = if (pIdx != null) bandBottom[pIdx] else visBottom
            bandTop[i] = vTop
            bandBottom[i] = vBottom
            if (tn.scrollable) {
                bandTop[i] = maxOf(vTop, t)
                bandBottom[i] = minOf(vBottom, b)
            }
            if (tn.right <= tn.left || tn.bottom <= tn.top) continue
            // A tag that reads as content isn't an identity: the node is left out (a pin there uses its ancestors).
            val seg = AnchorPaths.segment(tn.tag) ?: continue
            val parent = pIdx?.let { indexOf[it] }?.takeIf { it >= 0 } ?: hostIndex
            val scroll = if (tn.scrollable) doubleArrayOf(0.0, tn.scrollOffset / density, ((tn.right - tn.left) / density).coerceAtLeast(0.01), (tn.scrollContent / density).coerceAtLeast(0.01)) else null
            indexOf[i] = nodes.size
            nodes.add(
                AnchorSnapshot.Node(
                    parent, baseDepth + tn.depth,
                    AnchorPaths.join(idSegs + seg), null,
                    (tn.left - windowOrigin[0]) / w, t,
                    (tn.right - windowOrigin[0]) / w, b,
                    vTop, vBottom, scroll,
                ),
            )
        }
    }

    /** [offsetX, offsetY, contentWidth, contentHeight] in pixels, or null. */
    private fun scrollState(v: View, kinds: Kinds): DoubleArray? = try {
        when {
            v is ScrollView || v is HorizontalScrollView || kinds.isNested(v) -> {
                val child = (v as ViewGroup).getChildAt(0)
                doubleArrayOf(v.scrollX.toDouble(), v.scrollY.toDouble(), (child?.width ?: v.width).toDouble(), (child?.height ?: v.height).toDouble())
            }
            kinds.isRecycler(v) -> {
                val c = v.javaClass
                fun call(name: String): Int = (c.getMethod(name).invoke(v) as? Int) ?: 0
                doubleArrayOf(
                    call("computeHorizontalScrollOffset").toDouble(),
                    call("computeVerticalScrollOffset").toDouble(),
                    call("computeHorizontalScrollRange").toDouble().coerceAtLeast(v.width.toDouble()),
                    call("computeVerticalScrollRange").toDouble().coerceAtLeast(v.height.toDouble()),
                )
            }
            else -> null
        }
    } catch (_: Throwable) {
        null
    }

    /** android.R.id.content when present (fewer framework levels in every path), else the decor view. */
    private fun contentRoot(decor: View): View = decor.findViewById(android.R.id.content) ?: decor

    /** [ids]' name for [v], or null (none, empty, or the provider failed). */
    internal fun wrapperName(v: View, ids: (View) -> String?): String? = try {
        // A name that reads as content is no name: the view keeps the native fallbacks (a row's class and index).
        ids(v)?.takeIf { it.isNotEmpty() && !AnchorPaths.looksLikeContent(it) }
    } catch (_: Throwable) {
        null
    }

    internal fun entryName(v: View, cache: HashMap<Int, String?>): String? {
        val id = v.id
        if (id == View.NO_ID || id <= 0) return null
        // Framework IDs (android:id/content and the like) aren't the app's. An ID with no package byte isn't a
        // resource at all (View.generateViewId's, or React Native's view tags): looking it up would only throw.
        if ((id ushr 24) == 0x01 || (id ushr 24) == 0) return null
        if (cache.containsKey(id)) return cache[id]
        val name = try {
            v.resources.getResourceEntryName(id)
        } catch (_: Throwable) {
            null
        }
        cache[id] = name
        return name
    }

    private fun isA(v: View, name: String): Boolean = MatchedClassNames.isNamed(v.javaClass, name)

    /** The first and last adapter positions laid out in [list], or null. */
    private fun listRange(list: ViewGroup, kinds: Kinds): Pair<Int, Int>? {
        var first = Int.MAX_VALUE
        var last = -1
        for (i in 0 until list.childCount) {
            val c = list.getChildAt(i) ?: continue
            val p = kinds.position(list, c) ?: continue
            if (p < first) first = p
            if (p > last) last = p
        }
        return if (last < 0) null else first to last
    }
}

/**
 * Reads anchors inside a view the view walk can't see into: a Compose host's test tags. pintiv's `feedback-compose`
 * module provides the one for Compose (found by name); apps don't implement this. Main thread; may throw (caught).
 */
@PintivDebugApi
public interface PintivAnchorSource {
    public fun handles(view: View): Boolean

    /**
     * The nodes with a test tag in [view], parents before children, at most [max]: tags and window-pixel bounds, and
     * for a scrollable its offset and content height (pixels). Tags only, never text.
     */
    public fun tagged(view: View, max: Int): List<Tagged>

    public class Tagged(
        public val tag: String,
        /** The index (in the list) of the nearest tagged ancestor, or -1. */
        public val parent: Int,
        /** Levels below the host (for the deepest-under-the-point rule). */
        public val depth: Int,
        public val left: Float,
        public val top: Float,
        public val right: Float,
        public val bottom: Float,
        public val scrollable: Boolean = false,
        public val scrollOffset: Double = 0.0,
        public val scrollContent: Double = 0.0,
    )
}

@OptIn(PintivDebugApi::class)
internal object AnchorSources {
    private const val SOURCE_CLASS = "dev.pintiv.feedback.compose.PintivComposeAnchorSource"

    @Volatile
    private var loaded = false

    @Volatile
    private var source: PintivAnchorSource? = null

    fun forView(v: View): PintivAnchorSource? {
        if (!ComposeMasks.isComposeHost(v)) return null
        if (!loaded) {
            source = try {
                Class.forName(SOURCE_CLASS).getDeclaredConstructor().newInstance() as? PintivAnchorSource
            } catch (_: Throwable) {
                null
            }
            loaded = true
        }
        return source?.takeIf {
            try {
                it.handles(v)
            } catch (_: Throwable) {
                false
            }
        }
    }
}
