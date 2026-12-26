@file:OptIn(PintivCaptureInternalApi::class)

package dev.pintiv.feedback.compose

import android.view.View
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.pintiv.feedback.core.PintivCaptureInternalApi
import dev.pintiv.feedback.core.PintivHidingMaskSource
import dev.pintiv.feedback.core.PintivKeyedMaskSink
import dev.pintiv.feedback.core.PintivLocalMaskSink
import dev.pintiv.feedback.core.PintivViewMaskSource
import dev.pintiv.feedback.core.ScreenshotHiding
import dev.pintiv.feedback.core.isPasswordOrOneTimeCodeAutofillHints
import dev.pintiv.feedback.core.isSensitiveAutofillHints

/**
 * Reads masks from a Compose host view's semantics tree (unmerged): sensitive fields (the `Password` semantics
 * property, set by `TextField` with `PasswordVisualTransformation` and by `SecureTextField`, and a password, one-time
 * code or card content type, for autofill) and content marked with [pintivMask]. Follows the project's Screenshot
 * privacy: content marked with [pintivMask] only at its default level, card fields at that level and at "Only
 * passwords and card details", and password and one-time-code fields (the `Password` semantics, a password or
 * one-time-code content type) at every level, "Nothing" included. feedback-core finds this class by name at capture
 * time; apps don't use it.
 */
public class PintivComposeMaskSource : PintivHidingMaskSource {
    override fun handles(view: View): Boolean = view is RootForTest

    override fun collect(view: View, sink: PintivViewMaskSource.MaskSink): Boolean =
        collect(view, sink, ScreenshotHiding.STANDARD)

    override fun collect(view: View, sink: PintivViewMaskSource.MaskSink, hiding: ScreenshotHiding): Boolean {
        val root = (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return false
        // Each entry: a node, and whether a private node above it holds it (what it draws can reach outside the
        // private node, which Compose doesn't clip by default: every node inside it is masked too).
        // The box of the private node above (null outside one): a node inside it is masked only where it reaches
        // outside that box, so a large private container doesn't add a mask per node.
        val local = sink is PintivLocalMaskSink
        val stack = ArrayDeque<Triple<SemanticsNode, Boolean, Rect?>>()
        stack.addLast(Triple(root, false, null))
        var visited = 0
        while (stack.isNotEmpty()) {
            val (node, insidePrivate, outer) = stack.removeLast()
            if (++visited > MAX_NODES) return false
            val private = insidePrivate || isPrivate(node, hiding)
            var box = outer
            if (private) {
                // Composed but not placed (a lazy list's prefetched or parked item): not drawn, and its bounds are
                // made up (the list's top). Not a mask, and not something a later walk would find in the same place.
                if (!isPlaced(node)) continue
                val b = if (local) node.boundsInRoot else node.boundsInWindow
                if (outer == null || !contains(outer, b)) {
                    addBox(sink, node.id.toLong(), b.left, b.top, b.right, b.bottom, local)
                    box = if (outer == null) b else outer
                }
                // What it draws through layouts with no semantics of their own (an image, a canvas, a background
                // offset past it): each placed layout inside it, where it reaches outside the box.
                if (outer == null && !addLayoutsInside(sink, node, box ?: b, local)) return false
            }
            node.children.forEach { stack.addLast(Triple(it, private, box)) }
        }
        // `Modifier.pintivMask()` also registers its element apart from semantics, so a modifier that clears the
        // semantics (clearAndSetSemantics, in either order) can't remove the mask.
        if (hiding == ScreenshotHiding.STANDARD) {
            for (entry in PintivComposeMasks.entries(view)) {
                val b = entry.bounds(local) ?: continue
                addBox(sink, entry.key, b.left, b.top, b.right, b.bottom, local)
            }
        }
        return true
    }

    /** Whether [node] itself is private at [hiding]: password and one-time-code fields at every level, the rest as it says. */
    private fun isPrivate(node: SemanticsNode, hiding: ScreenshotHiding): Boolean {
        val config = node.config
        val contentType = config.getOrNull(SemanticsProperties.ContentType)
        return config.contains(SemanticsProperties.Password) || when (hiding) {
            ScreenshotHiding.NONE -> isPasswordOrOneTimeCodeContentType(contentType)
            ScreenshotHiding.SECURE_FIELDS_ONLY -> isSensitiveContentType(contentType)
            ScreenshotHiding.STANDARD ->
                config.getOrNull(PintivMaskKey) == true || isSensitiveContentType(contentType)
        }
    }

    /**
     * Adds the box of every placed layout inside [node] (at most [MAX_NODES]) that reaches outside [outer], keyed by
     * its layout's id. False when there are too many to read (the whole view is masked then). A Compose UI whose
     * layouts don't give their children (read by name: [childrenOf]) covers only what the semantics tree holds.
     */
    private fun addLayoutsInside(sink: PintivViewMaskSource.MaskSink, node: SemanticsNode, outer: Rect, local: Boolean): Boolean {
        val start = try {
            node.layoutInfo
        } catch (_: Throwable) {
            null
        } ?: return true
        val stack = ArrayDeque<LayoutInfo>()
        stack.addAll(childrenOf(start) ?: return true)
        var visited = 0
        while (stack.isNotEmpty()) {
            val info = stack.removeLast()
            if (++visited > MAX_NODES) return false
            if (!info.isPlaced || !info.isAttached) continue
            val c = info.coordinates
            if (!c.isAttached) continue
            val b = if (local) c.boundsInRoot() else c.boundsInWindow()
            if (!contains(outer, b)) addBox(sink, LAYOUT_KEYS + info.semanticsId, b.left, b.top, b.right, b.bottom, local)
            childrenOf(info)?.let { stack.addAll(it) }
        }
        return true
    }

    private fun contains(outer: Rect, inner: Rect): Boolean =
        inner.left >= outer.left && inner.top >= outer.top && inner.right <= outer.right && inner.bottom <= outer.bottom

    private fun addBox(sink: PintivViewMaskSource.MaskSink, key: Long, l: Float, t: Float, r: Float, b: Float, local: Boolean) {
        // A box that can't be placed (not a number): the whole view is masked (the capture catches this).
        check(l.isFinite() && t.isFinite() && r.isFinite() && b.isFinite()) { "a mask that can't be placed" }
        if (!(r > l && b > t)) return
        when {
            local && sink is PintivLocalMaskSink -> sink.addInView(key, l, t, r, b)
            // Without a sink that takes the view's own pixels, a box in them can't be placed: none is reported.
            local -> return
            sink is PintivKeyedMaskSink -> sink.add(key, l, t, r, b)
            else -> sink.add(l, t, r, b)
        }
    }

    internal companion object {
        const val MAX_NODES = 20_000

        /** Keys of masks from layouts inside a private node: apart from semantics node ids. */
        private const val LAYOUT_KEYS = 1L shl 40

        @Volatile
        private var childrenReader: java.lang.reflect.Method? = null

        @Volatile
        private var childrenReaderLooked = false

        /**
         * A layout's child layouts, through Compose UI's own `getChildrenInfo` (public on the JVM, not in Kotlin; kept by
         * this module's consumer rules), or null when it can't give them.
         */
        fun childrenOf(info: LayoutInfo): List<LayoutInfo>? = try {
            if (!childrenReaderLooked) {
                childrenReader = try {
                    info.javaClass.getMethod("getChildrenInfo").takeIf { List::class.java.isAssignableFrom(it.returnType) }
                } catch (_: Throwable) {
                    null
                }
                childrenReaderLooked = true
            }
            val list = childrenReader?.invoke(info) as? List<*>
            list?.filterIsInstance<LayoutInfo>()
        } catch (_: Throwable) {
            null
        }

        /** At most this many layout levels are read above a node; deeper than that counts as placed (masked). */
        private const val MAX_DEPTH = 1_000

        /**
         * Whether [node] is drawn: its layout node and every one above it placed in the last layout. A node that can't
         * be read counts as placed, so it stays masked.
         */
        fun isPlaced(node: SemanticsNode): Boolean = isPlaced(
            try {
                node.layoutInfo
            } catch (_: Throwable) {
                null
            },
        )

        /** [isPlaced] from a node's layout: false when it, or a layout above it, isn't placed; true when unreadable. */
        fun isPlaced(layout: LayoutInfo?): Boolean = try {
            var info: LayoutInfo? = layout
            var depth = 0
            var placed = true
            while (info != null && depth++ < MAX_DEPTH) {
                if (!info.isPlaced) {
                    placed = false
                    break
                }
                info = info.parentInfo
            }
            placed
        } catch (_: Throwable) {
            true
        }

        /**
         * The content types (for autofill) that make a field sensitive: passwords, one-time codes, and a payment card's
         * number, security code and expiry date. A password field that declares one stays masked when its "show
         * password" toggle removes the Password semantics. A revealed field without a content type isn't detected:
         * use pintivMask() (which counts at the default level only).
         */
        private val SENSITIVE_CONTENT_TYPES: Set<ContentType> = setOf(
            ContentType.Password,
            ContentType.NewPassword,
            ContentType.SmsOtpCode,
            ContentType.CreditCardNumber,
            ContentType.CreditCardSecurityCode,
            ContentType.CreditCardExpirationDate,
            ContentType.CreditCardExpirationMonth,
            ContentType.CreditCardExpirationYear,
            ContentType.CreditCardExpirationDay,
        )

        /** The content types covered at every level, "Nothing" included: passwords and one-time codes. */
        private val ALWAYS_CONTENT_TYPES: Set<ContentType> = setOf(
            ContentType.Password,
            ContentType.NewPassword,
            ContentType.SmsOtpCode,
        )

        /**
         * Also by the type's autofill hints, as Views are matched, so a combined type (`ContentType.Username +
         * ContentType.Password`) or one made from a hint (`ContentType("creditCardNumber")`) counts too: a content
         * type isn't equal to another with the same hints. An older Compose UI without the hints' accessor matches
         * the types above only; a type it can't read is treated as sensitive (masked).
         */
        fun isSensitiveContentType(type: ContentType?): Boolean {
            if (type == null) return false
            if (type in SENSITIVE_CONTENT_TYPES) return true
            // A type whose hints can't be read (a Compose UI that changed its reader) could be anything: masked.
            val hints = hintsOf(type) ?: return true
            return isSensitiveAutofillHints(hints)
        }

        /**
         * Whether [type] is a password or one-time-code content type, by the types above or by its hints as
         * [isSensitiveContentType] reads them (`ContentType.Username + ContentType.Password` counts; a card type
         * doesn't): the fields covered at every level.
         */
        fun isPasswordOrOneTimeCodeContentType(type: ContentType?): Boolean {
            if (type == null) return false
            if (type in ALWAYS_CONTENT_TYPES) return true
            val hints = hintsOf(type) ?: return true
            return isPasswordOrOneTimeCodeAutofillHints(hints)
        }

        /**
         * [type]'s autofill hints (at most [MAX_HINTS]), or null when Compose UI can't give them. Compose UI returns an
         * array up to 1.13 and a set from 1.14; both are read.
         */
        private fun hintsOf(type: ContentType): Array<String?>? = try {
            hintsFrom(contentHints()?.invoke(null, type))
        } catch (_: Throwable) {
            null
        }

        /** The hints in what Compose UI's reader returned: an array or a collection of strings; null for anything else. */
        fun hintsFrom(value: Any?): Array<String?>? {
            val items: List<Any?> = when (value) {
                is Array<*> -> value.take(MAX_HINTS)
                is Collection<*> -> value.take(MAX_HINTS)
                else -> return null
            }
            if (items.any { it !is String }) return null
            return Array(items.size) { items[it] as String }
        }

        private const val MAX_HINTS = 16

        /** Compose UI's own reader of a content type's hints (not public API): looked up once, null when missing. */
        @Volatile
        private var hintsReader: java.lang.reflect.Method? = null

        @Volatile
        private var hintsReaderLooked = false

        private fun contentHints(): java.lang.reflect.Method? {
            if (!hintsReaderLooked) {
                hintsReader = try {
                    Class.forName("androidx.compose.ui.autofill.ContentType_androidKt")
                        .getMethod("getContentHints", ContentType::class.java)
                        .takeIf { it.returnType == Array<String>::class.java || Collection::class.java.isAssignableFrom(it.returnType) }
                } catch (_: Throwable) {
                    null
                }
                hintsReaderLooked = true
            }
            return hintsReader
        }
    }
}
