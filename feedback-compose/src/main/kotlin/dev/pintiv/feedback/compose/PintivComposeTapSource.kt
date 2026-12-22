@file:OptIn(PintivCaptureInternalApi::class, PintivDebugApi::class)

package dev.pintiv.feedback.compose

import android.view.View
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import dev.pintiv.feedback.core.PintivCaptureInternalApi
import dev.pintiv.feedback.core.PintivDebugApi
import dev.pintiv.feedback.core.PintivFailSafe
import dev.pintiv.feedback.core.PintivTapNode
import dev.pintiv.feedback.core.PintivTapSource

/**
 * Where users may get stuck in Compose: what a tap hit, and whether anything changed after it, read from a Compose host
 * view's semantics tree (unmerged). A node is named by its test tag or role only, never by its text or content
 * description. feedback-core finds this class by name the first time a Compose host is tapped while pintiv counts;
 * apps don't use it. Main thread; bounded ([MAX_DEPTH], [MAX_HIT_NODES], the caller's node cap).
 */
public class PintivComposeTapSource : PintivTapSource {
    // Called from pintiv's tap counting inside the app's touch dispatch: an error here (a Compose the app updated past
    // what this module knows) is pintiv's own, reported, and the tap counts as not readable.
    override fun handles(view: View): Boolean = PintivFailSafe.value(PintivFailSafe.Part.OTHER, "stuck tap source handles", false) { view is RootForTest }

    override fun nodesAt(view: View, x: Float, y: Float, max: Int): List<PintivTapNode>? =
        PintivFailSafe.value(PintivFailSafe.Part.OTHER, "stuck tap source nodes", null) { readNodesAt(view, x, y, max) }

    override fun stateHash(view: View, maxNodes: Int): LongArray? =
        PintivFailSafe.value(PintivFailSafe.Part.OTHER, "stuck tap source state", null) { readStateHash(view, maxNodes) }

    private fun readNodesAt(view: View, x: Float, y: Float, max: Int): List<PintivTapNode>? {
        val root = (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return null
        // The root's place in the window: the nodes' touch bounds are in the root's own pixels.
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val rx = x - loc[0]
        val ry = y - loc[1]
        val path = ArrayList<SemanticsNode>()
        path.add(root)
        var node = root
        var depth = 0
        var looked = 0
        outer@ while (depth++ < MAX_DEPTH) {
            val children = node.children
            looked += children.size
            if (looked > MAX_HIT_NODES) break
            // The last child is drawn on top: it takes the tap first.
            for (i in children.indices.reversed()) {
                val c = children[i]
                if (c.size.width <= 0 || c.size.height <= 0 || !isPlaced(c)) continue
                val b = c.touchBoundsInRoot
                if (rx >= b.left && rx < b.right && ry >= b.top && ry < b.bottom) {
                    node = c
                    path.add(c)
                    continue@outer
                }
            }
            break
        }
        val out = ArrayList<PintivTapNode>(minOf(path.size, max))
        for (i in path.indices.reversed()) {
            if (out.size >= max) break
            out.add(describe(path[i]))
        }
        return out
    }

    private fun readStateHash(view: View, maxNodes: Int): LongArray? {
        val root = (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return null
        var h = 17L
        fun mix(v: Long) {
            h = h * 31 + v
        }
        val stack = ArrayDeque<SemanticsNode>()
        stack.addLast(root)
        var count = 0
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (++count > maxNodes) return null
            // A node's identity (a new screen, a dialog, a row added or removed), place and size (moved, scrolled,
            // resized, shown or hidden), and its semantics (text, toggled, selected, enabled, a progress, a scroll).
            mix(n.id.toLong())
            val p = n.positionInWindow
            mix(java.lang.Float.floatToIntBits(p.x).toLong())
            mix(java.lang.Float.floatToIntBits(p.y).toLong())
            mix(n.size.width.toLong())
            mix(n.size.height.toLong())
            mix(configHash(n.config))
            val children = n.children
            // The cap before any child is kept: a node with a very long children list is never walked.
            if (count + stack.size + children.size > maxNodes) return null
            var placed = 0
            for (i in children.indices.reversed()) {
                val c = children[i]
                // Measured but not placed (a lazy list's prefetched item): not on screen, so not part of the state.
                if (!isPlaced(c)) continue
                stack.addLast(c)
                placed++
            }
            mix(placed.toLong())
        }
        return longArrayOf(h, count.toLong())
    }

    internal companion object {
        /** The most levels walked down to the tapped node. */
        const val MAX_DEPTH = 64

        /** The most nodes looked at to find the tapped node. */
        const val MAX_HIT_NODES = 2_000

        /** The most items of a list value (a text's parts, the content descriptions) folded in. */
        private const val MAX_LIST = 32

        /** Whether [n] is placed (laid out on screen); true when it can't be told. */
        fun isPlaced(n: SemanticsNode): Boolean = try {
            n.layoutInfo.isPlaced
        } catch (_: Throwable) {
            true
        }

        fun describe(n: SemanticsNode): PintivTapNode {
            val c = n.config
            return PintivTapNode(
                tag = c.getOrNull(SemanticsProperties.TestTag),
                role = c.getOrNull(SemanticsProperties.Role)?.let { roleName(it) },
                clickable = c.contains(SemanticsActions.OnClick),
                enabled = !c.contains(SemanticsProperties.Disabled),
                textField = c.contains(SemanticsProperties.EditableText) || c.contains(SemanticsActions.SetText),
                hasText = c.contains(SemanticsProperties.Text),
                list = c.contains(SemanticsProperties.CollectionInfo),
                area = n.size.width.toLong() * n.size.height.toLong(),
            )
        }

        /** A role's name, as the element is sent when the node has no test tag. */
        fun roleName(role: Role): String? = when (role) {
            Role.Button -> "Button"
            Role.Checkbox -> "Checkbox"
            Role.Switch -> "Switch"
            Role.RadioButton -> "RadioButton"
            Role.Tab -> "Tab"
            Role.Image -> "Image"
            Role.DropdownList -> "DropdownList"
            Role.ValuePicker -> "ValuePicker"
            Role.Carousel -> "Carousel"
            else -> null
        }

        /**
         * A node's semantics folded in: each property's key, and its value when it's a state (a text, a flag, a number,
         * a toggle, a range). Actions (their lambdas are new at each recomposition) and values of other kinds count by
         * their key only, so nothing that merely recomposed reads as a change. Texts are folded in as hashes, in memory
         * only (a String keeps its hash once computed): never kept, sent or logged.
         */
        fun configHash(config: SemanticsConfiguration): Long {
            var h = 0L
            // A property map: the same properties in another order are the same state.
            for (entry in config) h += (entry.key.name.hashCode().toLong() * 31 + valueHash(entry.value)) * 1_000_003L
            return h
        }

        fun valueHash(value: Any?): Int = when (value) {
            null -> 0
            is String -> value.hashCode()
            is AnnotatedString -> value.text.hashCode()
            is Boolean, is Int, is Long, is Float, is Double -> value.hashCode()
            is Enum<*> -> value.ordinal + 1
            is Unit -> 1
            is List<*> -> {
                var h = value.size
                for (i in 0 until minOf(value.size, MAX_LIST)) h = h * 31 + valueHash(value[i])
                h
            }
            is ScrollAxisRange -> {
                val v = try {
                    value.value()
                } catch (_: Throwable) {
                    0f
                }
                val m = try {
                    value.maxValue()
                } catch (_: Throwable) {
                    0f
                }
                (v.toBits() * 31 + m.toBits()) * 31 + if (value.reverseScrolling) 1 else 0
            }
            is CollectionInfo -> value.rowCount * 31 + value.columnCount
            is CollectionItemInfo -> ((value.rowIndex * 31 + value.rowSpan) * 31 + value.columnIndex) * 31 + value.columnSpan
            is AccessibilityAction<*>, is CustomAccessibilityAction, is Function<*> -> 0
            // Value classes and plain data (a role, a text range, a progress): equal when equal.
            else -> if (hasValueHash(value.javaClass)) value.hashCode() else 0
        }

        private val valueHashClasses = HashMap<Class<*>, Boolean>()

        /** Whether [c] has a hash of its own (not identity), so two equal values hash alike. Cached per class. */
        private fun hasValueHash(c: Class<*>): Boolean {
            valueHashClasses[c]?.let { return it }
            val own = try {
                c.getMethod("hashCode").declaringClass != Any::class.java
            } catch (_: Throwable) {
                false
            }
            if (valueHashClasses.size < 256) valueHashClasses[c] = own
            return own
        }
    }
}
