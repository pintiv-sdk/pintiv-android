@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

package dev.pintiv.feedback.compose

import android.graphics.RectF
import android.view.View
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import dev.pintiv.feedback.core.PintivFailSafe
import dev.pintiv.feedback.core.PintivTourAnchorTarget
import dev.pintiv.feedback.core.PintivTourAnchors
import java.lang.ref.WeakReference

/**
 * Marks this content as the app's own Send feedback row or button: the same as `Pintiv.tour.anchor(view)` for a View.
 * From someone's third visit, the first time it's at least half on screen, pintiv's intro tour points at it once
 * ("Spot a problem or have an idea? Tap Send feedback…"), with the rest of the app dimmed around it. Taps on it reach
 * your content as usual. The last anchor set wins; it clears when this content leaves the composition.
 *
 * [cornerRadius]: the spotlight's corners (12 dp when null).
 */
public fun Modifier.pintivTourAnchor(cornerRadius: Dp? = null): Modifier =
    PintivFailSafe.value(PintivFailSafe.Part.OTHER, "tour anchor", this) {
        composed {
            // The composable reads and effects stay outside a try (Compose doesn't allow one around them); the rest is
            // guarded: an error leaves the content as it was.
            val view = LocalView.current
            val density = LocalDensity.current
            val target = remember(view) { ComposeTourAnchor(view) }
            PintivFailSafe.run(PintivFailSafe.Part.OTHER, "tour anchor setup") {
                target.cornerRadiusPx = cornerRadius?.let { with(density) { it.toPx() } }
            }
            DisposableEffect(target) {
                PintivFailSafe.run(PintivFailSafe.Part.OTHER, "tour anchor set") { PintivTourAnchors.set(target) }
                onDispose { PintivFailSafe.run(PintivFailSafe.Part.OTHER, "tour anchor clear") { PintivTourAnchors.clear(target) } }
            }
            PintivFailSafe.value(PintivFailSafe.Part.OTHER, "tour anchor setup", this) {
                this.onGloballyPositioned { PintivFailSafe.run(PintivFailSafe.Part.OTHER, "tour anchor position") { target.coordinates = WeakReference(it) } }
            }
        }
    }

/** The modifier's anchor: its node's last placed bounds in the host view's window. */
internal class ComposeTourAnchor(view: View) : PintivTourAnchorTarget {
    private val viewRef = WeakReference(view)

    @Volatile
    var coordinates: WeakReference<LayoutCoordinates>? = null

    override var cornerRadiusPx: Float? = null

    override val hostView: View? get() = viewRef.get()

    override fun boundsInWindow(): RectF? = try {
        val c = coordinates?.get()
        if (c == null || !c.isAttached) {
            null
        } else {
            // Unclipped: the tour checks how much of it is on screen itself.
            val p = c.positionInWindow()
            val w = c.size.width.toFloat()
            val h = c.size.height.toFloat()
            if (w <= 0f || h <= 0f || !p.x.isFinite() || !p.y.isFinite()) null else RectF(p.x, p.y, p.x + w, p.y + h)
        }
    } catch (_: Throwable) {
        null
    }
}
