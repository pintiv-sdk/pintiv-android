@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.net.AnnotationColor
import dev.pintiv.feedback.net.AnnotationKind
import dev.pintiv.feedback.net.AnnotationMark
import kotlin.math.abs
import kotlin.math.hypot

// Pin mode's drawing tools (§4, frames 1a and 1b): the tools, the marks and their caps. Pure logic,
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

/** A mark's color (frame 1b): red, yellow, pintiv blue, white. */
internal enum class DrawColor(val argb: Int) {
    RED(0xFFE5342B.toInt()), YELLOW(0xFFFFD23F.toInt()), BLUE(0xFF2504FD.toInt()), WHITE(0xFFFFFFFF.toInt());

    val annotationColor: AnnotationColor
        get() = when (this) {
            RED -> AnnotationColor.RED
            YELLOW -> AnnotationColor.YELLOW
            BLUE -> AnnotationColor.BLUE
            WHITE -> AnnotationColor.WHITE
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
    var color: DrawColor = DrawColor.RED

    private val list = ArrayList<DrawnMark>()
    val marks: List<DrawnMark> get() = list

    /** The mark under the finger, until it lifts. */
    var current: DrawnMark? = null
        private set
    private var cx = FloatArray(16)
    private var cy = FloatArray(16)
    private var cn = 0
    private var currentTool = DrawTool.ARROW
    private var currentColor = DrawColor.RED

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
