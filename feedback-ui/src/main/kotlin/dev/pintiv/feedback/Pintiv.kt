@file:OptIn(PintivInternalApi::class)

package dev.pintiv.feedback

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Rect
import android.view.View
import dev.pintiv.feedback.net.ButtonSource
import dev.pintiv.feedback.net.NetEvent
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.ui.EntryAction
import dev.pintiv.feedback.ui.EntryCalls
import dev.pintiv.feedback.ui.EntryFlow
import dev.pintiv.feedback.ui.Haptics
import dev.pintiv.feedback.ui.OpenEntry
import dev.pintiv.feedback.ui.PinsEnvironment
import dev.pintiv.feedback.ui.FeedbackFlow
import dev.pintiv.feedback.ui.FirstConfigGate
import dev.pintiv.feedback.ui.FloatingButton
import dev.pintiv.feedback.ui.OpenRules
import dev.pintiv.feedback.ui.ScreenNames
import dev.pintiv.feedback.ui.UiLog
import dev.pintiv.feedback.ui.UsageAnalytics
import dev.pintiv.feedback.ui.draftScope
import dev.pintiv.feedback.ui.safely
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * pintiv's entry point.
 *
 * Call [configure] once, from `Application.onCreate` (or before the first activity resumes): it only stores the
 * settings and registers activity callbacks. Nothing else runs until [feedback] is called: no capture, no network,
 * no thread. Every method may be called from any thread, never throws, and does its UI work on the main thread.
 */
public object Pintiv {
    private val main = Handler(Looper.getMainLooper())
    private val registered = AtomicBoolean(false)

    @Volatile
    private var projectKey: String? = null

    @Volatile
    private var resumed: WeakReference<Activity>? = null

    private val screens = ScreenNames()

    @Volatile
    private var excluded: Set<String> = emptySet()

    @Volatile
    private var theme: PintivTheme = PintivTheme.DEFAULT

    @Volatile
    private var listener: PintivEventListener? = null

    @Volatile
    private var propertiesListener: PintivEventPropertiesListener? = null

    /** `configure`'s `apiHost`. */
    @Volatile
    private var apiHost: PintivApiHost = PintivApiHost.PRODUCTION

    /** `configure`'s `usageAnalytics`. */
    @Volatile
    private var usageAnalytics: Boolean = true

    /**
     * Stores the project's publishable key and the server to send to, and registers activity callbacks. Calling it
     * again replaces both. Use a sandbox key (`pk_test_…`) in development builds.
     *
     * [apiHost] is [PintivApiHost.PRODUCTION] unless given: pass [PintivApiHost.STAGING] in internal builds (see the
     * README). Another key or host starts over: an open feedback flow closes, and no draft, config or sign-in session
     * carries over (each host keeps its own session and installation ID).
     *
     * [haptics] turns pintiv's haptics on or off (on by default): a few deliberate moments (a pin drops, a send, a
     * failure, choosing a drawing tool, undo, upvoting similar feedback, leaving pin mode to scroll), never while typing
     * or scrolling. The phone's own touch-feedback setting turns them off too.
     *
     * [usageAnalytics] (on by default): whether the SDK sends pintiv anonymous counts of its own feedback flow (the
     * events [onEvent] gets, with how long each step took and where feedback was left; never text, screenshots, screen
     * names or user IDs). Pass `false` to send none. See "What pintiv counts" in the install guide.
     */
    @JvmStatic
    @JvmOverloads
    public fun configure(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost = PintivApiHost.PRODUCTION,
        haptics: Boolean = true,
        usageAnalytics: Boolean = true,
    ) {
        try {
            Haptics.enabled = haptics
            this.usageAnalytics = usageAnalytics
            UsageAnalytics.settingsChanged(usageAnalytics, isEnabled)
            // Another key or host: nothing is counted until the old one's flows are gone (below, on the main thread).
            val switching = this.projectKey != null && (this.projectKey != projectKey || this.apiHost != apiHost)
            this.apiHost = apiHost
            if (switching) UsageAnalytics.switchStarted()
            val app = context.applicationContext as? Application ?: context as? Application
            UiLog.init(app ?: context)
            if (!projectKey.startsWith("pk_")) UiLog.w("the project key should start with pk_")
            this.projectKey = projectKey
            FeedbackFlow.host = flowHost
            // feedback-compose's `Modifier.pintivFeedbackButton`: a tap there is a feedback() call (stored only).
            dev.pintiv.feedback.core.PintivFeedbackButtons.handler = { bounds, placement -> feedbackFrom(bounds, placement) }
            EntryFlow.host = entryHost
            dev.pintiv.feedback.ui.Triggers.host = triggersHost
            // Stores the key and host only: the network starts at the first open().
            PintivNetwork.configure(app ?: context, projectKey, apiHost.netHost)
            // Drafts are kept under the key and the server the network uses: another of either drops them. Read on the
            // main thread when it runs, so the last change wins whichever threads configure() was called from.
            onMain {
                val scope = PintivNetwork.activeScope ?: draftScope(this.projectKey.orEmpty(), null)
                // Another key or host: the chooser and the pick-a-screen pin belong to the old one.
                if (scope != FeedbackFlow.scope) {
                    // What the old one's teardown sets off isn't counted for the new one (the usage events waiting
                    // were dropped with the switch).
                    UsageAnalytics.dropping {
                        // An open waiting for the old project's config never opens with it.
                        configWaits.drop()
                        EntryFlow.endAll()
                        // The screenshot prompt belongs to the old one too.
                        dev.pintiv.feedback.ui.Triggers.removeBanner(dismissed = false)
                        FeedbackFlow.onScopeChanged(scope)
                        dev.pintiv.feedback.ui.Triggers.onScopeChanged()
                        // A where-to-find tip on show has the old project's words.
                        dev.pintiv.feedback.ui.Tour.onScopeChanged()
                    }
                }
                FeedbackFlow.onScopeChanged(scope)
                UsageAnalytics.switchDone()
            }
            PintivNetwork.setEventSink { flowHost.emit(it.toPintivEvent()) }
            // Offline: reports saved with no connection send themselves (the network back, the app in front, configure,
            // feedback opening). Here only the hooks are set; the first look at the folder is off the main thread.
            dev.pintiv.feedback.ui.Connectivity.appContext = app ?: context.applicationContext ?: context
            PintivNetwork.setOutboxEventSink { e -> dev.pintiv.feedback.ui.OfflineOutbox.onEvent(e) }
            dev.pintiv.feedback.ui.OfflineOutbox.emit = { e, p -> flowHost.emit(e, p) }
            dev.pintiv.feedback.ui.OfflineOutbox.isAppInFront = { foreground.isInForeground }
            main.post { safely("outbox") { dev.pintiv.feedback.ui.OfflineOutbox.start() } }
            PintivNetwork.setConfigListener {
                refreshFloatingButton()
                onMain { dev.pintiv.feedback.ui.Triggers.refreshShake() }
            }
            if (app != null && registered.compareAndSet(false, true)) {
                app.registerActivityLifecycleCallbacks(callbacks)
            }
            // configure() called from a resumed activity: track it now.
            if (context is Activity && resumed == null && !context.isFinishing) resumed = WeakReference(context)
            // The intro tour: its state is read off the main thread, on the main queue's next turn (configure itself
            // only stores settings); the launch counts as a visit once an activity is in the foreground.
            if (tourStarted.compareAndSet(false, true)) {
                val ctx = app ?: context.applicationContext ?: context
                val fromActivity = (context as? Activity)?.let { WeakReference(it) }
                main.post {
                    safely("tour") {
                        // Only an activity that started counts: one that called finish() in the onCreate it called
                        // configure from never starts (and never stops), so it would keep the app "in the foreground".
                        val current = dev.pintiv.feedback.ui.TourRules.startedActivity(
                            startCandidate(fromActivity?.get()),
                            startCandidate(resumed?.get()),
                        )
                        startTour(ctx, foregroundNow = current != null, activityId = current)
                    }
                }
            }
        } catch (t: Throwable) {
            UiLog.w("configure failed: ${t.javaClass.simpleName}")
        }
    }

    /** Whether [configure] has been called. */
    @JvmStatic
    public val isConfigured: Boolean get() = projectKey != null

    /** When false, [open] does nothing and the floating button is hidden. True by default. */
    @JvmStatic
    @Volatile
    public var isEnabled: Boolean = true
        set(value) {
            field = value
            // Off: the usage events waiting are dropped, and none are queued until it's on again.
            UsageAnalytics.settingsChanged(usageAnalytics, value)
            refreshFloatingButton()
            onMain { dev.pintiv.feedback.ui.Triggers.refreshShake() }
        }

    /** Shows the floating "Send feedback" button on every screen that isn't excluded. Off by default. */
    @JvmStatic
    @Volatile
    public var isFloatingButtonEnabled: Boolean = false
        set(value) {
            field = value
            refreshFloatingButton()
        }

    /**
     * Opens feedback for one of your app's Send feedback buttons: what it does is set in pintiv's dashboard (Settings ›
     * General › Send feedback buttons), so it can change without an app update. Call it from every Send feedback button.
     *
     * [from] is the button (pin mode spreads from it, or pintiv's pin flies from it; without it, from the middle). From
     * Java: `Pintiv.feedback()`, `Pintiv.feedback(view)`, `Pintiv.feedback(view, "settings")` (`view` may be null).
     * [placement] names the button (`"settings"`, `"tab_bar"`: 1 to 40 letters, digits, `_`, `-` or `.`), so the
     * dashboard can set it apart from the default; a button without a name follows the default, and so does a name that
     * doesn't fit (with a warning in debug builds). The dashboard's two questions, for each button:
     *
     * - **Where is it?** On the screens people comment on: the pin drops on the screen they're on, right away. Or in a
     *   menu, tab bar or settings: pintiv's pin follows them to the screen they want, and they tap it there.
     * - **Ask first?** A short menu first: "Point out something" (which then does the above) and, with an ideas board
     *   link, the board.
     *
     * The settings come with the config this call asks for (3 seconds at most the first time, 600 ms after that, off the
     * main thread; the same request every open makes, which tells the server the button's name). A server without these
     * settings: what [open] did before (the dashboard's "Let them choose"). With pins off, a button that doesn't ask first
     * opens feedback mode on this screen. The same checks as before: configured, enabled, not already open.
     * Main-thread safe; never throws.
     */
    @JvmStatic
    @JvmOverloads
    public fun feedback(from: View? = null, placement: String? = null) {
        appEntry()
        val name = try {
            EntryCalls.validPlacement(placement)
        } catch (_: Throwable) {
            null
        }
        enter(EntryCalls.entryFor(name), from, source = ButtonSource.APP, placement = name)
    }

    /** [feedback] from a Compose button (`Modifier.pintivFeedbackButton`): its [bounds] on screen instead of a view. */
    private fun feedbackFrom(bounds: Rect?, placement: String?) {
        appEntry()
        val name = try {
            EntryCalls.validPlacement(placement)
        } catch (_: Throwable) {
            null
        }
        enter(EntryCalls.entryFor(name), null, source = ButtonSource.APP, placement = name, fromBounds = bounds)
    }

    /**
     * [feedback] with no button and no name: the dashboard's default for Send feedback buttons. Kept for apps that call
     * it; new code calls [feedback].
     *
     * The first call asks pintiv for the project's settings, waiting 3 seconds at most. Every later call asks again,
     * so a change made in the dashboard shows now: it waits 600 ms at most for the answer (off the main thread; the app
     * stays usable), then opens with the settings it has (newer ones that come later are the next open's). The requests
     * are bounded (none within 5 seconds of the last, 60 an hour at most): past them, an open uses what it has.
     */
    @JvmStatic
    public fun open() {
        feedback()
    }

    /**
     * Fixed: "Go to the screen" at once, whatever the dashboard sets (use [feedback] to let the dashboard decide). For an
     * app's own "Point out something" button: pintiv's pin and its hint (go to the screen, then tap this icon), no sheet.
     * [from] is the app's button: the pin flies from it to its spot; without it, the pin fades in there. The same checks
     * as [open] (configured, enabled, already open, the settings check: 3 s at most the first time, 600 ms after that);
     * when the project has pins off, it does what [open] did before Send feedback buttons (the config's `entry`).
     * Main-thread safe; never throws.
     */
    @JvmStatic
    @JvmOverloads
    public fun pointOut(from: View? = null) {
        appEntry()
        enter(OpenEntry.POINT_OUT, from)
    }

    /**
     * Fixed: pin mode on the current screen at once, whatever the dashboard sets (use [feedback] to let the dashboard
     * decide). For an app's own "Pin this screen" button: "Tap anywhere to leave feedback", no sheet, no pintiv pin.
     * [from] is the app's button: pin mode spreads from it and the prompt points at it; without it, pin mode spreads
     * from the middle and the prompt sits at the bottom. The same checks as [open]; with pins off, or on a screen
     * excluded from screenshots, it does what [open] did before Send feedback buttons. Main-thread safe; never throws.
     */
    @JvmStatic
    @JvmOverloads
    public fun pinHere(from: View? = null) {
        appEntry()
        enter(OpenEntry.PIN_HERE, from)
    }

    /** The app's own call opens: a shake's entry hint doesn't apply to it (main thread). */
    private fun appEntry() {
        onMain { UsageAnalytics.clearEntryHint() }
    }

    /**
     * Every way in: the same checks, then what [entry] asks for. [source]: a Send feedback button ([feedback], the
     * floating button, shake), which the dashboard's `buttons` decide; null for the fixed calls ([pinHere],
     * [pointOut]). [placement]: a valid name, sent with the config request the open makes. [asksFresh] false: a shake,
     * whose trigger asked for the config already (one wait per action).
     */
    private fun enter(
        entry: OpenEntry,
        from: View?,
        asksFresh: Boolean = true,
        source: ButtonSource? = null,
        placement: String? = null,
        fromBounds: Rect? = null,
    ) {
        val fromRef = from?.let { WeakReference(it) }
        val bounds = fromBounds?.let { Rect(it) }
        onMain {
            if (!isEnabled) return@onMain UiLog.w("open ignored: pintiv is disabled")
            if (!isConfigured) return@onMain UiLog.w("open ignored: call Pintiv.configure first")
            // A where-to-find tip on show goes (a tap on its anchor that opened feedback counts it done).
            dev.pintiv.feedback.ui.Tour.feedbackWillOpen()
            askedToOpen = true
            UsageAnalytics.askedToOpen = true
            // A named button: its name, and the screen it's on, go with the config request this open makes.
            val screen = if (placement == null) null else resumed?.get()?.let { screens.current(it, it.javaClass.simpleName) }
            // The config, never at configure: the first open fetches it and waits up to 3 s (its remote exclusions and
            // off switch), then goes ahead with the app's own settings. Every later open asks for it again, so a change
            // made in the dashboard shows now: it waits up to 600 ms for the answer, then opens with the newest config
            // it has (the fresh one, when it comes later, is the next open's). Off the main thread; past the requests'
            // bounds (5 s, 60 an hour) it opens at once.
            val started = firstConfig.run(
                hasConfig = PintivNetwork.config != null,
                fetch = { done -> PintivNetwork.refreshConfigFor(placement, screen) { done() } },
                fresh = if (asksFresh) freshConfig(joinRunning = true, placement, screen) else null,
                proceed = { safely("open") { openNow(entry, fromRef?.get()?.let { screenRect(it) } ?: bounds, source, placement) } },
                scope = { PintivNetwork.activeScope },
            )
            if (!started) UiLog.d("open ignored: waiting for the config")
        }
    }

    private val configWaits by lazy { dev.pintiv.feedback.ui.ConfigWaits(FeedbackFlow.mainScheduler) }
    private val firstConfig get() = configWaits.open

    /**
     * Whether anything asked feedback to open in this process (an open, a shake, a screenshot): until then, coming back
     * to the foreground asks the API nothing (nothing runs until feedback opens). Main thread.
     */
    private var askedToOpen = false

    /** The open's fresh-config ask: true when a request is under way, and [done] then runs on the main thread. */
    private fun freshConfig(joinRunning: Boolean, placement: String? = null, screen: String? = null): (done: () -> Unit) -> Boolean = { done ->
        PintivNetwork.requestConfigFor(placement, screen, joinRunning) { done() }
    }

    /**
     * The intro tour's two calls: `Pintiv.tour.anchor(view)` gives your app's own Send feedback row for the first tip;
     * `Pintiv.tour.show()` shows the pin mode tips again. The project's settings turn the tour's parts on or off.
     */
    @JvmField
    public val tour: PintivTour = PintivTour

    private val tourStarted = AtomicBoolean(false)

    /** [activity] as the tour's start sees it (its identity, finishing, destroyed), or null. */
    private fun startCandidate(activity: Activity?): dev.pintiv.feedback.ui.TourRules.StartCandidate? {
        val a = activity ?: return null
        return dev.pintiv.feedback.ui.TourRules.StartCandidate(System.identityHashCode(a), a.isFinishing, a.isDestroyed)
    }

    /** Wires the tour to the SDK (its settings file, its windows, the main thread's timer, the events) and starts it. */
    @OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)
    private fun startTour(context: Context, foregroundNow: Boolean, activityId: Int?) {
        val t = dev.pintiv.feedback.ui.Tour
        t.store = dev.pintiv.feedback.ui.SettingsTourStore(context)
        val presenter = dev.pintiv.feedback.ui.TourWindowPresenter({ resumed?.get() }, { theme })
        t.presenterProvider = { presenter }
        t.environment = TourLiveEnvironment(context.applicationContext ?: context)
        t.elapsedNow = { android.os.SystemClock.elapsedRealtime() }
        t.wallNow = { System.currentTimeMillis() }
        t.schedule = { delay, action -> dev.pintiv.feedback.ui.TourMainScheduler.schedule(delay, action) }
        t.emitter = { e -> e.mapped().let { (event, props) -> flowHost.emit(event, props) } }
        // `Modifier.pintivTourAnchor()` (feedback-compose) hands its node over here.
        // The tour reads the node through the registry each time (never holding it or its view itself).
        dev.pintiv.feedback.core.PintivTourAnchors.listener = { target ->
            onMain { if (target != null) t.setAnchor(dev.pintiv.feedback.ui.ComposeTourAnchorAdapter) }
        }
        dev.pintiv.feedback.core.PintivTourAnchors.clearedListener = { _ ->
            onMain { if (dev.pintiv.feedback.core.PintivTourAnchors.current == null) t.clearAnchor(dev.pintiv.feedback.ui.ComposeTourAnchorAdapter) }
        }
        if (dev.pintiv.feedback.core.PintivTourAnchors.current != null && t.currentAnchor == null) {
            t.setAnchor(dev.pintiv.feedback.ui.ComposeTourAnchorAdapter)
        }
        t.start(foregroundNow, activityId)
    }

    /** The tour's view of the SDK: pintiv's switches, its UI, the config in memory and the keyboard. Main thread. */
    private class TourLiveEnvironment(private val app: Context) : dev.pintiv.feedback.ui.TourEnvironment {
        override fun allowed(): Boolean = isEnabled && isConfigured && !PintivNetwork.isRemotelyDisabled

        override fun pintivUiShowing(): Boolean = FeedbackFlow.isOpen || FeedbackFlow.exiting > 0 || EntryFlow.isBusy ||
            dev.pintiv.feedback.ui.Triggers.isBannerShowing || configWaits.isWaiting

        override fun currentScope(): String? = PintivNetwork.activeScope ?: draftScope(projectKey.orEmpty(), null)

        override fun readConfig(): dev.pintiv.feedback.ui.TourConfigReading =
            dev.pintiv.feedback.ui.TourOverrides.readConfig?.invoke() ?: dev.pintiv.feedback.ui.TourOverrides.networkReading()

        override fun keyboardShowing(): Boolean = try {
            val decor = resumed?.get()?.window?.peekDecorView()
            if (decor == null) {
                false
            } else if (android.os.Build.VERSION.SDK_INT >= 30) {
                decor.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
            } else {
                // Before API 30: the window's visible part is a good deal shorter than the window.
                val visible = Rect()
                decor.getWindowVisibleDisplayFrame(visible)
                decor.height > 0 && decor.rootView.height - visible.bottom > decor.rootView.height * 0.15f
            }
        } catch (_: Throwable) {
            false
        }

        override fun canFetchConfig(): Boolean = android.os.Build.FINGERPRINT != "robolectric"

        override fun fetchConfig(done: () -> Unit) {
            val fake = dev.pintiv.feedback.ui.TourOverrides.fetchConfig
            if (fake != null) return fake(done)
            dev.pintiv.feedback.ui.TourOverrides.networkFetch(done)
        }

        override fun text(id: dev.pintiv.feedback.ui.TourText, arg: String?): String = when (id) {
            dev.pintiv.feedback.ui.TourText.WHERE_TO_FIND -> app.getString(dev.pintiv.feedback.ui.R.string.pintiv_tour_where_to_find)
            dev.pintiv.feedback.ui.TourText.WHERE_TO_FIND_TEXT -> app.getString(dev.pintiv.feedback.ui.R.string.pintiv_tour_where_to_find_text, arg.orEmpty())
            dev.pintiv.feedback.ui.TourText.OR_SHAKE -> app.getString(dev.pintiv.feedback.ui.R.string.pintiv_tour_or_shake)
        }
    }

    /** [view]'s frame on screen, while it's attached and laid out; else null. */
    private fun screenRect(view: View): Rect? = try {
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) {
            null
        } else {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
        }
    } catch (_: Throwable) {
        null
    }

    /** Opens feedback over the resumed activity, once the config question is settled. Main thread. */
    private fun openNow(entry: OpenEntry, from: Rect?, source: ButtonSource? = null, placement: String? = null) {
        // The newest config decides from here (the open asked for it again, so a project turned back on is seen too).
        // The config's tour switches (or its off switch) are kept for this open's tips and the next launches.
        dev.pintiv.feedback.ui.Tour.rememberConfig()
        if (!isEnabled) return UiLog.w("open ignored: pintiv is disabled")
        if (PintivNetwork.isRemotelyDisabled) return UiLog.w("open ignored: feedback is off for this project")
        val activity = resumed?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return UiLog.w("open ignored: no resumed activity")
        }
        if (FeedbackFlow.isOpen) return UiLog.d("open ignored: feedback is already open")
        // Offline: pintiv opening (the chooser included) sends what waits.
        dev.pintiv.feedback.ui.OfflineOutbox.feedbackOpened()
        val pinsOff = PinsEnvironment.projectPinsOff()
        val excluded = currentScreenExcluded(activity)
        // A Send feedback button: what the dashboard set for it (`buttons`); the fixed calls: their own behavior.
        val plan = source?.let { EntryCalls.feedbackAction(EntryFlow.buttons(), placement, it, pinsOff, excluded) }
        when (plan?.action ?: EntryCalls.action(entry, pinsOff, excluded)) {
            // The config's `entry`: the chooser first, or feedback mode at once (before `buttons`).
            EntryAction.AS_OPEN -> {
                if (EntryFlow.onOpen(activity, entry)) return
                captureOn(activity, entry)
            }
            // Ask first: the chooser, whatever `entry` says; its "Point out something" follows the button's `where`.
            EntryAction.ASK_FIRST -> {
                if (EntryFlow.onOpen(activity, entry, plan?.chooserEntry())) return
                captureOn(activity, entry)
            }
            EntryAction.POINT_OUT -> {
                // A Send feedback button while "Go to the screen" waits: a tap on its pin (feedback mode here), as the
                // other settings do. The fixed pointOut() leaves the waiting pin as it is.
                if (source != null && EntryFlow.onPinHere(activity)) return
                EntryFlow.pointOut(activity, from, if (source == null) OpenEntry.POINT_OUT else entry)
            }
            EntryAction.PIN_HERE -> {
                // "Go to the screen" waiting: pinHere is a tap on its pin (feedback mode here); a chooser closes first.
                if (EntryFlow.onPinHere(activity)) return
                captureOn(activity, entry, from, spread = true)
            }
            // Pins off (or an excluded screen): feedback mode on this screen, as a tap on the waiting pin would be.
            EntryAction.CAPTURE -> {
                if (EntryFlow.onPinHere(activity)) return
                captureOn(activity, entry)
            }
        }
    }

    /** Feedback mode on [activity], after the same checks as [open]: from `open()`, or from the chooser and its pin. */
    private fun captureOn(activity: Activity, entry: OpenEntry = OpenEntry.OPEN, from: Rect? = null, spread: Boolean = entry == OpenEntry.PIN_HERE) {
        if (!isEnabled || !isConfigured) return UiLog.w("capture ignored: pintiv is disabled")
        if (PintivNetwork.isRemotelyDisabled) return UiLog.w("capture ignored: feedback is off for this project")
        if (activity.isFinishing || activity.isDestroyed) return UiLog.w("capture ignored: the activity is gone")
        // Offline: every way into feedback mode sends what waits (the screenshot prompt and the waiting pin too; a second
        // trigger in the same open only asks for one more flush after the running one).
        dev.pintiv.feedback.ui.OfflineOutbox.feedbackOpened()
        val screen = screens.current(activity, activity.javaClass.simpleName)
        FloatingButton.detach()
        // Every way into feedback mode (the screenshot prompt and the waiting pin too): a where-to-find tip goes.
        dev.pintiv.feedback.ui.Tour.feedbackWillOpen()
        FeedbackFlow.open(activity, OpenRules.isExcluded(screen, allExcluded()), screen, entry, from, spread)
    }

    /**
     * Names the current screen, for [excludeScreens] (and, later, for feedback). The name belongs to the activity
     * that is resumed when it's set (or, from `onCreate`, the one about to resume) and is dropped when another activity
     * resumes. Without one, or after null, the screen is the resumed activity's class name.
     */
    @JvmStatic
    public fun setScreen(name: String?) {
        screens.set(name, resumed?.get())
        refreshFloatingButton()
    }

    /**
     * The screens where pintiv never captures: feedback there is text-only and the floating button is hidden. Matches
     * names given to [setScreen], or activity class names (`CheckoutActivity`). Replaces the previous list.
     */
    @JvmStatic
    public fun excludeScreens(names: Collection<String>) {
        excluded = names.toSet()
        refreshFloatingButton()
    }

    /** [excludeScreens] with names. */
    @JvmStatic
    public fun excludeScreens(vararg names: String) {
        excludeScreens(names.toList())
    }

    /** The colors of the feedback UI. Applies the next time feedback opens. */
    @JvmStatic
    public fun setTheme(theme: PintivTheme) {
        this.theme = theme
    }

    /** Receives the flow's events (counts only) on the main thread. Null stops them. Replaces the previous one. */
    @JvmStatic
    public fun onEvent(listener: PintivEventListener?) {
        this.listener = listener
    }

    /**
     * Receives the flow's events with their properties (counts only: `pinsShown`'s `count`, `pinsScopeChanged`'s
     * `scope`, `pickScreenCancelled`'s `sent`, …) on the main thread. Null stops them. Replaces the previous one; it
     * runs beside [onEvent]'s listener.
     */
    @JvmStatic
    public fun onEventWithProperties(listener: PintivEventPropertiesListener?) {
        this.propertiesListener = listener
    }

    /**
     * Identifies the app's signed-in user with an identity token your backend issued (a JWT signed with one of the
     * project's identity secrets): their feedback is then verified as theirs. Null forgets it. Kept in memory only.
     */
    @JvmStatic
    public fun identify(token: String?) {
        PintivNetwork.identify(token)
    }

    /**
     * Key-value context for feedback, replacing the previous one: at most 20 entries, each key and value at most 100
     * characters; anything beyond is dropped silently. Kept in memory only. Never put personal data in it.
     */
    @JvmStatic
    public fun setContext(context: Map<String, String>?) {
        PintivNetwork.setContext(context)
    }

    /**
     * Forgets everything about the current user: the identity token, the context, the sign-in session (also revoked on
     * the server) and any unsent feedback draft. Call it when your app's user signs out.
     */
    @JvmStatic
    public fun reset() {
        // The usage events waiting go first, before the install ID changes; what the teardown below sets off about
        // the user before (a flow closing, saved reports deleted) isn't counted under the next one's ID.
        safely("usage reset") { UsageAnalytics.resetStarted() }
        // The composer's kept draft and any open flow go too (main thread), so the next user never sees them.
        onMain {
            try {
                // An open waiting for its config never opens for the next user.
                configWaits.drop()
                EntryFlow.endAll()
                dev.pintiv.feedback.ui.Triggers.reset()
                FeedbackFlow.onReset()
                // Offline: a flush under way stops (the network deletes the saved reports and the hashing key).
                dev.pintiv.feedback.ui.OfflineOutbox.onReset()
                // The intro tour starts over (no visits, nothing seen, no config kept); this visit counts as the first.
                dev.pintiv.feedback.ui.Tour.reset()
            } finally {
                UsageAnalytics.resetDone()
            }
        }
        PintivNetwork.reset()
    }

    private fun allExcluded(): Set<String> {
        val remote = PintivNetwork.config?.excludedScreenIds ?: return excluded
        return excluded + remote
    }

    /** The network layer's events, as iOS maps them (the flow doesn't count these itself on the real network). */
    private fun NetEvent.toPintivEvent(): PintivEvent = when (this) {
        NetEvent.SUBMITTED -> PintivEvent.SUBMITTED
        NetEvent.SUBMIT_FAILED -> PintivEvent.SUBMIT_FAILED
        NetEvent.RETRIED -> PintivEvent.RETRIED
        NetEvent.SIGN_IN_STARTED -> PintivEvent.SIGN_IN_STARTED
        NetEvent.SIGN_IN_COMPLETED -> PintivEvent.SIGN_IN_COMPLETED
        NetEvent.SIGN_IN_FAILED -> PintivEvent.SIGN_IN_FAILED
    }

    private val flowHost = object : FeedbackFlow.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun emit(event: PintivEvent) = emit(event, PintivEventProperties.NONE)

        override fun emit(event: PintivEvent, properties: PintivEventProperties) {
            // Queued for pintiv's anonymous usage counts (unless the app opted out), before the app's listeners run, so
            // the flow's state is the event's.
            safely("usage") { UsageAnalytics.record(event, properties) }
            listener?.let { l -> safely("event listener") { l.onEvent(event) } }
            propertiesListener?.let { l -> safely("event listener") { l.onEvent(event, properties) } }
        }

        override fun onFlowClosed() {
            // From "Go to the screen": back on the live app with the pin and its ×.
            EntryFlow.onFlowClosed()
            refreshFloatingButton()
            // A where-to-find tip that's due may show again later.
            dev.pintiv.feedback.ui.Tour.feedbackDidClose()
        }

        override fun resumedActivity(): Activity? = resumed?.get()
    }

    private val entryHost = object : EntryFlow.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun emit(event: PintivEvent) = flowHost.emit(event)

        override fun emit(event: PintivEvent, properties: PintivEventProperties) = flowHost.emit(event, properties)

        override fun resumedActivity(): Activity? = resumed?.get()

        override fun capture(activity: Activity, entry: OpenEntry) = safely("capture") {
            // The chooser's pick or the waiting pin's tap continues an open that asked already: no second wait (the pin
            // comes back at once when nothing opens), but a request when one is due (a pin tapped minutes later).
            PintivNetwork.requestConfig(joinRunning = false, callback = null)
            captureOn(activity, entry)
        }

        override fun allowed(): Boolean = isEnabled && isConfigured && !PintivNetwork.isRemotelyDisabled

        override fun onStateChanged() = refreshFloatingButton()
    }

    private val triggersHost = object : dev.pintiv.feedback.ui.Triggers.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun emit(event: PintivEvent) = flowHost.emit(event)

        override fun allowed(): Boolean = isEnabled && isConfigured && !PintivNetwork.isRemotelyDisabled

        override fun busy(): Boolean = FeedbackFlow.isOpen || EntryFlow.isBusy

        override fun excluded(activity: Activity): Boolean = currentScreenExcluded(activity)

        // The shake's trigger asked for the config already: the open goes on with the newest at once.
        override fun open() {
            safely("usage") { UsageAnalytics.hintEntry("shake") }
            // Always the screen they're on, never asking first (or the config's `entry` on an older server).
            enter(OpenEntry.OPEN, null, asksFresh = false, source = ButtonSource.SHAKE)
        }

        override fun capture(activity: Activity) = safely("capture") {
            // The screenshot prompt's Send: counted as `other` (it isn't the app's button).
            UsageAnalytics.hintEntry("other")
            // The banner's Send continues the screenshot's ask: no second wait, but a request when one is due.
            PintivNetwork.requestConfig(joinRunning = false, callback = null)
            captureOn(activity)
        }

        override fun ensureConfig(done: () -> Unit) {
            askedToOpen = true
            UsageAnalytics.askedToOpen = true
            if (dev.pintiv.feedback.ui.FeaturesEnvironment.override != null) return done()
            if (PintivNetwork.config == null) {
                // The one fetch open() would make, off the main thread; the answer comes back on it.
                PintivNetwork.refreshConfig { main.post { safely("config for trigger") { done() } } }
                return
            }
            // As an open: asks for the config again, 600 ms at most, then the newest config decides.
            // Its own wait: an open() meanwhile isn't turned away.
            val started = configWaits.trigger.run(
                hasConfig = true,
                fetch = { it() },
                fresh = freshConfig(joinRunning = true),
                proceed = { safely("config for trigger") { done() } },
                scope = { PintivNetwork.activeScope },
            )
            if (!started) UiLog.d("trigger ignored: another trigger is waiting for its config")
        }
    }

    private fun currentScreenExcluded(activity: Activity): Boolean =
        OpenRules.isExcluded(screens.current(activity, activity.javaClass.simpleName), allExcluded())

    private fun refreshFloatingButton() {
        onMain {
            // Turned off (here or remotely): the chooser and the pick-a-screen pin go too.
            EntryFlow.refresh()
            val activity = resumed?.get()
            val visible = activity != null && isFloatingButtonEnabled && isEnabled && isConfigured &&
                !PintivNetwork.isRemotelyDisabled && !FeedbackFlow.isOpen && !EntryFlow.isBusy && !currentScreenExcluded(activity)
            // Always the screen they're on, never asking first (or the config's `entry` on an older server).
            FloatingButton.update(activity, visible, recheck = { refreshFloatingButtonIfReady() }) { floatingButtonTapped() }
        }
    }

    /** pintiv's floating button: a Send feedback button of pintiv's own, with no name. */
    private fun floatingButtonTapped() {
        appEntry()
        enter(OpenEntry.OPEN, null, source = ButtonSource.FLOATING_BUTTON)
    }

    /** The deferred re-check: only while the activity's window has its token, so it never loops. */
    private fun refreshFloatingButtonIfReady() {
        val decor = resumed?.get()?.window?.peekDecorView() ?: return
        if (decor.windowToken != null) refreshFloatingButton()
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        val run = Runnable { safely("pintiv") { block() } }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
        } catch (_: Throwable) {
        }
    }

    /** Whether the app is in the foreground, from the activities' starts and stops (main thread). */
    private val foreground = dev.pintiv.feedback.ui.ForegroundTracker()

    /**
     * An activity started. The first after the app was in the background brings it back to the foreground: a config a
     * minute old or more is asked for again then, in the background, within the requests' bounds; nothing before
     * feedback was first asked to open in this process, and nothing without a config.
     */
    private fun onStarted(id: Int) {
        val returned = foreground.onStarted(id)
        if (returned && askedToOpen && isConfigured && isEnabled) PintivNetwork.refreshConfigOnForeground()
        // Offline: saved reports send when the app comes to the foreground.
        if (returned && isConfigured) dev.pintiv.feedback.ui.OfflineOutbox.onForeground()
    }

    private fun onStopped(id: Int, changingConfigurations: Boolean) {
        val wasInForeground = foreground.isInForeground
        foreground.onStopped(id, changingConfigurations)
        // The app went to the background: the usage events waiting are sent now (on the SDK's executor).
        if (wasInForeground && !foreground.isInForeground && !changingConfigurations) {
            UsageAnalytics.appBackgrounded()
            // The app left: a comment held behind the Sent toast uploads now.
            FeedbackFlow.releaseHeldNow()
        }
    }

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            safely("lifecycle") {
                resumed = WeakReference(activity)
                screens.onResumed(activity)
                FeedbackFlow.onActivityResumed(activity)
                EntryFlow.onActivityResumed(activity)
                dev.pintiv.feedback.ui.Triggers.onActivityResumed(activity)
                refreshFloatingButton()
                dev.pintiv.feedback.ui.Tour.onActivityResumed()
            }
        }

        override fun onActivityPaused(activity: Activity) {
            safely("lifecycle") {
                if (resumed?.get() === activity) resumed = null
                FloatingButton.detach()
                EntryFlow.onActivityPaused(activity)
                dev.pintiv.feedback.ui.Triggers.onActivityPaused(activity)
                dev.pintiv.feedback.ui.Tour.onActivityPaused(activity.isChangingConfigurations)
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            safely("lifecycle") {
                if (resumed?.get() === activity) resumed = null
                foreground.onDestroyed(System.identityHashCode(activity))
                FeedbackFlow.onActivityDestroyed(activity)
                EntryFlow.onActivityDestroyed(activity)
                dev.pintiv.feedback.ui.PillPresenter.onActivityDestroyed(activity)
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            // The pins' filter choices come back after process death (the activity's saved state; never a file).
            if (savedInstanceState != null) safely("lifecycle") { dev.pintiv.feedback.ui.PinsSessionStore.restoreFrom(savedInstanceState) }
        }
        override fun onActivityStarted(activity: Activity) {
            safely("lifecycle") { onStarted(System.identityHashCode(activity)) }
            // The screenshot prompt's callback (Android 14+): stored only; it does nothing until a screenshot.
            safely("lifecycle") { if (isConfigured && isEnabled) dev.pintiv.feedback.ui.Triggers.onActivityStarted(activity) }
            // The tour's visits: the first started activity brings the app to the foreground.
            safely("lifecycle") { dev.pintiv.feedback.ui.Tour.onActivityStarted(System.identityHashCode(activity)) }
        }

        override fun onActivityStopped(activity: Activity) {
            safely("lifecycle") { onStopped(System.identityHashCode(activity), activity.isChangingConfigurations) }
            safely("lifecycle") { dev.pintiv.feedback.ui.Triggers.onActivityStopped(activity) }
            safely("lifecycle") { dev.pintiv.feedback.ui.Tour.onActivityStopped(System.identityHashCode(activity), activity.isChangingConfigurations) }
        }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
            safely("lifecycle") { dev.pintiv.feedback.ui.PinsSessionStore.saveTo(outState) }
        }
    }
}
