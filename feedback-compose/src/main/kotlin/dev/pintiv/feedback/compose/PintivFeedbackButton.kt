@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

package dev.pintiv.feedback.compose

import android.graphics.Rect
import androidx.compose.foundation.clickable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.semantics.Role
import dev.pintiv.feedback.core.PintivFailSafe
import dev.pintiv.feedback.core.PintivFeedbackButtons
import java.lang.ref.WeakReference

/**
 * Makes this content one of your app's Send feedback buttons: a tap calls `Pintiv.feedback(from, placement)`, with this
 * content as `from` (pin mode spreads from it, or pintiv's pin flies from it). What it does is set in pintiv's
 * dashboard (Settings › General › Send feedback buttons). [placement] names the button (`"settings"`, `"tab_bar"`: 1 to
 * 40 letters, digits, `_`, `-` or `.`) so the dashboard can set it apart; without one, it follows the default.
 *
 * For content that isn't clickable yet (a settings row, an icon, a label): it adds the click (with the button role for
 * TalkBack). A Material `Button` has its own `onClick`: call `Pintiv.feedback(placement = "settings")` there instead.
 * Uses Compose Foundation's `clickable`, which every app with Material has.
 */
public fun Modifier.pintivFeedbackButton(placement: String? = null): Modifier =
    PintivFailSafe.value(PintivFailSafe.Part.BUTTON, "compose feedback button", this) {
        composed {
            // remember is composable (never inside a try); the rest is guarded: an error leaves the content as it was.
            val holder = remember { FeedbackButtonBounds() }
            PintivFailSafe.value(PintivFailSafe.Part.BUTTON, "compose feedback button setup", this) {
                this
                    .onGloballyPositioned { c ->
                        PintivFailSafe.run(PintivFailSafe.Part.BUTTON, "compose feedback button position") { holder.coordinates = WeakReference(c) }
                    }
                    .clickable(role = Role.Button) {
                        PintivFailSafe.run(PintivFailSafe.Part.BUTTON, "compose feedback button tap") {
                            PintivFeedbackButtons.tapped(holder.boundsOnScreen(), placement)
                        }
                    }
            }
        }
    }

/** The modifier's node: its last placed bounds on screen. */
internal class FeedbackButtonBounds {
    @Volatile
    var coordinates: WeakReference<LayoutCoordinates>? = null

    fun boundsOnScreen(): Rect? = try {
        val c = coordinates?.get()
        if (c == null || !c.isAttached) {
            null
        } else {
            val p = c.positionOnScreen()
            val w = c.size.width
            val h = c.size.height
            if (w <= 0 || h <= 0 || !p.x.isFinite() || !p.y.isFinite()) null else Rect(p.x.toInt(), p.y.toInt(), p.x.toInt() + w, p.y.toInt() + h)
        }
    } catch (_: Throwable) {
        null
    }
}
