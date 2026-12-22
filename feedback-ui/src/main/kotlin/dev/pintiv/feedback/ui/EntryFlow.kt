@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.net.EntryOption
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.SdkEntry
import java.lang.ref.WeakReference

/**
 * What `Pintiv.open()` does before feedback mode, as the project's config says (`entry`): nothing
 * (capture at once, as before), or the chooser, then the pick-a-screen pin, feedback mode, or a link in a Custom Tab.
 * The host app only calls `open()`. Main thread only; nothing here runs before `open()`.
 */
internal object EntryFlow {
    interface Host {
        val theme: PintivTheme
        fun emit(event: PintivEvent)

        /** An event with its properties (counts only). */
        fun emit(event: PintivEvent, properties: dev.pintiv.feedback.PintivEventProperties)
        fun resumedActivity(): Activity?

        /**
         * Feedback mode on [activity], as `open()` did before the chooser (its checks, exclusions and FLAG_SECURE).
         * [entry]: the call that led here (the `opened` event's `entry`).
         */
        fun capture(activity: Activity, entry: OpenEntry)

        /** Whether pintiv may show anything now (configured, enabled, not turned off remotely). */
        fun allowed(): Boolean

        /** The chooser or the pin came or went: the floating button hides or shows again. */
        fun onStateChanged()
    }

    var host: Host? = null

    /** The debug fake network's `entry`, when it sets one; null uses the config's. */
    @Volatile
    var entryOverride: (() -> SdkEntry?)? = null

    private val main = Handler(Looper.getMainLooper())
    private val pick = GoToScreenState()
    private var chooser: ChooserDialog? = null
    private var chooserActivity: WeakReference<Activity>? = null

    /** Feedback mode is open from a tap on the pin: its sends count toward the hint and `{sent}`. */
    private var captureFromPin = false

    /** The call that opened the chooser, or "Go to the screen" (`open` or `point_out`): the `opened` event's `entry`. */
    private var chooserEntry = OpenEntry.OPEN
    private var pickEntry = OpenEntry.OPEN

    /** The chooser is showing, or the pin is waiting for a tap: the floating button stays hidden. */
    val isBusy: Boolean get() = chooser != null || pick.isOpen || myFeedback != null

    val isMyFeedbackShowing: Boolean get() = myFeedback?.isShowing == true

    /** Offline: the window token of pintiv's sheet on top now (My feedback, else the chooser), for the pills; or null. */
    val topSheetToken: android.os.IBinder?
        get() = myFeedback?.takeIf { it.isShowing }?.window?.decorView?.windowToken
            ?: chooser?.takeIf { it.isShowing }?.window?.decorView?.windowToken

    /** Offline, for the debug API: My feedback's saved cards shown, and its "Waiting to send · N" header. */
    val myFeedbackSavedCards: Int get() = myFeedback?.savedCardsShown ?: 0
    val myFeedbackSavedHeader: String? get() = myFeedback?.savedHeaderText
    val isMyFeedbackDiscardAsking: Boolean get() = myFeedback?.isSavedDiscardAsking == true
    val isMyFeedbackArchivedOpen: Boolean get() = myFeedback?.isArchivedOpen == true
    val myFeedbackArchivedCount: Int get() = myFeedback?.archivedCount ?: -1
    val myFeedbackItemCount: Int get() = myFeedback?.itemCount ?: -1
    val myFeedbackRestoreFailures: Int get() = myFeedback?.restoreFailuresShown ?: 0

    fun myFeedbackPillText(): String? = chooser?.myFeedbackPillText()

    /** My feedback, while it shows. */
    private var myFeedback: MyFeedbackDialog? = null

    val isChooserShowing: Boolean get() = chooser?.isShowing == true

    val isPickActive: Boolean get() = pick.isOpen

    /** The debug fake network's `display`, when it sets one; null uses the config's. */
    @Volatile
    var displayOverride: (() -> dev.pintiv.feedback.net.SdkDisplay?)? = null

    /** How feedback mode looks now: the debug fake's, else the cached config's, else null (the SDK's defaults). */
    fun display(): dev.pintiv.feedback.net.SdkDisplay? = try {
        displayOverride?.invoke() ?: PintivNetwork.config?.display
    } catch (_: Throwable) {
        null
    }

    /** The debug fake network's `buttons`, when it sets one; null uses the config's. */
    @Volatile
    var buttonsOverride: (() -> dev.pintiv.feedback.net.SdkButtons?)? = null

    /** The Send feedback buttons to follow now: the debug fake's, else the cached config's, else null (`entry` decides). */
    fun buttons(): dev.pintiv.feedback.net.SdkButtons? = try {
        // The fake's `entry` alone: `entry` decides, as on a server without `buttons`.
        buttonsOverride?.invoke() ?: if (entryOverride?.invoke() != null) null else PintivNetwork.config?.buttons
    } catch (_: Throwable) {
        null
    }

    /** The entry to follow now: the debug fake's, else the cached config's, else capture. */
    fun entry(): SdkEntry = try {
        entryOverride?.invoke() ?: PintivNetwork.config?.entry ?: SdkEntry.CAPTURE
    } catch (_: Throwable) {
        SdkEntry.CAPTURE
    }

    /**
     * `open()` on [activity], after its checks: shows the chooser and returns true, or returns false for the caller to
     * capture at once (today's behavior). A pin that was waiting goes first (`pick_screen_cancelled`): `open()` again
     * shows the sheet again. [askFirst]: Ask first's chooser for a Send feedback button, shown whatever the
     * config's `entry` says; null follows `entry`.
     */
    fun onOpen(activity: Activity, entry: OpenEntry = OpenEntry.OPEN, askFirst: SdkEntry? = null): Boolean {
        if (FeedbackFlow.isOpen) return false
        chooserEntry = entry
        if (chooser != null) {
            // Already showing over this activity: one sheet at a time. Over another one (no longer in front): it goes.
            if (ChooserRules.chooserStays(chooserActivity?.get(), activity)) return true
            closeChooser()
        }
        // "Go to the screen" ends only with its ×: open() meanwhile is a tap on the pin (feedback mode on this screen).
        if (pick.isOpen) {
            onPinTapped()
            return true
        }
        val sheet = askFirst ?: entry()
        if (!ChooserRules.showsChooser(sheet)) return false
        val h = host ?: return false
        val features = FeaturesEnvironment.setup()
        val withMyFeedback = features.isOn(Feature.MY_FEEDBACK)
        val dialog = ChooserDialog(activity, sheet, ChooserPalette.of(h.theme, ChooserPalette.isNight(activity)), object : ChooserDialog.Listener {
            override fun onChosen(option: EntryOption) = safely("chooser choice") { chosen(option) }
            override fun onDismissed() = safely("chooser dismissed") { chooserClosed(PintivEvent.CHOOSER_DISMISSED) }
            override fun onMyFeedback() = safely("chooser my feedback") {
                val from = chooserActivity?.get()
                chooserClosed(null)
                openMyFeedback(h.resumedActivity() ?: from, features)
            }
            override fun onPoweredBy() = safely("chooser powered by") {
                val d = chooser ?: return@safely
                PoweredBy.open(d.root) { h.emit(it) }
            }
        }, ChooserDialog.Extras(myFeedback = withMyFeedback, poweredBy = features.poweredBy))
        chooser = dialog
        chooserActivity = WeakReference(activity)
        try {
            dialog.show()
        } catch (t: Throwable) {
            UiLog.w("chooser failed: ${t.javaClass.simpleName}")
            chooser = null
            chooserActivity = null
            // The activity's window went away meanwhile (a token race) stays quiet; anything else is pintiv's own.
            if (t !is android.view.WindowManager.BadTokenException) failed("chooser show", t)
            return false
        }
        h.emit(PintivEvent.CHOOSER_SHOWN, openProperties(entry))
        h.onStateChanged()
        // The new-reply pill: asked when the chooser opens; failures stay quiet (no pill).
        if (withMyFeedback) {
            try {
                FeaturesEnvironment.client.myFeedback { answer ->
                    safely("chooser my feedback pill") {
                        val d = chooser
                        if (d !== dialog || answer !is PinsAnswer.Ok) return@myFeedback
                        d.setMyFeedbackPill(replyPill(d.context, MyFeedbackRow.newReplies(answer.value)))
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return true
    }

    /** My feedback's sheet, from the chooser. */
    private fun openMyFeedback(activity: Activity?, features: FeaturesSetup) {
        val h = host ?: return
        if (activity == null || activity.isFinishing || activity.isDestroyed || myFeedback != null) return
        // The app's version is read off the main thread (a PackageManager call); the list is drawn after its answer.
        val ctx = activity.applicationContext
        if (appVersion == null) {
            FeedbackFlow.offMain(Runnable {
                appVersion = runningVersion(ctx)
                FeedbackFlow.onMain(Runnable { myFeedback?.onVersionKnown() })
            })
        }
        val d = MyFeedbackDialog(
            activity, h.theme, ChooserPalette.of(h.theme, ChooserPalette.isNight(activity)), features, { appVersion },
            emit = { h.emit(it) },
            emitWith = { e, p -> h.emit(e, p) },
            onClosed = {
                myFeedback = null
                h.onStateChanged()
            },
        )
        myFeedback = d
        try {
            d.show()
        } catch (t: Throwable) {
            UiLog.w("my feedback failed: ${t.javaClass.simpleName}")
            myFeedback = null
            if (t !is android.view.WindowManager.BadTokenException) failed("my feedback show", t)
            return
        }
        h.emit(PintivEvent.MY_FEEDBACK_OPENED)
        h.onStateChanged()
    }

    @Volatile
    private var appVersion: String? = null

    private fun runningVersion(ctx: android.content.Context): String? = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0)?.versionName?.takeIf { it.length <= 64 }
    } catch (_: Throwable) {
        null
    }

    private fun chooserClosed(event: PintivEvent?) {
        chooser = null
        chooserActivity = null
        if (event != null) host?.emit(event)
        host?.onStateChanged()
    }

    private fun chosen(option: EntryOption) {
        val activity = chooserActivity?.get()
        // The "Point out something" row's pin icon, before the sheet goes: the pin's flight starts there.
        val icon = chooser?.pickIconOnScreen()
        chooserClosed(null)
        val h = host ?: return
        when (ChooserRules.action(option)) {
            ChooserAction.CAPTURE_NOW -> {
                h.emit(ChooserRules.chosenEvent(option))
                val target = h.resumedActivity() ?: activity
                if (target != null) h.capture(target, chooserEntry)
            }
            ChooserAction.PICK_SCREEN -> {
                h.emit(ChooserRules.chosenEvent(option))
                startPick(chooserEntry, icon)
            }
            ChooserAction.OPEN_LINK -> {
                val link = option as? EntryOption.Link
                val from = h.resumedActivity() ?: activity
                val opened = link != null && from != null && PintivNetwork.openLink(from, link.url)
                if (!opened) UiLog.w("link not opened: no browser")
                // Opened, or the sheet closed with nothing opened (no browser): one outcome either way.
                h.emit(ChooserRules.linkEvent(opened))
            }
        }
    }

    /** The open's events (`chooserShown`, `pickScreenShown`): whether a named button opened it, never the name. */
    private fun openProperties(entry: OpenEntry) = dev.pintiv.feedback.PintivEventProperties(placementNamed = entry.placementNamed)

    // --- "Go to the screen": the pintiv pin, its × and the hint ---

    /**
     * `Pintiv.pointOut()`: "Go to the screen" at once, its pin flying from [from] (the app's button), or fading
     * in. A chooser that's open closes first; a state already open stays as it is.
     */
    fun pointOut(activity: Activity, from: android.graphics.Rect?, entry: OpenEntry = OpenEntry.POINT_OUT) {
        if (FeedbackFlow.isOpen) return
        if (chooser != null) closeChooser()
        if (pick.isOpen) return
        startPick(entry, from?.let { android.graphics.RectF(it) }, fadeWithoutFrom = true)
    }

    /**
     * `Pintiv.pinHere()`, before pin mode opens: a chooser that's open closes; with "Go to the screen" waiting,
     * it's a tap on its pin (feedback mode here, with the pin back afterwards) and returns true.
     */
    fun onPinHere(activity: Activity): Boolean {
        if (chooser != null) closeChooser()
        if (!pick.isOpen) return false
        onPinTapped()
        return true
    }

    private fun startPick(entry: OpenEntry = OpenEntry.OPEN, flyFrom: android.graphics.RectF? = null, fadeWithoutFrom: Boolean = false) {
        val h = host ?: return
        if (!pick.open()) return
        scrollHint = false
        pickEntry = entry
        // The hint shows whenever the state opens (it hides after the first send).
        h.emit(PintivEvent.PICK_SCREEN_SHOWN, openProperties(entry))
        h.onStateChanged()
        val arrival = when {
            flyFrom != null -> PickScreenPin.Arrival.Fly(flyFrom)
            fadeWithoutFrom -> PickScreenPin.Arrival.Fade
            else -> PickScreenPin.Arrival.Fade
        }
        attachPin(h.resumedActivity(), announce = true, arrival = arrival)
    }

    /** The pin's hint says to scroll first: "Go to the screen" opened by a drag in pin mode (drag to scroll). */
    private var scrollHint = false

    /** Drag to scroll: the pin flies from where the finger lifted when pin mode's overlay is gone. */
    private var pendingArrival: PickScreenPin.Arrival? = null

    /**
     * Drag to scroll: pin mode handed the screen back. "Go to the screen" opens (if it isn't
     * already) with the scroll hint, and its pin comes back once pin mode's overlay is gone, flying from [liftedAt]
     * (screen pixels; it fades in without one). Returns false when it can't (pintiv off).
     */
    fun leaveToScroll(liftedAt: android.graphics.PointF? = null): Boolean {
        val h = host ?: return false
        if (!h.allowed()) return false
        if (pick.open()) pickEntry = OpenEntry.POINT_OUT
        // The hint shows, saying to scroll first, whether "Go to the screen" was already open or not.
        scrollHint = true
        pick.showHintAgain()
        PickScreenPin.detach()
        captureFromPin = true
        val r = 12f
        pendingArrival = if (liftedAt != null) {
            PickScreenPin.Arrival.Fly(android.graphics.RectF(liftedAt.x - r, liftedAt.y - r, liftedAt.x + r, liftedAt.y + r), silentLanding = true)
        } else {
            PickScreenPin.Arrival.Fade
        }
        h.onStateChanged()
        return true
    }

    /**
     * A send in feedback mode opened from the pin just ended: the pin's next showing may carry the tour's after-send
     * tip.
     */
    private var justSent = false

    private fun attachPin(activity: Activity?, announce: Boolean = false, arrival: PickScreenPin.Arrival = PickScreenPin.Arrival.None) {
        val h = host ?: return
        if (!pick.isOpen || activity == null || FeedbackFlow.isOpen) return
        val ctx = activity
        // The tour's after-send tip, once, after the first send: in the hint's place (after that, no hint, as
        // approved).
        val afterSendTip = justSent && !scrollHint && Tour.shouldShow(TourTip.AFTER_SEND)
        justSent = false
        PickScreenPin.show(
            activity, BrandingEnvironment.apply(h.theme, ChooserPalette.isNight(activity)), ChooserPalette.of(h.theme, ChooserPalette.isNight(activity)),
            hintVisible = pick.hintVisible || afterSendTip,
            afterSendTip = afterSendTip,
            onTourTipDone = { Tour.done(TourTip.AFTER_SEND) },
            recheck = { if (h.resumedActivity() === activity) attachPin(activity, announce, arrival) },
            onTap = ::onPinTapped,
            onClose = { endPick() },
            onMoved = { side -> h.emit(PintivEvent.LAUNCHER_MOVED, dev.pintiv.feedback.PintivEventProperties(side = side.wire)) },
            arrival = arrival,
            scrollHint = scrollHint,
        )
        if (announce && PickScreenPin.isShowing) PickScreenPin.announce(ctx.getString(R.string.pintiv_pick_shown_announcement))
        if (afterSendTip && PickScreenPin.tourTip != null) {
            Tour.markShown(TourTip.AFTER_SEND)
            PickScreenPin.tourTip?.let { tip -> tip.post { safely("tour after send") { tip.announce() } } }
        }
    }

    /** The pin was tapped: feedback mode on whatever is showing; the pin and its × come back when it closes. */
    private fun onPinTapped() {
        if (!pick.isOpen) return
        val activity = PickScreenPin.activity ?: host?.resumedActivity()
        PickScreenPin.detach()
        captureFromPin = true
        // Feedback mode on whatever is showing: the same path as open() in capture mode (excluded screens and
        // FLAG_SECURE stay text-only).
        if (activity != null) host?.capture(activity, pickEntry)
        // Nothing opened (no activity, pintiv turned off meanwhile): the pin comes back at once.
        if (!FeedbackFlow.isOpen) {
            captureFromPin = false
            attachPin(host?.resumedActivity())
        }
    }

    /** A send succeeded in feedback mode opened from the pin: the hint hides from now on. */
    fun onFeedbackSent() {
        if (!captureFromPin) return
        justSent = true
        // After a send the scroll hint is over too (as iOS clears leftToScroll): the pin shows the after-send tip, or
        // no hint.
        scrollHint = false
        pick.onSent()
        PickScreenPin.setHintVisible(pick.hintVisible)
    }

    /** Feedback mode closed (send, cancel or the no-jump exit): the person is back on the live app with the pin. */
    fun onFlowClosed() {
        // Taken now, whatever happens next: a stale flight never carries over to a later close.
        val arrival = pendingArrival ?: PickScreenPin.Arrival.None
        pendingArrival = null
        if (!captureFromPin) return
        captureFromPin = false
        if (!pick.isOpen) return
        main.post { safely("pick pin back") { attachPin(host?.resumedActivity(), arrival = arrival) } }
    }

    /** The × (or a reset, pintiv turned off or reconfigured): the state ends, with the count sent while it was open. */
    private fun endPick() {
        pendingArrival = null
        justSent = false
        val sent = pick.close() ?: return
        captureFromPin = false
        PickScreenPin.detach()
        host?.emit(PintivEvent.PICK_SCREEN_CANCELLED, dev.pintiv.feedback.PintivEventProperties(sent = sent))
        host?.onStateChanged()
    }

    /** Whether the hint shows now (debug API). */
    val isPickHintShowing: Boolean get() = PickScreenPin.isHintShowing

    // --- Lifecycle and settings ---

    fun onActivityResumed(activity: Activity) {
        if (chooser != null && !ChooserRules.chooserStays(chooserActivity?.get(), activity)) closeChooser()
        if (!pick.isOpen) return
        attachPin(activity)
    }

    fun onActivityPaused(activity: Activity) {
        if (PickScreenPin.activity === activity) PickScreenPin.detach()
    }

    fun onActivityDestroyed(activity: Activity) {
        if (myFeedback?.ownerActivity === activity || myFeedback?.context?.findActivity() === activity) {
            myFeedback?.closeQuietly()
            myFeedback = null
        }
        if (chooserActivity?.get() === activity) closeChooser()
        if (PickScreenPin.activity === activity) PickScreenPin.detach()
    }

    /**
     * pintiv was turned off (here or remotely), reset, or configured with another key or host: the chooser closes
     * (`chooser_dismissed`) and "Go to the screen" ends (`pick_screen_cancelled {sent}`).
     */
    fun endAll() {
        // Both windows go first, each on its own: a failing teardown never leaves a pintiv dialog on screen.
        val d = chooser
        val wasOpen = d != null && safelyOr("chooser close", false) { d.closeQuietly() }
        val m = myFeedback
        myFeedback = null
        safely("my feedback close") { m?.closeQuietly() }
        if (d != null) chooserClosed(if (wasOpen) PintivEvent.CHOOSER_DISMISSED else null)
        endPick()
    }

    /** Called when pintiv's settings change: everything ends once pintiv may no longer show. */
    fun refresh() {
        val h = host ?: return
        if (isBusy && !h.allowed()) endAll()
    }

    private fun closeChooser() {
        val d = chooser ?: return
        val wasOpen = d.closeQuietly()
        chooserClosed(if (wasOpen) PintivEvent.CHOOSER_DISMISSED else null)
    }

    /** The debug API's control names: "chooserOption0".."chooserOption3", "chooserCancel", "pickPin", "pickClose". */
    fun controlCenterOnScreen(name: String): IntArray? = when {
        name.startsWith("chooser") -> chooser?.controlCenterOnScreen(name.removePrefix("chooser").replaceFirstChar { it.lowercaseChar() })
        name.startsWith("pick") -> PickScreenPin.controlCenterOnScreen(name)
        name.startsWith("myFeedback") -> myFeedback?.controlCenterOnScreen(name)
        else -> null
    }
}
