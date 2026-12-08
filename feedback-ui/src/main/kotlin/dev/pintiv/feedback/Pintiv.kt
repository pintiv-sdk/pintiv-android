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
import dev.pintiv.feedback.ui.draftScope
import dev.pintiv.feedback.ui.safely
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * pintiv's entry point.
 *
 * Call [configure] once, from `Application.onCreate` (or before the first activity resumes): it only stores the
 * settings and registers activity callbacks. Nothing else runs until [open] is called: no capture, no network,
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
     */
    @JvmStatic
    @JvmOverloads
    public fun configure(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost = PintivApiHost.PRODUCTION,
        haptics: Boolean = true,
    ) {
        try {
            Haptics.enabled = haptics
            val app = context.applicationContext as? Application ?: context as? Application
            UiLog.init(app ?: context)
            if (!projectKey.startsWith("pk_")) UiLog.w("the project key should start with pk_")
            this.projectKey = projectKey
            FeedbackFlow.host = flowHost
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
                    EntryFlow.endAll()
                    // The screenshot prompt belongs to the old one too.
                    dev.pintiv.feedback.ui.Triggers.removeBanner(dismissed = false)
                    FeedbackFlow.onScopeChanged(scope)
                    dev.pintiv.feedback.ui.Triggers.onScopeChanged()
                    // A where-to-find tip on show has the old project's words.
                    dev.pintiv.feedback.ui.Tour.onScopeChanged()
                }
                FeedbackFlow.onScopeChanged(scope)
            }
            PintivNetwork.setEventSink { flowHost.emit(it.toPintivEvent()) }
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
     * Opens feedback mode over the current resumed activity: pintiv captures the screen (masked, in memory) and shows
     * it frozen, for the user to pin. Text-only on an excluded screen or when no screenshot can be taken. Does nothing
     * (with a warning in debug builds) when pintiv isn't configured or enabled, or no activity is resumed.
     *
     * When the project's settings ask for it (the dashboard's "Let them choose"), pintiv first shows a chooser: point at
     * something in the app (feedback mode on this screen, or on a screen the person goes to and marks with pintiv's
     * pin), or open the project's ideas board in the browser. The app's code stays the same.
     */
    @JvmStatic
    public fun open() {
        enter(OpenEntry.OPEN, null)
    }

    /**
     * Opens "Go to the screen" at once, for an app's own "Point out something" button: pintiv's pin and its hint (go to
     * the screen, then tap this icon), no sheet. [from] is the app's button: the pin flies from it to its spot; without
     * it, the pin fades in there. The same checks as [open] (configured, enabled, already open, the first settings
     * check); when the project has pins off, it does what [open] does. Main-thread safe; never throws.
     */
    @JvmStatic
    @JvmOverloads
    public fun pointOut(from: View? = null) {
        enter(OpenEntry.POINT_OUT, from)
    }

    /**
     * Opens pin mode on the current screen at once, for an app's own "Pin this screen" button: "Tap anywhere to leave
     * feedback", no sheet, no pintiv pin. [from] is the app's button: pin mode spreads from it and the prompt points at
     * it; without it, pin mode spreads from the middle and the prompt sits at the bottom. The same checks as [open];
     * with pins off, or on a screen excluded from screenshots, it does what [open] does. Main-thread safe; never throws.
     */
    @JvmStatic
    @JvmOverloads
    public fun pinHere(from: View? = null) {
        enter(OpenEntry.PIN_HERE, from)
    }

    /** [open], [pointOut] and [pinHere]: the same checks, then what [entry] asks for. */
    private fun enter(entry: OpenEntry, from: View?) {
        val fromRef = from?.let { WeakReference(it) }
        onMain {
            if (!isEnabled) return@onMain UiLog.w("open ignored: pintiv is disabled")
            if (!isConfigured) return@onMain UiLog.w("open ignored: call Pintiv.configure first")
            // A where-to-find tip on show goes (a tap on T1's anchor that opened feedback counts it done).
            dev.pintiv.feedback.ui.Tour.feedbackWillOpen()
            // The config: fetched on the first open (and when 10 minutes old), never at configure. The first open waits
            // up to 3 s for it (its remote exclusions and off switch), then goes ahead with the app's own settings.
            val started = firstConfig.run(
                hasConfig = PintivNetwork.config != null,
                fetch = { done -> PintivNetwork.refreshConfig { done() } },
                proceed = { safely("open") { openNow(entry, fromRef?.get()?.let { screenRect(it) }) } },
            )
            if (!started) UiLog.d("open ignored: waiting for the first config")
        }
    }

    private val firstConfig by lazy { FirstConfigGate(FeedbackFlow.mainScheduler) }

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
            dev.pintiv.feedback.ui.Triggers.isBannerShowing || firstConfig.isWaiting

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
    private fun openNow(entry: OpenEntry, from: Rect?) {
        // A fresh copy when the one in memory is old (a no-op otherwise); asked before the off-switch check, so a project
        // turned back on is seen again.
        PintivNetwork.refreshConfig(null)
        // The config's tour switches (or its off switch) are kept for this open's tips and the next launches.
        dev.pintiv.feedback.ui.Tour.rememberConfig()
        if (!isEnabled) return UiLog.w("open ignored: pintiv is disabled")
        if (PintivNetwork.isRemotelyDisabled) return UiLog.w("open ignored: feedback is off for this project")
        val activity = resumed?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return UiLog.w("open ignored: no resumed activity")
        }
        if (FeedbackFlow.isOpen) return UiLog.d("open ignored: feedback is already open")
        when (EntryCalls.action(entry, PinsEnvironment.projectPinsOff(), currentScreenExcluded(activity))) {
            // The config's `entry`: the chooser first, or feedback mode at once (today's behavior).
            EntryAction.AS_OPEN -> {
                if (EntryFlow.onOpen(activity, entry)) return
                captureOn(activity, entry)
            }
            EntryAction.POINT_OUT -> EntryFlow.pointOut(activity, from)
            EntryAction.PIN_HERE -> {
                // "Go to the screen" waiting: pinHere is a tap on its pin (feedback mode here); a chooser closes first.
                if (EntryFlow.onPinHere(activity)) return
                captureOn(activity, entry, from)
            }
        }
    }

    /** Feedback mode on [activity], after the same checks as [open]: from `open()`, or from the chooser and its pin. */
    private fun captureOn(activity: Activity, entry: OpenEntry = OpenEntry.OPEN, from: Rect? = null) {
        if (!isEnabled || !isConfigured) return UiLog.w("capture ignored: pintiv is disabled")
        if (PintivNetwork.isRemotelyDisabled) return UiLog.w("capture ignored: feedback is off for this project")
        if (activity.isFinishing || activity.isDestroyed) return UiLog.w("capture ignored: the activity is gone")
        val screen = screens.current(activity, activity.javaClass.simpleName)
        FloatingButton.detach()
        // Every way into feedback mode (the screenshot prompt and the waiting pin too): a where-to-find tip goes.
        dev.pintiv.feedback.ui.Tour.feedbackWillOpen()
        FeedbackFlow.open(activity, OpenRules.isExcluded(screen, allExcluded()), screen, entry, from)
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
        // The composer's kept draft and any open flow go too (main thread), so the next user never sees them.
        onMain {
            EntryFlow.endAll()
            dev.pintiv.feedback.ui.Triggers.reset()
            FeedbackFlow.onReset()
            // The intro tour starts over (no visits, nothing seen, no config kept); this visit counts as the first.
            dev.pintiv.feedback.ui.Tour.reset()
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

        override fun capture(activity: Activity, entry: OpenEntry) = safely("capture") { captureOn(activity, entry) }

        override fun allowed(): Boolean = isEnabled && isConfigured && !PintivNetwork.isRemotelyDisabled

        override fun onStateChanged() = refreshFloatingButton()
    }

    private val triggersHost = object : dev.pintiv.feedback.ui.Triggers.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun emit(event: PintivEvent) = flowHost.emit(event)

        override fun allowed(): Boolean = isEnabled && isConfigured && !PintivNetwork.isRemotelyDisabled

        override fun busy(): Boolean = FeedbackFlow.isOpen || EntryFlow.isBusy

        override fun excluded(activity: Activity): Boolean = currentScreenExcluded(activity)

        override fun open() = this@Pintiv.open()

        override fun capture(activity: Activity) = safely("capture") { captureOn(activity) }

        override fun ensureConfig(done: () -> Unit) {
            if (PintivNetwork.config != null || dev.pintiv.feedback.ui.FeaturesEnvironment.override != null) return done()
            // The one fetch open() would make, off the main thread; the answer comes back on it.
            PintivNetwork.refreshConfig { main.post { safely("config for trigger") { done() } } }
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
            FloatingButton.update(activity, visible, recheck = { refreshFloatingButtonIfReady() }) { open() }
        }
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
                FeedbackFlow.onActivityDestroyed(activity)
                EntryFlow.onActivityDestroyed(activity)
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            // The pins' filter choices come back after process death (the activity's saved state; never a file).
            if (savedInstanceState != null) safely("lifecycle") { dev.pintiv.feedback.ui.PinsSessionStore.restoreFrom(savedInstanceState) }
        }
        override fun onActivityStarted(activity: Activity) {
            // The screenshot prompt's callback (Android 14+): stored only; it does nothing until a screenshot.
            safely("lifecycle") { if (isConfigured && isEnabled) dev.pintiv.feedback.ui.Triggers.onActivityStarted(activity) }
            // The tour's visits: the first started activity brings the app to the foreground.
            safely("lifecycle") { dev.pintiv.feedback.ui.Tour.onActivityStarted(System.identityHashCode(activity)) }
        }

        override fun onActivityStopped(activity: Activity) {
            safely("lifecycle") { dev.pintiv.feedback.ui.Triggers.onActivityStopped(activity) }
            safely("lifecycle") { dev.pintiv.feedback.ui.Tour.onActivityStopped(System.identityHashCode(activity), activity.isChangingConfigurations) }
        }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
            safely("lifecycle") { dev.pintiv.feedback.ui.PinsSessionStore.saveTo(outState) }
        }
    }
}
