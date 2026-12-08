package dev.pintiv.feedback.core

import android.graphics.RectF
import android.view.View

/**
 * The intro tour's anchor that isn't a View of its own: feedback-compose's `Modifier.pintivTourAnchor()` gives one
 * (its node's bounds in the Compose host view's window). Apps use `Pintiv.tour.anchor(view)` or the modifier, never
 * this. Main thread only.
 */
@PintivDebugApi
public interface PintivTourAnchorTarget {
    /** The view the target is drawn in (the Compose host view), or null once it's gone. */
    public val hostView: View?

    /** The target's bounds in [hostView]'s window, in pixels, or null when it isn't laid out or placed. */
    public fun boundsInWindow(): RectF?

    /** The spotlight's corner radius in pixels the app gave, or null for the default. */
    public val cornerRadiusPx: Float?
}

/**
 * Where feedback-compose hands its anchor to the feedback UI (which reads it through [listener]): feedback-compose
 * depends on feedback-core only. Apps never call this. Main thread only; never throws.
 */
@PintivDebugApi
public object PintivTourAnchors {
    /** The feedback UI's receiver (set by `Pintiv.configure`): the target set, or null to clear. */
    @Volatile
    public var listener: ((PintivTourAnchorTarget?) -> Unit)? = null

    /** The last target set and not cleared, held weakly, for a listener that comes later. */
    private var last: java.lang.ref.WeakReference<PintivTourAnchorTarget>? = null

    /** [target] is now the tour's anchor (the last one set wins). */
    public fun set(target: PintivTourAnchorTarget) {
        try {
            last = java.lang.ref.WeakReference(target)
            listener?.invoke(target)
        } catch (_: Throwable) {
        }
    }

    /** [target] went away: the anchor clears when it's still [target]. */
    public fun clear(target: PintivTourAnchorTarget) {
        try {
            if (last?.get() === target) last = null
            clearedListener?.invoke(target)
        } catch (_: Throwable) {
        }
    }

    /** The feedback UI's receiver for [clear]: it clears the anchor only when [target] is still the one it holds. */
    @Volatile
    public var clearedListener: ((PintivTourAnchorTarget) -> Unit)? = null

    /** The last target set and not cleared, if it's still alive. */
    public val current: PintivTourAnchorTarget? get() = last?.get()
}
