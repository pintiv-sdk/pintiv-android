package dev.pintiv.feedback.ui

import java.lang.ref.WeakReference

/**
 * The screens' names. A name set with `Pintiv.setScreen` belongs to the activity that was resumed when it was set (or,
 * when none was, to the next one that resumes) and stays that activity's: another activity resuming in between (a
 * payment screen, an ad, pintiv's own image picker) never drops it, and it's that activity's screen again when it
 * comes back. Each activity has one name (the latest given while it was resumed); an activity without one is its class
 * name, so one activity's name never hides another's exclusion by class name. pintiv's own activities never take a
 * name ([isOwn]). A name set while a dialog or bottom sheet is on show is that sheet's too ([nameSheet], [sheetName]):
 * its pins are kept under it. Pure (activities and sheets are plain objects here), so it runs in JVM unit tests.
 * Activities are held weakly; at most [MAX_NAMED] are remembered (the oldest dropped first).
 */
internal class ScreenNames(
    private val isOwn: (Any) -> Boolean = { false },
    /** Whether an activity is gone (destroyed or finishing): its name is dropped first when room is needed. */
    private val isGone: (Any) -> Boolean = { false },
) {
    private class Named(val activity: WeakReference<Any>, val name: String)

    /** Each named activity's name, the newest last. */
    private val names = ArrayList<Named>()

    /** A name given with no activity resumed: the next one (not pintiv's) to resume takes it. */
    private var pending: String? = null

    /** The latest name given (to any activity, or pending). */
    private var lastGiven: String? = null
    private var sheetName: String? = null
    private var sheet: WeakReference<Any>? = null

    /** How many times [set] ran: a sheet is named only by the latest name ([nameSheet]). */
    private var generation = 0

    private fun nameOf(activity: Any): String? = names.firstOrNull { it.activity.get() === activity }?.name

    private fun put(activity: Any, name: String?) {
        names.removeAll { it.activity.get() == null || it.activity.get() === activity }
        // Room first from activities already gone (destroyed or finishing), only then the oldest.
        if (names.size >= MAX_NAMED) names.removeAll { e -> e.activity.get()?.let { isGone(it) } ?: true }
        if (name == null) return
        names.add(Named(WeakReference(activity), name))
        while (names.size > MAX_NAMED) names.removeAt(0)
    }

    /**
     * `setScreen(name)`, called while [resumed] is the resumed activity (null between activities). Returns its turn, for
     * [nameSheet]; -1 when it only gave the screen's name again (an activity's `onResume`, a wrapper re-applying it):
     * that never names a sheet on show, which keeps its own key.
     */
    @Synchronized
    fun set(name: String?, resumed: Any?): Int {
        // pintiv's own activity in front: the name is the app's screen's, which resumes next.
        val activity = resumed?.takeIf { !isOwn(it) }
        if (activity == null) {
            // Given again with no activity resumed (paused for a permission or a result, or between activities), once or
            // more: it belongs to the next one that resumes, and a sheet on show keeps its own key.
            val again = name != null && (name == pending || name == lastGiven)
            pending = name
            lastGiven = name
            if (again) return -1
        } else {
            // The resumed activity's own name again: nothing changes (a sheet on show keeps its own key).
            val again = name != null && pending == null && nameOf(activity) == name
            lastGiven = name
            if (again) return -1
            pending = null
            put(activity, name)
        }
        generation++
        // A name given with no sheet on show (or a later one) never stays on an earlier sheet shown again.
        sheetName = null
        sheet = null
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

    /** An activity resumed: it takes a name given while none was resumed; its own name, if it has one, stays. */
    @Synchronized
    fun onResumed(activity: Any) {
        if (isOwn(activity)) return
        val p = pending ?: return
        pending = null
        put(activity, p)
    }

    /** An activity was destroyed: its name goes. */
    @Synchronized
    fun onDestroyed(activity: Any) {
        names.removeAll { it.activity.get() == null || it.activity.get() === activity }
    }

    /** The name the app gave [sheet] while it was on show, or null. */
    @Synchronized
    fun sheetName(sheet: Any): String? = sheetName?.takeIf { this.sheet?.get() === sheet }

    /** The screen's name for the resumed [activity] (whose class name is [activityName]). */
    @Synchronized
    fun current(activity: Any, activityName: String): String = OpenRules.screenName(nameOf(activity), activityName)

    companion object {
        /** How many activities' names are remembered at once (the oldest dropped first). */
        const val MAX_NAMED: Int = 32

        /** Whether [activity] is one of pintiv's own (its image picker): such an activity never takes a screen name. */
        fun isPintivActivity(activity: Any): Boolean = activity.javaClass.name.startsWith("dev.pintiv.feedback.")
    }
}
