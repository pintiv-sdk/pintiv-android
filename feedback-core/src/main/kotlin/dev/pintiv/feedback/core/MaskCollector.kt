package dev.pintiv.feedback.core

import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView

/**
 * Walks a window's view tree on the main thread and returns the rectangles to mask, in window pixels.
 *
 * What is masked follows [hiding] (the project's Screenshot privacy). At [ScreenshotHiding.STANDARD] (the default):
 * sensitive fields ([SensitiveFields]: password input types or transformations, and password, one-time code and card
 * autofill hints), views marked `pintivMasked = true`, every web view not marked `pintivMasked = false`, views pintiv
 * can't see into (Flutter, Compose without `feedback-compose`), and what a [PintivViewMaskSource] reports inside a
 * view it handles (Compose). At [ScreenshotHiding.SECURE_FIELDS_ONLY]: the same without the app's own marks
 * (`pintivMasked = true`, and `Modifier.pintivMask()` through [PintivHidingMaskSource]). At [ScreenshotHiding.NONE]:
 * password and one-time-code fields only ([SensitiveFields.isAlwaysCovered], and what a [PintivHidingMaskSource]
 * reports at that level; a Compose view whose source can't read it is masked whole), and the walk still finds the
 * surfaces the capture copies. Fails closed: past [MAX_VIEWS] views or
 * [MAX_MASKS] masks the walk returns null, and the capture returns no screenshot rather than one that might miss a
 * mask.
 */
@OptIn(PintivCaptureInternalApi::class, PintivWrapperApi::class)
internal class MaskCollector(
    private val sources: List<PintivViewMaskSource>,
    private val hiding: ScreenshotHiding = ScreenshotHiding.STANDARD,
    /**
     * The content hook's answers ([PintivContentHook]): a view that was asked is masked by its answer's masks instead of
     * the web view and self-drawing rules, and covered whole when its answer can't be used.
     */
    private val content: ContentAnswers? = null,
    /**
     * The capture's last try: a mask under a running View animation covers the area its content is confined to
     * instead of making the capture wait ([Scan.animating]).
     */
    private val coverMoving: Boolean = false,
) {
    class TooManyException : Exception()

    var viewsVisited: Int = 0
        private set

    /**
     * What one walk of a window found: masks in window pixels ([masks]; the same with what each covers, in [walk]), and
     * the surfaces the window's copy doesn't hold.
     */
    class Scan(
        val walk: List<WalkMask>,
        val surfaceViews: List<SurfaceView>,
        val textureViews: List<TextureView>,
        /**
         * A mask is on or inside a view that a running View animation moves (or that is leaving its parent while one
         * runs): it is drawn somewhere the walk can't place, so the capture waits, or takes no screenshot.
         */
        val animating: Boolean = false,
    ) {
        val masks: List<PxRect> get() = walk.map { it.rect }
    }

    /** A Compose node's identity in a walk: its host view and its semantics id. */
    private data class SourceKey(val host: View, val id: Long)

    /**
     * The views with a content provider when the walk started ([PintivContentHook.registeredNow]). One that this capture
     * didn't ask (registered after its question went out, or while it waited) has no answer here: covered whole, at
     * every level, as one that didn't answer in time.
     */
    private var provided: List<View> = emptyList()

    private var surfaceViews = ArrayList<SurfaceView>()
    private var textureViews = ArrayList<TextureView>()

    /** Set during a walk: a mask was added under a running View animation. */
    private var animating = false

    fun collect(root: View): Scan? = try {
        val out = ArrayList<WalkMask>()
        surfaceViews = ArrayList()
        textureViews = ArrayList()
        animating = false
        provided = PintivContentHook.registeredNow()
        rootPan = WindowPan.of(root)
        walk(root, out)
        Scan(out, surfaceViews, textureViews, animating)
    } catch (_: TooManyException) {
        PintivLog.d("mask walk over its caps (views $viewsVisited)")
        null
    } catch (_: TransitionRunningException) {
        PintivLog.d("layout transition running; no screenshot")
        null
    }

    class TransitionRunningException : Exception()

    /**
     * One view to visit: whether a masked ancestor's box doesn't hold it, and, when a View animation (or a removal
     * still drawn) moves what it draws, the view whose area holds it ([moving]: everything it draws stays inside the
     * nearest view clipped to its own bounds, from there up) and whether that animation is still running ([running]).
     */
    private class Visit(val view: View, val insideMasked: Boolean, val moving: View? = null, val running: Boolean = false)

    /** The pan of the window being walked, for masks a source gives in window pixels (which include it). */
    private var rootPan: WindowPan.Pan? = null

    private fun walk(root: View, out: MutableList<WalkMask>) {
        val stack = ArrayDeque<Visit>()
        stack.addLast(Visit(root, insideMasked = false))
        while (stack.isNotEmpty()) {
            val visit = stack.removeLast()
            val v = visit.view
            val insideMasked = visit.insideMasked
            if (++viewsVisited > MAX_VIEWS) throw TooManyException()
            // INVISIBLE and GONE views draw nothing, nor does anything inside them, unless a legacy View animation
            // still runs on them (a ViewGroup keeps drawing such a child, e.g. startAnimation(fadeOut) then GONE).
            if (v.visibility != View.VISIBLE && v.animation == null) continue
            // A running LayoutTransition draws views that are leaving, which the walk can't reach: fail closed.
            if (v is ViewGroup && v.layoutTransition?.isRunning == true) throw TransitionRunningException()
            // A legacy View animation moves what the view draws, not where the view is: masks under it can't be placed
            // where the view is. A running one makes the capture wait; an ended one that keeps its last frame
            // (fillAfter), or one not started yet, covers the area the view draws in.
            val state = animationOf(v)
            val moving = visit.moving ?: if (state != NOT_ANIMATED) (v.parent as? View ?: v) else null
            val running = visit.running || state == RUNNING
            this.movingArea = moving
            this.movingRunning = running
            val asked = content?.wasAsked(v) == true
            // A view with a provider that this capture didn't ask: no answer, so covered whole whatever the level.
            val unasked = !asked && provided.isNotEmpty() && provided.any { it === v }
            val masked = insideMasked || unasked || if (asked) isMaskedByApp(v, hiding) else isMasked(v, hiding)
            if (v is ViewGroup) pushLeaving(v, stack, masked, moving)
            if (!masked && asked) {
                // A wrapper's view (a Capacitor web view): its answer's masks, or the whole view without a usable one.
                val answer = content?.usable(v)
                val boxes = answer?.let { ContentAnswerCheck.maskRects(it, hiding) }
                if (boxes == null) {
                    addView(v, out)
                    if (v is ViewGroup && !clippedToItself(v)) pushChildren(v, stack, true, moving, running)
                    continue
                }
                // Each box from the page, with no key: walks match them in order (the same answer, the same order).
                for (box in boxes) add(WalkMask(rectOf(v, box) ?: continue, null), out)
            }
            if (masked) {
                addView(v, out)
                // The box covers everything inside it only when the view is clipped to its own bounds (its parent
                // clips its children). Otherwise its children may draw outside it: each is masked in turn.
                if (v is ViewGroup && !clippedToItself(v)) pushChildren(v, stack, true, moving, running)
                continue
            }
            // A SurfaceView's content is a separate surface, outside the window's own; a TextureView's isn't drawn by
            // a software canvas. The capture copies both separately.
            if (v is SurfaceView) surfaceViews.add(v) else if (v is TextureView) textureViews.add(v)
            val source = sourceFor(v)
            if (source != null) {
                val found = ArrayList<WalkMask>()
                val ok = try {
                    val sink = object : PintivLocalMaskSink {
                        override fun add(left: Float, top: Float, right: Float, bottom: Float) {
                            if (found.size >= MAX_MASKS) throw TooManyException()
                            found.add(WalkMask(fromWindowPixels(left, top, right, bottom), null))
                        }

                        override fun add(key: Long, left: Float, top: Float, right: Float, bottom: Float) {
                            if (found.size >= MAX_MASKS) throw TooManyException()
                            found.add(WalkMask(fromWindowPixels(left, top, right, bottom), SourceKey(v, key)))
                        }

                        override fun addInView(key: Long, left: Float, top: Float, right: Float, bottom: Float) {
                            if (found.size >= MAX_MASKS) throw TooManyException()
                            // In the view's own pixels: placed through the view tree, as the walk places views.
                            val box = PxRect(left, top, right, bottom)
                            if (box.isEmpty) return
                            if (!(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())) throw UnplaceableException()
                            val r = rectOf(v, box, clipToView = false) ?: return
                            found.add(WalkMask(r, SourceKey(v, key)))
                        }
                    }
                    // A source that doesn't follow the level reports all it finds: over-masking, never under.
                    if (source is PintivHidingMaskSource) source.collect(v, sink, hiding) else source.collect(v, sink)
                } catch (e: TooManyException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    val window = PxRect(0f, 0f, root.width.toFloat(), root.height.toFloat())
                    for (m in found) add(WalkMask(m.rect.intersect(window) ?: continue, m.key), out)
                } else {
                    // Couldn't read inside it: mask all of it.
                    addView(v, out)
                    continue
                }
            }
            if (v is ViewGroup) pushChildren(v, stack, false, moving, running)
        }
    }

    private class UnplaceableException : Exception()

    /**
     * A source's box in window pixels as Android reports positions (getLocationInWindow, Compose's boundsInWindow:
     * less the window's pan), in the view tree's pixels as the walk's other masks are: the pan lower, over its whole
     * range. A pan that can't be read can't place it: the source's view is masked whole.
     */
    private fun fromWindowPixels(left: Float, top: Float, right: Float, bottom: Float): PxRect {
        val pan = rootPan ?: throw UnplaceableException()
        if (!(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())) throw UnplaceableException()
        return PxRect(left, top + pan.low, right, bottom + pan.high)
    }

    /** The visited view's moving area and whether its animation runs, for [add]. */
    private var movingArea: View? = null
    private var movingRunning = false

    /**
     * Who reads inside [v], if anyone. At [ScreenshotHiding.NONE] only a source that follows the level
     * ([PintivHidingMaskSource]: pintiv's Compose source, which then reports password and one-time-code fields only)
     * is asked, and a Compose view without one isn't masked whole: nothing but those fields is masked there.
     */
    private fun sourceFor(v: View): PintivViewMaskSource? {
        val found = if (hiding == ScreenshotHiding.NONE) {
            sources.firstOrNull { it is PintivHidingMaskSource && safeHandles(it, v) }
        } else {
            sources.firstOrNull { safeHandles(it, v) }
        }
        return found ?: fallbackSource(hiding, ComposeMasks.isComposeHost(v))
    }

    private fun pushChildren(v: ViewGroup, stack: ArrayDeque<Visit>, insideMasked: Boolean, moving: View?, running: Boolean) {
        for (i in v.childCount - 1 downTo 0) {
            val child = v.getChildAt(i) ?: continue
            stack.addLast(Visit(child, insideMasked, moving, running))
        }
    }

    /**
     * Children that were removed from [v] but are still drawn while their exit animation runs (a ViewGroup's
     * disappearing children): not among its children, so visited here, as moved by an animation, and masked whole
     * when [v] is.
     */
    private fun pushLeaving(v: ViewGroup, stack: ArrayDeque<Visit>, masked: Boolean, moving: View?) {
        // Past the cap: not all can be visited, so no screenshot.
        val leaving = LeavingViews.of(v) ?: throw TooManyException()
        // Drawn wherever their animation has them, inside v's area (or the area of an animation that moves v):
        // anything masked there makes the capture wait.
        for (child in leaving.asReversed()) stack.addLast(Visit(child, masked, moving ?: v, running = true))
    }

    private fun safeHandles(s: PintivViewMaskSource, v: View): Boolean = try {
        s.handles(v)
    } catch (_: Throwable) {
        false
    }

    /** Masks [v]'s box, keyed by the view itself. */
    private fun addView(v: View, out: MutableList<WalkMask>) {
        add(WalkMask(rectOf(v) ?: return, v), out)
    }

    private fun add(m: WalkMask, out: MutableList<WalkMask>) {
        if (m.rect.isEmpty) return
        if (out.size >= MAX_MASKS) throw TooManyException()
        val area = movingArea
        if (area == null) {
            out.add(m)
            return
        }
        // Under an animation: a running one makes the capture wait, until its last try.
        if (movingRunning && !coverMoving) {
            animating = true
            out.add(m)
            return
        }
        // Everything the animated view draws stays inside the nearest view clipped to its own bounds: that area.
        out.add(WalkMask(rectOf(clippingAncestor(area)) ?: return, MovingKey(area)))
    }

    /** A mask covering a moving view's area, keyed by the view whose area it is. */
    private data class MovingKey(val area: View)

    companion object {
        const val MAX_VIEWS: Int = 20_000
        const val MAX_MASKS: Int = 1_000

        /**
         * Whether [v] itself is masked at [hiding] (its children aside). The app's own mark (`pintivMasked = true`)
         * counts at [ScreenshotHiding.STANDARD] only; sensitive fields, web views (unless opted out with
         * `pintivMasked = false`) and views pintiv can't see into at [ScreenshotHiding.STANDARD] and
         * [ScreenshotHiding.SECURE_FIELDS_ONLY]; password and one-time-code fields only at [ScreenshotHiding.NONE]
         * (`pintivMasked = false` never unmasks them).
         */
        fun isMasked(v: View, hiding: ScreenshotHiding): Boolean {
            if (hiding == ScreenshotHiding.NONE) return SensitiveFields.isAlwaysCovered(v)
            val marked = v.pintivMasked
            if (marked == true && hiding == ScreenshotHiding.STANDARD) return true
            return SensitiveFields.isSensitive(v) || (v is WebView && marked != false) || isSelfDrawingHost(v)
        }

        /**
         * [isMasked] for a view the content hook answers for: the app's own mark at [ScreenshotHiding.STANDARD] and
         * sensitive fields only (its answer replaces the web view and self-drawing rules).
         */
        fun isMaskedByApp(v: View, hiding: ScreenshotHiding): Boolean {
            // At NONE, the password and one-time-code fields every level covers (as isMasked).
            if (hiding == ScreenshotHiding.NONE) return SensitiveFields.isAlwaysCovered(v)
            if (v.pintivMasked == true && hiding == ScreenshotHiding.STANDARD) return true
            return SensitiveFields.isSensitive(v)
        }

        /**
         * The source for a view no source handles: [ComposeMasks.MissingSource] (masked whole) for a Compose host,
         * except at [ScreenshotHiding.NONE], where nothing but detected password and one-time-code fields is masked.
         */
        fun fallbackSource(hiding: ScreenshotHiding, composeHost: Boolean): PintivViewMaskSource? =
            if (composeHost && hiding != ScreenshotHiding.NONE) ComposeMasks.MissingSource else null

        fun isPasswordInputType(inputType: Int): Boolean {
            val cls = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            return when (cls) {
                InputType.TYPE_CLASS_TEXT ->
                    variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
        }

        /**
         * UI toolkits that draw their own widgets into one view (Flutter), where the view walk can't find password
         * fields: masked whole, matched by class name so pintiv doesn't depend on them
         * ([MatchedClassNames.FLUTTER_HOSTS], kept by this module's consumer rules; a subclass counts too).
         */
        fun isSelfDrawingHost(v: View): Boolean = MatchedClassNames.isNamedAny(v.javaClass, MatchedClassNames.FLUTTER_HOSTS)

        fun isSelfDrawingClass(name: String): Boolean = name in MatchedClassNames.FLUTTER_HOSTS

        fun isPasswordField(v: View): Boolean {
            if (v !is TextView) return false
            return isPasswordInputType(v.inputType) || v.transformationMethod is PasswordTransformationMethod
        }

        /**
         * Whether [v] is clipped to its own bounds when drawn: its parent clips its children (`clipChildren`, which
         * clips each child to the child's bounds). A window's root is clipped to the window.
         */
        fun clippedToItself(v: View): Boolean {
            val parent = v.parent
            return if (parent is ViewGroup) parent.clipChildren else parent !is View
        }

        /**
         * Whether a legacy View animation ([android.view.animation.Animation]) runs on [v], or is about to, or ended
         * and keeps its last frame (fillAfter): what [v] draws isn't where [v] is then.
         */
        fun isAnimating(v: View): Boolean = animationOf(v) != NOT_ANIMATED

        const val NOT_ANIMATED: Int = 0
        const val RUNNING: Int = 1

        /** Ended but keeping its last frame (fillAfter), or set and not started: what it draws stays moved. */
        const val HELD: Int = 2

        fun animationOf(v: View): Int {
            val a = v.animation ?: return NOT_ANIMATED
            return try {
                when {
                    a.hasStarted() && !a.hasEnded() -> RUNNING
                    a.hasEnded() && !a.fillAfter -> NOT_ANIMATED
                    else -> HELD
                }
            } catch (_: Throwable) {
                HELD
            }
        }

        /** [v], or the nearest view above it, that is clipped to its own bounds (the window's root at the latest). */
        fun clippingAncestor(v: View): View {
            var cur: View = v
            var depth = 0
            while (!clippedToItself(cur) && depth++ < 1_000) cur = cur.parent as? View ?: return cur
            return cur
        }

        /** The view's rectangle in its window, through every ancestor's offset, scroll, transform and clip. */
        fun rectOf(view: View): PxRect? {
            val chain = ArrayList<ViewFrame>()
            var v: View? = view
            while (v != null) {
                chain.add(frameOf(v))
                v = v.parent as? View
            }
            return MaskGeometry.rectInWindow(chain)
        }

        /**
         * [box] (in [view]'s own pixels from its top-left corner, as its content shows on screen: the view's scroll
         * doesn't move it) in [view]'s window, through every ancestor's offset, scroll, transform and clip, and clipped
         * to the view itself. Rounded outwards.
         */
        fun rectOf(view: View, box: PxRect, clipToView: Boolean = true): PxRect? {
            if (box.isEmpty) return null
            val l = Math.floor(box.left.toDouble()).toInt()
            val t = Math.floor(box.top.toDouble()).toInt()
            val r = Math.ceil(box.right.toDouble()).toInt()
            val b = Math.ceil(box.bottom.toDouble()).toInt()
            val chain = ArrayList<ViewFrame>()
            // The box as a child of the view, offset by the view's scroll, which the walk up takes away again.
            chain.add(ViewFrame(left = l + view.scrollX, top = t + view.scrollY, width = r - l, height = b - t))
            var v: View? = view
            while (v != null) {
                val frame = frameOf(v)
                chain.add(if (v === view && clipToView) frame.copy(clipToBounds = true) else frame)
                v = v.parent as? View
            }
            return MaskGeometry.rectInWindow(chain)
        }

        private fun frameOf(v: View): ViewFrame {
            val has3d = v.rotationX != 0f || v.rotationY != 0f
            val hasTransform = has3d || v.translationX != 0f || v.translationY != 0f || v.scaleX != 1f ||
                v.scaleY != 1f || v.rotation != 0f
            return ViewFrame(
                left = v.left,
                top = v.top,
                width = v.width,
                height = v.height,
                scrollX = v.scrollX,
                scrollY = v.scrollY,
                clipChildren = (v as? ViewGroup)?.clipChildren ?: true,
                transform = if (!hasTransform) {
                    null
                } else {
                    ViewTransform(
                        translationX = v.translationX,
                        translationY = v.translationY,
                        scaleX = v.scaleX,
                        scaleY = v.scaleY,
                        rotationDegrees = v.rotation,
                        pivotX = v.pivotX,
                        pivotY = v.pivotY,
                        has3d = has3d,
                    )
                },
            )
        }
    }
}
