@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

package dev.pintiv.feedback.compose

import android.view.View
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.pintiv.feedback.core.PintivAnchorSource

/**
 * Reads pins' anchors from a Compose host view's semantics tree (unmerged): the nodes with a `testTag`, with their
 * unclipped bounds, and for a tagged `verticalScroll` container its offset and content height (a lazy list's range is
 * an estimate, so it's left out: its items go by their tags).
 * Tags and geometry only, never text. feedback-core finds this class by name when feedback opens; apps don't use it.
 */
public class PintivComposeAnchorSource : PintivAnchorSource {
    override fun handles(view: View): Boolean = view is RootForTest

    override fun tagged(view: View, max: Int): List<PintivAnchorSource.Tagged> {
        val root = (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return emptyList()
        val out = ArrayList<PintivAnchorSource.Tagged>()
        // (node, nearest tagged ancestor's index, depth)
        val stack = ArrayDeque<Triple<SemanticsNode, Int, Int>>()
        stack.addLast(Triple(root, -1, 0))
        var visited = 0
        while (stack.isNotEmpty() && out.size < max) {
            val (node, parent, depth) = stack.removeLast()
            if (++visited > MAX_NODES || depth > MAX_DEPTH) break
            val tag = node.config.getOrNull(SemanticsProperties.TestTag)
            var here = parent
            if (!tag.isNullOrEmpty()) {
                // Unclipped: a node scrolled out of its container keeps its real place (it reads as above or below).
                val pos = node.positionInWindow
                val w = node.size.width.toFloat()
                val h = node.size.height.toFloat()
                val range = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                // A lazy list's scroll range is an estimate, not pixels: only a plain scroll container's is recorded.
                val lazy = node.config.getOrNull(SemanticsProperties.CollectionInfo) != null
                val pixels = range != null && !lazy
                out.add(
                    PintivAnchorSource.Tagged(
                        tag, parent, depth, pos.x, pos.y, pos.x + w, pos.y + h,
                        scrollable = pixels,
                        scrollOffset = if (pixels) range?.value?.invoke()?.toDouble() ?: 0.0 else 0.0,
                        scrollContent = if (pixels) (range?.maxValue?.invoke()?.toDouble() ?: 0.0) + h else 0.0,
                    ),
                )
                here = out.size - 1
            }
            // Last child pushed first: the walk visits children in drawing order.
            val children = node.children
            for (i in children.indices.reversed()) stack.addLast(Triple(children[i], here, depth + 1))
        }
        return out
    }

    private companion object {
        const val MAX_NODES = 5_000
        const val MAX_DEPTH = 64
    }
}
