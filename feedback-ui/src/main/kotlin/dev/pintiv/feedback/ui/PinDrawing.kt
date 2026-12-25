package dev.pintiv.feedback.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The dropped pin (the design's "Feedback pin"): two layers, each casting the design's shadow. Underneath, a backing
 * in the pin's edge color ([BrandColors.pinEdge]: white, or dark ink on a light [primary]): the teardrop filled with it,
 * with an edge [PinLook.EDGE] outside it. On top, the pin in [primary] with its speech bubble cut out, so the bubble
 * shows the backing, not the screen, on any background. Its tip marks the spot. 27 × 32 dp at scale 1 ([sizeDp] scales all of it). The floating button's mark and the logo keep their
 * see-through bubble: they don't draw through this.
 */
internal class PinDrawing(context: Context, primary: Int, sizeDp: Float = 32f) {
    val height: Float = context.dpF(sizeDp)
    val width: Float = height * PinGlyph.WIDTH / PinGlyph.HEIGHT
    /** Pixels per design unit (the design is 32 units high). */
    private val unit = height / PinGlyph.HEIGHT
    private val outline = Path()
    private val outer = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary; style = Paint.Style.FILL }
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BrandColors.pinEdge(primary)
        // The stroke's outer half is the edge; its inner half and the fill are the backing.
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = PinLook.edgeStrokePx(unit)
        strokeJoin = Paint.Join.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { color = PinLook.SHADOW_COLOR }
    private val shadowDy = PinLook.SHADOW_DY * unit
    /** The pin with its edge and shadows, about the tip: the group a fade draws into. */
    private val groupBounds = RectF()
    /** The two layers' blurred shadows (the backing's, the pin's), made at the first draw; a null one isn't drawn. */
    private var shadows: Array<PinShadow?>? = null

    init {
        // The glyph's tip at (0, 0), scaled from the design's units to pixels.
        val m = Matrix()
        m.setTranslate(-PinGlyph.TIP_X, -PinGlyph.TIP_Y)
        m.postScale(unit, unit)
        PinGlyph.path().transform(m, outline)
        PinGlyph.outerPath().transform(m, outer)
        outer.computeBounds(groupBounds, true)
        val box = PinLook.shadowBox(groupBounds.left, groupBounds.top, groupBounds.right, groupBounds.bottom, backing.strokeWidth, PinLook.shadowSigmaPx(unit))
        groupBounds.set(box[0].toFloat(), box[1].toFloat(), (box[0] + box[2]).toFloat(), (box[1] + box[3]).toFloat() + shadowDy)
    }

    /** Draws the pin with its tip at ([x], [y]), scaled by [scale] about the tip. */
    fun draw(canvas: Canvas, x: Float, y: Float, scale: Float, alpha: Float) {
        if (scale <= 0f || alpha <= 0f) return
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        val s = shadows ?: arrayOf(PinShadow.of(outer, backing.strokeWidth, unit), PinShadow.of(outline, 0f, unit)).also { shadows = it }
        val count = canvas.save()
        canvas.translate(x, y)
        canvas.scale(scale, scale)
        // A fade (the drop) fades the pin as one piece, as the design's component would: the layers at full strength
        // in a layer drawn at [a], so the backing never shows through a half-clear pin.
        if (PinLook.fadesAsGroup(a)) canvas.saveLayerAlpha(groupBounds, a)
        shadowPaint.alpha = PinLook.SHADOW_ALPHA
        // As the design stacks them: the backing's shadow, the backing, the pin's shadow (it shades the top of the
        // bubble a little), the pin.
        s[0]?.draw(canvas, shadowDy, shadowPaint)
        canvas.drawPath(outer, backing)
        s[1]?.draw(canvas, shadowDy, shadowPaint)
        canvas.drawPath(outline, fillPaint)
        canvas.restoreToCount(count)
    }
}

/**
 * One layer's drop shadow, blurred once into a small alpha-only bitmap and drawn with the shadow's color: blur mask
 * filters only draw on the GPU from Android 9, and this looks the same from Android 7 on. About 20 KB at 32 dp on a
 * 3x screen; two per [PinDrawing].
 */
internal class PinShadow private constructor(private val mask: Bitmap, private val left: Float, private val top: Float) {
    fun draw(canvas: Canvas, dy: Float, paint: Paint) {
        if (!mask.isRecycled) canvas.drawBitmap(mask, left, top + dy, paint)
    }

    companion object {
        /**
         * The blurred shadow of [path] (filled, and stroked [stroke] wide when it's above 0), at [unit] pixels a design
         * unit; null when it can't be made (out of memory, say): the pin then draws without it.
         */
        fun of(path: Path, stroke: Float, unit: Float): PinShadow? = try {
            val sigma = PinLook.shadowSigmaPx(unit)
            val bounds = RectF()
            path.computeBounds(bounds, true)
            val box = PinLook.shadowBox(bounds.left, bounds.top, bounds.right, bounds.bottom, stroke, sigma)
            val mask = Bitmap.createBitmap(box[2], box[3], Bitmap.Config.ALPHA_8)
            // Drawn pixel for pixel: a software canvas (a host window without hardware acceleration) would otherwise
            // scale it from the device's first density to the window's (after a Display size change).
            mask.density = Bitmap.DENSITY_NONE
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF000000.toInt()
                style = if (stroke > 0f) Paint.Style.FILL_AND_STROKE else Paint.Style.FILL
                strokeWidth = stroke
                strokeJoin = Paint.Join.ROUND
                PinLook.blurRadiusPx(sigma)?.let { maskFilter = BlurMaskFilter(it, BlurMaskFilter.Blur.NORMAL) }
            }
            val c = Canvas(mask)
            c.translate(-box[0].toFloat(), -box[1].toFloat())
            c.drawPath(path, paint)
            PinShadow(mask, box[0].toFloat(), box[1].toFloat())
        } catch (_: Throwable) {
            null
        }
    }
}

/** The dropped pin's measures from the design's "Feedback pin", in design units (dp on the 32 dp pin), and their math. Pure, for JVM tests. */
internal object PinLook {
    /** The edge outside the pin, in its edge color (the design's 2 px outside stroke). */
    const val EDGE: Float = 2f
    /** The shadow's color, #040838, drawn at [SHADOW_ALPHA] (30 %). */
    const val SHADOW_COLOR: Int = 0xFF040838.toInt()
    const val SHADOW_ALPHA: Int = 0x4D
    /** The shadow's offset down. */
    const val SHADOW_DY: Float = 2f
    /** The design's blur (Figma's radius, which is twice the Gaussian's sigma, as in CSS). */
    const val SHADOW_BLUR: Float = 4f

    /** The backing's stroke at [unit] pixels a design unit: its outer half is the [EDGE], the inner half under the pin. */
    fun edgeStrokePx(unit: Float): Float = EDGE * 2f * unit

    /** Whether a draw at [alpha] (0 to 255) fades the pin as one group (only when it isn't fully opaque). */
    fun fadesAsGroup(alpha: Int): Boolean = alpha < 255

    /** The Gaussian's sigma in pixels at [unit] pixels a design unit. */
    fun shadowSigmaPx(unit: Float): Float = SHADOW_BLUR / 2f * unit

    /**
     * BlurMaskFilter's radius for [sigma]: Android turns a radius r into sigma 0.57735 r + 0.5. Null when [sigma] is
     * too small for that (half a pixel or less): the shadow is then drawn sharp.
     */
    fun blurRadiusPx(sigma: Float): Float? = ((sigma - 0.5f) / 0.57735f).takeIf { it > 0f }

    /**
     * The shadow bitmap's box for a path with these bounds, stroked [stroke] wide, blurred by [sigma]: whole pixels
     * (left, top, width, height), with room for half the stroke and three sigmas of blur on every side.
     */
    fun shadowBox(left: Float, top: Float, right: Float, bottom: Float, stroke: Float, sigma: Float): IntArray {
        val pad = stroke / 2f + ceil(3f * sigma) + 1f
        val l = floor(left - pad).toInt()
        val t = floor(top - pad).toInt()
        val r = ceil(right + pad).toInt()
        val b = ceil(bottom + pad).toInt()
        return intArrayOf(l, t, (r - l).coerceAtLeast(1), (b - t).coerceAtLeast(1))
    }
}

/**
 * The pin's shape from the design's SVG, in its own units: 27 wide and 32 high, the tip at
 * ([TIP_X], [TIP_Y]). The second subpath is the speech bubble, cut out with the even-odd rule.
 */
internal object PinGlyph {
    const val WIDTH: Float = 27f
    const val HEIGHT: Float = 32f
    const val TIP_X: Float = 13.5f
    const val TIP_Y: Float = 32f

    // The SVG's path at 1x, moved so the shape's box starts at (0, 0).
    private const val OUTER = "M4.1472 23.5355C2.2051 21.6457 0.8655 19.2106 0.3005 16.5434C-0.2645 13.8763 -0.0291 11.0989 " +
        "0.9765 8.5683C1.9821 6.0377 3.712 3.8696 5.9437 2.3428C8.1754 0.8159 10.8069 0 13.5 0C16.1931 0 18.8246 0.8159 " +
        "21.0563 2.3428C23.288 3.8696 25.0179 6.0377 26.0235 8.5683C27.0291 11.0989 27.2646 13.8763 26.6995 16.5434C26.1345 " +
        "19.2106 24.7949 21.6457 22.8528 23.5355L14.6214 31.5433C14.3198 31.8364 13.918 32 13.5 32C13.082 32 12.6802 " +
        "31.8364 12.3786 31.5433L4.1472 23.5355Z"
    private const val BUBBLE = "M6.21 12.9077C6.21 11.4217 6.6549 9.9707 7.4858 8.746C8.3168 7.5213 9.4948 6.5807 10.8644 " +
        "6.0481C12.234 5.5156 13.7308 5.4162 15.1573 5.7631C16.5838 6.11 17.873 6.8868 18.8547 7.9911C19.8363 9.0954 " +
        "20.4644 10.4752 20.6559 11.9485C20.8474 13.4218 20.5935 14.9193 19.9275 16.2434C19.2615 17.5674 18.2149 18.6558 " +
        "16.9256 19.365C15.6364 20.0741 14.1652 20.3706 12.7062 20.2154C10.3788 19.9674 8.9586 21.4133 7.4844 22.4598C7.363 " +
        "22.5459 7.2206 22.5966 7.0727 22.6063C6.9248 22.6161 6.7771 22.5845 6.6456 22.5152C6.5142 22.4458 6.4041 22.3412 " +
        "6.3273 22.2128C6.2505 22.0844 6.2099 21.9371 6.21 21.787V12.9077Z"

    /** The pin as one even-odd path (teardrop minus bubble). A new path each call. */
    fun path(): Path = Path().apply {
        fillType = Path.FillType.EVEN_ODD
        SvgPath.append(this, OUTER)
        SvgPath.append(this, BUBBLE)
    }

    /** The teardrop alone, for the edge and the shadow. A new path each call. */
    fun outerPath(): Path = Path().apply { SvgPath.append(this, OUTER) }
}

/** Reads the absolute M, L, H, V, C and Z commands of an SVG path (all pintiv's icons use) into an Android [Path]. */
internal object SvgPath {
    fun append(path: Path, d: String) {
        for (cmd in SvgPathParser.parse(d)) {
            when (cmd.op) {
                'M' -> path.moveTo(cmd.args[0], cmd.args[1])
                'L' -> path.lineTo(cmd.args[0], cmd.args[1])
                'C' -> path.cubicTo(cmd.args[0], cmd.args[1], cmd.args[2], cmd.args[3], cmd.args[4], cmd.args[5])
                'Z' -> path.close()
            }
        }
    }
}

/** The pure part of [SvgPath]: absolute commands, with H and V turned into L. For JVM tests. */
internal object SvgPathParser {
    class Command(val op: Char, val args: FloatArray)

    private val ARITY = mapOf('M' to 2, 'L' to 2, 'H' to 1, 'V' to 1, 'C' to 6, 'Z' to 0)

    /**
     * The path's tokens: a command letter (M, L, H, V, C or Z), or a number (`-?[0-9]*\.?[0-9]+(e-?[0-9]+)?`); anything
     * else (spaces, commas) separates them. A plain scan, not a regex: Kotlin's `Regex.findAll` makes a new native
     * matcher, with its own copy of the whole string, for every token, and those copies stay in the native heap until a
     * GC (the logo's 2,626-character path alone left 3 MB at every open).
     */
    fun tokens(d: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < d.length) {
            val c = d[i]
            if (c == 'M' || c == 'L' || c == 'H' || c == 'V' || c == 'C' || c == 'Z') {
                out.add(c.toString())
                i++
                continue
            }
            val end = numberEnd(d, i)
            if (end > i) {
                out.add(d.substring(i, end))
                i = end
            } else {
                i++
            }
        }
        return out
    }

    /** Where the number starting at [start] ends (as the pattern above), or [start] when none starts there. */
    private fun numberEnd(d: String, start: Int): Int {
        var i = start
        if (i < d.length && d[i] == '-') i++
        val intStart = i
        while (i < d.length && d[i] in '0'..'9') i++
        if (i + 1 < d.length && d[i] == '.' && d[i + 1] in '0'..'9') {
            i += 2
            while (i < d.length && d[i] in '0'..'9') i++
        } else if (i == intStart) {
            return start
        }
        // An exponent only when digits follow it.
        if (i < d.length && d[i] == 'e') {
            var j = i + 1
            if (j < d.length && d[j] == '-') j++
            if (j < d.length && d[j] in '0'..'9') {
                while (j < d.length && d[j] in '0'..'9') j++
                i = j
            }
        }
        return i
    }

    fun parse(d: String): List<Command> {
        val out = ArrayList<Command>()
        val tokens = tokens(d)
        var i = 0
        var op = 'M'
        var x = 0f
        var y = 0f
        var startX = 0f
        var startY = 0f
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.length == 1 && t[0] in ARITY) {
                op = t[0]
                i++
                if (op == 'Z') {
                    out.add(Command('Z', FloatArray(0)))
                    x = startX
                    y = startY
                    continue
                }
            }
            val n = ARITY.getValue(op)
            if (n == 0 || i + n > tokens.size) break
            val a = FloatArray(n) { tokens[i + it].toFloat() }
            i += n
            when (op) {
                'M' -> {
                    out.add(Command('M', a)); x = a[0]; y = a[1]; startX = x; startY = y
                    op = 'L' // numbers after a moveto are linetos
                }
                'L' -> { out.add(Command('L', a)); x = a[0]; y = a[1] }
                'H' -> { x = a[0]; out.add(Command('L', floatArrayOf(x, y))) }
                'V' -> { y = a[0]; out.add(Command('L', floatArrayOf(x, y))) }
                'C' -> { out.add(Command('C', a)); x = a[4]; y = a[5] }
            }
        }
        return out
    }
}
