@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.net.EntryOption
import dev.pintiv.feedback.net.SdkEntry

/**
 * The pick-a-screen pin's states: shown after the chooser's "pick a screen" option, until
 * the person taps it (feedback mode on whatever is showing), closes it (✕), calls `open()` again, or leaves it for
 * [timeoutMillis] (10 minutes) without a tap. Every [start] ends in exactly one [Effect.CAPTURE] or [Effect.CANCELLED],
 * so `pick_screen_shown` is always followed by a capture or one `pick_screen_cancelled`. Pure (the clock is given), for
 * the JVM tests. Main thread.
 */
internal class PickScreenState(private val timeoutMillis: Long = TIMEOUT_MILLIS) {
    enum class Effect {
        /** Nothing changes (the pin wasn't showing). */
        NONE,

        /** The pin goes, and feedback mode opens on the current screen. */
        CAPTURE,

        /** The pin goes, with `pick_screen_cancelled`. */
        CANCELLED,
    }

    /** When the pin goes by itself (the clock's milliseconds), or null when it isn't showing. */
    var deadline: Long? = null
        private set

    val isActive: Boolean get() = deadline != null

    /**
     * Shows the pin at [now]. True when it was shown (`pick_screen_shown`); false when it already was (nothing changes,
     * not even the deadline, so a second start can't extend it).
     */
    fun start(now: Long): Boolean {
        if (deadline != null) return false
        deadline = now + timeoutMillis
        return true
    }

    /** The pin was tapped at [now]: feedback mode, unless its 10 minutes ran out first (the device slept). */
    fun tap(now: Long): Effect = when {
        deadline == null -> Effect.NONE
        expired(now) -> end(Effect.CANCELLED)
        else -> end(Effect.CAPTURE)
    }

    /** ✕, `open()` again, a reset, another key or host, or pintiv turned off. */
    fun cancel(): Effect = if (deadline == null) Effect.NONE else end(Effect.CANCELLED)

    /** The timer fired, or an activity resumed at [now]: the pin goes once its 10 minutes are up. */
    fun expireIfDue(now: Long): Effect = if (deadline != null && expired(now)) end(Effect.CANCELLED) else Effect.NONE

    /** Milliseconds left at [now] (0 when it's due), or null when not showing. */
    fun remaining(now: Long): Long? = deadline?.let { (it - now).coerceAtLeast(0) }

    private fun expired(now: Long): Boolean = deadline?.let { now >= it } ?: false

    private fun end(effect: Effect): Effect {
        deadline = null
        return effect
    }

    companion object {
        const val TIMEOUT_MILLIS: Long = 10 * 60 * 1000L

        /** The event an end counts: `pick_screen_cancelled` for a cancel; none for a capture (feedback mode counts `opened`). */
        fun eventFor(effect: Effect): PintivEvent? = if (effect == Effect.CANCELLED) PintivEvent.PICK_SCREEN_CANCELLED else null
    }
}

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
