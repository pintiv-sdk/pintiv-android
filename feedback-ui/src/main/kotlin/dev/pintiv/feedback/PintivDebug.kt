@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback

import android.os.Looper
import dev.pintiv.feedback.core.PintivDebugApi
import dev.pintiv.feedback.ui.FeedbackFlow
import dev.pintiv.feedback.ui.FlowStats
import dev.pintiv.feedback.ui.OverlayMode
import dev.pintiv.feedback.ui.SendState
import dev.pintiv.feedback.ui.SignInView
import dev.pintiv.feedback.ui.Stage

/** Debug only: a pin's position, 0 to 1 across and down the masked screenshot, rounded to four decimals. */
@PintivDebugApi
public class PintivPin internal constructor(public val x: Double, public val y: Double) {
    override fun toString(): String = "PintivPin($x, $y)"
}

/**
 * Debug only: the overlay's state and measurements, for pintiv's samples and instrumented tests. Read it on the
 * main thread.
 */
@PintivDebugApi
public object PintivDebug {
    /** Whether the feedback overlay is open (capturing, or shown). */
    @JvmStatic
    public val isOpen: Boolean get() = onMain { FeedbackFlow.isOpen } ?: false

    /** "capturing", "screenshot" or "textOnly", or null when closed. */
    @JvmStatic
    public val mode: String? get() = onMain {
        val s = FeedbackFlow.session ?: return@onMain null
        when (s.mode) {
            null -> "capturing"
            OverlayMode.SCREENSHOT -> "screenshot"
            OverlayMode.TEXT_ONLY -> "textOnly"
        }
    }

    /** Whether the overlay is shown and has drawn its first frame (it takes touches from then on). */
    @JvmStatic
    public val isOverlayVisible: Boolean get() = onMain {
        val s = FeedbackFlow.session
        s != null && s.measured && s.dialog?.isShowing == true
    } ?: false

    /**
     * Whether the overlay is shown and its window has input focus: a key event (the back key) goes to it from then on.
     * Tests wait for it before sending one, since the window is drawn before it gets focus, and another window (a
     * system dialog) can hold focus over it.
     */
    @JvmStatic
    public val overlayHasWindowFocus: Boolean get() = onMain {
        val d = FeedbackFlow.session?.dialog
        d != null && d.isShowing && d.root.hasWindowFocus()
    } ?: false

    /** The pin, or null. */
    @JvmStatic
    public val pin: PintivPin? get() = onMain { FeedbackFlow.session?.pins?.normalized()?.let { PintivPin(it.x, it.y) } }

    /** The pin's tip on screen, in pixels ([x, y]), or null. */
    @JvmStatic
    public fun pinTipOnScreen(): IntArray? = onMain { FeedbackFlow.session?.dialog?.root?.pinTipOnScreen() }

    /** Whether the floating button's window is attached. */
    @JvmStatic
    public val isFloatingButtonShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.FloatingButton.isShowing } ?: false

    /**
     * The floating button's fill color now (opaque ARGB; mid-crossfade, the color it is fading to), or null when it isn't
     * showing.
     */
    @JvmStatic
    public val floatingButtonColor: Int? get() = onMain { dev.pintiv.feedback.ui.FloatingButton.fillColorForDebug }

    /** A fresh config changed what shows and the open flow hasn't taken it yet (someone is writing, for example). */
    @JvmStatic
    public val isFreshConfigWaiting: Boolean get() = onMain { FeedbackFlow.freshConfigPending } ?: false

    /** The app scrolls under pin mode now (a drag, a fling or pintiv's own scroll), until the screen has frozen again. */
    @JvmStatic
    public val isPinModeScrolling: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isScrolling } ?: false

    /** A tap on the floating button (as the person's). False when it isn't showing. */
    @JvmStatic
    public fun tapFloatingButton(): Boolean = onMain { dev.pintiv.feedback.ui.FloatingButton.performClickForDebug() } ?: false

    /** Whether feedback mode opened with pinHere's flow (pin mode spreading from the button, or the middle). */
    @JvmStatic
    public val isPinHereFlow: Boolean get() = onMain { FeedbackFlow.session?.spread } ?: false

    /** Milliseconds from the last [Pintiv.open] to the overlay's first frame; -1 before any. */
    @JvmStatic
    public val lastOpenToVisibleMillis: Long get() = FlowStats.lastOpenToVisibleMillis

    /**
     * The flow's screen: "placing", "pinned", "composer", "review", "signIn", "signInCode" or "success"; null when
     * closed or capturing.
     */
    @JvmStatic
    public val stage: String? get() = onMain {
        val s = FeedbackFlow.session ?: return@onMain null
        if (s.mode == null) return@onMain null
        when (s.stage) {
            Stage.PLACING -> "placing"
            Stage.PINNED -> "pinned"
            Stage.COMPOSING -> "composer"
            Stage.REVIEW -> "review"
            Stage.SIGN_IN -> if (s.signInStep == SignInView.Step.CODE) "signInCode" else "signIn"
            Stage.SUCCESS -> "success"
        }
    }

    /** The send's state: "idle", "sending", "stillSending", "sent" or "failed"; null when closed. */
    @JvmStatic
    public val sendState: String? get() = onMain {
        val own = FeedbackFlow.session?.send?.state ?: return@onMain null
        // While a pin-mode comment uploads behind the next one, its send is the one shown.
        val state = if (own == SendState.IDLE) FeedbackFlow.uploadingState ?: own else own
        when (state) {
            SendState.IDLE -> "idle"
            SendState.SENDING -> "sending"
            SendState.STILL_SENDING -> "stillSending"
            SendState.SENT -> "sent"
            SendState.FAILED -> "failed"
            SendState.SAVED -> "saved"
        }
    }

    // --- Offline ---

    /** Whether the note above Send ("You're offline…") shows now. */
    @JvmStatic
    public val isOfflineNoteShowing: Boolean get() = onMain {
        FeedbackFlow.session?.dialog?.root?.dock?.offlineNote?.let { it.isShown && it.visibility == android.view.View.VISIBLE }
    } ?: false

    /** The offline note's text while it shows, else null. */
    @JvmStatic
    public val offlineNoteText: String? get() = onMain {
        FeedbackFlow.session?.dialog?.root?.dock?.offlineNote?.takeIf { it.isShown }?.text?.text?.toString()
    }

    /** The pill showing now ("saved", "sent" or "kept": a comment refused after feedback closed), or null. */
    @JvmStatic
    public val outboxPill: String? get() = onMain {
        when (dev.pintiv.feedback.ui.PillPresenter.showing) {
            null -> null
            is dev.pintiv.feedback.ui.OfflineOutbox.Pill.Sent -> "sent"
            dev.pintiv.feedback.ui.OfflineOutbox.Pill.Kept -> "kept"
            else -> "saved"
        }
    }

    /**
     * The pill's text while it shows ("Saved on your device. We'll send it when you're back online.", "2 pieces of
     * saved feedback sent"), or null.
     */
    @JvmStatic
    public val outboxPillText: String? get() = onMain { dev.pintiv.feedback.ui.PillPresenter.showingText }

    /** Whether a flush of the saved reports is running now. */
    @JvmStatic
    public val isOutboxFlushing: Boolean get() = onMain { dev.pintiv.feedback.ui.OfflineOutbox.isFlushing } ?: false

    /**
     * How many times the saved reports were looked for (the outbox's folder listed) in this process: 0 until the app has
     * been in the foreground 3 s or feedback opens.
     */
    @JvmStatic
    public val outboxFolderLooks: Int get() = dev.pintiv.feedback.ui.OfflineOutbox.folderLooks

    /**
     * Whether `reset()`'s flag (`resetClean`) has been read in this process: read on the tour's launch read of the same
     * file, never on a thread of its own. False until then (a reset before it runs in full).
     */
    @JvmStatic
    public val isResetFlagRead: Boolean get() = dev.pintiv.feedback.net.PintivNetwork.isResetFlagRead

    /** Whether the wait before the saved reports are looked for (the app in the foreground 3 s) is running. */
    @JvmStatic
    public val isOutboxLaunchWaiting: Boolean get() = onMain { Pintiv.outboxGate.isWaiting } ?: false

    /** My feedback's "Waiting to send" cards shown now (0 when it's closed or none wait). */
    @JvmStatic
    public val myFeedbackSavedCards: Int get() = onMain { dev.pintiv.feedback.ui.EntryFlow.myFeedbackSavedCards } ?: 0

    /** My feedback's "Waiting to send · N" header while it shows, else null. */
    @JvmStatic
    public val myFeedbackSavedHeader: String? get() = onMain { dev.pintiv.feedback.ui.EntryFlow.myFeedbackSavedHeader }

    /** Whether "Discard this feedback?" asks now. */
    @JvmStatic
    public val isSavedDiscardAsking: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isMyFeedbackDiscardAsking } ?: false

    /** Who watches the network now ("composer", "outbox"), sorted. */
    @JvmStatic
    public val networkWatchers: List<String> get() = onMain { dev.pintiv.feedback.ui.Connectivity.watchers.sorted() } ?: emptyList()

    /** Whether a closed draft is kept (and would be offered by the next open). */
    @JvmStatic
    public val hasKeptDraft: Boolean get() = onMain { FeedbackFlow.drafts.peek(FeedbackFlow.scope) != null } ?: false

    /** "Continue your comment?"'s second line while the card shows in the open flow, else null. */
    @JvmStatic
    public val draftOfferText: String? get() = onMain { FeedbackFlow.session?.let { dev.pintiv.feedback.ui.DraftOffers.detailText(it) } }

    /** Taps "Continue your comment?"'s Continue ([continueIt]) or Discard; false with no card. */
    @JvmStatic
    public fun tapDraftOffer(continueIt: Boolean): Boolean = onMain {
        FeedbackFlow.session?.let { dev.pintiv.feedback.ui.DraftOffers.tapForDebug(it, continueIt) }
    } ?: false

    /** The open draft's comment length, the person's mask count and whether it has a screenshot; null when closed. */
    @JvmStatic
    public val draftSummary: IntArray? get() = onMain {
        val d = FeedbackFlow.session?.draft ?: return@onMain null
        intArrayOf(d.comment.length, d.customerMasks.size, if (d.hasScreenshot) 1 else 0)
    }

    /** The draft's parts, as [text length, images attached, drawn marks, hidden areas], or null without a draft. */
    public val draftParts: IntArray? get() = onMain {
        val d = FeedbackFlow.session?.draft ?: return@onMain null
        intArrayOf(d.comment.length, d.images.size, d.drawing.marks.size, d.drawing.hides.size)
    }

    /**
     * The on-screen center ([x, y], pixels) of one of the overlay's controls when it's shown, else null: "cancel",
     * "noScreenshot", "comment", "thumbnail", "send", "tryAgain", "close", "chipIdea", "chipProblem", "updates",
     * "reviewImage", "reviewDone", "hideArea", "removeScreenshot", "signInField", "signInPrimary", "notNow", "google"; the
     * chooser's "chooserOption0" to "chooserOption3" and "chooserClose" ("chooserCancel" too); the pick-a-screen pin's "pickPin" and "pickClose";
     * My feedback's "myFeedbackSavedDiscard0" (newest first), "myFeedbackDiscardConfirm" and "myFeedbackDiscardCancel";
     * "Is this fixed for you?"'s "fixAskYes", "fixAskStill", "fixAskNotNow", "fixAskClose", "fixAskField", "fixAskAttach" and
     * "fixAskSend".
     */
    @JvmStatic
    public fun controlCenterOnScreen(name: String): IntArray? = onMain {
        dev.pintiv.feedback.ui.EntryFlow.controlCenterOnScreen(name) ?: dev.pintiv.feedback.ui.Triggers.controlCenterOnScreen(name)
            ?: FeedbackFlow.session?.dialog?.root?.controlCenterOnScreen(name)
            ?: dev.pintiv.feedback.ui.FixAsks.currentDialog?.controlCenterOnScreen(name)
    }

    // --- The dock, Undo, the Done bar, the screenshot confirm, images ---

    /** The open draft's text (tests only; never logged). Null when closed. */
    @JvmStatic
    public val draftComment: String? get() = onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) FeedbackFlow.session?.draft?.comment else null }

    /** Whether the dock shows now. */
    @JvmStatic
    public val isDockShowing: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.dock?.isShown } ?: false

    /** The comment sheet's bounds on screen (left, top, right, bottom; its background), or null when it doesn't show. */
    @JvmStatic
    public val commentSheetBoundsOnScreen: IntArray? get() = onMain {
        FeedbackFlow.session?.dialog?.root?.dock?.takeIf { it.isShown && it.width > 0 }?.let { v ->
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            intArrayOf(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
        }
    }

    /** Whether the strip's round × steps aside under the comment sheet now (landscape, the keyboard up). */
    @JvmStatic
    public val isCancelUnderCommentSheet: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isCancelUnderSheet } ?: false

    /** Whether the comment sheet's buttons are above the keyboard now (null: the sheet doesn't show). */
    @JvmStatic
    public val commentSheetButtonsAboveKeyboard: Boolean? get() = onMain { FeedbackFlow.session?.dialog?.root?.sheetButtonsAboveKeyboard() }

    /** The pill while the pin waits to drop again after the comment sheet's × or grabber, or null when it doesn't show. */
    @JvmStatic
    public val redropPillText: String? get() = onMain {
        FeedbackFlow.session?.dialog?.root?.redropPillView?.takeIf { it.isShown }?.text?.toString()
    }

    /** Whether the Updates popover ("Updates go to …") shows above the dock now. */
    @JvmStatic
    public val isUpdatesPopoverShowing: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.updatesPopover?.isShown } ?: false

    /** The Updates popover's two lines as shown (tests only; never logged), or null when it doesn't show. */
    @JvmStatic
    public val updatesPopoverText: String? get() = onMain {
        if (!dev.pintiv.feedback.ui.UiLog.isDebuggable) return@onMain null
        FeedbackFlow.session?.dialog?.root?.updatesPopover?.takeIf { it.isShown }?.let { "${it.title.text}\n${it.detail.text}" }
    }

    /** The comment sheet's Updates button: its name and whether it's on ("Updates:true"), or null when it doesn't show. */
    @JvmStatic
    public val updatesChipState: String? get() = onMain {
        FeedbackFlow.session?.dialog?.root?.dock?.updatesChip?.takeIf { it.isShown }?.let { "${it.contentDescription}:${it.isOn}" }
    }

    /** `meta.updates` the open draft would send now: true, false or null (absent). */
    @JvmStatic
    public val draftUpdates: Boolean? get() = onMain {
        FeedbackFlow.session?.draft?.let { dev.pintiv.feedback.ui.UpdatesRules.submissionUpdates(it.updatesChoice, it.wantsUpdates) }
    }

    /** The comments sent in this pin-mode session that weren't undone. */
    @JvmStatic
    public val sentCommentCount: Int get() = onMain { FeedbackFlow.session?.sent?.count { !it.undone } } ?: 0

    /** Whether the Sent toast shows now, and its text. */
    @JvmStatic
    public val toastText: String? get() = onMain {
        val r = FeedbackFlow.session?.dialog?.root ?: return@onMain null
        if (!r.isToastShown) null else r.toastMessage()
    }

    /** Whether "Send without the screenshot?" shows now. */
    @JvmStatic
    public val isScreenshotConfirmShowing: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isScreenshotConfirmShown } ?: false

    /**
     * The hold behind the Sent toast, in milliseconds (device tests whose subject isn't the hold); null: the real one
     * (5 s). Debuggable builds only.
     */
    @JvmStatic
    public fun setHoldMillis(millis: Long?) {
        onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) FeedbackFlow.holdForTests = millis?.coerceIn(0L, 60_000L) }
    }

    /** Ends the open flow as Done does (a held comment uploads; nothing typed is kept). Debuggable builds only. */
    @JvmStatic
    public fun closeFlow() {
        onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) FeedbackFlow.session?.let { FeedbackFlow.close(it, immediate = true) } }
    }

    /**
     * Adds images from their encoded bytes (JPEG or PNG) to the open draft through the picker's own path (read, shrunk
     * and re-encoded on the SDK's background thread); [done] gets how many were added, on the main thread. Debuggable
     * builds only (the memory test's images).
     */
    @JvmStatic
    public fun addEncodedTestImages(images: List<ByteArray>, done: (Int) -> Unit) {
        val ok = FeedbackFlow.offMainPosted(Runnable {
            val picked = images.mapNotNull { dev.pintiv.feedback.ui.ImagePicker.shrinkBytes(it) }
            FeedbackFlow.onMain(Runnable {
                val d = if (dev.pintiv.feedback.ui.UiLog.isDebuggable) FeedbackFlow.session?.draft else null
                val added = d?.addImages(picked) ?: 0
                picked.drop(added).forEach { it.thumbnail?.recycle() }
                FeedbackFlow.session?.dialog?.root?.applyStage(animate = false)
                dev.pintiv.feedback.core.PintivFailSafe.host { done(added) }
            })
        })
        if (!ok) done(0)
    }

    /** The open thread's reactions shown (chips), as "key:count:mine"; empty when none or no thread. */
    @JvmStatic
    public val pinThreadReactions: List<String> get() = onMain { FeedbackFlow.session?.dialog?.root?.pinsLayer?.threadReactions } ?: emptyList()

    /** A reaction chip's TalkBack label in the open thread (it says its count), or null. */
    @JvmStatic
    public fun pinThreadChipDescription(key: String): String? = onMain { FeedbackFlow.session?.dialog?.root?.pinsLayer?.threadChipDescription(key) }

    /** The open thread's reactions on its nth reply (from 0), as "key:count:mine" (the five's keys, any other emoji itself). */
    @JvmStatic
    public fun pinThreadReplyReactions(index: Int): List<String> =
        onMain { FeedbackFlow.session?.dialog?.root?.pinsLayer?.threadReplyReactions(index) } ?: emptyList()

    /** Whether the full emoji picker is open (pin mode's or App Review's). */
    @JvmStatic
    public val isEmojiPickerOpen: Boolean get() = onMain { emojiPicker() != null } ?: false

    /** Types [text] into the open emoji picker's search; false when none is open. */
    @JvmStatic
    public fun typeEmojiSearch(text: String): Boolean = onMain { emojiPicker()?.let { it.typeSearch(text); true } } ?: false

    /**
     * The open emoji picker's rows as text ("# Frequently used", then its emoji joined by spaces, "! No emoji found"), or
     * empty when none is open.
     */
    @JvmStatic
    public val emojiPickerRows: List<String> get() = onMain { emojiPicker()?.shownRows } ?: emptyList()

    /** The center on screen of the open emoji picker's cell showing [emoji] (in [from]'s section, or any), or null. */
    @JvmStatic
    @JvmOverloads
    public fun emojiCellCenterOnScreen(emoji: String, from: String? = null): IntArray? = onMain {
        val v = emojiPicker()?.cell(emoji, from) ?: return@onMain null
        if (!v.isShown || v.width == 0) return@onMain null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    private fun emojiPicker(): dev.pintiv.feedback.ui.EmojiPickerSheet? {
        val root = FeedbackFlow.session?.dialog?.root ?: return null
        return root.pinsLayer?.emojiPicker ?: root.reviewLayer?.emojiPicker
    }

    /** Comments held, queued or uploading now. */
    @JvmStatic
    public val pendingUploads: Int get() = onMain { FeedbackFlow.pendingUploads } ?: 0

    /** How many images the open draft has. */
    @JvmStatic
    public val draftImageCount: Int get() = onMain { FeedbackFlow.session?.draft?.images?.size } ?: 0

    /**
     * Adds [count] small test images to the open draft, as the Photo Picker would (the system picker itself can't be
     * driven from a test). Returns how many were added.
     */
    @JvmStatic
    // All of it runs on the main thread (onMain): lint reads the bitmap work as a worker thread's.
    @Suppress("ThreadConstraint")
    public fun addTestImages(count: Int): Int = onMain {
        // Debuggable builds only: a release build never gets images it didn't pick.
        if (!dev.pintiv.feedback.ui.UiLog.isDebuggable) return@onMain 0
        val s = FeedbackFlow.session ?: return@onMain 0
        val d = s.draft ?: return@onMain 0
        val list = (0 until count).map { i ->
            val bmp = android.graphics.Bitmap.createBitmap(64, 48, android.graphics.Bitmap.Config.RGB_565)
            bmp.eraseColor(if (i % 2 == 0) 0xFFFFB27A.toInt() else 0xFF8A8FF5.toInt())
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
            dev.pintiv.feedback.ui.PickedImage(out.toByteArray(), bmp)
        }
        val added = d.addImages(list)
        s.dialog?.root?.applyStage(animate = false)
        added
    } ?: 0

    /** Whether the drawing tools are open. */
    @JvmStatic
    public val isToolboxOpen: Boolean get() = onMain { FeedbackFlow.session?.toolboxOpen } ?: false

    /** The drawing's marks so far (hidden areas included). */
    @JvmStatic
    public val drawnMarks: Int get() = onMain { FeedbackFlow.session?.drawing?.marks?.size } ?: 0

    /** The similar items the comment sheet shows. */
    @JvmStatic
    public val similarShown: Int get() = onMain { FeedbackFlow.session?.similar?.items?.size } ?: 0

    /** Whether My feedback's sheet shows. */
    @JvmStatic
    public val isMyFeedbackShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isMyFeedbackShowing } ?: false

    /** Whether the screenshot feedback prompt's banner shows. */
    @JvmStatic
    public val isScreenshotPromptShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.Triggers.isBannerShowing } ?: false

    /** Shows the screenshot feedback prompt as after a system screenshot (Android 14+ delivers the real one). */
    @JvmStatic
    public fun simulateScreenshot() {
        onMain {
            val a = dev.pintiv.feedback.ui.EntryFlow.host?.resumedActivity() ?: return@onMain
            dev.pintiv.feedback.ui.Triggers.onScreenCaptured(a)
        }
    }

    /** Scrolls the comment sheet to its end (the PR's evidence: Send and the footer in view). */
    @JvmStatic
    public fun scrollSheetToEnd() {
        onMain { FeedbackFlow.session?.dialog?.root?.scrollSheetToEnd() }
    }

    /** The chooser's My feedback pill text ("1 reply"), or null when it's hidden or there's no chooser. */
    @JvmStatic
    public val myFeedbackPill: String? get() = onMain { dev.pintiv.feedback.ui.EntryFlow.myFeedbackPillText() }

    /** Whether the screenshot feedback prompt's callback is registered for the resumed activity (Android 14+). */
    @JvmStatic
    public val isScreenshotPromptRegistered: Boolean get() = onMain {
        dev.pintiv.feedback.ui.EntryFlow.host?.resumedActivity()?.let { dev.pintiv.feedback.ui.Triggers.isPromptRegistered(it) }
    } ?: false

    /** The "Go to the screen" pin's hint text while it shows, else null. */
    @JvmStatic
    public val pickHintText: String? get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.hintText() }

    /** Whether the accelerometer listener for shake is registered. */
    @JvmStatic
    public val isListeningForShake: Boolean get() = onMain { dev.pintiv.feedback.ui.Triggers.isListeningForShake } ?: false

    /** A shake, as the detector would report it. */
    @JvmStatic
    public fun simulateShake() {
        onMain { dev.pintiv.feedback.ui.Triggers.onShake() }
    }

    /**
     * Whether a closed feedback overlay is still on screen. Always false now: feedback mode keeps the status bar as the
     * app has it, so the overlay goes as soon as it closes (nothing to wait for).
     */
    @JvmStatic
    public val isOverlayExiting: Boolean get() = false

    /** Whether the pin's magnifier shows (while the pin is dragged). */
    @JvmStatic
    public val isMagnifierShowing: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isMagnifierShowing } ?: false

    /** The magnifier's center on screen ([x, y], pixels) while it shows, else null. */
    @JvmStatic
    public fun magnifierCenterOnScreen(): IntArray? = onMain { FeedbackFlow.session?.dialog?.root?.magnifierCenterOnScreen() }

    /** Whether feedback mode's top controls are faded out (a finger is down on the screenshot). */
    @JvmStatic
    public val controlsFaded: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.controlsFaded } ?: false

    /** Whether the feedback chooser's sheet is showing. */
    @JvmStatic
    public val isChooserShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isChooserShowing } ?: false

    /** Whether the pick-a-screen pin is waiting for a tap (its window may be detached between activities). */
    @JvmStatic
    public val isPickScreenActive: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isPickActive } ?: false

    /** Whether the pick-a-screen pin's window is attached to the resumed activity. */
    @JvmStatic
    public val isPickScreenShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.isShowing } ?: false

    /**
     * Goes back to the SDK's own network (`feedback-net`) after a debug fake. Main thread. The fake itself,
     * `PintivFakeNetwork` and `useFakeNetwork`, is in the library's debug build only: never in what apps get.
     */
    @JvmStatic
    public fun useRealNetwork() {
        onMain {
            FeedbackFlow.sender = dev.pintiv.feedback.ui.NetworkSender
            FeedbackFlow.signInClient = dev.pintiv.feedback.ui.NetworkSignIn
            dev.pintiv.feedback.ui.Connectivity.override = null
            dev.pintiv.feedback.ui.EntryFlow.entryOverride = null
            dev.pintiv.feedback.ui.EntryFlow.buttonsOverride = null
            dev.pintiv.feedback.ui.EntryFlow.displayOverride = null
            dev.pintiv.feedback.ui.PinsEnvironment.override = null
            dev.pintiv.feedback.ui.SandboxSamplesEnvironment.override = null
            dev.pintiv.feedback.ui.FeaturesEnvironment.override = null
            dev.pintiv.feedback.ui.ScreenshotHidingEnvironment.override = null
            dev.pintiv.feedback.ui.BrandingEnvironment.override = null
            dev.pintiv.feedback.ui.FeaturesEnvironment.clientOverride = null
            dev.pintiv.feedback.ui.FeaturesEnvironment.upvoteClient = null
            dev.pintiv.feedback.ui.TourOverrides.readConfig = null
            dev.pintiv.feedback.ui.TourOverrides.fetchConfig = null
            dev.pintiv.feedback.ui.FixAsks.client = dev.pintiv.feedback.ui.NetworkFixAskClient
        }
    }

    // --- "Is this fixed for you?" ---

    /** Whether "Is this fixed for you?" shows now. */
    @JvmStatic
    public val isFixAskShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.FixAsks.currentDialog?.isShowing == true } ?: false

    /** Whether it shows the reply (Still happening). */
    @JvmStatic
    public val isFixAskReplying: Boolean get() = onMain { dev.pintiv.feedback.ui.FixAsks.currentDialog?.isReplying == true } ?: false

    /** Whether the card shows the report's thumbnail (its slot: loading or loaded). */
    @JvmStatic
    public val isFixAskThumbnailShown: Boolean get() = onMain { dev.pintiv.feedback.ui.FixAsks.currentDialog?.isThumbnailShown == true } ?: false

    /** Whether the card's thumbnail has its picture (loaded and drawn). */
    @JvmStatic
    public val isFixAskThumbnailLoaded: Boolean get() = onMain { dev.pintiv.feedback.ui.FixAsks.currentDialog?.isThumbnailLoaded == true } ?: false

    /** The card's report line ("You sent this Dec 14 · 3.2.1 · Checkout"), or null when it shows none. */
    @JvmStatic
    public val fixAskReportLine: String? get() = onMain { dev.pintiv.feedback.ui.FixAsks.currentDialog?.reportLineText }

    /** Whether an ask is held, waiting for its moment. */
    @JvmStatic
    public val isFixAskHeld: Boolean get() = onMain { dev.pintiv.feedback.ui.FixAsks.held != null } ?: false

    /**
     * Debuggable apps only (the samples' device tests): a session starts now, as the app coming to the foreground
     * starts one (an ask waits its first 5 seconds from here). Main thread or any.
     */
    @JvmStatic
    public fun startFixAskSession() {
        onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) dev.pintiv.feedback.ui.FixAsks.sessionStarted() }
    }

    /** Whether the thanks after "Yes, it's fixed" shows now. */
    @JvmStatic
    public val isFixAskThanksShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.FixAsks.isToastShowing } ?: false

    // --- The intro tour ---

    /**
     * Debuggable apps only (the samples' device tests and screenshots): replaces the tour's saved state. [visits]: the
     * visits counted so far (the next counted one is `visits + 1`); [seenAll]: every tip seen (the older suites start so,
     * they predate the tour); [text] and [shake]: a config kept from an earlier open for this project, with
     * `whereToFindText` and shake on (null: none kept). The unanchored where-to-find tip's fetch may run again in
     * this process. Main thread.
     */
    @JvmStatic
    @JvmOverloads
    public fun setTourState(visits: Int, seenAll: Boolean = false, text: String? = null, shake: Boolean = false) {
        onMain {
            if (!dev.pintiv.feedback.ui.UiLog.isDebuggable) return@onMain
            val t = dev.pintiv.feedback.ui.Tour
            val scope = t.environment?.currentScope()
            val kept = text?.let {
                dev.pintiv.feedback.ui.KeptTourConfig(scope, settings = dev.pintiv.feedback.ui.TourSettings(whereToFindText = it), fetchedAtMillis = System.currentTimeMillis())
            }
            t.replaceStateForDebug(
                dev.pintiv.feedback.ui.TourState(
                    visits = visits.coerceIn(0, dev.pintiv.feedback.ui.TourRules.MAX_VISITS),
                    seen = if (seenAll) dev.pintiv.feedback.ui.TourTip.entries.toSet() else emptySet(),
                    config = kept,
                    shakeOn = shake && kept != null,
                ),
                allowFetchAgain = true,
            )
        }
    }

    /**
     * Debuggable apps only: whether `Pintiv.reset()` starts the tour over with every tip seen (the suites from before the
     * tour expect pin mode's own hint). Off by default.
     */
    @JvmStatic
    public fun setTourSeenOnReset(seen: Boolean) {
        onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) dev.pintiv.feedback.ui.Tour.debugSeenOnReset = seen }
    }

    /** Debuggable apps only: a new visit, as a return to the foreground after 30 minutes would count it. Main thread. */
    @JvmStatic
    public fun simulateTourVisit() {
        onMain { if (dev.pintiv.feedback.ui.UiLog.isDebuggable) dev.pintiv.feedback.ui.Tour.simulateNewVisitForDebug() }
    }

    /** The visits the tour counted on this install (-1 before its state is read). */
    @JvmStatic
    public val tourVisits: Int get() = onMain { dev.pintiv.feedback.ui.Tour.state?.visits } ?: -1

    /** The tips the tour has shown on this install (their `tip` names), sorted. */
    @JvmStatic
    public val tourSeen: List<String> get() = onMain { dev.pintiv.feedback.ui.Tour.state?.seen?.map { it.wire }?.sorted() } ?: emptyList()

    /** Whether the unanchored where-to-find tip's config fetch started in this process. */
    @JvmStatic
    public val tourConfigFetchStarted: Boolean get() = onMain { dev.pintiv.feedback.ui.Tour.configFetchStarted } ?: false

    private val tourPresenter: dev.pintiv.feedback.ui.TourWindowPresenter?
        get() = dev.pintiv.feedback.ui.Tour.presenterProvider() as? dev.pintiv.feedback.ui.TourWindowPresenter

    private fun tourBubble(): dev.pintiv.feedback.ui.TourBubbleView? {
        val root = FeedbackFlow.session?.dialog?.root
        return root?.tapTip?.takeIf { it.isShown } ?: root?.adjustTip?.takeIf { it.isShown }
            ?: dev.pintiv.feedback.ui.PickScreenPin.tourTip?.takeIf { it.isShown }
            ?: tourPresenter?.bubbleView?.takeIf { dev.pintiv.feedback.ui.Tour.showingTip != null && it.isAttachedToWindow }
    }

    /** The tour tip on show (`where_to_find`, `where_to_find_text`, `tap`, `adjust` or `after_send`), or null. */
    @JvmStatic
    public val tourTipShowing: String? get() = onMain { tourBubble()?.tip?.wire }

    /** The tip's words on show (both lines, joined by a space), or null. */
    @JvmStatic
    public val tourTipText: String? get() = onMain { tourBubble()?.fullText }

    /** The tip's dots (0 for the where-to-find tips, 3 for the pin-mode tips). */
    @JvmStatic
    public val tourTipDots: Int get() = onMain { tourBubble()?.dots?.size } ?: 0

    /** What TalkBack reads for the tip's text (its words and "Tip N of 3"), or null. */
    @JvmStatic
    public val tourTipDescription: String? get() = onMain {
        val b = tourBubble() ?: return@onMain null
        (b.getChildAt(0)?.contentDescription)?.toString()
    }

    /** The tip's bubble on screen (`[left, top, right, bottom]`, its pointer included), or null. */
    @JvmStatic
    public fun tourTipBounds(): IntArray? = onMain {
        val b = tourBubble() ?: return@onMain null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        intArrayOf(loc[0], loc[1], loc[0] + b.width, loc[1] + b.height)
    }

    /** The tip's button ("Got it" or "Skip tips") on screen, its center, or null. */
    @JvmStatic
    public fun tourTipButtonCenter(): IntArray? = onMain {
        val v = tourBubble()?.button ?: return@onMain null
        if (!v.isShown || v.width == 0) return@onMain null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /** Taps the tip's button (as a click). True when there was one. Main thread. */
    @JvmStatic
    public fun tapTourTipButton(): Boolean = onMain { tourBubble()?.button?.performClick() } ?: false

    /** The tour's anchor on screen (`[left, top, right, bottom]`) while it's at least half visible, else null. */
    @JvmStatic
    public fun tourAnchorBounds(): IntArray? = onMain {
        val s = dev.pintiv.feedback.ui.Tour.currentAnchor?.spotlightIfVisible() ?: return@onMain null
        intArrayOf(Math.round(s.left), Math.round(s.top), Math.round(s.right), Math.round(s.bottom))
    }

    /** Whether the anchored where-to-find tip's scrim (the app dimmed around the anchor) shows. */
    @JvmStatic
    public val isTourScrimShowing: Boolean get() = onMain { tourPresenter?.isScrimShowing } ?: false

    // --- Anchors and the pintiv pin ---

    /** The pins counted in the edge markers now: [above, below]. */
    @JvmStatic
    public fun pinsOffScreen(): IntArray = onMain { pins?.let { intArrayOf(it.lastAbove, it.lastBelow) } } ?: intArrayOf(0, 0)

    /** How long the last anchor capture took on the main thread, in microseconds (the 5 ms budget). */
    @JvmStatic
    public val lastAnchorCaptureMicros: Long get() = dev.pintiv.feedback.core.AnchorCapture.lastCaptureMicros

    /** How long the last view-tree snapshot (taken with the capture) took on the main thread, in microseconds. */
    @JvmStatic
    public val lastAnchorSnapshotMicros: Long get() = dev.pintiv.feedback.core.AnchorCapture.lastSnapshotMicros

    /** The draft's anchor (`meta.anchor`) as JSON, or null. */
    @JvmStatic
    public val draftAnchorJson: String? get() = onMain { FeedbackFlow.session?.draft?.anchorJson }

    /** Whether the comment sheet is lowered to its bar. */
    @JvmStatic
    public val isComposerLowered: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isLowered } ?: false

    /** Whether "Discard your comment?" shows on screen now (× no longer asks anything; see [isDiscardCommentAsking]). */
    @JvmStatic
    public val isDiscardAsking: Boolean get() = onMain { FeedbackFlow.session?.dialog?.root?.isDiscardAsking } ?: false

    /**
     * "Discard your comment?" while it shows (after the comment sheet is swiped down, or back, with something in it):
     * its title, its quote (or "" with none), the quote's lines as laid out, and whether Keep it has TalkBack's focus.
     * Null when it doesn't show.
     */
    @JvmStatic
    public val discardCommentPrompt: List<String>? get() = onMain {
        val root = FeedbackFlow.session?.dialog?.root ?: return@onMain null
        val p = root.discardCommentPrompt ?: return@onMain null
        listOf(
            p.title.text.toString(), if (p.quote.visibility == android.view.View.VISIBLE) p.quote.text.toString() else "",
            p.quote.lineCount.toString(), p.keep.isAccessibilityFocused.toString(),
        )
    }

    /** Whether the comment sheet's own "Discard your comment?" (swiped down or back) asks now. */
    @JvmStatic
    public val isDiscardCommentAsking: Boolean get() = onMain { FeedbackFlow.session?.discardPrompt } ?: false

    /** Answers the swiped-down sheet's "Discard your comment?": Keep it, or Discard. False when it isn't asking. */
    @JvmStatic
    public fun answerDiscardComment(keep: Boolean): Boolean = onMain {
        val s = FeedbackFlow.session ?: return@onMain false
        FeedbackFlow.answerDiscardCommentForDebug(s, keep)
    } ?: false

    /** The comment sheet swiped down by its grabber, as a drag far enough does. False when the sheet couldn't close. */
    @JvmStatic
    public fun swipeCommentSheetDown(): Boolean = onMain {
        val s = FeedbackFlow.session ?: return@onMain false
        FeedbackFlow.swipeDownForDebug(s)
    } ?: false

    /** The pintiv pin's side ("left" or "right") while "Go to the screen" shows, else null. */
    @JvmStatic
    public val pickPinSide: String? get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.currentSpot?.side?.wire }

    /** Whether the pintiv pin is flying in now. */
    @JvmStatic
    public val isPickPinFlying: Boolean get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.isFlying } ?: false

    /** Whether the pintiv pin's × shows now. */
    @JvmStatic
    public val isPickCloseShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.PickScreenPin.isCloseShowing } ?: false

    /** Moves the pintiv pin to "left" or "right", as TalkBack's actions do. */
    @JvmStatic
    public fun movePickPin(side: String): Boolean = onMain {
        dev.pintiv.feedback.ui.PickScreenPin.moveTo(if (side == "left") dev.pintiv.feedback.ui.PickPinSide.LEFT else dev.pintiv.feedback.ui.PickPinSide.RIGHT)
    } ?: false

    /** Lowers the comment sheet, as TalkBack's "Lower" does. */
    @JvmStatic
    public fun lowerComposer(): Boolean = onMain {
        val s = FeedbackFlow.session ?: return@onMain false
        FeedbackFlow.lowerForDebug(s)
        true
    } ?: false

    // --- App Review's review pins ---

    private val review: dev.pintiv.feedback.ui.ReviewPinsLayer? get() = FeedbackFlow.session?.dialog?.root?.reviewLayer

    /** The team's review pins shown in pin mode now (0 with App Review off or none). */
    @JvmStatic
    public val reviewPinsShown: Int get() = onMain { review?.pinCount } ?: 0

    /** Whether a review pin's thread is open. */
    @JvmStatic
    public val isReviewThreadOpen: Boolean get() = onMain { review?.isThreadOpen } ?: false

    /** The open review thread's messages (its comment and each reply), or -1 with none open. */
    @JvmStatic
    public val reviewThreadMessageCount: Int get() = onMain { review?.threadMessageCount } ?: -1

    /** Whether the open review thread says its reply couldn't be sent. */
    @JvmStatic
    public val isReviewReplyFailed: Boolean get() = onMain { review?.isReplyFailed } ?: false

    /** The open review thread's reactions on "pin" or a reply (its index from 0), as "emoji:count:mine". */
    @JvmStatic
    public fun reviewThreadReactions(which: String): List<String> = onMain { review?.threadReactions(which) } ?: emptyList()

    /** Types [text] into the open review thread's Reply field. */
    @JvmStatic
    public fun typeReviewReply(text: String): Boolean = onMain { review?.typeReply(text) } ?: false

    /** Whether the tip "Your team asked you to open …" shows, and its title. */
    @JvmStatic
    public val isReviewAskShowing: Boolean get() = onMain { review?.isAskShowing } ?: false

    @JvmStatic
    public val reviewAskTitle: String? get() = onMain { review?.askTitle }

    /** Forgets every build's "Got it" (the next pin mode shows the tip again). */
    @JvmStatic
    public fun clearReviewAsk() {
        dev.pintiv.feedback.net.ReviewAskStore.clear()
    }

    // --- Pins ---

    private val pins: dev.pintiv.feedback.ui.PinsLayer? get() = FeedbackFlow.session?.dialog?.root?.pinsLayer

    /** The pins shown in pin mode now (0 with pins off or none). */
    @JvmStatic
    public val pinsShown: Int get() = onMain { pins?.pinCount } ?: 0

    /** Whether pin mode has pins on now (the filter button is in the strip). */
    @JvmStatic
    public val pinsOn: Boolean get() = onMain { pins != null } ?: false

    @JvmStatic
    public val isPinThreadOpen: Boolean get() = onMain { pins?.isThreadOpen } ?: false

    /**
     * The open thread's authors as shown: the comment's, then each reply's, as "name", or "name (initial)" for someone the
     * app identified shown with their initial (tests only; never logged). Empty when no thread is open.
     */
    @JvmStatic
    public val pinThreadAuthors: List<String> get() = onMain {
        if (dev.pintiv.feedback.ui.UiLog.isDebuggable) pins?.threadAuthors() else null
    } ?: emptyList()

    // --- Sample feedback (a sandbox key only) ---
    // Controls (controlCenterOnScreen): "samples.pin1" to "samples.pin3", "samples.label", "samples.card",
    // "samples.close", "samples.fire", "samples.upvote", "samples.callout".

    private val samples: dev.pintiv.feedback.ui.SandboxSamplesLayer? get() = FeedbackFlow.session?.dialog?.root?.samplesLayer

    /** Whether Sample feedback shows in pin mode now (its pins and label on the screen). */
    @JvmStatic
    public val samplesShown: Boolean get() = onMain { samples?.let { !it.isHidden } } ?: false

    /** The open sample card: 1 to 3 for a sample, 0 for the person's own feedback, -1 with none. */
    @JvmStatic
    public val sampleCardOpen: Int get() = onMain { samples?.openCard } ?: -1

    /** The open sample card's texts, in order (and the callout's, once it shows). */
    @JvmStatic
    public val sampleCardTexts: List<String> get() = onMain { samples?.cardTexts() } ?: emptyList()

    /** Sample feedback's layout numbers (dp; see the layer's `metrics`), for the device tests. Empty with none. */
    @JvmStatic
    public val sampleMetrics: Map<String, Float> get() = onMain { samples?.metrics() } ?: emptyMap()

    /** Debug only: forgets that a test report went in this launch (Sample feedback may show again). */
    @JvmStatic
    public fun forgetSampleReportSent() {
        dev.pintiv.feedback.ui.SandboxSamples.reportSentWithKey = null
    }

    // --- Archive and Delete on your own feedback ---
    // Controls (controlCenterOnScreen): "pins.threadMore" (the thread's ⋮), "pins.threadReplyMore.<n>" (your nth reply's
    // ⋮), "pins.menuEdit", "pins.menuArchive", "pins.menuDelete", "pins.deleteCancel", "pins.deleteConfirm",
    // "pins.snackbarUndo"; the comment's editor: "pins.editField", "pins.editCancel", "pins.editSave"; My feedback's
    // "myFeedbackArchived" (the "Archived (n) ›" row), "myFeedbackArchivedBack" and "myFeedbackRestore<n>".

    /** Whether the open thread's comment is being edited (its editor shows). */
    @JvmStatic
    public val isPinThreadEditing: Boolean get() = onMain { pins?.threadIsEditing } ?: false

    /** The text in the open thread's comment editor, or null without one. */
    @JvmStatic
    public val pinThreadEditText: String? get() = onMain { pins?.threadEditText }

    /** The line under the open thread's comment editor, else null. */
    @JvmStatic
    public val pinThreadEditFailure: String? get() = onMain { pins?.threadEditFailureText }

    /** Types [text] into the open thread's comment editor (replacing what's there); false when it isn't open. */
    @JvmStatic
    public fun typePinEdit(text: String): Boolean = onMain { pins?.typeEdit(text) } ?: false

    /** Whether the thread's ⋮ shows (your own feedback only). */
    @JvmStatic
    public val pinThreadHasMore: Boolean get() = onMain { pins?.threadHasMore } ?: false

    /** Whether the ⋮ menu is open. */
    @JvmStatic
    public val isPinMenuOpen: Boolean get() = onMain { pins?.isMenuOpen } ?: false

    /** Whether Delete's question shows. */
    @JvmStatic
    public val isDeleteAsking: Boolean get() = onMain { pins?.isDeleteAsking } ?: false

    /** The "Archived" snackbar's words while it shows, else null. */
    @JvmStatic
    public val archivedSnackbarText: String? get() = onMain { pins?.snackbarText }

    /** The failure line under the open thread's comment, else null. */
    @JvmStatic
    public val pinThreadFailure: String? get() = onMain { pins?.threadFailureText }

    /** The failure line under your [index]th reply (from 0, oldest first) in the open thread, else null. */
    @JvmStatic
    public fun pinThreadReplyFailure(index: Int): String? = onMain { pins?.threadReplyFailure(index) }

    /** Whether your [index]th reply (from 0, oldest first) in the open thread still shows its ⋮. */
    @JvmStatic
    public fun pinThreadReplyHasMore(index: Int): Boolean = onMain { pins?.threadReplyHasMore(index) } ?: false

    /** The replies the open thread shows (-1 without one). */
    @JvmStatic
    public val pinThreadReplyCount: Int get() = onMain { pins?.threadReplyCount } ?: -1

    /** The open thread's status line ("Couldn't load this thread."), or null when none shows: never "Loading…". */
    @JvmStatic
    public val pinThreadStatus: String? get() = onMain { pins?.threadStatusText }

    /** The open thread's comment as shown, or null without one. */
    @JvmStatic
    public val pinThreadComment: String? get() = onMain { pins?.threadCommentText }

    /** Whether the open thread is a comment sent in this pin mode (opened from its pin, `sentPin.<n>`). */
    @JvmStatic
    public val isSentPinThreadOpen: Boolean get() = onMain { pins?.isSentThreadOpen } ?: false

    /** How many threads pin mode fetched ahead and keeps now (the first few on screen). */
    @JvmStatic
    public val prefetchedThreads: Int get() = onMain { pins?.prefetchedCount } ?: 0

    /** How many sent pins can be tapped now (`controlCenterOnScreen("sentPin.<n>")`). */
    @JvmStatic
    public val sentPinTargets: Int get() = onMain { FeedbackFlow.session?.dialog?.root?.sentPinTargets } ?: 0

    /** The IDs of the pins shown now, in number order. */
    @JvmStatic
    public val pinIds: List<String> get() = onMain { pins?.pinIds } ?: emptyList()

    /** My feedback: whether its Archived page shows, how many are archived (-1 closed), and the list's items. */
    @JvmStatic
    public val isMyFeedbackArchivedOpen: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isMyFeedbackArchivedOpen } ?: false

    @JvmStatic
    public val myFeedbackArchivedCount: Int get() = onMain { dev.pintiv.feedback.ui.EntryFlow.myFeedbackArchivedCount } ?: -1

    @JvmStatic
    public val myFeedbackItemCount: Int get() = onMain { dev.pintiv.feedback.ui.EntryFlow.myFeedbackItemCount } ?: -1

    /** How many archived items show "Couldn't restore. Try again." on the Archived page now. */
    @JvmStatic
    public val myFeedbackRestoreFailures: Int get() = onMain { dev.pintiv.feedback.ui.EntryFlow.myFeedbackRestoreFailures } ?: 0

    /** Whether the open thread shows the reply's failure state. */
    @JvmStatic
    public val isPinReplyFailed: Boolean get() = onMain { pins?.isReplyFailed } ?: false

    @JvmStatic
    public val isPinFiltersOpen: Boolean get() = onMain { pins?.isFiltersOpen } ?: false

    /**
     * The room Filters keeps under its content and the navigation bar's height (px), or null when Filters is closed:
     * never a keyboard's room, also when Filters opened over a comment being typed.
     */
    @JvmStatic
    public val pinFiltersBottomRoom: IntArray? get() = onMain {
        val root = FeedbackFlow.session?.dialog?.root ?: return@onMain null
        val room = pins?.filtersBottomRoom?.takeIf { it >= 0 } ?: return@onMain null
        intArrayOf(room, root.safeBottomForDebug)
    }

    /** The filter button's badge count. */
    @JvmStatic
    public val pinFiltersBadge: Int get() = onMain { pins?.filterButton?.badgeCount } ?: 0

    /** The stepper's text ("2 of 5"). */
    @JvmStatic
    public val pinStepperText: String? get() = onMain { pins?.stepper?.text }

    /** Types [text] into the open thread's "Add to this…" field. */
    @JvmStatic
    public fun typePinReply(text: String): Boolean = onMain { pins?.typeReply(text) } ?: false

    /** Whether "Go to the screen"'s hint shows now. */
    @JvmStatic
    public val isPickHintShowing: Boolean get() = onMain { dev.pintiv.feedback.ui.EntryFlow.isPickHintShowing } ?: false

    /**
     * The strip's controls and the cutout, in the overlay's pixels: `[left, top, right, bottom]` for "cancel", "filter"
     * and each "cutout<i>"; for the device test that fails when a strip control sits below the cutout.
     */
    @JvmStatic
    public fun stripRects(): Map<String, FloatArray> = onMain {
        val root = FeedbackFlow.session?.dialog?.root ?: return@onMain emptyMap<String, FloatArray>()
        val out = LinkedHashMap<String, FloatArray>()
        root.lastStrip?.let { p ->
            out["cancel"] = floatArrayOf(p.cancel.left, p.cancel.top, p.cancel.right, p.cancel.bottom)
            p.filter?.let { out["filter"] = floatArrayOf(it.left, it.top, it.right, it.bottom) }
        }
        root.cutoutBoxes.forEachIndexed { i, b -> out["cutout$i"] = floatArrayOf(b.left, b.top, b.right, b.bottom) }
        out
    } ?: emptyMap()

    /** The border's corner radii (top left, top right, bottom right, bottom left), in pixels. */
    @JvmStatic
    public val borderCornerRadii: FloatArray? get() = onMain { FeedbackFlow.session?.dialog?.root?.borderCornerRadii }

    /** The comment sheet's heading on screen (`[left, top, right, bottom]`), or null when it isn't shown. */
    @JvmStatic
    public fun sheetHeadingOnScreen(): IntArray? = onMain { FeedbackFlow.session?.dialog?.root?.sheetHeadingOnScreen() }

    /** Drops a kept draft. Main thread. */
    @JvmStatic
    public fun clearKeptDraft() {
        onMain { FeedbackFlow.drafts.clear() }
    }

    /** Whether the last screenshot's bitmap has been recycled. */
    @JvmStatic
    public val lastScreenshotRecycled: Boolean get() = FlowStats.lastScreenshotRecycled

    private inline fun <T> onMain(block: () -> T): T? =
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                block()
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
}
