@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
        fun resumedActivity(): Activity?

        /** Feedback mode on [activity], as `open()` did before the chooser (its checks, exclusions and FLAG_SECURE). */
        fun capture(activity: Activity)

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
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
    private val pick = PickScreenState()
    private var chooser: ChooserDialog? = null
    private var chooserActivity: WeakReference<Activity>? = null
    private val timeout = Runnable { safely("pick pin timeout") { onTimeout() } }

    /** The chooser is showing, or the pin is waiting for a tap: the floating button stays hidden. */
    val isBusy: Boolean get() = chooser != null || pick.isActive

    val isChooserShowing: Boolean get() = chooser?.isShowing == true

    val isPickActive: Boolean get() = pick.isActive

    /** The debug fake network's `display`, when it sets one; null uses the config's. */
    @Volatile
    var displayOverride: (() -> dev.pintiv.feedback.net.SdkDisplay?)? = null

    /** How feedback mode looks now: the debug fake's, else the cached config's, else null (the SDK's defaults). */
    fun display(): dev.pintiv.feedback.net.SdkDisplay? = try {
        displayOverride?.invoke() ?: PintivNetwork.config?.display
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
     * shows the sheet again.
     */
    fun onOpen(activity: Activity): Boolean {
        if (FeedbackFlow.isOpen) return false
        if (chooser != null) {
            // Already showing over this activity: one sheet at a time. Over another one (no longer in front): it goes.
            if (ChooserRules.chooserStays(chooserActivity?.get(), activity)) return true
            closeChooser()
        }
        cancelPick()
        val entry = entry()
        if (!ChooserRules.showsChooser(entry)) return false
        val h = host ?: return false
        val dialog = ChooserDialog(activity, entry, ChooserPalette.of(h.theme, ChooserPalette.isNight(activity)), object : ChooserDialog.Listener {
            override fun onChosen(option: EntryOption) = safely("chooser choice") { chosen(option) }
            override fun onDismissed() = safely("chooser dismissed") { chooserClosed(PintivEvent.CHOOSER_DISMISSED) }
        })
        chooser = dialog
        chooserActivity = WeakReference(activity)
        try {
            dialog.show()
        } catch (t: Throwable) {
            UiLog.w("chooser failed: ${t.javaClass.simpleName}")
            chooser = null
            chooserActivity = null
            return false
        }
        h.emit(PintivEvent.CHOOSER_SHOWN)
        h.onStateChanged()
        return true
    }

    private fun chooserClosed(event: PintivEvent?) {
        chooser = null
        chooserActivity = null
        if (event != null) host?.emit(event)
        host?.onStateChanged()
    }

    private fun chosen(option: EntryOption) {
        val activity = chooserActivity?.get()
        chooserClosed(null)
        val h = host ?: return
        when (ChooserRules.action(option)) {
            ChooserAction.CAPTURE_NOW -> {
                h.emit(ChooserRules.chosenEvent(option))
                val target = h.resumedActivity() ?: activity
                if (target != null) h.capture(target)
            }
            ChooserAction.PICK_SCREEN -> {
                h.emit(ChooserRules.chosenEvent(option))
                startPick()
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

    // --- The pick-a-screen pin ---

    private fun startPick() {
        val h = host ?: return
        if (!pick.start(clock())) return
        h.emit(PintivEvent.PICK_SCREEN_SHOWN)
        scheduleTimeout()
        h.onStateChanged()
        attachPin(h.resumedActivity(), announce = true)
    }

    private fun attachPin(activity: Activity?, announce: Boolean = false) {
        val h = host ?: return
        if (!pick.isActive || activity == null) return
        val ctx = activity
        PickScreenPin.show(
            activity, h.theme, ChooserPalette.of(h.theme, ChooserPalette.isNight(activity)),
            recheck = { if (h.resumedActivity() === activity) attachPin(activity, announce) },
            onTap = ::onPinTapped,
            onClose = { end(pick.cancel()) },
        )
        if (announce && PickScreenPin.isShowing) PickScreenPin.announce(ctx.getString(R.string.pintiv_pick_shown_announcement))
    }

    private fun onPinTapped() {
        val activity = PickScreenPin.activity ?: host?.resumedActivity()
        val effect = pick.tap(clock())
        end(effect)
        // Feedback mode on whatever is showing: the same path as open() in capture mode (excluded screens and
        // FLAG_SECURE stay text-only).
        if (effect == PickScreenState.Effect.CAPTURE && activity != null) host?.capture(activity)
    }

    private fun onTimeout() {
        val effect = pick.expireIfDue(clock())
        if (effect != PickScreenState.Effect.NONE) end(effect) else if (pick.isActive) scheduleTimeout()
    }

    private fun scheduleTimeout() {
        main.removeCallbacks(timeout)
        val left = pick.remaining(clock()) ?: return
        main.postDelayed(timeout, left + 50)
    }

    private fun cancelPick() = end(pick.cancel())

    /** Applies the end of the pin's wait: the window goes, and a cancel is counted. */
    private fun end(effect: PickScreenState.Effect) {
        if (effect == PickScreenState.Effect.NONE) return
        main.removeCallbacks(timeout)
        PickScreenPin.detach()
        PickScreenState.eventFor(effect)?.let { host?.emit(it) }
        host?.onStateChanged()
    }

    // --- Lifecycle and settings ---

    fun onActivityResumed(activity: Activity) {
        if (chooser != null && !ChooserRules.chooserStays(chooserActivity?.get(), activity)) closeChooser()
        if (!pick.isActive) return
        // The device may have slept past the 10 minutes: the timer runs on uptime, the deadline on real time.
        val effect = pick.expireIfDue(clock())
        if (effect != PickScreenState.Effect.NONE) return end(effect)
        attachPin(activity)
    }

    fun onActivityPaused(activity: Activity) {
        if (PickScreenPin.activity === activity) PickScreenPin.detach()
    }

    fun onActivityDestroyed(activity: Activity) {
        if (chooserActivity?.get() === activity) closeChooser()
        if (PickScreenPin.activity === activity) PickScreenPin.detach()
    }

    /**
     * pintiv was turned off (here or remotely), reset, or configured with another key or host: the chooser closes
     * (`chooser_dismissed`) and the pin goes (`pick_screen_cancelled`).
     */
    fun endAll() {
        closeChooser()
        cancelPick()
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
        else -> null
    }
}
