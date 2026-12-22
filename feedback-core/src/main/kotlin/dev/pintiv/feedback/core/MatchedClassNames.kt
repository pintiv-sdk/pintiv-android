package dev.pintiv.feedback.core

/**
 * Every class of another library pintiv recognizes by its name, in one place. pintiv depends on none of them, so it
 * can't test a view's type, only its class's name; an app's release build (R8) renames classes, so each of these has a
 * `-keepnames` rule in this module's `consumer-rules.pro` (names only: R8 still shrinks and optimizes them), which
 * every app with pintiv gets whatever its own rules are. A test checks each name here has its rule, and that no other
 * code of pintiv's compares a class with such a name.
 */
internal object MatchedClassNames {
    /** Compose's host view. With `feedback-compose`, its sources also recognize it by type ([ComposeMasks.isComposeHost]). */
    const val COMPOSE_HOST: String = "androidx.compose.ui.platform.AndroidComposeView"

    /** AndroidX's list views: their children are rows (anchors, Where users may get stuck). */
    const val RECYCLER_VIEW: String = "androidx.recyclerview.widget.RecyclerView"
    const val NESTED_SCROLL_VIEW: String = "androidx.core.widget.NestedScrollView"

    /**
     * Flutter's views and render surfaces: they draw Flutter's widgets themselves, so pintiv can't see into them and
     * masks them whole ([MaskCollector.isSelfDrawingHost]).
     */
    val FLUTTER_HOSTS: Set<String> = setOf(
        "io.flutter.embedding.android.FlutterView",
        "io.flutter.embedding.android.FlutterSurfaceView",
        "io.flutter.embedding.android.FlutterTextureView",
        "io.flutter.view.FlutterView",
    )

    /** Every name above. */
    val NAMES: List<String> = listOf(COMPOSE_HOST, RECYCLER_VIEW, NESTED_SCROLL_VIEW) + FLUTTER_HOSTS

    /** The most superclasses looked at: a subclass of a matched class counts as it. */
    const val MAX_DEPTH: Int = 10

    /** Whether [cls] or one of its first [MAX_DEPTH] superclasses is named [name]. */
    fun isNamed(cls: Class<*>?, name: String): Boolean {
        var c = cls
        var depth = 0
        while (c != null && depth < MAX_DEPTH) {
            if (c.name == name) return true
            c = c.superclass
            depth++
        }
        return false
    }

    /** Whether [cls] or one of its first [MAX_DEPTH] superclasses has one of [names]. */
    fun isNamedAny(cls: Class<*>?, names: Set<String>): Boolean {
        var c = cls
        var depth = 0
        while (c != null && depth < MAX_DEPTH) {
            if (c.name in names) return true
            c = c.superclass
            depth++
        }
        return false
    }
}
