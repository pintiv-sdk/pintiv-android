package dev.pintiv.feedback.ui

/** How the overlay shows: over a frozen screenshot, or as a text-only sheet. */
internal enum class OverlayMode { SCREENSHOT, TEXT_ONLY }

/** Why the overlay is text-only. */
internal enum class TextOnlyReason {
    /** The screen is in `Pintiv.excludeScreens`: no capture is attempted. */
    EXCLUDED,

    /** The capture returned no screenshot (FLAG_SECURE, capture off, a failure). */
    UNAVAILABLE,

    /** The user tapped "No screenshot". */
    USER_CHOSE,
}

/** The decisions `Pintiv.open()` takes before and after a capture. Pure, so they run in plain JVM unit tests. */
internal object OpenRules {
    /** The current screen's name: the one the app set, else the activity's class name. */
    fun screenName(explicit: String?, activitySimpleName: String): String =
        explicit?.takeIf { it.isNotBlank() } ?: activitySimpleName

    fun isExcluded(screen: String, excluded: Set<String>): Boolean = screen in excluded

    /** Text-only before any capture when the screen is excluded; null when a capture should run. */
    fun beforeCapture(excluded: Boolean): TextOnlyReason? = if (excluded) TextOnlyReason.EXCLUDED else null

    /** After the capture: a screenshot when one came back and could be decoded, else text-only. */
    fun afterCapture(hasScreenshot: Boolean): OverlayMode = if (hasScreenshot) OverlayMode.SCREENSHOT else OverlayMode.TEXT_ONLY
}
