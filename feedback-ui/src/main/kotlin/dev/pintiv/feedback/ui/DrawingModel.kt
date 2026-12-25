@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.net.AnnotationColor
import dev.pintiv.feedback.net.AnnotationKind
import dev.pintiv.feedback.net.AnnotationMark
import kotlin.math.abs
import kotlin.math.hypot

// Pin mode's drawing tools: the tools, the marks and their caps. Pure logic,
// unit-tested; DrawingLayer puts it on screen. Main thread.

/** A drawing tool. [HIDE] is a redaction: painted into the screenshot's pixels, never sent as a mark. */
internal enum class DrawTool(val wire: String) {
    ARROW("arrow"), BOX("box"), PEN("pen"), HIGHLIGHT("highlight"), HIDE("hide");

    /** The mark's kind on the wire; null for [HIDE]. */
    val annotationKind: AnnotationKind?
        get() = when (this) {
            ARROW -> AnnotationKind.ARROW
            BOX -> AnnotationKind.BOX
            PEN -> AnnotationKind.PEN
            HIGHLIGHT -> AnnotationKind.HIGHLIGHT
            HIDE -> null
        }

    /** Hide is always black: it has no colors. */
    val hasColors: Boolean get() = this != HIDE

    /** Arrow, box and hide are dragged from one corner (or the tail) to the other. */
    val isTwoPoint: Boolean get() = this == ARROW || this == BOX || this == HIDE
}

/**
 * A mark's color: one of the color menu's seven defaults, or any color from pintiv's own color picker ("Custom color…").
 * Kept as its RGB (0xRRGGBB, no alpha): the phone draws the real color.
 */
internal class DrawColor(rgb: Int) {
    /** 0xRRGGBB. */
    val rgb: Int = rgb and 0xFFFFFF

    /** The color, opaque, for a Paint. */
    val argb: Int get() = rgb or OPAQUE

    /** The default's name (`red` … `white`), for TalkBack's word and the debug control name; null for a custom color. */
    val defaultName: String? get() = DEFAULTS.indexOf(this).takeIf { it >= 0 }?.let { NAMES[it] }

    val isCustom: Boolean get() = defaultName == null

    /**
     * The color a mark is sent with. The server takes only four mark colors (red, yellow, blue and white), so every
     * color, the defaults and a custom one alike, goes as the nearest of those four by RGB distance; the phone keeps
     * drawing the real color. Red, yellow, blue and white go as themselves.
     */
    val annotationColor: AnnotationColor
        get() {
            var best = AnnotationColor.RED
            var bestDistance = Long.MAX_VALUE
            for ((wire, color) in WIRE_COLORS) {
                val d = distanceSquared(this, color)
                if (d < bestDistance) {
                    best = wire
                    bestDistance = d
                }
            }
            return best
        }

    override fun equals(other: Any?): Boolean = other is DrawColor && other.rgb == rgb
    override fun hashCode(): Int = rgb
    override fun toString(): String = defaultName ?: "custom"

    companion object {
        private const val OPAQUE: Int = -0x1000000

        val RED = DrawColor(0xE5342B)
        val ORANGE = DrawColor(0xFF9500)
        val YELLOW = DrawColor(0xFFD23F)
        val GREEN = DrawColor(0x34C759)

        /** pintiv's blue, whatever the app's theme: it names the same color on the dashboard. */
        val BLUE = DrawColor(0x2504FD)
        val BLACK = DrawColor(0x11111C)
        val WHITE = DrawColor(0xFFFFFF)

        /** The color menu's defaults, in order. */
        val DEFAULTS: List<DrawColor> = listOf(RED, ORANGE, YELLOW, GREEN, BLUE, BLACK, WHITE)
        private val NAMES = listOf("red", "orange", "yellow", "green", "blue", "black", "white")

        /** The server's mark colors, each with the RGB the phone draws it in. */
        private val WIRE_COLORS: List<Pair<AnnotationColor, DrawColor>> = listOf(
            AnnotationColor.RED to RED, AnnotationColor.YELLOW to YELLOW, AnnotationColor.BLUE to BLUE, AnnotationColor.WHITE to WHITE,
        )

        /** The default named [name] (`red` … `white`); null for any other word. */
        fun named(name: String): DrawColor? = NAMES.indexOf(name).takeIf { it >= 0 }?.let { DEFAULTS[it] }

        /**
         * The color last picked, for the whole run of the app: the next marks, the next comment and the next pin mode
         * start with it. Memory only, never on disk. Main thread.
         */
        @Volatile
        var last: DrawColor = RED

        /** The squared RGB distance between two colors. */
        fun distanceSquared(a: DrawColor, b: DrawColor): Long {
            val dr = (a.rgb shr 16 and 0xFF) - (b.rgb shr 16 and 0xFF)
            val dg = (a.rgb shr 8 and 0xFF) - (b.rgb shr 8 and 0xFF)
            val db = (a.rgb and 0xFF) - (b.rgb and 0xFF)
            return dr.toLong() * dr + dg.toLong() * dg + db.toLong() * db
        }
    }
}

/**
 * The drawing tools' bar, in order: the color button first, then the tools and undo. There is no ×: Done, beside the
 * bar, closes the tools.
 */
internal enum class DrawBarItem { COLOR, ARROW, BOX, PEN, HIGHLIGHT, HIDE, UNDO;

    /** The tool this item picks; null for the color button and undo. */
    val tool: DrawTool?
        get() = when (this) {
            ARROW -> DrawTool.ARROW
            BOX -> DrawTool.BOX
            PEN -> DrawTool.PEN
            HIGHLIGHT -> DrawTool.HIGHLIGHT
            HIDE -> DrawTool.HIDE
            COLOR, UNDO -> null
        }
}

/** What the drawing tools show, from their state. Pure, for the JVM tests. */
internal object DrawingRules {
    /** Done shows whenever the tools show: it is how they close (back to the comment), drawn on or not. */
    fun doneVisible(toolsShown: Boolean): Boolean = toolsShown

    /** The color button works with every tool but hide (always black). */
    fun colorEnabled(tool: DrawTool): Boolean = tool.hasColors

    /** The color menu (or the color picker) shows only with the tools shown and a tool that has colors. */
    fun colorMenuVisible(wantsOpen: Boolean, toolsShown: Boolean, tool: DrawTool): Boolean = wantsOpen && toolsShown && tool.hasColors
}

/** The custom color picker's math: hue, saturation and brightness to RGB and back. Pure, for the JVM tests. */
internal object ColorPickerMath {
    /** [h] 0 to 360, [s] and [v] 0 to 1 (out-of-range and non-finite values are clamped) to 0xRRGGBB. */
    fun hsvToRgb(h: Float, s: Float, v: Float): Int {
        val hh = if (h.isFinite()) ((h % 360f) + 360f) % 360f else 0f
        val ss = if (s.isFinite()) s.coerceIn(0f, 1f) else 0f
        val vv = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
        val c = vv * ss
        val x = c * (1f - kotlin.math.abs((hh / 60f) % 2f - 1f))
        val m = vv - c
        val (r, g, b) = when ((hh / 60f).toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        fun byte(f: Float) = Math.round(((f + m) * 255f).coerceIn(0f, 255f))
        return (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
    }

    /** 0xRRGGBB to hue (0 to 360), saturation and brightness (0 to 1). */
    fun rgbToHsv(rgb: Int): FloatArray {
        val r = (rgb shr 16 and 0xFF) / 255f
        val g = (rgb shr 8 and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val d = max - min
        val h = when {
            d == 0f -> 0f
            max == r -> 60f * (((g - b) / d) % 6f)
            max == g -> 60f * ((b - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }
        return floatArrayOf((h + 360f) % 360f, if (max == 0f) 0f else d / max, max)
    }
}

/** One mark, in points 0 to 1 of the screenshot (top-left origin), as parallel arrays. */
internal class DrawnMark(val tool: DrawTool, val color: DrawColor, val xs: FloatArray, val ys: FloatArray) {
    val size: Int get() = minOf(xs.size, ys.size)

    fun toNet(): AnnotationMark = AnnotationMark(
        tool.annotationKind ?: AnnotationKind.PEN, color.annotationColor,
        DoubleArray(size) { xs[it].toDouble() }, DoubleArray(size) { ys[it].toDouble() },
    )

    override fun equals(other: Any?): Boolean = other is DrawnMark && other.tool == tool && other.color == color &&
        other.xs.contentEquals(xs) && other.ys.contentEquals(ys)

    override fun hashCode(): Int = (tool.hashCode() * 31 + color.hashCode()) * 31 + xs.contentHashCode() * 17 + ys.contentHashCode()
}

/** What the drawing hands the draft: the marks to send and the areas to paint black. */
internal data class DrawingOutput(val marks: List<DrawnMark>, val hides: List<NormalizedRect>) {
    val isEmpty: Boolean get() = marks.isEmpty() && hides.isEmpty()

    companion object {
        val EMPTY = DrawingOutput(emptyList(), emptyList())
    }
}

/**
 * The marks drawn in one pin mode, the one being drawn, and the chosen tool and color. Bounded: at most [MAX_MARKS]
 * marks and [MAX_HIDES] hidden areas, and [MAX_RAW_POINTS] points in a stroke.
 */
internal class DrawingModel {
    var tool: DrawTool = DrawTool.ARROW

    /** The color for the next marks: the one last picked in this run of the app ([DrawColor.last]). */
    var color: DrawColor = DrawColor.last

    private val list = ArrayList<DrawnMark>()
    val marks: List<DrawnMark> get() = list

    /** The mark under the finger, until it lifts. */
    var current: DrawnMark? = null
        private set
    private var cx = FloatArray(16)
    private var cy = FloatArray(16)
    private var cn = 0
    private var currentTool = DrawTool.ARROW
    private var currentColor = color

    /** The person picked [c] (a default or a custom color): it draws the next marks and stays picked ([DrawColor.last]). */
    fun pickColor(c: DrawColor) {
        color = c
        DrawColor.last = c
    }

    val hasMarks: Boolean get() = list.isNotEmpty()
    val markCount: Int get() = list.count { it.tool != DrawTool.HIDE }
    val hideCount: Int get() = list.count { it.tool == DrawTool.HIDE }

    fun canStart(t: DrawTool): Boolean = if (t == DrawTool.HIDE) hideCount < MAX_HIDES else markCount < MAX_MARKS

    /** A finger went down at ([x], [y]) (0 to 1). False when the cap is reached (nothing starts). */
    fun begin(x: Float, y: Float): Boolean {
        current = null
        cn = 0
        if (!x.isFinite() || !y.isFinite() || !canStart(tool)) return false
        currentTool = tool
        currentColor = color
        add(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
        if (tool.isTwoPoint) add(cx[0], cy[0])
        publish()
        return true
    }

    /** The finger moved: a two-point mark's end follows it; a stroke gains a point (when it moved far enough). */
    fun move(x: Float, y: Float, publish: Boolean = true) {
        if (cn == 0 || !x.isFinite() || !y.isFinite()) return
        val px = x.coerceIn(0f, 1f)
        val py = y.coerceIn(0f, 1f)
        if (currentTool.isTwoPoint) {
            cx[1] = px
            cy[1] = py
        } else {
            if (hypot(px - cx[cn - 1], py - cy[cn - 1]) < MIN_STEP) return
            if (cn >= MAX_RAW_POINTS) halve()
            add(px, py)
        }
        if (publish) publish() else dirty = true
    }

    /** A batch of [move]s changed the stroke since it was last published. */
    private var dirty = false

    /** Publishes the stroke after a batch of [move]s with `publish = false`: one copy per touch event that moved it. */
    fun flush() {
        if (cn > 0 && dirty) publish()
    }

    /** The finger lifted: the mark is kept (and returned) unless it is too small to be meant. */
    fun end(): DrawnMark? {
        val m = current
        current = null
        cn = 0
        if (m == null || !isMeant(m) || !canStart(m.tool)) return null
        list.add(m)
        return m
    }

    /** Every mark goes (the comment they belong to was discarded). */
    fun clear() = keepFirst(0)

    /** Only the first [count] marks stay (those from before the discarded comment); the rest go. */
    fun keepFirst(count: Int) {
        while (list.size > count.coerceAtLeast(0)) list.removeAt(list.size - 1)
        current = null
        cn = 0
    }

    /** The touch was taken away (a system gesture): nothing is kept. */
    fun cancel() {
        current = null
        cn = 0
    }

    /** Removes the last mark (a hidden area included). False when there's none. */
    fun undo(): Boolean {
        if (list.isEmpty()) return false
        list.removeAt(list.size - 1)
        return true
    }

    /**
     * A kept comment came back ("Continue your comment?"): its marks, then its hidden areas as hide marks, in place of
     * any (within the caps).
     */
    fun restore(output: DrawingOutput) {
        current = null
        cn = 0
        list.clear()
        list.addAll(output.marks.filter { it.tool != DrawTool.HIDE }.take(MAX_MARKS))
        for (r in output.hides.take(MAX_HIDES)) {
            list.add(DrawnMark(DrawTool.HIDE, DrawColor.BLACK, floatArrayOf(r.left, r.right), floatArrayOf(r.top, r.bottom)))
        }
    }

    /** The marks to send (every mark but hide, in the order drawn) and the hidden areas. */
    fun output(): DrawingOutput = DrawingOutput(
        list.filter { it.tool != DrawTool.HIDE },
        list.filter { it.tool == DrawTool.HIDE }.mapNotNull { hideRect(it) },
    )

    private fun add(x: Float, y: Float) {
        if (cn == cx.size) {
            cx = cx.copyOf(cn * 2)
            cy = cy.copyOf(cn * 2)
        }
        cx[cn] = x
        cy[cn] = y
        cn++
    }

    /** Every other point, the first and the last kept. */
    private fun halve() {
        if (cn <= 2) return
        val lx = cx[cn - 1]
        val ly = cy[cn - 1]
        var j = 0
        var i = 0
        while (i < cn - 1) {
            cx[j] = cx[i]
            cy[j] = cy[i]
            j++
            i += 2
        }
        cx[j] = lx
        cy[j] = ly
        cn = j + 1
    }

    private fun publish() {
        dirty = false
        current = DrawnMark(currentTool, currentColor, cx.copyOf(cn), cy.copyOf(cn))
    }

    companion object {
        /** The marks sent (the server's limit). */
        const val MAX_MARKS: Int = 64

        /** The hidden areas: as many as review's masks. */
        const val MAX_HIDES: Int = Draft.MAX_CUSTOMER_MASKS

        /** A stroke keeps at most this many points while drawn; at the cap every other point goes (ends kept). */
        const val MAX_RAW_POINTS: Int = 1_000

        /** A stroke's next point is kept only this far (0 to 1) from the last one. */
        const val MIN_STEP: Float = 0.002f

        /** An arrow or box shorter than this (0 to 1) is a stray tap. */
        const val MIN_LENGTH: Float = 0.01f

        fun hideRect(m: DrawnMark): NormalizedRect? {
            if (m.size < 2) return null
            return NormalizedRect.between(m.xs[0], m.ys[0], m.xs[m.size - 1], m.ys[m.size - 1])
        }

        fun isMeant(m: DrawnMark): Boolean {
            if (m.size < 2) return false
            val dx = m.xs[m.size - 1] - m.xs[0]
            val dy = m.ys[m.size - 1] - m.ys[0]
            return when (m.tool) {
                DrawTool.HIDE -> hideRect(m) != null
                DrawTool.ARROW -> hypot(dx, dy) >= MIN_LENGTH
                DrawTool.BOX -> abs(dx) >= MIN_LENGTH && abs(dy) >= MIN_LENGTH
                DrawTool.PEN, DrawTool.HIGHLIGHT -> true
            }
        }
    }
}
