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

    /**
     * Whether [v] is a Compose host: by its class's name ([MatchedClassNames.COMPOSE_HOST], kept by this module's
     * consumer rules), or, when the app has `feedback-compose`, by its type (its source's `handles`: Compose's
     * `RootForTest`), which holds whatever R8 named it.
     */
    fun isComposeHost(v: View): Boolean {
        if (MatchedClassNames.isNamed(v.javaClass, MatchedClassNames.COMPOSE_HOST)) return true
        for (s in sources()) {
            val handled = try {
                s.handles(v)
            } catch (_: Throwable) {
                false
            }
            if (handled) return true
        }
        return false
    }

    /** Stands in when `feedback-compose` is missing: it can't read inside, so the whole view is masked. */
    object MissingSource : PintivViewMaskSource {
        override fun handles(view: View): Boolean = false
        override fun collect(view: View, sink: PintivViewMaskSource.MaskSink): Boolean = false
    }
}
