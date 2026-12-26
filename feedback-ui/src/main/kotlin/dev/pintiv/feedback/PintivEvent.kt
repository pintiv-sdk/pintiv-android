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

    /**
     * A submission failed for good (after its automatic retries, or at once on an error a retry can't fix). Property:
     * `reason`, `identityToken` when the server refused the identity token (expired or not valid): call
     * `Pintiv.identify` with a new token. The feedback is then kept on the device (`reportSavedOffline`) when it can
     * be, and sends once the new token, for the same person, is given.
     */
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

    /**
     * A comment closed before Send came back: "Continue your comment?"'s Continue (or, with no pin mode, the draft
     * opened back in the comment field).
     */
    DRAFT_RESTORED("draftRestored"),

    /** Pin mode opened with a comment closed before Send: "Continue your comment?" showed. */
    DRAFT_OFFERED("draftOffered"),

    /** "Continue your comment?"'s Discard: the comment closed before Send was deleted. */
    DRAFT_DISCARDED("draftDiscarded"),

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

    /** A pin was upvoted, from its thread's upvote box (never from 👍, an ordinary reaction). Property: `from`, `box`. */
    PIN_UPVOTED("pinUpvoted"),

    /** A pin's upvote was taken back, from its thread's upvote box. Property: `from`, `box`. */
    PIN_UNUPVOTED("pinUnupvoted"),

    /** A reply was sent in a pin's thread (the server accepted it). */
    PIN_REPLY_SENT("pinReplySent"),

    /** The filters' Show row (All or Mine) changed, when applied (property: `scope`, `all` or `mine`). */
    PINS_SCOPE_CHANGED("pinsScopeChanged"),

    /**
     * The filters were applied ("Show N pins"). Properties: `count`, the filters that are on, and `filters`, which ones
     * (`show`, `appVersion`, `when`, `status`, `type`).
     */
    PINS_FILTERS_APPLIED("pinsFiltersApplied"),

    /** The filters sheet opened from pin mode's filter button (top right). No properties. */
    PINS_FILTERS_OPENED("pinsFiltersOpened"),

    /** The pintiv pin ("Go to the screen") was dragged to a side (property: `side`, `left` or `right`). */
    LAUNCHER_MOVED("launcherMoved"),

    /** The comment sheet was lowered to a bar, to move the pin. */
    COMPOSER_LOWERED("composerLowered"),

    /** The lowered comment sheet came back ("Continue", a tap on the bar or a drag up). */
    COMPOSER_RESTORED("composerRestored"),

    /** The pin was moved while the sheet was lowered (once per lowering). */
    PIN_MOVED_BEFORE_SEND("pinMovedBeforeSend"),

    /** No longer sent: × no longer asks "Discard this feedback?" (it keeps the comment). Kept so older code compiles. */
    FEEDBACK_DISCARD_ASKED("feedbackDiscardAsked"),

    /** No longer sent, with [FEEDBACK_DISCARD_ASKED]. */
    FEEDBACK_DISCARDED("feedbackDiscarded"),

    /** The drawing tools opened (the comment field's Draw). */
    TOOLBOX_OPENED("toolboxOpened"),

    /** The drawing tools closed (Done, or back); the drawings stay. */
    TOOLBOX_CLOSED("toolboxClosed"),

    /** A mark was finished with a drawing tool (property: `tool`: arrow, box, pen, highlight or hide). */
    DRAW_TOOL_USED("drawToolUsed"),

    /** The last mark was undone. */
    DRAW_UNDONE("drawUndone"),

    /** Similar feedback showed under the comment (property: `count`). */
    SIMILAR_SHOWN("similarShown"),

    /** A similar item was upvoted instead of sending a new one (the server took the upvote). */
    SIMILAR_UPVOTED("similarUpvoted"),

    /** My feedback opened. */
    MY_FEEDBACK_OPENED("myFeedbackOpened"),

    /** An item of My feedback was opened (its thread). */
    MY_FEEDBACK_ITEM_OPENED("myFeedbackItemOpened"),

    /** The screenshot feedback prompt's banner showed after a system screenshot (Android 14 and later). */
    SCREENSHOT_PROMPT_SHOWN("screenshotPromptShown"),

    /** The banner's Send was tapped. */
    SCREENSHOT_PROMPT_ACCEPTED("screenshotPromptAccepted"),

    /** The banner went without Send (its ×, or 6 seconds). */
    SCREENSHOT_PROMPT_DISMISSED("screenshotPromptDismissed"),

    /** Shaking the device opened feedback. */
    SHAKE_OPENED("shakeOpened"),

    /** "Powered by pintiv" was tapped (pintiv.com opened). */
    POWERED_BY_TAPPED("poweredByTapped"),

    /**
     * In pin mode, the person scrolled the app under it (a drag, or TalkBack's scroll), pin mode staying on. Once per
     * scroll, when it has settled. Property: `axis`, the way it mostly went: `x` (across) or `y` (up and down). Never
     * pintiv's own scrolls (the stepper, the edge markers).
     */
    PIN_MODE_SCROLLED("pinModeScrolled"),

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
     * 50 MB, the oldest goes), `signOut` (no longer sent: neither `Pintiv.reset()` nor signing out deletes saved
     * reports), `hostChange` (another API host), `refused` (the server
     * refused it on resend), `unreadable` (deleted unread: its file couldn't be decoded, its screenshot or an image was
     * gone or the wrong size, or its name was unexpected) or `userChanged` (at 7 days, never sent: the identified user
     * who made it wasn't identified again on this install).
     */
    SAVED_REPORT_EXPIRED("savedReportExpired"),

    /** The comment field opened on the keyboard by a new pin. */
    COMMENT_FIELD_OPENED("commentFieldOpened"),

    /**
     * A comment was sent from the field. Properties: `charsBucket` (its length as a bucket, never the text),
     * `screenshot` (`kept`, `removed` or `none`), `imagesCount` (0 to 3), `drew` and `updates` (update emails on: signed
     * in for them, or covered by the app's identity and left on).
     */
    COMMENT_SENT("commentSent"),

    /**
     * Undo on the Sent toast: the comment came back to the field, and nothing was sent. Also Delete on a just-sent pin
     * before anything of it reached the server (during the hold, taken out of the queue or the outbox unsent, or an
     * upload that ended without reaching it): the pin goes and nothing was sent. One that landed (before the
     * Delete, or anyway, and was then deleted on the server) is [COMMENT_DELETED] instead.
     */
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

    /**
     * A reaction was added, once the server took it. Properties: `emoji`, the fixed key of the five older reactions
     * (`thumbs_up`, `eyes`, `heart`, `tada`, `joy`) or any other emoji itself (🔥, as iOS sends it; 👍 on the feedback too,
     * an ordinary reaction, never [PIN_UPVOTED]); `target`, what was reacted to (`feedback`, `reply` or `team_reply`); and
     * `from`, where it was picked (`chip`, `picker`, `frequent`, `search` or `long_press`).
     */
    REACTION_ADDED("reactionAdded"),

    /** A reaction was taken back. Properties: `emoji`, `target` and `from`. */
    REACTION_REMOVED("reactionRemoved"),

    /** The full emoji picker opened (a reaction's +). Property: `target`, `feedback`, `reply` or `team_reply`. */
    EMOJI_PICKER_OPENED("emojiPickerOpened"),

    /**
     * A search in the full emoji picker settled (half a second without a change, or the picker closing). Property:
     * `count`, the emoji it found. Never the text searched for.
     */
    EMOJI_SEARCHED("emojiSearched"),

    /**
     * The person archived their own feedback, for them only (the thread's ⋮ menu), once the server took it. Property:
     * `from`, `menu`.
     */
    FEEDBACK_ARCHIVED("feedbackArchived"),

    /**
     * The person put their archived feedback back, once the server took it. Property: `from`, `toast` (Undo on the
     * "Archived" snackbar) or `my_feedback` (Restore in My feedback › Archived).
     */
    FEEDBACK_RESTORED("feedbackRestored"),

    /** The person deleted their own feedback, or one of their own replies, once the server took it. */
    COMMENT_DELETED("commentDeleted"),

    /** The person edited their own feedback's comment, once the server took it. Never the text. */
    COMMENT_EDITED("commentEdited"),

    /**
     * App Review (tester builds only): a screen's masked image was saved for this build. Never the image, its text or
     * the screen's name.
     */
    BUILD_REVIEW_CAPTURE_SAVED("buildReviewCaptureSaved"),

    /**
     * App Review (tester builds only): a screen wasn't saved. Property: `reason`, `lowData` (Data Saver is on),
     * `excludedScreen`, `captureFailed` (no masked image could be made, a `FLAG_SECURE` window included; no image is
     * sent then), `screenChanged`, `limit`
     * (the server's limits) or `refused` (the server's setting, plan or build checks).
     */
    BUILD_REVIEW_CAPTURE_SKIPPED("buildReviewCaptureSkipped"),

    /**
     * Sample feedback showed in pin mode: 3 sample pins, on screen only, while the project has a sandbox key and no
     * test feedback yet. Once per pin mode, when they actually show.
     */
    SANDBOX_SAMPLES_SHOWN("sandboxSamplesShown"),

    /** A sample's thread opened (property: `sample`, 1 to 3). On screen only. */
    SANDBOX_SAMPLE_OPENED("sandboxSampleOpened"),

    /** The sample reply showed on the person's own feedback after Send (on screen only). */
    SANDBOX_SAMPLE_REPLY_SHOWN("sandboxSampleReplyShown"),

    /**
     * App Review in pin mode (tester builds only): the tip "Your team asked you to open …" showed. No properties: never
     * the screen or the tip's text.
     */
    BUILD_REVIEW_ASK_SHOWN("buildReviewAskShown"),

    /** App Review in pin mode: the tip's "Got it" (it stays hidden for this build). No properties. */
    BUILD_REVIEW_ASK_DISMISSED("buildReviewAskDismissed"),

    /** App Review in pin mode: one of the team's review pins was opened (its thread). No properties: never its text or a name. */
    BUILD_REVIEW_TEAM_PIN_OPENED("buildReviewTeamPinOpened"),

    /**
     * "Is this fixed for you?" showed: a fix for feedback this person sent shipped, and the server asked them once
     * whether it's fixed for them. Never the comment.
     */
    REPORTER_ASK_SHOWN("reporterAskShown"),

    /**
     * The person answered "Is this fixed for you?". Property: `answer`, `fixed` ("Yes, it's fixed") or `still_happening`
     * (sent with "Send to the team"). Never the text they typed or the screen attached.
     */
    REPORTER_ASK_ANSWERED("reporterAskAnswered"),

    /** The person put "Is this fixed for you?" off: Not now, ✕, a tap outside the card or back. */
    REPORTER_ASK_DISMISSED("reporterAskDismissed"),

    /** The Updates popover showed ("Updates go to …"), for a person the app identified with an email. Never the email. */
    UPDATES_POPOVER_SHOWN("updatesPopoverShown"),

    /** Update emails turned on or off for the feedback being written. Properties: `on`, `via`. Never the email or a name. */
    UPDATES_TOGGLED("updatesToggled"),

    /**
     * The comment's pin was dropped again after the comment sheet was closed with its × or its grabber, the comment
     * kept; sent instead of a second [PIN_PLACED]. Property: `via`, `close_button` (×) or
     * `swipe_down` (the grabber, dragged down or tapped). Never the text.
     */
    PIN_REDROPPED("pinRedropped"),

    /**
     * The comment sheet was closed with its × or its grabber, counted at the tap. Property: `via` (`close_button` or
     * `swipe_down`). pintiv's usage counts also get whether the comment stays as a draft and whether pin mode stays on;
     * the app's listeners don't. Never the text.
     */
    COMMENT_SHEET_CLOSED("commentSheetClosed"),

    /**
     * The comment sheet was swiped down (or Back was pressed) with something in the comment: "Discard your comment?"
     * asks before it goes. Never the text.
     */
    DISCARD_PROMPT_SHOWN("discardPromptShown"),

    /**
     * "Discard your comment?" was answered: Keep it (the pin lifts and the comment waits for the next tap) or Discard
     * (the pin and the comment go). pintiv's usage counts also get the answer, `keep` or `discard`; the app's listeners
     * don't. Never the text.
     */
    DISCARD_PROMPT_ANSWERED("discardPromptAnswered"),

    /**
     * The pin was moved before sending, with the comment open: dragged to another spot (once per drag that moved it),
     * or one step of TalkBack's "Move pin". No properties; never the text or where.
     */
    PIN_NUDGED("pinNudged"),

    /**
     * "Sounds like…": the similar band's Upvote took the comment's place (the upvote was added; the comment and its pin
     * went, with Undo). No properties; never the text or the item.
     */
    UPVOTED_INSTEAD("upvotedInstead"),

    /** Undo after [UPVOTED_INSTEAD]: the upvote was taken back and the comment came back. No properties. */
    UPVOTED_INSTEAD_UNDONE("upvotedInsteadUndone"),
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
    /**
     * `savedReportExpired`: why it was deleted unsent (`age`, `limit`, `signOut`, `hostChange`, `refused`, `unreadable`
     * or `userChanged`). `buildReviewCaptureSkipped`: why a screen wasn't saved (`lowData`, `excludedScreen`,
     * `captureFailed`, `screenChanged`, `limit` or `refused`). `submitFailed`: `identityToken` when the identity token
     * was refused (expired or not valid); otherwise null.
     */
    public val reason: String? = null,
    /** `commentSent`: the comment's length as a bucket (`1-19`, `20-49`, `50-99`, `100-199`, `200+`), never the text. */
    public val charsBucket: String? = null,
    /** `commentSent`: the screenshot `kept`, `removed` by the person, or `none` taken. */
    public val screenshot: String? = null,
    /** `commentSent`: the images attached (0 to 3). */
    public val imagesCount: Int? = null,
    /** `commentSent`: anything was drawn on the screenshot. */
    public val drew: Boolean? = null,
    /** `commentSent`: update emails are on for it (signed in for them, or covered by the app's identity and left on). */
    public val updates: Boolean? = null,
    /** `imageAttached`: where the images came from (`picker`). */
    public val source: String? = null,
    /**
     * `screenshotRemoveCancelled`: how the screenshot was kept (`keep` or `hide_part`). `updatesToggled`: `app` (the
     * app's identity covers the person's update emails: the Updates popover) or `pintiv` (pintiv's own sign-in).
     */
    public val via: String? = null,
    /**
     * `opened`, `chooserShown` and `pickScreenShown`: whether a named Send feedback button opened feedback
     * (`Pintiv.feedback(from, placement)` with a valid name). Never the name. For your own listener only: pintiv's
     * anonymous usage counts don't carry it.
     */
    public val placementNamed: Boolean? = null,
    /**
     * `reactionAdded`, `reactionRemoved`: the fixed key of one of the five older reactions, or any other emoji itself
     * (only one the server took as a reaction, never text a person typed).
     */
    public val emoji: String? = null,
    /**
     * `threadOpened`: where it opened from (`pin_mode`). `pinUpvoted`, `pinUnupvoted`: `box` (the thread's upvote
     * box). `feedbackArchived`: `menu`. `feedbackRestored`: `toast` or
     * `my_feedback`. `reactionAdded`, `reactionRemoved`: where the reaction was picked (`chip`, `picker`, `frequent`,
     * `search` or `long_press`).
     */
    public val from: String? = null,
    filters: List<String>? = null,
    /**
     * `reactionAdded`, `reactionRemoved` and `emojiPickerOpened`: what was reacted to: `feedback`, `reply` (an app user's
     * or a tester's reply) or `team_reply` (the team's reply). In pintiv's usage counts as `on`.
     */
    public val target: String? = null,
    /** `sandboxSampleOpened`: which sample's thread opened, 1 to 3. */
    public val sample: Int? = null,
    /** `clusterExpanded`: the pins in the bubble that spread out. The iOS SDK sends it; this SDK has no bubbles yet. */
    public val size: Int? = null,
    /** `reporterAskAnswered`: `fixed` or `still_happening`. Never the text. */
    public val answer: String? = null,
    /** `updatesToggled`: whether update emails are now on for the feedback being written. */
    public val on: Boolean? = null,
    /** `pinModeScrolled`: the way the scroll mostly went, `x` (across) or `y` (up and down). */
    public val axis: String? = null,
) {
    /**
     * Properties for pintiv's own usage counts only, never shown to the app's listeners (as on iOS): `commentSheetClosed`'s
     * `kept` and `pinModeOn`, and `discardPromptAnswered`'s `answer`. Set once by the SDK before the event is sent; not part of equality. Synthetic accessors:
     * Java code can't call them either.
     */
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var usageOnly: Map<String, Any?> = emptyMap()

    /**
     * `pinsFiltersApplied`: the filters that differ from their defaults, by name, in this order: `show` (Mine),
     * `appVersion`, `when`, `status`, `type`. Never a version, a status or text. At most five, one per row; kept as given, as the iOS SDK keeps it
     * (the SDK alone makes the list), read-only.
     */
    public val filters: List<String>? = filters?.let { java.util.Collections.unmodifiableList(ArrayList(it)) }

    override fun equals(other: Any?): Boolean =
        other is PintivEventProperties && other.count == count && other.scope == scope && other.sent == sent &&
            other.tool == tool && other.entry == entry && other.haptics == haptics && other.side == side && other.tip == tip &&
            other.waitSeconds == waitSeconds && other.reason == reason && other.charsBucket == charsBucket &&
            other.screenshot == screenshot && other.imagesCount == imagesCount && other.drew == drew &&
            other.updates == updates && other.source == source && other.via == via && other.placementNamed == placementNamed &&
            other.emoji == emoji && other.from == from && other.filters == filters && other.target == target &&
            other.sample == sample && other.size == size && other.answer == answer && other.on == on &&
            other.axis == axis

    override fun hashCode(): Int = ((((((((count ?: -1) * 31 + (scope?.hashCode() ?: 0)) * 31 + (sent ?: -1)) * 31 +
        (tool?.hashCode() ?: 0)) * 31 + (entry?.hashCode() ?: 0)) * 31 + (haptics?.hashCode() ?: 0)) * 31 + (side?.hashCode() ?: 0)) * 31 +
        (tip?.hashCode() ?: 0)) * 31 + (waitSeconds?.hashCode() ?: 0) * 17 + (reason?.hashCode() ?: 0) +
        31 * java.util.Objects.hash(charsBucket, screenshot, imagesCount, drew, updates, source, via) +
        (placementNamed?.hashCode() ?: 0) * 13 + java.util.Objects.hash(emoji, from) * 7 +
        java.util.Objects.hash(filters, target, sample, size) * 11 + (answer?.hashCode() ?: 0) * 5 + (on?.hashCode() ?: 0) * 3 +
        (axis?.hashCode() ?: 0) * 19

    override fun toString(): String =
        "PintivEventProperties(count=$count, scope=$scope, sent=$sent, tool=$tool, entry=$entry, haptics=$haptics, side=$side, tip=$tip, " +
            "waitSeconds=$waitSeconds, reason=$reason, charsBucket=$charsBucket, screenshot=$screenshot, imagesCount=$imagesCount, " +
            "drew=$drew, updates=$updates, source=$source, via=$via, placementNamed=$placementNamed, emoji=$emoji, from=$from, " +
            "filters=$filters, target=$target, sample=$sample, size=$size, answer=$answer, on=$on, axis=$axis)"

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
