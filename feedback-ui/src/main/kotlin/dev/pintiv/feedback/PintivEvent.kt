package dev.pintiv.feedback

/**
 * What happened in the feedback flow. Counts only: an event carries its kind and nothing about the user, the
 * screen's content or the comment.
 */
public enum class PintivEvent(
    /** The event's name, as it is counted. */
    public val eventName: String,
) {
    /** Feedback mode opened (over a screenshot or text-only). */
    OPENED("opened"),

    /** A pin was placed on the screenshot (not counted again when it's moved). */
    PIN_PLACED("pinPlaced"),

    /** The user cancelled (the Cancel button or the back gesture). */
    CANCELLED("cancelled"),

    /** The server accepted a submission (a 2xx). */
    SUBMITTED("submitted"),

    /** A submission failed for good (after its automatic retries, or at once on an error a retry can't fix). */
    SUBMIT_FAILED("submitFailed"),

    /** A submission is being tried again automatically (counted once per retry). */
    RETRIED("retried"),

    /** The user started signing in (an email code was requested, or the browser opened). */
    SIGN_IN_STARTED("signInStarted"),

    /** The user signed in. */
    SIGN_IN_COMPLETED("signInCompleted"),

    /** A sign-in step failed or was cancelled. */
    SIGN_IN_FAILED("signInFailed"),

    /** The full composer (comment, type, updates) was shown (once per flow). */
    COMPOSER_SHOWN("composerShown"),

    /** A feedback type chip was chosen. */
    TYPE_CHOSEN("typeChosen"),

    /** Screenshot review was opened from the thumbnail. */
    REVIEW_OPENED("reviewOpened"),

    /** The user hid an area of the screenshot in review (once per area). */
    AREA_HIDDEN("areaHidden"),

    /** The user removed the screenshot from the feedback. */
    SCREENSHOT_REMOVED("screenshotRemoved"),

    /** Send was tapped and a send started ("Try again" is [TRY_AGAIN_TAPPED]). */
    SEND_TAPPED("sendTapped"),

    /** "Try again" was tapped after a failed send. */
    TRY_AGAIN_TAPPED("tryAgainTapped"),

    /** Feedback opened with a kept draft, restored. */
    DRAFT_RESTORED("draftRestored"),

    /** The sign-in sheet for updates was shown. */
    SIGN_IN_SHOWN("signInShown"),

    /** The user left the sign-in sheet without signing in ("Not now" or back). */
    SIGN_IN_SKIPPED("signInSkipped"),

    /** `open()` showed the feedback chooser (the project's config asks to choose first). */
    CHOOSER_SHOWN("chooserShown"),

    /** A capture option was chosen in the chooser (this screen, or pick a screen). */
    CHOOSER_CAPTURE_CHOSEN("chooserCaptureChosen"),

    /** A link option (the ideas board) was chosen and opened in the browser. */
    CHOOSER_LINK_OPENED("chooserLinkOpened"),

    /** The chooser closed without a choice (Cancel, a tap outside, swiping down or back). */
    CHOOSER_DISMISSED("chooserDismissed"),

    /** The pick-a-screen pin and its hint were shown. */
    PICK_SCREEN_SHOWN("pickScreenShown"),

    /** The pick-a-screen pin went without a tap (its close button, 10 minutes, or `open()` again). */
    PICK_SCREEN_CANCELLED("pickScreenCancelled"),
}

/** Receives [PintivEvent]s on the main thread. */
public fun interface PintivEventListener {
    public fun onEvent(event: PintivEvent)
}
