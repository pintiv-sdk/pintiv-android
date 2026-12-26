@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

package dev.pintiv.feedback.compose

import android.view.View
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import dev.pintiv.feedback.core.PintivFailSafe
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** The semantics key pintiv reads to find private Compose content. */
internal val PintivMaskKey: SemanticsPropertyKey<Boolean> = SemanticsPropertyKey(
    name = "PintivMask",
    mergePolicy = { parent, child -> parent ?: child },
)

private var SemanticsPropertyReceiver.pintivMask by PintivMaskKey

/**
 * Marks this content as private: pintiv paints a solid box over its bounds, and over everything drawn inside it, in
 * every capture.
 *
 * It works in any order with other modifiers, `clearAndSetSemantics` included: the mark is kept in the semantics tree
 * and, apart from it, by the element's position.
 *
 * `masked = false` adds no mask (for a mask that is conditional). It doesn't unmask anything: password fields and
 * web views inside stay masked.
 */
public fun Modifier.pintivMask(masked: Boolean = true): Modifier = PintivFailSafe.value(PintivFailSafe.Part.MASK, "compose mask", this) {
    if (!masked) {
        this
    } else {
        this.semantics { PintivFailSafe.run(PintivFailSafe.Part.MASK, "compose mask semantics") { pintivMask = true } }
            .composed {
                // The composable reads and effects stay outside a try (Compose doesn't allow one around them).
                val view = LocalView.current
                val entry = remember(view) { PintivComposeMasks.Entry() }
                DisposableEffect(view, entry) {
                    PintivFailSafe.run(PintivFailSafe.Part.MASK, "compose mask add") { PintivComposeMasks.add(view, entry) }
                    onDispose { PintivFailSafe.run(PintivFailSafe.Part.MASK, "compose mask remove") { PintivComposeMasks.remove(view, entry) } }
                }
                PintivFailSafe.value(PintivFailSafe.Part.MASK, "compose mask position", Modifier) {
                    Modifier.onGloballyPositioned { c ->
                        PintivFailSafe.run(PintivFailSafe.Part.MASK, "compose mask position") { entry.coordinates = WeakReference(c) }
                    }
                }
            }
    }
}

/**
 * The elements marked with [pintivMask] in each Compose host view, apart from the semantics tree, so a modifier that
 * clears semantics can't remove a mark. Main thread only. At most [MAX_PER_VIEW] per view; past that, the view's
 * capture masks the whole view.
 */
internal object PintivComposeMasks {
    const val MAX_PER_VIEW = 1_000

    private val ids = AtomicLong(0)
    private val byView = WeakHashMap<View, LinkedHashSet<Entry>>()

    class Entry {
        /** Negative, so it never matches a semantics node's id in the same view. */
        val key: Long = -1L - ids.getAndIncrement()

        @Volatile
        var coordinates: WeakReference<LayoutCoordinates>? = null

        /**
         * Its last placed bounds, in the host view's own pixels ([local]) or in its window, or null when it isn't on
         * screen now.
         */
        fun bounds(local: Boolean): Rect? = try {
            val c = coordinates?.get()
            if (c == null || !c.isAttached) null else if (local) c.boundsInRoot() else c.boundsInWindow()
        } catch (_: Throwable) {
            null
        }
    }

    fun add(view: View, entry: Entry) {
        val set = byView.getOrPut(view) { LinkedHashSet() }
        set.add(entry)
    }

    fun remove(view: View, entry: Entry) {
        val set = byView[view] ?: return
        set.remove(entry)
        if (set.isEmpty()) byView.remove(view)
    }

    /** The view's entries; too many to read throws, so the capture masks the whole view. */
    fun entries(view: View): List<Entry> {
        val set = byView[view] ?: return emptyList()
        if (set.size > MAX_PER_VIEW) throw IllegalStateException("too many masks")
        return set.toList()
    }
}
