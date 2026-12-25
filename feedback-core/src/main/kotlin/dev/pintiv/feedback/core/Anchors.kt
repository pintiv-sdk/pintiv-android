package dev.pintiv.feedback.core

import kotlin.math.roundToLong

/**
 * What a pin points at in the app's view tree (`PinAnchor` in pintiv's API): the view ([target]), where in it
 * ([offsetX], [offsetY], 0 to 1 from its top-left corner) and, when it scrolls, its scroll container ([scroll]).
 * Identities and numbers only, never text, labels or values. Built by [AnchorCapture] at a pin's drop; read back from
 * `GET /v1/sdk/pins` to place pins again. pintiv's own, not for apps.
 */
@PintivDebugApi
public class PinAnchor(
    public val target: String,
    public val offsetX: Double,
    public val offsetY: Double,
    public val scroll: ScrollAnchor? = null,
) {
    /** The anchor as the API's JSON, rounded as the spec rounds it, or null when it can't be sent (over 1 KB). */
    public fun toJson(): String? {
        if (!AnchorPaths.isValid(target)) return null
        val base = "{\"target\":\"$target\",\"offset\":{\"x\":${num(round(offsetX.coerceIn(0.0, 1.0), 4))},\"y\":${num(round(offsetY.coerceIn(0.0, 1.0), 4))}}"
        val s = scroll?.takeIf { AnchorPaths.isValid(it.container) }
        val full = if (s == null) {
            "$base}"
        } else {
            val ox = round(s.offsetX.coerceIn(0.0, MAX_SCROLL), 2)
            val oy = round(s.offsetY.coerceIn(0.0, MAX_SCROLL), 2)
            val w = round(s.contentWidth.coerceIn(0.01, MAX_SCROLL), 2).coerceAtLeast(0.01)
            val h = round(s.contentHeight.coerceIn(0.01, MAX_SCROLL), 2).coerceAtLeast(0.01)
            "$base,\"scroll\":{\"container\":\"${s.container}\",\"offset\":{\"x\":${num(ox)},\"y\":${num(oy)}}," +
                "\"contentSize\":{\"w\":${num(w)},\"h\":${num(h)}}}}"
        }
        // The whole anchor is at most 1,024 bytes: without the scroll part first, else none at all.
        if (full.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) return full
        val bare = "$base}"
        return bare.takeIf { it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES }
    }

    override fun equals(other: Any?): Boolean = other is PinAnchor && other.target == target && other.offsetX == offsetX &&
        other.offsetY == offsetY && other.scroll == scroll

    override fun hashCode(): Int = (target.hashCode() * 31 + offsetX.hashCode()) * 31 + offsetY.hashCode()

    /** Never the path: it may only be logged as present or absent. */
    override fun toString(): String = "PinAnchor(scroll=${scroll != null})"

    public companion object {
        public const val MAX_BYTES: Int = 1024
        public const val MAX_SCROLL: Double = 10_000_000.0

        internal fun round(v: Double, places: Int): Double {
            if (!v.isFinite()) return 0.0
            val f = if (places == 4) 10_000.0 else 100.0
            return (v * f).roundToLong() / f
        }

        /** A JSON number without a trailing ".0" (so 1.0 reads as 1). */
        internal fun num(v: Double): String = if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString() else v.toString()
    }
}

/** The scroll container a pin's target is in, and how far it was scrolled, in density-independent pixels. */
@PintivDebugApi
public class ScrollAnchor(
    public val container: String,
    public val offsetX: Double,
    public val offsetY: Double,
    public val contentWidth: Double,
    public val contentHeight: Double,
) {
    override fun equals(other: Any?): Boolean = other is ScrollAnchor && other.container == container &&
        other.offsetX == offsetX && other.offsetY == offsetY && other.contentWidth == contentWidth &&
        other.contentHeight == contentHeight

    override fun hashCode(): Int = container.hashCode() * 31 + offsetY.hashCode()

    override fun toString(): String = "ScrollAnchor"
}

/**
 * The API's `AnchorPath`: `/`-separated segments, at most 24; each starts with a letter or `_`, then up to 63 letters,
 * digits, `_`, `.`, `:` or `-`, and may end in a 1 to 4 digit index in brackets; never 7 digits in a row, never white
 * space or `@`. Pure, for the JVM tests.
 */
@PintivDebugApi
public object AnchorPaths {
    public const val MAX_LEVELS: Int = 24
    public const val MAX_INDEX: Int = 9999
    private const val MAX_NAME: Int = 64

    private val PATTERN = Regex(
        "^(?!.*[0-9]{7})[A-Za-z_][A-Za-z0-9_.:-]{0,63}(\\[[0-9]{1,4}\\])?(/[A-Za-z_][A-Za-z0-9_.:-]{0,63}(\\[[0-9]{1,4}\\])?){0,23}$",
    )

    public fun isValid(path: String): Boolean = path.length in 1..PinAnchor.MAX_BYTES && PATTERN.matches(path)

    /**
     * One segment: [name] with [index] in brackets when it's 0 to 9999, or null when [name] looks like content (white
     * space, `@`, 7 or more digits in a row, or any character outside letters, digits, `_`, `.`, `:` and `-`): such a
     * view isn't identified by it (its ancestors' identity, or its structural path, is used instead). Kotlin's
     * generated class names (`$`) are made safe. At most 64 characters; a leading digit gets a `_` before it.
     */
    public fun segment(name: String, index: Int? = null): String? {
        if (name.isEmpty()) return null
        if (looksLikeContent(name)) return null
        val sb = StringBuilder(minOf(name.length + 1, MAX_NAME))
        var digits = 0
        for (c in name) {
            if (sb.length >= MAX_NAME) break
            val ok = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '.' || c == ':' || c == '-'
            val ch = if (ok) c else '_'
            if (ch in '0'..'9') {
                digits++
                if (digits > 6) continue
            } else {
                digits = 0
            }
            if (sb.isEmpty() && !(ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_')) sb.append('_')
            if (sb.length < MAX_NAME) sb.append(ch)
        }
        // An index after a name that ends in digits could still make 7 in a row: the index then goes.
        val idx = index?.takeIf { it in 0..MAX_INDEX }
        val out = sb.toString()
        if (idx == null) return out
        val trailing = out.takeLastWhile { it in '0'..'9' }.length
        return if (trailing + idx.toString().length >= 7) out else "$out[$idx]"
    }

    /** Whether a name reads as content rather than an identity (the API refuses those: white space, `@`, 7+ digits). */
    public fun looksLikeContent(name: String): Boolean {
        var digits = 0
        for (c in name) {
            if (c in '0'..'9') {
                if (++digits >= 7) return true
                continue
            }
            digits = 0
            val ok = c in 'A'..'Z' || c in 'a'..'z' || c == '_' || c == '.' || c == ':' || c == '-' || c == '$'
            if (!ok) return true
        }
        return false
    }

    /**
     * [segments] (each made by [segment], so already safe) joined, or null when there are none, more than 24, or over
     * 1,024 characters. No pattern check here (the walk joins one per view); [PinAnchor.toJson] checks the one sent.
     */
    public fun join(segments: List<String>): String? {
        if (segments.isEmpty() || segments.size > MAX_LEVELS) return null
        val s = segments.joinToString("/")
        return s.takeIf { it.length <= PinAnchor.MAX_BYTES }
    }
}

/** Where a pin goes when pin mode places it again: in this order, the first that applies. */
@PintivDebugApi
public sealed class PinPlacement {
    /** On screen, 0 to 1 across and down the screenshot. [step] is 1 (the target), 3 (the scroll offset) or 4 (x and y). */
    public class OnScreen(public val x: Double, public val y: Double, public val step: Int) : PinPlacement()

    /** Off screen: an edge marker. [step] is 2 (the target) or 3 (the scroll offset). */
    public class Above(public val step: Int) : PinPlacement()

    public class Below(public val step: Int) : PinPlacement()
}

/**
 * What the view tree says about an anchor now, in the screenshot's 0-to-1 space. Built by [AnchorCapture.resolver]
 * from the live view tree (behind the frozen screen), or by tests.
 */
@PintivDebugApi
public interface AnchorLookup {
    /** Where [target] is now. */
    public fun find(target: String): TargetLocation

    /** The scroll container [container] now (its visible frame and offset), or null when it isn't on screen. */
    public fun container(container: String): ContainerLocation?

    /**
     * [container] for a pin on [target]: by default [container]. A lookup may refuse a container that holds no element
     * like the target (the content hook's: none of its anchors has the target's stem, so it is another list).
     */
    public fun container(container: String, target: String): ContainerLocation? = container(container)
}

/** A target's state now. */
@PintivDebugApi
public sealed class TargetLocation {
    /** Laid out: its frame (0 to 1 across and down the screenshot) and the part of the screen it may show in. */
    public class Found(
        public val left: Double,
        public val top: Double,
        public val right: Double,
        public val bottom: Double,
        /** The visible area (its scroll container's frame, or the screen), top and bottom. */
        public val visibleTop: Double = 0.0,
        public val visibleBottom: Double = 1.0,
    ) : TargetLocation()

    /** Known to be in a list but not laid out (a RecyclerView row scrolled away): above or below what shows. */
    public object RowAbove : TargetLocation()

    public object RowBelow : TargetLocation()

    public object Missing : TargetLocation()
}

/** A scroll container now: its frame (0 to 1 down the screenshot) and offset (dp), and the screen's dp height. */
@PintivDebugApi
public class ContainerLocation(
    public val top: Double,
    public val bottom: Double,
    public val offsetX: Double,
    public val offsetY: Double,
    /** The screenshot's height in dp, to turn a scroll difference into the 0-to-1 space. */
    public val screenHeightDp: Double,
)

/** The placement order. Pure, for the JVM tests. */
@PintivDebugApi
public object AnchorPlacement {
    public fun place(x: Double, y: Double, anchor: PinAnchor?, lookup: AnchorLookup?): PinPlacement {
        val raw = PinPlacement.OnScreen(x.coerceIn(0.0, 1.0), y.coerceIn(0.0, 1.0), 4)
        if (anchor == null || lookup == null) return raw
        // 1 and 2: the target, on screen at its frame plus the offset, or off screen as an edge marker. A pin in a scroll
        // view's gap (its target is its own container) skips them: it goes by the scroll offset (3).
        val gap = anchor.scroll?.container == anchor.target
        when (val t = if (gap) TargetLocation.Missing else safeFind(lookup, anchor.target)) {
            is TargetLocation.Found -> {
                val px = t.left + (t.right - t.left) * anchor.offsetX.coerceIn(0.0, 1.0)
                val py = t.top + (t.bottom - t.top) * anchor.offsetY.coerceIn(0.0, 1.0)
                if (px.isFinite() && py.isFinite()) {
                    val vTop = maxOf(0.0, t.visibleTop)
                    val vBottom = minOf(1.0, t.visibleBottom)
                    return when {
                        py < vTop -> PinPlacement.Above(2)
                        py > vBottom -> PinPlacement.Below(2)
                        px < 0.0 || px > 1.0 -> raw
                        else -> PinPlacement.OnScreen(px, py, 1)
                    }
                }
            }
            TargetLocation.RowAbove -> return PinPlacement.Above(2)
            TargetLocation.RowBelow -> return PinPlacement.Below(2)
            TargetLocation.Missing -> Unit
        }
        // 3: by the scroll offset: the pin moves by as much as its container scrolled since the drop.
        val s = anchor.scroll
        if (s != null) {
            val c = try {
                lookup.container(s.container, anchor.target)
            } catch (_: Throwable) {
                null
            }
            if (c != null && c.screenHeightDp > 0) {
                val dy = (c.offsetY - s.offsetY) / c.screenHeightDp
                val ny = y - dy
                if (ny.isFinite()) {
                    return when {
                        ny < c.top -> PinPlacement.Above(3)
                        ny > c.bottom -> PinPlacement.Below(3)
                        else -> PinPlacement.OnScreen(x.coerceIn(0.0, 1.0), ny.coerceIn(0.0, 1.0), 3)
                    }
                }
            }
        }
        // 4: the screenshot's x and y.
        return raw
    }

    private fun safeFind(lookup: AnchorLookup, target: String): TargetLocation = try {
        lookup.find(target)
    } catch (_: Throwable) {
        TargetLocation.Missing
    }
}
