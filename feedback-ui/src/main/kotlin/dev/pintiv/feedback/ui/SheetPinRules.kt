@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.core.AnchorLookup
import dev.pintiv.feedback.core.TargetLocation

/**
 * Which pins pin mode shows on a dialog or bottom sheet: they're placed, counted and marked against the sheet's own
 * views only. Pure (the view trees come as lookups), for the tests.
 */
internal object SheetPinRules {
    /**
     * Pins kept under the sheet's own key and the [shared] ones (kept under the screen's key, before sheets had keys of
     * their own; their IDs) after them, without one already among the sheet's, at most [max].
     */
    fun merge(own: List<PinItem>, shared: List<PinItem>, max: Int): Pair<List<PinItem>, Set<String>> {
        val ownSorted = own.take(max).sortedBy { it.number }
        val ids = ownSorted.mapTo(HashSet()) { it.id }
        val old = shared.filter { it.id !in ids }.distinctBy { it.id }.sortedBy { it.number }
        val all = (ownSorted + old).take(max)
        return all to old.mapTo(HashSet()) { it.id }.apply { retainAll(all.map { it.id }.toSet()) }
    }

    /**
     * Whether pin [p] shows on the sheet whose views [sheet] looks up ([identified]: whether a path is found on it by an
     * identifier).
     * - A pin of the sheet's own: with no anchor, by its x and y; with one, only when its target, or its scroll
     *   container, is on the sheet (a pin anchored anywhere else is never drawn, behind an edge marker or counted).
     * - A [shared] pin (the screen's key): only where its target, or its scroll container, is found on the sheet by an
     *   identifier (never by a path of class names alone, which another sheet built the same way has too), and isn't
     *   on the screen under it as well ([under]: that screen's views, null when unknown): the screen's own pins never
     *   show on a sheet.
     */
    fun isHere(p: PinItem, shared: Boolean, sheet: AnchorLookup, identified: (String) -> Boolean, under: AnchorLookup?): Boolean = try {
        val a = p.anchor
        if (a == null) {
            !shared
        } else {
            val gap = a.scroll?.container == a.target
            val target = if (gap) TargetLocation.Missing else sheet.find(a.target)
            if (target !is TargetLocation.Missing) {
                !shared || (identified(a.target) && (under == null || under.find(a.target) is TargetLocation.Missing))
            } else {
                val s = a.scroll
                if (s == null || sheet.container(s.container, a.target) == null) {
                    false
                } else {
                    !shared || (identified(s.container) && (under == null || under.container(s.container, a.target) == null))
                }
            }
        }
    } catch (_: Throwable) {
        false
    }
}
