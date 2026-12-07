package dev.pintiv.feedback.ui

import java.lang.ref.WeakReference

/**
 * The current screen's name. A name set with `Pintiv.setScreen` belongs to the activity that was resumed when it was
 * set (or, when none was, to the next one that resumes) and is dropped when another activity resumes. Then the
 * resumed activity's class name is the screen again, so a name left over from one screen never hides another
 * screen's exclusion by class name. Pure (activities are plain objects here), so it runs in JVM unit tests.
 */
internal class ScreenNames {
    private var name: String? = null
    private var owner: WeakReference<Any>? = null
    private var pending = false

    /** `setScreen(name)`, called while [resumed] is the resumed activity (null between activities). */
    @Synchronized
    fun set(name: String?, resumed: Any?) {
        this.name = name
        if (name == null) {
            owner = null
            pending = false
        } else if (resumed != null) {
            owner = WeakReference(resumed)
            pending = false
        } else {
            owner = null
            pending = true
        }
    }

    /** An activity resumed. */
    @Synchronized
    fun onResumed(activity: Any) {
        if (name == null) return
        if (pending) {
            owner = WeakReference(activity)
            pending = false
        } else if (owner?.get() !== activity) {
            name = null
            owner = null
        }
    }

    /** The screen's name for the resumed [activity] (whose class name is [activityName]). */
    @Synchronized
    fun current(activity: Any, activityName: String): String {
        val n = name
        val explicit = if (n != null && !pending && owner?.get() === activity) n else null
        return OpenRules.screenName(explicit, activityName)
    }
}
