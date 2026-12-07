@file:OptIn(PintivInternalApi::class)

package dev.pintiv.feedback

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import dev.pintiv.feedback.net.NetEvent
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.ui.EntryFlow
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

    /**
     * Stores the project's publishable key and the server to send to, and registers activity callbacks. Calling it
     * again replaces both. Use a sandbox key (`pk_test_…`) in development builds.
     *
     * [apiHost] is [PintivApiHost.PRODUCTION] unless given: pass [PintivApiHost.STAGING] in internal builds (see the
     * README). Another key or host starts over: an open feedback flow closes, and no draft, config or sign-in session
     * carries over (each host keeps its own session and installation ID).
     */
    @JvmStatic
    @JvmOverloads
    public fun configure(context: Context, projectKey: String, apiHost: PintivApiHost = PintivApiHost.PRODUCTION) {
        try {
            val app = context.applicationContext as? Application ?: context as? Application
            UiLog.init(app ?: context)
            if (!projectKey.startsWith("pk_")) UiLog.w("the project key should start with pk_")
            this.projectKey = projectKey
            FeedbackFlow.host = flowHost
            EntryFlow.host = entryHost
            // Stores the key and host only: the network starts at the first open().
            PintivNetwork.configure(app ?: context, projectKey, apiHost.netHost)
            // Drafts are kept under the key and the server the network uses: another of either drops them. Read on the
            // main thread when it runs, so the last change wins whichever threads configure() was called from.
            onMain {
                val scope = PintivNetwork.activeScope ?: draftScope(this.projectKey.orEmpty(), null)
                // Another key or host: the chooser and the pick-a-screen pin belong to the old one.
                if (scope != FeedbackFlow.scope) EntryFlow.endAll()
                FeedbackFlow.onScopeChanged(scope)
            }
            PintivNetwork.setEventSink { flowHost.emit(it.toPintivEvent()) }
            PintivNetwork.setConfigListener { refreshFloatingButton() }
            if (app != null && registered.compareAndSet(false, true)) {
                app.registerActivityLifecycleCallbacks(callbacks)
            }
            // configure() called from a resumed activity: track it now.
            if (context is Activity && resumed == null && !context.isFinishing) resumed = WeakReference(context)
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
        onMain {
            if (!isEnabled) return@onMain UiLog.w("open ignored: pintiv is disabled")
            if (!isConfigured) return@onMain UiLog.w("open ignored: call Pintiv.configure first")
            // The config: fetched on the first open (and when 10 minutes old), never at configure. The first open waits
            // up to 3 s for it (its remote exclusions and off switch), then goes ahead with the app's own settings.
            val started = firstConfig.run(
                hasConfig = PintivNetwork.config != null,
                fetch = { done -> PintivNetwork.refreshConfig { done() } },
                proceed = { safely("open") { openNow() } },
            )
            if (!started) UiLog.d("open ignored: waiting for the first config")
        }
    }

    private val firstConfig by lazy { FirstConfigGate(FeedbackFlow.mainScheduler) }

    /** Opens feedback over the resumed activity, once the config question is settled. Main thread. */
    private fun openNow() {
        // A fresh copy when the one in memory is old (a no-op otherwise); asked before the off-switch check, so a project
        // turned back on is seen again.
        PintivNetwork.refreshConfig(null)
        if (!isEnabled) return UiLog.w("open ignored: pintiv is disabled")
        if (PintivNetwork.isRemotelyDisabled) return UiLog.w("open ignored: feedback is off for this project")
        val activity = resumed?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return UiLog.w("open ignored: no resumed activity")
        }
        // The config's `entry`: the chooser first, or feedback mode at once (today's behavior).
        if (EntryFlow.onOpen(activity)) return
        captureOn(activity)
    }

    /** Feedback mode on [activity], after the same checks as [open]: from `open()`, or from the chooser and its pin. */
    private fun captureOn(activity: Activity) {
        if (!isEnabled || !isConfigured) return UiLog.w("capture ignored: pintiv is disabled")
        if (PintivNetwork.isRemotelyDisabled) return UiLog.w("capture ignored: feedback is off for this project")
        if (activity.isFinishing || activity.isDestroyed) return UiLog.w("capture ignored: the activity is gone")
        val screen = screens.current(activity, activity.javaClass.simpleName)
        FloatingButton.detach()
        FeedbackFlow.open(activity, OpenRules.isExcluded(screen, allExcluded()), screen)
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
            FeedbackFlow.onReset()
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

        override fun emit(event: PintivEvent) {
            val l = listener ?: return
            safely("event listener") { l.onEvent(event) }
        }

        override fun onFlowClosed() = refreshFloatingButton()

        override fun resumedActivity(): Activity? = resumed?.get()
    }

    private val entryHost = object : EntryFlow.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun emit(event: PintivEvent) = flowHost.emit(event)

        override fun resumedActivity(): Activity? = resumed?.get()

        override fun capture(activity: Activity) = safely("capture") { captureOn(activity) }

        override fun allowed(): Boolean = isEnabled && isConfigured && !PintivNetwork.isRemotelyDisabled

        override fun onStateChanged() = refreshFloatingButton()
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
                refreshFloatingButton()
            }
        }

        override fun onActivityPaused(activity: Activity) {
            safely("lifecycle") {
                if (resumed?.get() === activity) resumed = null
                FloatingButton.detach()
                EntryFlow.onActivityPaused(activity)
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            safely("lifecycle") {
                if (resumed?.get() === activity) resumed = null
                FeedbackFlow.onActivityDestroyed(activity)
                EntryFlow.onActivityDestroyed(activity)
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }
}
