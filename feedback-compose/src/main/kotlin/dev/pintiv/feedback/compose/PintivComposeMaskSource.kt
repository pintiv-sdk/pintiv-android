package dev.pintiv.feedback.compose

import android.view.View
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.pintiv.feedback.core.PintivViewMaskSource

/**
 * Reads masks from a Compose host view's semantics tree (unmerged): password text fields (the `Password`
 * semantics property, set by `TextField` with `PasswordVisualTransformation` and by `SecureTextField`) and content
 * marked with [pintivMask]. feedback-core finds this class by name at capture time; apps don't use it.
 */
public class PintivComposeMaskSource : PintivViewMaskSource {
    override fun handles(view: View): Boolean = view is RootForTest

    override fun collect(view: View, sink: PintivViewMaskSource.MaskSink): Boolean {
        val root = (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return false
        val stack = ArrayDeque<SemanticsNode>()
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (++visited > MAX_NODES) return false
            val config = node.config
            val private = config.getOrNull(PintivMaskKey) == true || config.contains(SemanticsProperties.Password) ||
                isPasswordContentType(config.getOrNull(SemanticsProperties.ContentType))
            if (private) {
                val b = node.boundsInWindow
                if (b.width > 0f && b.height > 0f) sink.add(b.left, b.top, b.right, b.bottom)
                continue
            }
            node.children.forEach { stack.addLast(it) }
        }
        return true
    }

    private companion object {
        const val MAX_NODES = 20_000

        /**
         * A field that declares a password content type (for autofill) stays masked when its "show password" toggle
         * removes the Password semantics. A revealed field without a content type isn't detected: use pintivMask().
         */
        fun isPasswordContentType(type: ContentType?): Boolean =
            type != null && (type == ContentType.Password || type == ContentType.NewPassword)
    }
}
