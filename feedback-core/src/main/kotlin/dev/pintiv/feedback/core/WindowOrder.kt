package dev.pintiv.feedback.core

/**
 * Orders an app's windows back to front. Pure, so it can be unit tested.
 *
 * The window manager doesn't tell an app the z-order of its own windows, so this follows its rules:
 * - application windows (types 1–99) in the order they were added;
 * - each sub-window (types 1000–1999: pop-ups, panels, spinners' drop-downs) right above its parent window,
 *   except media windows (1001 and 1004), which sit right below it;
 * - system window types (2000 and up, such as an app's overlays and toasts) above all of them, in the order added.
 */
internal object WindowOrder {
    data class Entry(
        /** The caller's own key for the window. */
        val key: Int,
        /** WindowManager.LayoutParams.type */
        val type: Int,
        /** LayoutParams.token: a sub-window's parent window token, or null. */
        val parentToken: Any?,
        /** The window's own token (its root view's windowToken). */
        val ownToken: Any?,
    )

    private const val FIRST_SUB = 1000
    private const val LAST_SUB = 1999
    private const val FIRST_SYSTEM = 2000
    private const val TYPE_APPLICATION_MEDIA = 1001
    private const val TYPE_APPLICATION_MEDIA_OVERLAY = 1004

    private fun isSub(t: Int) = t in FIRST_SUB..LAST_SUB
    private fun isBelowParent(t: Int) = t == TYPE_APPLICATION_MEDIA || t == TYPE_APPLICATION_MEDIA_OVERLAY

    /** [entries] in the order the windows were added; returns them back to front. */
    fun backToFront(entries: List<Entry>): List<Entry> {
        // In the order added: an activity's dialogs follow its base window, and a later activity's windows go above
        // them (hoisting every base window first would draw a lower activity's dialog over a translucent activity).
        val app = entries.filter { !isSub(it.type) && it.type < FIRST_SYSTEM }
        val system = entries.filter { it.type >= FIRST_SYSTEM }
        val subs = entries.filter { isSub(it.type) }
        val result = ArrayList<Entry>(entries.size)
        val visited = HashSet<Int>()
        fun place(e: Entry) {
            if (!visited.add(e.key)) return
            val children = subs.filter { it.key != e.key && it.parentToken != null && it.parentToken == e.ownToken }
            children.filter { isBelowParent(it.type) }.forEach { place(it) }
            result.add(e)
            children.filter { !isBelowParent(it.type) }.forEach { place(it) }
        }
        app.forEach { place(it) }
        system.forEach { place(it) }
        // Sub-windows whose parent wasn't found go on top, in the order added: never dropped.
        subs.forEach { place(it) }
        return result
    }
}
