@file:OptIn(PintivCaptureInternalApi::class)

package dev.pintiv.feedback.compose

import android.view.View
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.pintiv.feedback.core.PintivCaptureInternalApi
import dev.pintiv.feedback.core.PintivHidingMaskSource
import dev.pintiv.feedback.core.PintivKeyedMaskSink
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
        val stack = ArrayDeque<SemanticsNode>()
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (++visited > MAX_NODES) return false
            val config = node.config
            val contentType = config.getOrNull(SemanticsProperties.ContentType)
            // Password and one-time-code fields at every level; card fields and the app's marks as the level says.
            val private = config.contains(SemanticsProperties.Password) || when (hiding) {
                ScreenshotHiding.NONE -> isPasswordOrOneTimeCodeContentType(contentType)
                ScreenshotHiding.SECURE_FIELDS_ONLY -> isSensitiveContentType(contentType)
                ScreenshotHiding.STANDARD ->
                    config.getOrNull(PintivMaskKey) == true || isSensitiveContentType(contentType)
            }
            if (private) {
                // Composed but not placed (a lazy list's prefetched or parked item): not drawn, and its bounds are
                // made up (the list's top). Not a mask, and not something a later walk would find in the same place.
                if (!isPlaced(node)) continue
                val b = node.boundsInWindow
                if (b.width > 0f && b.height > 0f) {
                    if (sink is PintivKeyedMaskSink) {
                        sink.add(node.id.toLong(), b.left, b.top, b.right, b.bottom)
                    } else {
                        sink.add(b.left, b.top, b.right, b.bottom)
                    }
                }
                continue
            }
            node.children.forEach { stack.addLast(it) }
        }
        return true
    }

    internal companion object {
        const val MAX_NODES = 20_000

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
         * the types above only.
         */
        fun isSensitiveContentType(type: ContentType?): Boolean {
            if (type == null) return false
            if (type in SENSITIVE_CONTENT_TYPES) return true
            val hints = hintsOf(type) ?: return false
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
            val hints = hintsOf(type) ?: return false
            return isPasswordOrOneTimeCodeAutofillHints(hints)
        }

        /** [type]'s autofill hints (at most [MAX_HINTS]), or null when Compose UI can't give them. */
        private fun hintsOf(type: ContentType): Array<String?>? = try {
            val hints = contentHints()?.invoke(null, type) as? Array<*>
            if (hints == null) null else Array(minOf(hints.size, MAX_HINTS)) { hints[it] as? String }
        } catch (_: Throwable) {
            null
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
                        .takeIf { it.returnType == Array<String>::class.java }
                } catch (_: Throwable) {
                    null
                }
                hintsReaderLooked = true
            }
            return hintsReader
        }
    }
}
