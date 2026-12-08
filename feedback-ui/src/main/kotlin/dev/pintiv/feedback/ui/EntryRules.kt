@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.net.EntryOption
import dev.pintiv.feedback.net.SdkEntry

/** What a tap on a chooser option does. */
internal enum class ChooserAction { CAPTURE_NOW, PICK_SCREEN, OPEN_LINK }

/** The chooser's decisions and texts. Pure (string resources are passed as IDs), for the JVM tests. */
internal object ChooserRules {
    /** Whether `open()` shows the chooser (else it goes straight to feedback mode, as before). */
    fun showsChooser(entry: SdkEntry?): Boolean =
        entry != null && entry.mode == SdkEntry.Mode.CHOOSE && entry.options.isNotEmpty()

    fun action(option: EntryOption): ChooserAction = when (option) {
        is EntryOption.Capture -> when (option.behavior) {
            EntryOption.Capture.Behavior.PICK_SCREEN -> ChooserAction.PICK_SCREEN
            EntryOption.Capture.Behavior.THIS_SCREEN -> ChooserAction.CAPTURE_NOW
        }
        is EntryOption.Link -> ChooserAction.OPEN_LINK
    }

    /** The event a chosen option counts (`chooser_link_opened` only once the link actually opened). */
    fun chosenEvent(option: EntryOption): PintivEvent = when (option) {
        is EntryOption.Capture -> PintivEvent.CHOOSER_CAPTURE_CHOSEN
        is EntryOption.Link -> PintivEvent.CHOOSER_LINK_OPENED
    }

    /**
     * The event a link choice ends with: `chooser_link_opened` when a browser opened it, else `chooser_dismissed`, so
     * every `chooser_shown` has one outcome.
     */
    fun linkEvent(opened: Boolean): PintivEvent = if (opened) PintivEvent.CHOOSER_LINK_OPENED else PintivEvent.CHOOSER_DISMISSED

    /**
     * Whether an open chooser stays when [resumed] is in front: only over its own activity. Another activity in front
     * (a notification, a deep link) closes it, so `open()` and the floating button work there.
     */
    fun chooserStays(chooserActivity: Any?, resumed: Any?): Boolean = chooserActivity != null && chooserActivity === resumed

    /** Where My feedback goes among [options]: before the first link, else last (frame 6). */
    fun myFeedbackIndex(options: List<EntryOption>): Int = options.indexOfFirst { it is EntryOption.Link }.let { if (it < 0) options.size else it }

    /** The option the chooser highlights: the first capture option, or -1 when there's none. */
    fun highlightedIndex(options: List<EntryOption>): Int = options.indexOfFirst { it is EntryOption.Capture }

    /**
     * The title the note under the options names ("ⓘ {title} opens the community feedback board."): the first link
     * option's (the server's, else its default), or null when there's no link option (no note).
     */
    fun linkNoteTitle(options: List<EntryOption>, resolve: (Int) -> String): String? {
        val link = options.firstOrNull { it is EntryOption.Link } ?: return null
        return text(link.title, defaultTexts(link).first, resolve)
    }

    /** The note's text without its leading ⓘ (U+24D8), for TalkBack. */
    fun withoutInfoGlyph(text: String): String = text.removePrefix("\u24D8").trimStart()

    /** The option's default title and subtitle (string resource IDs): used when the server sends none. */
    fun defaultTexts(option: EntryOption): Pair<Int, Int> = when (option) {
        is EntryOption.Capture -> R.string.pintiv_chooser_capture_title to R.string.pintiv_chooser_capture_subtitle
        is EntryOption.Link -> when (option.icon) {
            EntryOption.Link.Icon.IDEAS -> R.string.pintiv_chooser_ideas_title to R.string.pintiv_chooser_ideas_subtitle
        }
    }

    /** The server's text when it sent one, else the default ([resolve] reads a string resource). */
    fun text(server: String?, defaultRes: Int, resolve: (Int) -> String): String = server ?: resolve(defaultRes)

    /** What TalkBack reads for an option: its title and subtitle, and for a link that it opens in the browser. */
    fun accessibilityLabel(title: String, subtitle: String, isLink: Boolean, opensInBrowser: String): String =
        if (isLink) "$title. $subtitle. $opensInBrowser" else "$title. $subtitle"
}

/** How feedback was opened (M2q2, part E): the `opened` event's `entry` property. */
internal enum class OpenEntry(val wire: String) {
    OPEN("open"),
    POINT_OUT("point_out"),
    PIN_HERE("pin_here"),
}

/** What a call does, once the checks `open()` makes have passed. */
internal enum class EntryAction {
    /** What `open()` does: the chooser when the config asks for it, else feedback mode at once. */
    AS_OPEN,

    /** "Go to the screen" at once: the pintiv pin and its hint, no sheet. */
    POINT_OUT,

    /** Pin mode on this screen at once, with "Tap anywhere to leave feedback": no sheet, no pintiv pin. */
    PIN_HERE,
}

/** `Pintiv.open()`, `pointOut()` and `pinHere()`'s rules (part E). Pure, for the JVM tests. */
internal object EntryCalls {
    /**
     * With pins off (the project's `pins` level), `pointOut` and `pinHere` do what `open()` does; `pinHere` on a screen
     * excluded from screenshots does too. `pointOut` on an excluded screen still shows the pin (today's rules apply
     * when it's tapped).
     */
    fun action(entry: OpenEntry, pinsOff: Boolean, excluded: Boolean): EntryAction = when (entry) {
        OpenEntry.OPEN -> EntryAction.AS_OPEN
        OpenEntry.POINT_OUT -> if (pinsOff) EntryAction.AS_OPEN else EntryAction.POINT_OUT
        OpenEntry.PIN_HERE -> if (pinsOff || excluded) EntryAction.AS_OPEN else EntryAction.PIN_HERE
    }
}
