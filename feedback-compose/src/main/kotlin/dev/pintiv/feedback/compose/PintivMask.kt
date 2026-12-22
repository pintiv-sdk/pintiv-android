@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

package dev.pintiv.feedback.compose

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import dev.pintiv.feedback.core.PintivFailSafe

/** The semantics key pintiv reads to find private Compose content. */
internal val PintivMaskKey: SemanticsPropertyKey<Boolean> = SemanticsPropertyKey(
    name = "PintivMask",
    mergePolicy = { parent, child -> parent ?: child },
)

private var SemanticsPropertyReceiver.pintivMask by PintivMaskKey

/**
 * Marks this content as private: pintiv paints a solid box over its bounds in every capture.
 *
 * `masked = false` adds no mask (for a mask that is conditional). It doesn't unmask anything: password fields and
 * web views inside stay masked.
 */
public fun Modifier.pintivMask(masked: Boolean = true): Modifier = PintivFailSafe.value(PintivFailSafe.Part.MASK, "compose mask", this) {
    if (masked) this.semantics { PintivFailSafe.run(PintivFailSafe.Part.MASK, "compose mask semantics") { pintivMask = true } } else this
}
