package dev.pintiv.feedback.core

import android.view.View

/**
 * Where users may get stuck, inside a view the view walk can't see into: a Compose host's semantics. pintiv's
 * `feedback-compose` module provides the one for Compose (found by name); apps don't implement this. Main thread;
 * may throw (the caller catches). Identities and structure only, never text: a node's test tag and role, never what it
 * shows or its content description.
 */
@PintivCaptureInternalApi
public interface PintivTapSource {
    public fun handles(view: View): Boolean

    /**
     * The nodes under ([x], [y]) (window pixels) in [view], the deepest first, then each one's parent, at most [max];
     * null when it can't be told.
     */
    public fun nodesAt(view: View, x: Float, y: Float, max: Int): List<PintivTapNode>?

    /**
     * [view]'s content folded into one number, to compare with itself later (in memory, never kept, sent or logged),
     * and how many nodes it looked at: `[hash, nodes]`; null past [maxNodes] nodes or when it can't be told.
     */
    public fun stateHash(view: View, maxNodes: Int): LongArray?
}

/**
 * One node under a tap, as the stuck-signal rules need it. [tag] is the node's test tag (an identity the app sets),
 * [role] its role's name (`Button`, `Checkbox`, `Image`...), never its text or content description.
 */
@PintivCaptureInternalApi
public class PintivTapNode(
    public val tag: String?,
    public val role: String?,
    /** It has a click action (clickable, toggleable, selectable). */
    public val clickable: Boolean,
    /** It isn't disabled. */
    public val enabled: Boolean,
    /** A text field: it reacts to a tap by showing the keyboard. */
    public val textField: Boolean,
    /** It shows a text (only whether it does: never the text). */
    public val hasText: Boolean,
    /** A list (a lazy list or grid): its children are rows. */
    public val list: Boolean,
    /** Its size in pixels, width times height. */
    public val area: Long,
)

/** Finds the tap source of pintiv's optional `feedback-compose` module, by name, the first time a Compose host is tapped. */
@PintivCaptureInternalApi
public object PintivTapSources {
    private const val SOURCE_CLASS = "dev.pintiv.feedback.compose.PintivComposeTapSource"

    @Volatile
    private var loaded = false

    @Volatile
    private var source: PintivTapSource? = null

    /**
     * Whether [view] is a Compose host view: by class name (feedback-core has no dependency on Compose; its consumer
     * rules keep the name), or by type when the app has `feedback-compose` ([ComposeMasks.isComposeHost]).
     */
    public fun isComposeHost(view: View): Boolean = ComposeMasks.isComposeHost(view)

    /** Whether [view] is AndroidX's RecyclerView or a subclass, by class name (feedback-core's consumer rules keep it). */
    public fun isRecyclerView(view: Any?): Boolean =
        view != null && MatchedClassNames.isNamed(view.javaClass, MatchedClassNames.RECYCLER_VIEW)

    /** The source that reads inside [view], or null (not a Compose host, or the app hasn't `feedback-compose`). */
    public fun forView(view: View): PintivTapSource? {
        if (!ComposeMasks.isComposeHost(view)) return null
        if (!loaded) {
            source = try {
                Class.forName(SOURCE_CLASS).getDeclaredConstructor().newInstance() as? PintivTapSource
            } catch (_: Throwable) {
                null
            }
            loaded = true
        }
        return source?.takeIf {
            try {
                it.handles(view)
            } catch (_: Throwable) {
                false
            }
        }
    }
}
