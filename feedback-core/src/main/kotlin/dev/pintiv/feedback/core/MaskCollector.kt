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
@OptIn(PintivCaptureInternalApi::class)
internal class MaskCollector(
    private val sources: List<PintivViewMaskSource>,
    private val hiding: ScreenshotHiding = ScreenshotHiding.STANDARD,
) {
    class TooManyException : Exception()

    var viewsVisited: Int = 0
        private set

    /** What one walk of a window found: masks in window pixels, and the surfaces the window's copy doesn't hold. */
    class Scan(val masks: List<PxRect>, val surfaceViews: List<SurfaceView>, val textureViews: List<TextureView>)

    private var surfaceViews = ArrayList<SurfaceView>()
    private var textureViews = ArrayList<TextureView>()

    fun collect(root: View): Scan? = try {
        val out = ArrayList<PxRect>()
        surfaceViews = ArrayList()
        textureViews = ArrayList()
        walk(root, out)
        Scan(out, surfaceViews, textureViews)
    } catch (_: TooManyException) {
        PintivLog.d("mask walk over its caps (views $viewsVisited)")
        null
    } catch (_: TransitionRunningException) {
        PintivLog.d("layout transition running; no screenshot")
        null
    }

    class TransitionRunningException : Exception()

    private fun walk(root: View, out: MutableList<PxRect>) {
        // Each entry: a view, and whether an ancestor that is masked but doesn't clip its children covers it.
        val stack = ArrayDeque<Pair<View, Boolean>>()
        stack.addLast(root to false)
        while (stack.isNotEmpty()) {
            val (v, insideMasked) = stack.removeLast()
            if (++viewsVisited > MAX_VIEWS) throw TooManyException()
            // INVISIBLE and GONE views draw nothing, nor does anything inside them, unless a legacy View animation
            // still runs on them (a ViewGroup keeps drawing such a child, e.g. startAnimation(fadeOut) then GONE).
            if (v.visibility != View.VISIBLE && v.animation == null) continue
            // A running LayoutTransition draws views that are leaving, which the walk can't reach: fail closed.
            if (v is ViewGroup && v.layoutTransition?.isRunning == true) throw TransitionRunningException()
            val masked = insideMasked || isMasked(v, hiding)
            if (masked) {
                add(rectOf(v), out)
                // The box covers everything inside it, unless the view lets its children draw outside its bounds.
                if (v is ViewGroup && !v.clipChildren) pushChildren(v, stack, true)
                continue
            }
            // A SurfaceView's content is a separate surface, outside the window's own; a TextureView's isn't drawn by
            // a software canvas. The capture copies both separately.
            if (v is SurfaceView) surfaceViews.add(v) else if (v is TextureView) textureViews.add(v)
            val source = sourceFor(v)
            if (source != null) {
                val found = ArrayList<PxRect>()
                val ok = try {
                    val sink = PintivViewMaskSource.MaskSink { l, t, r, b ->
                        if (found.size >= MAX_MASKS) throw TooManyException()
                        found.add(PxRect(l, t, r, b))
                    }
                    // A source that doesn't follow the level reports all it finds: over-masking, never under.
                    if (source is PintivHidingMaskSource) source.collect(v, sink, hiding) else source.collect(v, sink)
                } catch (e: TooManyException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    found.forEach { add(it.intersect(PxRect(0f, 0f, root.width.toFloat(), root.height.toFloat())), out) }
                } else {
                    // Couldn't read inside it: mask all of it.
                    add(rectOf(v), out)
                    continue
                }
            }
            if (v is ViewGroup) pushChildren(v, stack, false)
        }
    }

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

    private fun pushChildren(v: ViewGroup, stack: ArrayDeque<Pair<View, Boolean>>, insideMasked: Boolean) {
        for (i in v.childCount - 1 downTo 0) {
            val child = v.getChildAt(i) ?: continue
            stack.addLast(child to insideMasked)
        }
    }

    private fun safeHandles(s: PintivViewMaskSource, v: View): Boolean = try {
        s.handles(v)
    } catch (_: Throwable) {
        false
    }

    private fun add(r: PxRect?, out: MutableList<PxRect>) {
        if (r == null || r.isEmpty) return
        if (out.size >= MAX_MASKS) throw TooManyException()
        out.add(r)
    }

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
