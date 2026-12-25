package dev.pintiv.feedback.ui

import java.lang.ref.WeakReference

/**
 * The current screen's name. A name set with `Pintiv.setScreen` belongs to the activity that was resumed when it was
 * set (or, when none was, to the next one that resumes) and is dropped when another activity resumes. Then the
 * resumed activity's class name is the screen again, so a name left over from one screen never hides another
 * screen's exclusion by class name. A name set while a dialog or bottom sheet is on show is that sheet's too
 * ([nameSheet], [sheetName]): its pins are kept under it. Pure (activities and sheets are plain objects here), so it
 * runs in JVM unit tests.
 */
internal class ScreenNames {
    private var name: String? = null
    private var owner: WeakReference<Any>? = null
    private var pending = false
    private var sheetName: String? = null
    private var sheet: WeakReference<Any>? = null

    /** How many times [set] ran: a sheet is named only by the latest name ([nameSheet]). */
    private var generation = 0

    /**
     * `setScreen(name)`, called while [resumed] is the resumed activity (null between activities). Returns its turn, for
     * [nameSheet]; -1 when it only gave the screen's name again (an activity's `onResume`, a wrapper re-applying it):
     * that never names a sheet on show, which keeps its own key.
     */
    @Synchronized
    fun set(name: String?, resumed: Any?): Int {
        if (name != null && name == this.name) {
            // Given again with no activity resumed (paused for a permission or a result, or between activities), once or
            // more: it belongs to the next one that resumes, and a sheet on show keeps its own key.
            if (resumed == null) {
                owner = null
                pending = true
                return -1
            }
            // The resumed activity's own name again: nothing changes (a sheet on show keeps its own key).
            if (!pending && owner?.get() === resumed) return -1
        }
        generation++
        // A name given with no sheet on show (or a later one) never stays on an earlier sheet shown again.
        sheetName = null
        sheet = null
        setScreen(name, resumed)
        return generation
    }

    /**
     * The name of [set]'s turn [turn] is also [sheet]'s, the dialog or bottom sheet on show when it was given (once its
     * window is laid out): its pins are kept under it. Nothing when another name was given since.
     */
    @Synchronized
    fun nameSheet(turn: Int, name: String?, sheet: Any) {
        if (turn != generation) return
        sheetName = name
        this.sheet = if (name == null) null else WeakReference(sheet)
    }

    private fun setScreen(name: String?, resumed: Any?) {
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

    /** The name the app gave [sheet] while it was on show, or null. */
    @Synchronized
    fun sheetName(sheet: Any): String? = sheetName?.takeIf { this.sheet?.get() === sheet }

    /** The screen's name for the resumed [activity] (whose class name is [activityName]). */
    @Synchronized
    fun current(activity: Any, activityName: String): String {
        val n = name
        val explicit = if (n != null && !pending && owner?.get() === activity) n else null
        return OpenRules.screenName(explicit, activityName)
    }
}
