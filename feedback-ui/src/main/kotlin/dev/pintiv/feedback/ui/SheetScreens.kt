@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity

/**
 * The screen pins are kept under: [key]; and, on a dialog or bottom sheet with no name of its own, [sharedKey], the
 * screen's key under it, where every sheet's pins went before sheets had keys of their own (null otherwise).
 */
internal class PinsScreen(val key: String, val sharedKey: String?)

/**
 * A dialog or bottom sheet on top of the activity's window is a screen of its own for pins: the name the app gave
 * while it was on show (`Pintiv.setScreen`), else a key from its content (`base/Dialog<first identifier>`, the same on
 * every launch and build), so two sheets built by the same code with different content keep their own pins.
 */
internal object SheetScreens {
    /** The longest screen key (as the app's own screen names). */
    const val MAX_KEY_LENGTH = 100

    /**
     * The pins screen for [base] (the screen's name under any sheet): [base] itself with no sheet on show
     * ([onSheet] false); the sheet's own [sheetName] when the app gave it one; else [base]'s key for a sheet with
     * [contentKey] (its first identifier, or none). Pure, for the tests.
     */
    fun resolve(base: String, onSheet: Boolean, sheetName: String?, contentKey: String?): PinsScreen {
        if (!onSheet) return PinsScreen(base, null)
        sheetName?.takeIf { it.isNotBlank() }?.let { return PinsScreen(it, null) }
        val suffix = "/Dialog" + (contentKey?.takeIf { it.isNotEmpty() }?.let { "<$it>" } ?: "")
        val key = base.take((MAX_KEY_LENGTH - suffix.length).coerceAtLeast(0)) + suffix
        return PinsScreen(key.take(MAX_KEY_LENGTH), base)
    }

    /**
     * How a screen key reads to a person: an unnamed sheet's (`Home/Dialog<reviews>`, `Home/Dialog`) by the screen
     * under it, through [sheetOn] ("a sheet on Home"); any other key (a screen's, a named sheet's) as it is. Pure.
     */
    fun label(key: String, sheetOn: (String) -> String): String {
        val cut = key.lastIndexOf("/Dialog")
        if (cut <= 0) return key
        val rest = key.substring(cut + "/Dialog".length)
        val sheet = rest.isEmpty() || (rest.startsWith("<") && rest.endsWith(">") && rest.indexOf('>') == rest.length - 1)
        return if (sheet) sheetOn(key.substring(0, cut)) else key
    }

    /** The pins screen over [activity] now, [base] being its screen's name. Main thread; never throws. */
    fun of(activity: Activity, base: String, names: ScreenNames): PinsScreen = try {
        val sheet = dev.pintiv.feedback.core.SheetWindows.top(activity)
        if (sheet == null) {
            PinsScreen(base, null)
        } else {
            val named = names.sheetName(sheet)
            resolve(base, true, named, if (named == null) dev.pintiv.feedback.core.SheetWindows.contentKey(sheet) else null)
        }
    } catch (_: Throwable) {
        PinsScreen(base, null)
    }
}
