package dev.pintiv.feedback

/**
 * What happened in the feedback flow. Counts only: an event carries its kind and nothing about the user, the
 * screen's content or the comment.
 */
public enum class PintivEvent(
    /** The event's name, as it is counted. */
    public val eventName: String,
) {
    /**
     * Feedback mode opened (over a screenshot or text-only). Properties: `entry`, how it was opened (`open`, `point_out`,
     * `pin_here` or `placement`: a named Send feedback button), `haptics`, whether pintiv's haptics are on
     * (`Pintiv.configure`'s option), and `placementNamed`, whether a named Send feedback button opened it.
     */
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

    /**
     * The feedback chooser showed: Ask first, set in the dashboard for the button (or the config's `entry` on an older
     * server). Property: `placementNamed`.
     */
    CHOOSER_SHOWN("chooserShown"),

    /** A capture option was chosen in the chooser (this screen, or pick a screen). */
    CHOOSER_CAPTURE_CHOSEN("chooserCaptureChosen"),

    /** A link option (the ideas board) was chosen and opened in the browser. */
    CHOOSER_LINK_OPENED("chooserLinkOpened"),

    /** The chooser closed without a choice (Cancel, a tap outside, swiping down or back). */
    CHOOSER_DISMISSED("chooserDismissed"),

    /** The pick-a-screen pin and its hint were shown. Property: `placementNamed`. */
    PICK_SCREEN_SHOWN("pickScreenShown"),

    /**
     * "Go to the screen" ended: its × (the only control that ends it), or `open()` again, a reset or pintiv turned off.
     * Property: `sent`, the feedback sent while it was open.
     */
    PICK_SCREEN_CANCELLED("pickScreenCancelled"),

    /** Pin mode showed the pins already left on this screen (property: `count`). */
    PINS_SHOWN("pinsShown"),

    /** A pin's thread opened. */
    PIN_OPENED("pinOpened"),

    /** ‹ or › stepped to another pin. */
    PINS_STEPPED("pinsStepped"),

    /** A pin was upvoted. */
    PIN_UPVOTED("pinUpvoted"),

    /** A pin's upvote was taken back. */
    PIN_UNUPVOTED("pinUnupvoted"),

    /** A reply was sent in a pin's thread (the server accepted it). */
    PIN_REPLY_SENT("pinReplySent"),

    /** The filters' Show row (All or Mine) changed, when applied (property: `scope`, `all` or `mine`). */
    PINS_SCOPE_CHANGED("pinsScopeChanged"),

    /** The filters were applied ("Show N pins"; property: `count`, the filters that are on). */
    PINS_FILTERS_APPLIED("pinsFiltersApplied"),

    /** The pintiv pin ("Go to the screen") was dragged to a side (property: `side`, `left` or `right`). */
    LAUNCHER_MOVED("launcherMoved"),

    /** The comment sheet was lowered to a bar, to move the pin. */
    COMPOSER_LOWERED("composerLowered"),

    /** The lowered comment sheet came back ("Continue", a tap on the bar or a drag up). */
    COMPOSER_RESTORED("composerRestored"),

    /** The pin was moved while the sheet was lowered (once per lowering). */
    PIN_MOVED_BEFORE_SEND("pinMovedBeforeSend"),

    /** The strip's × asked "Discard this feedback?" (something was typed). */
    FEEDBACK_DISCARD_ASKED("feedbackDiscardAsked"),

    /** "Discard" was chosen: the feedback was dropped. */
    FEEDBACK_DISCARDED("feedbackDiscarded"),

    /** The drawing tools opened (the pencil). */
    TOOLBOX_OPENED("toolboxOpened"),

    /** The drawing tools folded back (×); the drawings stay. */
    TOOLBOX_CLOSED("toolboxClosed"),

    /** A mark was finished with a drawing tool (property: `tool`: arrow, box, pen, highlight or hide). */
    DRAW_TOOL_USED("drawToolUsed"),

    /** The last mark was undone. */
    DRAW_UNDONE("drawUndone"),

    /** Similar feedback showed under the comment (property: `count`). */
    SIMILAR_SHOWN("similarShown"),

    /** A similar item was upvoted instead of sending a new one. */
    SIMILAR_UPVOTED("similarUpvoted"),

    /** My feedback opened. */
    MY_FEEDBACK_OPENED("myFeedbackOpened"),

    /** An item of My feedback was opened (its thread). */
    MY_FEEDBACK_ITEM_OPENED("myFeedbackItemOpened"),

    /** The screenshot prompt's banner showed after a system screenshot (Android 14 and later). */
    SCREENSHOT_PROMPT_SHOWN("screenshotPromptShown"),

    /** The banner's Send was tapped. */
    SCREENSHOT_PROMPT_ACCEPTED("screenshotPromptAccepted"),

    /** The banner went without Send (its ×, or 6 seconds). */
    SCREENSHOT_PROMPT_DISMISSED("screenshotPromptDismissed"),

    /** Shaking the device opened feedback. */
    SHAKE_OPENED("shakeOpened"),

    /** "Powered by pintiv" was tapped (pintiv.com opened). */
    POWERED_BY_TAPPED("poweredByTapped"),

    /** In pin mode, a drag handed the screen back to the app to scroll (drag to scroll). */
    PIN_MODE_LEFT_TO_SCROLL("pinModeLeftToScroll"),

    /**
     * The intro tour: a tip showed. Property: `tip`, which one (`where_to_find`, `where_to_find_text`,
     * `tap`, `adjust` or `after_send`). Each tip shows once per install.
     */
    TOUR_TIP_SHOWN("tourTipShown"),

    /**
     * A tour tip was done: its "Got it", a tap on the where-to-find tip's anchor that opened feedback, or the step it
     * asks for (a pin dropped for `tap`; typing, moving the pin or lowering the sheet for `adjust`). Property: `tip`.
     */
    TOUR_TIP_DONE("tourTipDone"),

    /** "Skip tips": the pin mode tips (`tap`, `adjust`, `after_send`) end for good. Property: `tip`, the one it was on. */
    TOUR_SKIPPED("tourSkipped"),

    /** Send found no connection: the report (its screenshot already masked) was saved on the device to send later. */
    REPORT_SAVED_OFFLINE("reportSavedOffline"),

    /** A saved report sent itself once the connection was back. Property: `waitSeconds`, how long it waited. */
    SAVED_REPORT_SENT("savedReportSent"),

    /** A saved report was discarded from My feedback ("Waiting to send"). */
    SAVED_REPORT_DISCARDED("savedReportDiscarded"),

    /**
     * A saved report was deleted unsent, once per report. Property: `reason`: `age` (7 days), `limit` (10 reports or
     * 50 MB, the oldest goes), `signOut` (`Pintiv.reset()`), `hostChange` (another API host) or `refused` (the server
     * refused it on resend, or its screenshot file was gone).
     */
    SAVED_REPORT_EXPIRED("savedReportExpired"),

    /** The comment field opened on the keyboard by a new pin. */
    COMMENT_FIELD_OPENED("commentFieldOpened"),

    /**
     * A comment was sent from the field. Properties: `charsBucket` (its length as a bucket, never the text),
     * `screenshot` (`kept`, `removed` or `none`), `imagesCount` (0 to 3), `drew` and `updates`.
     */
    COMMENT_SENT("commentSent"),

    /** Undo on the Sent toast: the comment came back to the field, and nothing was sent. */
    COMMENT_UNDONE("commentUndone"),

    /** Images were added to the comment. Properties: `source` (`picker`) and `count`, how many at once. */
    IMAGE_ATTACHED("imageAttached"),

    /** An image was taken off the comment. */
    IMAGE_REMOVED("imageRemoved"),

    /** An image was refused: 3 are attached already. */
    IMAGE_LIMIT_REACHED("imageLimitReached"),

    /** The screenshot's review opened from the comment field's Screenshot chip. */
    SCREENSHOT_REVIEWED("screenshotReviewed"),

    /** "Send without the screenshot?" showed. */
    SCREENSHOT_REMOVE_ASKED("screenshotRemoveAsked"),

    /** The screenshot was kept after the question. Property: `via`, `keep` or `hide_part`. */
    SCREENSHOT_REMOVE_CANCELLED("screenshotRemoveCancelled"),

    /** A thread opened. Property: `from`, `pin_mode`. */
    THREAD_OPENED("threadOpened"),

    /** A reaction was added on a piece of feedback. Property: `emoji`, its fixed key (`eyes`, `heart`, `tada`, `joy`; 👍 is the upvote, reported as [PIN_UPVOTED]). */
    REACTION_ADDED("reactionAdded"),

    /** A reaction was taken back. Property: `emoji`. */
    REACTION_REMOVED("reactionRemoved"),
}

/**
 * What an event carries beyond its name, for [Pintiv.onEventWithProperties]. Counts only: no screenshot, text, user or
 * device data. A property an event doesn't have is null.
 */
public class PintivEventProperties internal constructor(
    /** `pinsShown`: the pins shown. `pinsFiltersApplied`: the filters that are on. `similarShown`: the items shown. */
    public val count: Int? = null,
    /** `pinsScopeChanged`: `"mine"` or `"all"`. */
    public val scope: String? = null,
    /** `pickScreenCancelled`: the feedback sent while "Go to the screen" was open. */
    public val sent: Int? = null,
    /** `drawToolUsed`: the tool (`arrow`, `box`, `pen`, `highlight` or `hide`). */
    public val tool: String? = null,
    /** `opened`: how feedback was opened: `open`, `point_out`, `pin_here` or `placement` (a named Send feedback button). */
    public val entry: String? = null,
    /** `opened`: whether pintiv's haptics are on. */
    public val haptics: Boolean? = null,
    /** `launcherMoved`: the side the pintiv pin went to, `left` or `right`. */
    public val side: String? = null,
    /**
     * `tourTipShown`, `tourTipDone` and `tourSkipped`: the tip (`where_to_find`, `where_to_find_text`, `tap`, `adjust` or
     * `after_send`).
     */
    public val tip: String? = null,
    /** `savedReportSent`: how long the report waited on the device, in seconds. */
    public val waitSeconds: Long? = null,
    /** `savedReportExpired`: why it was deleted unsent (`age`, `limit`, `signOut`, `hostChange` or `refused`). */
    public val reason: String? = null,
    /** `commentSent`: the comment's length as a bucket (`1-19`, `20-49`, `50-99`, `100-199`, `200+`), never the text. */
    public val charsBucket: String? = null,
    /** `commentSent`: the screenshot `kept`, `removed` by the person, or `none` taken. */
    public val screenshot: String? = null,
    /** `commentSent`: the images attached (0 to 3). */
    public val imagesCount: Int? = null,
    /** `commentSent`: anything was drawn on the screenshot. */
    public val drew: Boolean? = null,
    /** `commentSent`: the person asked for updates. */
    public val updates: Boolean? = null,
    /** `imageAttached`: where the images came from (`picker`). */
    public val source: String? = null,
    /** `screenshotRemoveCancelled`: how the screenshot was kept (`keep` or `hide_part`). */
    public val via: String? = null,
    /**
     * `opened`, `chooserShown` and `pickScreenShown`: whether a named Send feedback button opened feedback
     * (`Pintiv.feedback(from, placement)` with a valid name). Never the name. For your own listener only: pintiv's
     * anonymous usage counts don't carry it.
     */
    public val placementNamed: Boolean? = null,
    /** `reactionAdded`, `reactionRemoved`: the reaction's fixed key, never an emoji a person typed. */
    public val emoji: String? = null,
    /** `threadOpened`: where it opened from (`pin_mode`). */
    public val from: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is PintivEventProperties && other.count == count && other.scope == scope && other.sent == sent &&
            other.tool == tool && other.entry == entry && other.haptics == haptics && other.side == side && other.tip == tip &&
            other.waitSeconds == waitSeconds && other.reason == reason && other.charsBucket == charsBucket &&
            other.screenshot == screenshot && other.imagesCount == imagesCount && other.drew == drew &&
            other.updates == updates && other.source == source && other.via == via && other.placementNamed == placementNamed &&
            other.emoji == emoji && other.from == from

    override fun hashCode(): Int = ((((((((count ?: -1) * 31 + (scope?.hashCode() ?: 0)) * 31 + (sent ?: -1)) * 31 +
        (tool?.hashCode() ?: 0)) * 31 + (entry?.hashCode() ?: 0)) * 31 + (haptics?.hashCode() ?: 0)) * 31 + (side?.hashCode() ?: 0)) * 31 +
        (tip?.hashCode() ?: 0)) * 31 + (waitSeconds?.hashCode() ?: 0) * 17 + (reason?.hashCode() ?: 0) +
        31 * java.util.Objects.hash(charsBucket, screenshot, imagesCount, drew, updates, source, via) +
        (placementNamed?.hashCode() ?: 0) * 13 + java.util.Objects.hash(emoji, from) * 7

    override fun toString(): String =
        "PintivEventProperties(count=$count, scope=$scope, sent=$sent, tool=$tool, entry=$entry, haptics=$haptics, side=$side, tip=$tip, " +
            "waitSeconds=$waitSeconds, reason=$reason, charsBucket=$charsBucket, screenshot=$screenshot, imagesCount=$imagesCount, " +
            "drew=$drew, updates=$updates, source=$source, via=$via, placementNamed=$placementNamed, emoji=$emoji, from=$from)"

    public companion object {
        /** No properties. */
        @JvmField
        public val NONE: PintivEventProperties = PintivEventProperties()
    }
}

/** Receives [PintivEvent]s and their [PintivEventProperties] on the main thread. */
public fun interface PintivEventPropertiesListener {
    public fun onEvent(event: PintivEvent, properties: PintivEventProperties)
}

/** Receives [PintivEvent]s on the main thread. */
public fun interface PintivEventListener {
    public fun onEvent(event: PintivEvent)
}
