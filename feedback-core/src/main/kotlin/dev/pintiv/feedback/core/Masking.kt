@file:JvmName("PintivMasking")
@file:OptIn(PintivDebugApi::class)

package dev.pintiv.feedback.core

import android.view.View

/**
 * Marks a view as private (`true`): pintiv paints a solid box over it, and over everything inside it, in every
 * capture.
 *
 * `false` opts a web view out of the default whole-web-view mask, and lets a `SurfaceView`'s content be copied (it
 * stays black otherwise: Android doesn't say whether a surface is secure); it unmasks nothing else (password fields
 * and views marked `true` stay masked). `null` (the default) leaves the decision to pintiv.
 *
 * From Java: `PintivMasking.setPintivMasked(view, true)`.
 */
public var View.pintivMasked: Boolean?
    get() = getTag(R.id.pintiv_masked) as? Boolean
    set(value) = PintivFailSafe.run(PintivFailSafe.Part.MASK, "mask flag") { setTag(R.id.pintiv_masked, value) }

/**
 * Marks a window's root view as pintiv's own (its feedback UI, for example), so captures leave that window out.
 */
public var View.pintivExcludedFromCapture: Boolean
    get() = getTag(R.id.pintiv_excluded_from_capture) == true
    set(value) = PintivFailSafe.run(PintivFailSafe.Part.CAPTURE, "capture exclusion flag") {
        setTag(R.id.pintiv_excluded_from_capture, if (value) true else null)
    }

/**
 * Finds masks inside a view the view walk can't see into, such as a Compose host view.
 *
 * pintiv's `feedback-compose` module provides the one for Compose; apps don't implement this.
 */
public interface PintivViewMaskSource {
    /** Whether this source reads the masks of [view]. Called on the main thread. */
    public fun handles(view: View): Boolean

    /**
     * Adds the masks inside [view] to [sink], in its window's coordinates (pixels from the top-left corner of
     * the window's root view). Called on the main thread. Return false when the masks couldn't be read: the
     * whole view is masked then.
     */
    public fun collect(view: View, sink: MaskSink): Boolean

    /** Receives one mask rectangle, in window pixels. */
    public fun interface MaskSink {
        public fun add(left: Float, top: Float, right: Float, bottom: Float)
    }
}
