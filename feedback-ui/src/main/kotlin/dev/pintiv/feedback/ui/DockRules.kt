package dev.pintiv.feedback.ui

/**
 * Commenting with no comment sheet. The rules of the dock (the field that rides on the keyboard), the held
 * upload behind the Sent toast and its Undo, the Done bar that keeps pin mode on, and the screenshot's confirm. Pure,
 * so they run in plain JVM unit tests.
 */
internal object DockRules {
    /**
     * How long a sent comment is held before it uploads, which is how long the Sent toast (and its Undo) shows: 5 s,
     * as on the web and iOS, and longer while an accessibility service (TalkBack) is on, so Undo can be reached.
     */
    const val HOLD_MILLIS: Long = 5_000
    const val HOLD_ACCESSIBLE_MILLIS: Long = 20_000

    /** How long the other toasts ("Saved…", "Comment back to edit") show. */
    const val NOTE_MILLIS: Long = 4_000

    /** How many comments one pin-mode session remembers as sent (their pins on the frozen screen); oldest go first. */
    const val MAX_SENT_MARKERS: Int = 20

    /** Sends waiting to upload, at most (their drafts are in memory): a new one past it releases the oldest first. */
    const val MAX_QUEUED: Int = 5

    /** The dock's field shows up to this many lines, then scrolls (Enter adds a line; Send sends). */
    const val FIELD_MAX_LINES: Int = 5

    /** Similar feedback ("Sounds like…") is asked for from this many words, and shows in a band on top of the sheet. */
    const val SIMILAR_MIN_WORDS: Int = SimilarWords.MIN

    fun holdMillis(accessibilityOn: Boolean): Long = if (accessibilityOn) HOLD_ACCESSIBLE_MILLIS else HOLD_MILLIS

    /** Whether the dock shows: once a pin is down (or with no screenshot), while the comment is written. */
    fun dockVisible(stage: Stage): Boolean = stage == Stage.PINNED || stage == Stage.COMPOSING

    /**
     * Whether the comment sheet's × and grabber lift the pin to drop again: in pin mode (a
     * screenshot), not with a comment that couldn't go (its × keeps it for the next open), nor while drawing.
     */
    fun canRedrop(screenshotMode: Boolean, failed: Boolean, drawingFromDock: Boolean): Boolean = screenshotMode && !failed && !drawingFromDock

    /**
     * Whether closing the comment sheet asks "Discard your comment?" first: swiped down (or back) with something in the
     * comment. × never asks (it keeps the comment).
     */
    fun swipeAsksFirst(via: RedropVia, hasContent: Boolean): Boolean = via == RedropVia.SWIPE_DOWN && hasContent

    /**
     * Whether back in the comment sheet is the sheet swiped down: in pin mode ([screenshotMode]) with the pin down, the
     * full sheet up ([stage] composing or pinned), and the pin able to lift (not after a failed send, not drawing).
     */
    fun backSwipesSheetDown(stage: Stage, screenshotMode: Boolean, hasPin: Boolean, failed: Boolean, drawingFromDock: Boolean): Boolean =
        (stage == Stage.COMPOSING || stage == Stage.PINNED) && hasPin && canRedrop(screenshotMode, failed, drawingFromDock)

    /**
     * The marks and hidden areas drawn for this comment: those in [now] beyond the ones it started with ([atStart], kept
     * from an earlier comment on the same screenshot). Any change counts as one.
     */
    fun ownDrawings(now: DrawingOutput, atStart: DrawingOutput): Int =
        if (now == atStart) 0 else maxOf(1, now.marks.size + now.hides.size - atStart.marks.size - atStart.hides.size)

    /** Whether a draft holds something to keep when its sheet closes: text, an image or a drawing. */
    fun hasContent(comment: String, images: Int, drawings: Int): Boolean = comment.isNotBlank() || images > 0 || drawings > 0

    /** The similar line: once there's a match, from [SIMILAR_MIN_WORDS] words. */
    fun similarLineVisible(comment: String, matches: Int): Boolean = matches > 0 && SimilarWords.count(comment) >= SIMILAR_MIN_WORDS

    /** A pin-mode Send holds the comment (Undo stays local); text-only sends at once and ends as before. */
    fun holdsOnSend(screenshotMode: Boolean): Boolean = screenshotMode

    /** Send is enabled with a comment that isn't only white space, while nothing is sending and no upvote waits. */
    fun sendEnabled(comment: String, busy: Boolean, upvoting: Boolean): Boolean = comment.isNotBlank() && !busy && !upvoting

    /** Undo works only while the comment is still held: nothing has been uploaded, so it stays on the device. */
    fun canUndo(sent: SentComment?): Boolean = sent?.state == HoldState.HOLDING

    /**
     * Back or × in pin mode after something was sent, with nothing written since: it ends like Done (the session sent
     * feedback; it isn't "cancelled").
     */
    fun backEndsLikeDone(stage: Stage, sentCount: Int, typed: Boolean): Boolean = stage == Stage.PLACING && sentCount > 0 && !typed

    /** Back in the dock with text typed (text only, or the pin waiting to drop again) does what × does: it keeps it. */
    fun backAsksFirst(stage: Stage, typed: Boolean): Boolean = typed && (stage == Stage.COMPOSING || stage == Stage.PINNED)

    /** Back in the dock: what collapsed the old sheet cancels instead (the keyboard's back already hid the keyboard). */
    fun onBack(action: FlowAction): FlowAction = if (action == FlowAction.COLLAPSE) FlowAction.CANCEL else action

    /** Remembers [sent], keeping the newest [MAX_SENT_MARKERS] pins (an older one still uploading keeps its draft). */
    fun remember(list: MutableList<SentComment>, sent: SentComment) {
        list.add(sent)
        while (list.size > MAX_SENT_MARKERS) list.removeAt(0)
    }

    /** `comment_sent`'s `charsBucket` (the length only, never the text): sdk-web's buckets. */
    fun charsBucket(chars: Int): String = when {
        chars < 20 -> "1-19"
        chars < 50 -> "20-49"
        chars < 100 -> "50-99"
        chars < 200 -> "100-199"
        else -> "200+"
    }

    /** `comment_sent`'s `screenshot`: kept, removed by the person, or none taken (text-only). */
    fun screenshotProp(hasScreenshot: Boolean, removedByPerson: Boolean): String = when {
        hasScreenshot -> "kept"
        removedByPerson -> "removed"
        else -> "none"
    }

    /** The screenshot confirm's answers, top to bottom; [ScreenshotChoice.KEEP] is the default. */
    val screenshotChoices: List<ScreenshotChoice> = listOf(ScreenshotChoice.REMOVE, ScreenshotChoice.HIDE_PART, ScreenshotChoice.KEEP)

    /** The answer back, a tap outside and dismissing the dialog give: the screenshot stays. */
    val screenshotDefault: ScreenshotChoice = ScreenshotChoice.KEEP

    /** `screenshot_remove_cancelled`'s `via` for an answer that keeps the screenshot; null for Remove anyway. */
    fun cancelledVia(choice: ScreenshotChoice): String? = when (choice) {
        ScreenshotChoice.KEEP -> "keep"
        ScreenshotChoice.HIDE_PART -> "hide_part"
        ScreenshotChoice.REMOVE -> null
    }

    /** "Hide part" is offered only when there's a screenshot to open in review. */
    fun hidePartOffered(hasScreenshot: Boolean, hasBitmap: Boolean): Boolean = hasScreenshot && hasBitmap
}

/** Where a held comment is. */
internal enum class HoldState {
    /** Waiting for its hold to end (Undo puts it back). */
    HOLDING,

    /** Released, waiting for the send before it to end. */
    QUEUED,
    SENDING,
    SENT,

    /** No connection: saved on the device, sends itself later. */
    SAVED,
    FAILED,

    /** Undone during its hold: never sent. */
    UNDONE,
}

/** The screenshot confirm's answers ("Send without the screenshot?"). */
internal enum class ScreenshotChoice { REMOVE, HIDE_PART, KEEP }

/**
 * A comment sent in this pin-mode session: its pin stays on the frozen screen, and while it's held Undo brings it
 * back. Its [draft] (text, images, drawing) stays in memory only until it has gone out; never logged.
 */
internal class SentComment(
    /** Where its pin shows on the frozen screen (it moves with its content when the app scrolls in pin mode). */
    var pin: NormalizedPoint?,
    /** The draft as sent, until it's uploaded (or saved), then dropped. */
    var draft: Draft?,
    /** When Send was tapped (wall clock): its thread's age before the server's copy is known. */
    val sentAtMillis: Long = System.currentTimeMillis(),
) {
    var state: HoldState = HoldState.HOLDING

    /** The frozen screen it was sent from ([Session.frame]): it goes back into the dock only on that screen. */
    var frame: Int = 0

    /** [DraftStore.personGeneration] when it was sent: a failed upload is kept for the next open only while unchanged. */
    var personGeneration: Int = 0

    /** Gone from the screen: undone during its hold, or deleted by the person (see [deleted]). */
    val undone: Boolean get() = state == HoldState.UNDONE || deleted

    /** Its idempotency key: the outbox knows a saved copy by it (Delete takes that copy out). */
    val key: String? = draft?.idempotencyKey

    /** Its own words for its thread before it lands: never logged, and dropped with the session. */
    val comment: String = draft?.comment.orEmpty()
    val type: FeedbackType? = draft?.type

    /** Its images (the draft's own bytes, not copied), for its thread until its upload ends; then dropped. */
    var images: List<ByteArray> = draft?.images?.map { it.jpeg }.orEmpty()

    /** The feedback's ID on the server once it landed (a 2xx with an ID); its real thread opens from then on. */
    var serverId: String? = null

    /** The person deleted it before it landed: it's hidden now, never sent again, and deleted once it lands. */
    var deleted: Boolean = false

    /** The person archived it before it landed: it's hidden now and archived once it lands (Undo takes that back). */
    var archivePending: Boolean = false

    /** The device was offline when Send was tapped: a saved upload says so; online, it's retried quietly. */
    var offlineAtSend: Boolean = false

    /** Archived (for you only) from its thread: its pin leaves your screen until Undo. */
    var archived: Boolean = false

    /** Whether its pin shows on the frozen screen: not undone, deleted or archived. */
    val shown: Boolean get() = !undone && !archived && !archivePending

    /** What waits for its server ID (a reply, a reaction, an archive): called with the ID, or null when it never lands. */
    val whenLanded: MutableList<(String?) -> Unit> = ArrayList()

    /** Ends the hold (the timer); null once released. */
    var release: Runnable? = null

    /** Its own send's state machine (Still sending…, its failure). */
    var controller: SendController? = null

    /** Whether its sender counts "submitted" and "submitFailed" itself. */
    var countsItself: Boolean = false

    /** Whether its sender deletes it itself when it lands after the person deleted it (the network does). */
    var deletesItself: Boolean = false

    /** The session it was sent from (its UI); weak, so a closed session is never kept alive by its uploads. */
    var owner: java.lang.ref.WeakReference<Session>? = null
}

/** How the comment sheet was closed with its pin lifted to drop again: `pinRedropped`'s `via`. */
internal enum class RedropVia(val wire: String) {
    /** The sheet's ×. */
    CLOSE_BUTTON("close_button"),

    /** Its grabber, dragged down or tapped. */
    SWIPE_DOWN("swipe_down"),
}
