package dev.pintiv.feedback.core

import android.view.View

/**
 * Finds the Compose mask source of pintiv's optional `feedback-compose` module, by name, at capture time.
 *
 * `feedback-core` has no dependency on Compose. A Compose host view (`AndroidComposeView`) draws its content
 * itself, so the view walk can't see password fields or `Modifier.pintivMask()` inside it. When the app has
 * `feedback-compose`, its source reads the semantics tree; when it doesn't, the whole Compose view is masked.
 */
internal object ComposeMasks {
    private const val SOURCE_CLASS = "dev.pintiv.feedback.compose.PintivComposeMaskSource"
    private const val COMPOSE_HOST_CLASS = "androidx.compose.ui.platform.AndroidComposeView"

    @Volatile
    private var loaded = false

    @Volatile
    private var source: PintivViewMaskSource? = null

    fun sources(): List<PintivViewMaskSource> {
        if (!loaded) {
            source = try {
                Class.forName(SOURCE_CLASS).getDeclaredConstructor().newInstance() as? PintivViewMaskSource
            } catch (_: Throwable) {
                null
            }
            loaded = true
        }
        return listOfNotNull(source)
    }

    fun isComposeHost(v: View): Boolean {
        var c: Class<*>? = v.javaClass
        var depth = 0
        while (c != null && depth < 8) {
            if (c.name == COMPOSE_HOST_CLASS) return true
            c = c.superclass
            depth++
        }
        return false
    }

    /** Stands in when `feedback-compose` is missing: it can't read inside, so the whole view is masked. */
    object MissingSource : PintivViewMaskSource {
        override fun handles(view: View): Boolean = false
        override fun collect(view: View, sink: PintivViewMaskSource.MaskSink): Boolean = false
    }
}
