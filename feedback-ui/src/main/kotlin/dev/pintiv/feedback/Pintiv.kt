@file:OptIn(PintivInternalApi::class, dev.pintiv.feedback.core.PintivDebugApi::class)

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
import dev.pintiv.feedback.ui.safelyOr
import dev.pintiv.feedback.ui.UiFailSafe
import dev.pintiv.feedback.core.PintivFailSafe
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * pintiv's entry point.
 *
 * Call [configure] once, from `Application.onCreate` (or before the first activity resumes): it only stores the
 * settings and registers activity callbacks. Nothing else runs until [feedback] is called: no capture, no network,
 * no thread. Every method may be called from any thread, never throws, and does its UI work on the main thread.
 *
 * An error inside pintiv never reaches the app: pintiv's UI closes and the floating button hides until the app
 * restarts, and (unless `configure`'s `diagnostics` is false) pintiv is told, with the SDK and Android versions only.
 * See "When pintiv itself hits an error" in the install guide.
 */
public object Pintiv {
    private val main = Handler(Looper.getMainLooper())

    init {
        // pintiv's own errors stay inside pintiv: reported (unless off) and the UI shut down at the first one.
        try {
            UiFailSafe.install()
            UiFailSafe.shutDown = { failSafeShutDown() }
        } catch (_: Throwable) {
        }
    }
    private val registered = AtomicBoolean(false)

    @Volatile
    private var projectKey: String? = null

    @Volatile
    private var resumed: WeakReference<Activity>? = null

    private val screens = ScreenNames(
        isOwn = { ScreenNames.isPintivActivity(it) },
        isGone = { (it as? Activity)?.let { a -> a.isDestroyed || a.isFinishing } ?: false },
    )

    @Volatile
    private var excluded: Set<String> = emptySet()

    @Volatile
    private var theme: PintivTheme = PintivTheme.DEFAULT

    /** Who receives the flow's events: [onEvent]'s and [onEventWithProperties]'s listeners and the wrappers' added ones. */
    private val eventListeners = PintivEventListeners()

    /** `configure`'s `apiHost`. */
    @Volatile
    private var apiHost: PintivApiHost = PintivApiHost.PRODUCTION

    /** `configure`'s `build`: null before the first call. */
    @Volatile
    private var build: PintivBuild? = null

    /** `configure`'s `usageAnalytics`. */
    @Volatile
    private var usageAnalytics: Boolean = true

    /** What `configure` keeps between calls, under one lock (see [ConfigureSettings]). */
    private val settings = dev.pintiv.feedback.ui.ConfigureSettings()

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
     *
     * [diagnostics] (on by default): whether the SDK tells pintiv when it hits an error of its own (the SDK and Android
     * versions, the error's type, the part of pintiv it happened in and pintiv's own code lines; never a message,
     * nothing about the app, the device or the person), once per error per app process, at most 10 a process. Pass
     * `false` to send none. Either way, such an error stays inside pintiv: whatever pintiv shows closes and the floating
     * button hides until the app restarts, instead of the app crashing. See "When pintiv itself hits an error" in the
     * install guide.
     *
     * [build] is [PintivBuild.AUTOMATIC] unless given: pass [PintivBuild.TESTING] in the builds you give testers on the
     * production host (a Play testing track), never in the build everyone installs (see the README's "Testing builds on
     * production"). Like [apiHost], each call says it: a call that leaves it out is [PintivBuild.AUTOMATIC]. Another
     * value with the same key and host keeps the open flow, the draft and the session, and applies from that call on.
     *
     * An option left out (null) keeps what an earlier `configure` set: a second call without `usageAnalytics`,
     * `haptics` or `diagnostics` never undoes an opt-out. From Java, the overloads without them do the same.
     */
    @JvmStatic
    @JvmSynthetic
    @JvmName("configureWithOptions")
    public fun configure(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost = PintivApiHost.PRODUCTION,
        haptics: Boolean? = null,
        usageAnalytics: Boolean? = null,
        diagnostics: Boolean? = null,
        build: PintivBuild = PintivBuild.AUTOMATIC,
    ) {
        configureNow(context, projectKey, apiHost, haptics, usageAnalytics, diagnostics, build)
    }

    /**
     * Binary compatibility only: 0.5.0's Kotlin `configure(…)` with options (before `build`). An app built against 0.5.0
     * still links (this and its `configureWithOptions$default`), with [PintivBuild.AUTOMATIC]. Not callable from source.
     */
    @JvmStatic
    @JvmSynthetic
    @JvmName("configureWithOptions")
    @Deprecated("Binary compatibility with 0.5.0 only.", level = DeprecationLevel.HIDDEN)
    public fun configure050(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost = PintivApiHost.PRODUCTION,
        haptics: Boolean? = null,
        usageAnalytics: Boolean? = null,
        diagnostics: Boolean? = null,
    ) {
        configureNow(context, projectKey, apiHost, haptics, usageAnalytics, diagnostics)
    }

    private fun configureNow(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost,
        haptics: Boolean?,
        usageAnalytics: Boolean?,
        diagnostics: Boolean? = null,
        build: PintivBuild = PintivBuild.AUTOMATIC,
    ) {
        // First, so an error inside configure itself already follows the app's choice. Left out: an earlier choice stays.
        // Guarded too: a call that can't link (a pintiv-net of another version) stays inside pintiv.
        if (diagnostics != null) safely("configure diagnostics") { PintivNetwork.setDiagnosticsEnabled(diagnostics) }
        try {
            PintivFailSafe.checkFault("configure")
            val app = context.applicationContext as? Application ?: context as? Application
            UiLog.init(app ?: context)
            if (!projectKey.startsWith("pk_")) UiLog.w("the project key should start with pk_")
            FeedbackFlow.host = flowHost
            // feedback-compose's `Modifier.pintivFeedbackButton`: a tap there is a feedback() call (stored only).
            dev.pintiv.feedback.core.PintivFeedbackButtons.handler = { bounds, placement -> feedbackFrom(bounds, placement) }
            EntryFlow.host = entryHost
            dev.pintiv.feedback.ui.Triggers.host = triggersHost
            // App Review (tester builds): the hooks only. It starts after a config that says so, once feedback was asked
            // to open in this launch; never at configure.
            dev.pintiv.feedback.ui.BuildReview.host = buildReviewHost
            // "Is this fixed for you?": only the hook here; an ask comes with a config, never at launch.
            dev.pintiv.feedback.ui.FixAsks.host = fixAskHost
            dev.pintiv.feedback.ui.BuildReview.appContext = app ?: context.applicationContext ?: context
            // One lock for the whole read-compare-write: two calls at once agree on whether the project changed, and the
            // key stored here is the network's, in the same order.
            var testerChanged = false
            settings.apply(projectKey, apiHost, haptics, usageAnalytics) { applied ->
                Haptics.enabled = applied.haptics
                this.usageAnalytics = applied.usageAnalytics
                UsageAnalytics.settingsChanged(applied.usageAnalytics, isEnabled)
                // Where users may get stuck: its host (stored only), and off at once when usage counts are.
                dev.pintiv.feedback.ui.StuckSignals.host = stuckHost
                // Another key or host: nothing is counted until the old one's flows are gone (below, on the main thread).
                this.apiHost = apiHost
                // Another PintivBuild: every request from here on carries it (the key, host and session stay).
                val wasTester = if (this.build != null) PintivNetwork.isTester() else null
                this.build = build
                if (applied.switching) UsageAnalytics.switchStarted()
                this.projectKey = projectKey
                // Stores the key, host and build only: the network starts at the first open().
                PintivNetwork.configure(app ?: context, projectKey, apiHost.netHost, build.testing)
                testerChanged = dev.pintiv.feedback.ui.ConfigureSettings.stopsAppReview(applied.switching, wasTester, PintivNetwork.isTester())
            }
            // The same project and server, and a build that stops or starts being a tester's: App Review's recording (if
            // any) was decided for the old one, so it stops; the next config (asked again) decides. Nothing else keeps
            // the build. (Another key or server stops it below anyway.)
            if (testerChanged) onMain { dev.pintiv.feedback.ui.BuildReview.stop() }
            // Drafts are kept under the key and the server the network uses: another of either drops them. Read on the
            // main thread when it runs, so the last change wins whichever threads configure() was called from.
            onMain {
                val scope = PintivNetwork.activeScope ?: draftScope(this.projectKey.orEmpty(), null)
                // The last config's settings for this project and server: read off the main thread, used until this
                // launch's config is in memory (the remote off switch, excluded screens, privacy, the triggers).
                safely("last settings") {
                    dev.pintiv.feedback.ui.LastSettings.onLoaded = {
                        safely("last settings loaded") {
                            refreshFloatingButton()
                            dev.pintiv.feedback.ui.Triggers.refreshShake()
                            dev.pintiv.feedback.ui.Triggers.refreshScreenCaptureCallbacks()
                        }
                    }
                    dev.pintiv.feedback.ui.LastSettings.load(app ?: context.applicationContext ?: context, scope)
                }
                // Another key or host: the chooser and the pick-a-screen pin belong to the old one.
                if (scope != FeedbackFlow.scope) {
                    // A switch from an earlier key or host in this process (not the launch's first configure).
                    val switchedFromAnother = FeedbackFlow.scope != null
                    // What the old one's teardown sets off isn't counted for the new one (the usage events waiting
                    // were dropped with the switch).
                    UsageAnalytics.dropping {
                        // An open waiting for the old project's config never opens with it.
                        configWaits.drop()
                        EntryFlow.endAll()
                        // The screenshot feedback prompt belongs to the old one too.
                        dev.pintiv.feedback.ui.Triggers.removeBanner(dismissed = false)
                        FeedbackFlow.onScopeChanged(scope)
                        dev.pintiv.feedback.ui.Triggers.onScopeChanged()
                        // A where-to-find tip on show has the old project's words.
                        dev.pintiv.feedback.ui.Tour.onScopeChanged()
                        // The old project's Branding never colors the new one's UI.
                        dev.pintiv.feedback.ui.BrandingEnvironment.clear()
                        dev.pintiv.feedback.ui.LiveConfig.clear()
                        // Where users may get stuck: the counts were the old one's (dropped; the next look decides). Not at
                        // the launch's first configure: the counts kept from earlier launches are this project's (the
                        // look keeps only the current project's and API's days).
                        if (switchedFromAnother) dev.pintiv.feedback.ui.StuckSignals.projectChanged()
                        // App Review records for one project and server: the next config decides for the new one. The old
                        // one's saved screens stay (sent only under it again) until their 7 days are up.
                        dev.pintiv.feedback.ui.BuildReview.stop()
                        // "Is this fixed for you?": the old project's ask (held or on screen) goes; its saved answers
                        // stay, sent only under it again.
                        dev.pintiv.feedback.ui.FixAsks.reset(clearSaved = false)
                    }
                }
                // Usage counts off (or pintiv turned off): Where users may get stuck stops, its unsent counts dropped.
                dev.pintiv.feedback.ui.StuckSignals.settingsChanged()
                FeedbackFlow.onScopeChanged(scope)
                UsageAnalytics.switchDone()
            }
            PintivNetwork.setEventSink { e -> safely("network event") { flowHost.emit(e.toPintivEvent(), e.properties()) } }
            // Offline: reports saved with no connection send themselves (the network back, the app in the foreground for
            // 3 s, feedback opening: `outboxGate`). Here only the hooks are set: nothing looks at the folder at launch.
            dev.pintiv.feedback.ui.Connectivity.appContext = app ?: context.applicationContext ?: context
            PintivNetwork.setOutboxEventSink { e -> safely("outbox event") { dev.pintiv.feedback.ui.OfflineOutbox.onEvent(e) } }
            dev.pintiv.feedback.ui.OfflineOutbox.emit = { e, p -> flowHost.emit(e, p) }
            dev.pintiv.feedback.ui.OfflineOutbox.isAppInFront = { foreground.isInForeground }
            // Consent withdrawn (`isEnabled = false`): saved reports aren't sent either. (Only the hook: the
            // launch gate below decides when saved reports are first looked for.)
            dev.pintiv.feedback.ui.OfflineOutbox.isAllowed = { isEnabled }
            PintivNetwork.setConfigListener { config -> safely("config listener") { configArrived(config) } }
            if (app != null && registered.compareAndSet(false, true)) {
                app.registerActivityLifecycleCallbacks(callbacks)
            }
            // configure() called from a resumed activity: track it now.
            if (context is Activity && resumed == null && !context.isFinishing) {
                resumed = WeakReference(context)
                // A late configure(): the app's session started before the callbacks; it counts from here.
                onMain { dev.pintiv.feedback.ui.FixAsks.sessionStartedIfUnknown() }
            }
            // The change signal waits only in the foreground: a configure() made while an activity is already started
            // or resumed (tracked just above) says so now; later the activities' starts, resumes and stops do.
            onMain { syncChangeSignal() }
            // The saved reports' wait starts here too (a timer only): configure() may come after the app's first activity
            // started (a late configure, from any context), and that start was before the callbacks. An activity's start,
            // when it comes, starts it again; with no activity in the foreground when it ends, nothing is looked at.
            onMain { outboxGate.onForeground() }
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
            dev.pintiv.feedback.ui.failed("configure", t)
        }
    }

    /** [configure] with the production host, and the options as an earlier call set them (on by default). */
    @JvmStatic
    public fun configure(context: Context, projectKey: String) {
        configureNow(context, projectKey, PintivApiHost.PRODUCTION, null, null)
    }

    /** [configure] with [apiHost], and the options as an earlier call set them (on by default). */
    @JvmStatic
    public fun configure(context: Context, projectKey: String, apiHost: PintivApiHost) {
        configureNow(context, projectKey, apiHost, null, null)
    }

    /** [configure] with [haptics], and `usageAnalytics` as an earlier call set it (on by default). */
    @JvmStatic
    public fun configure(context: Context, projectKey: String, apiHost: PintivApiHost, haptics: Boolean) {
        configureNow(context, projectKey, apiHost, haptics, null)
    }

    /**
     * Binary compatibility only: 0.4.0's `configure(…)` with defaults (`@JvmOverloads`, `Boolean` options) compiled a
     * Kotlin call leaving any argument out to this static method. An app built against 0.4.0 still links; an option it
     * left out (its bit in [mask]) keeps what an earlier call set, as the new `configure` does. Not callable from source.
     */
    @JvmStatic
    @JvmName("configure\$default")
    @Deprecated("Binary compatibility with 0.4.0 only.", level = DeprecationLevel.HIDDEN)
    public fun configureDefaultBridge(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost?,
        haptics: Boolean,
        usageAnalytics: Boolean,
        mask: Int,
        @Suppress("UNUSED_PARAMETER") marker: Any?,
    ) {
        val host = if (mask and 4 != 0 || apiHost == null) PintivApiHost.PRODUCTION else apiHost
        configureNow(context, projectKey, host, if (mask and 8 != 0) null else haptics, if (mask and 16 != 0) null else usageAnalytics)
    }

    /** [configure] with both options given, and `diagnostics` as an earlier call set it (on by default). */
    @JvmStatic
    public fun configure(context: Context, projectKey: String, apiHost: PintivApiHost, haptics: Boolean, usageAnalytics: Boolean) {
        configureNow(context, projectKey, apiHost, haptics, usageAnalytics)
    }

    /** [configure] with [apiHost] and [build], and the options as an earlier call set them (on by default). */
    @JvmStatic
    public fun configure(context: Context, projectKey: String, apiHost: PintivApiHost, build: PintivBuild) {
        configureNow(context, projectKey, apiHost, null, null, null, build)
    }

    /** [configure] with every option and [build] given (`diagnostics` false: no error reports). */
    @JvmStatic
    public fun configure(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost,
        haptics: Boolean,
        usageAnalytics: Boolean,
        diagnostics: Boolean,
        build: PintivBuild,
    ) {
        configureNow(context, projectKey, apiHost, haptics, usageAnalytics, diagnostics, build)
    }

    /** [configure] with every option given (`diagnostics` false: no error reports). */
    @JvmStatic
    public fun configure(
        context: Context,
        projectKey: String,
        apiHost: PintivApiHost,
        haptics: Boolean,
        usageAnalytics: Boolean,
        diagnostics: Boolean,
    ) {
        configureNow(context, projectKey, apiHost, haptics, usageAnalytics, diagnostics)
    }

    /**
     * For pintiv's own wrapper SDKs (Kotlin Multiplatform, and the others as they come), never for apps: names the SDK
     * wrapping this one, so every request's `User-Agent` names it first (`pintiv-kmp/0.1.0 pintiv-android/0.6.1`) and
     * the config, events and stuck-signal requests send its platform and version (the API's "Wrappers"), as the iOS SDK's
     * `identifyWrapper` does. [platform] is the spec's key (`react_native`, `flutter`, `capacitor` or `kmp`) and
     * [version] the wrapper's (a version the API's events route takes: `0.1.0`, `1.2.0-beta.1`, at most 32 characters);
     * anything else is ignored (with a warning in debug
     * builds) and leaves the wrapper as it was. A native app never calls it, and its requests are unchanged.
     *
     * Only stores the value: safe from any thread, and it never throws. Returns whether it was taken.
     */
    @JvmStatic
    @PintivWrapperApi
    public fun identifyWrapper(platform: String, version: String): Boolean = safelyOr("identify wrapper", false) {
        val wrapper = dev.pintiv.feedback.net.PintivWrapper.of(platform, version)
        if (wrapper == null) {
            UiLog.w("identifyWrapper: not a wrapper pintiv knows; ignored")
            false
        } else {
            dev.pintiv.feedback.net.PintivWrapper.current = wrapper
            true
        }
    }

    /**
     * For pintiv's own wrapper SDKs (React Native), never for apps: the wrapper's development build
     * owns the shake gesture (React Native's dev menu), so pintiv's shake to report stays off while [owns] is true, and
     * the tour's tips don't mention it. Safe from any thread (applied on the main thread); never throws.
     */
    @JvmStatic
    @PintivWrapperApi
    public fun setWrapperOwnsShake(owns: Boolean) {
        try {
            onMain {
                safely("wrapper shake") {
                    dev.pintiv.feedback.ui.WrapperShake.ownedByHost = owns
                    dev.pintiv.feedback.ui.Triggers.refreshShake()
                }
            }
        } catch (_: Throwable) {
            // Dropped.
        }
    }

    /**
     * For pintiv's own wrapper SDKs (React Native), never for apps: a pin's anchor for a view with no
     * resource ID. [provider] names it (React Native's `testID`, else its `nativeID`) or returns null. It's called on
     * the main thread while a pin drops, once per view without a resource name, so it must only read the view's tags;
     * a name that reads as content isn't used. Under a provider, an identified view at or above the scroll view a pin
     * is in isn't its target (the row's path inside the scroll view is), as the iOS SDK does. Null removes it.
     */
    @JvmStatic
    @PintivWrapperApi
    @OptIn(dev.pintiv.feedback.core.PintivCaptureInternalApi::class)
    public fun setAnchorIdentifierProvider(provider: ((View) -> String?)?) {
        dev.pintiv.feedback.core.WrapperAnchors.identifier = provider
    }

    /** Whether [configure] has been called. */
    @JvmStatic
    public val isConfigured: Boolean get() = projectKey != null

    /** The project key in use (Sample feedback checks that it's a sandbox key); null before [configure]. */
    internal val currentProjectKey: String? get() = projectKey

    /**
     * When false, nothing is sent from then on (comments, comments still held for Undo, replies, reactions, upvotes,
     * similar-feedback text, error reports, usage counts: the network refuses each request before it's made), an open
     * feedback screen closes with any tip, banner or prompt, [open] does nothing and the floating button is hidden. A
     * comment being written is kept on the device, and comments held for Undo are saved there for their sender; reports
     * saved on the device aren't sent (they wait, and expire after 7 days as ever). Use it to withdraw consent. True by
     * default.
     */
    @JvmStatic
    @Volatile
    public var isEnabled: Boolean = true
        set(value) {
            // One at a time (an app may set it from several threads): the network's switch always ends as this one.
            val changed = synchronized(enabledLock) {
                val c = field != value
                field = value
                // First, before anything else: the network refuses every request from this moment on.
                try {
                    dev.pintiv.feedback.net.HostConsent.isWithdrawn = !value
                } catch (_: Throwable) {
                }
                // Off: whom the comments held for Undo belong to, taken now on the caller's thread (an identify
                // right after, from the same thread, never takes them over).
                if (!value) {
                    offTicket = try {
                        PintivNetwork.senderSnapshot()
                    } catch (_: Throwable) {
                        -1
                    }
                }
                c
            }
            safely("set enabled") { enabledChanged(value, changed) }
        }

    private val enabledLock = Any()

    /** The sender snapshot taken when `isEnabled` last went false ([consentWithdrawn] keeps held comments for them). */
    @Volatile
    private var offTicket: Int = -1

    /**
     * While true, pintiv shows nothing on its own: no "Is this fixed for you?", no tip pointing at the app's feedback
     * button, no screenshot feedback prompt, no "saved feedback sent" pill. What the person opens still opens, the
     * floating button stays, sending and usage counts go on, and nothing is deleted; a card already open stays open.
     * Set it back to false and a held "Is this fixed for you?" shows a second later, if nothing else is in the way.
     * False by default, and never kept: each launch starts at false. Set it around a screen that shouldn't be
     * interrupted (a purchase, onboarding); pintiv already waits by itself while the app shows a dialog or a bottom
     * sheet, or the keyboard is up.
     */
    @JvmStatic
    public var holdsPrompts: Boolean
        get() = dev.pintiv.feedback.ui.PromptHold.held
        set(value) {
            safely("set holds prompts") {
                dev.pintiv.feedback.ui.PromptHold.set(value, onMain = { r -> onMain { r.run() } }) { newest -> holdChanged(newest) }
            }
        }

    /** `holdsPrompts` set (main thread, the newest value): let go, the held ask and the tip look again. Holding closes nothing. */
    private fun holdChanged(held: Boolean) {
        safely("fix ask hold") { dev.pintiv.feedback.ui.FixAsks.holdChanged(held) }
        if (!held) safely("tour hold") { dev.pintiv.feedback.ui.Tour.evaluate() }
    }

    /**
     * Whether pintiv's change signal may wait now, told to the network (memory only, cheap; main thread): configured,
     * enabled (`isEnabled` false stops it: nothing is sent), not shut down by the fail-safe, and the app in the
     * foreground (an activity started, or one resumed that a late configure() saw). The network waits only with a
     * config allowing it in memory.
     */
    internal fun changeSignalAllowed(): Boolean =
        isConfigured && isEnabled && !PintivFailSafe.isTripped && (foreground.isInForeground || resumed?.get() != null)

    private fun syncChangeSignal() {
        PintivNetwork.setInForeground(changeSignalAllowed())
    }

    private fun enabledChanged(value: Boolean, changed: Boolean) {
            // Off: the usage events waiting are dropped, and none are queued until it's on again. (The switch as it is
            // now: another thread may have set it again since.)
            UsageAnalytics.settingsChanged(usageAnalytics, isEnabled)
            refreshFloatingButton()
            onMain {
                // A newer setting came since (from another thread): its own turn applies it, this one is stale.
                if (value != isEnabled) return@onMain
                // Off: the change signal's request is cancelled and nothing more is asked; on again, it may wait.
                syncChangeSignal()
                dev.pintiv.feedback.ui.Triggers.refreshShake()
                // Off: Android's screenshot detection is unregistered; on again, it follows the prompt's setting.
                safely("screenshot callbacks") { dev.pintiv.feedback.ui.Triggers.refreshScreenCaptureCallbacks() }
                // Off: Where users may get stuck stops and drops its unsent counts (on again: from the next look).
                safely("stuck signals") { dev.pintiv.feedback.ui.StuckSignals.settingsChanged() }
                // Off: a flush under way stops after the report on its way; on again: what waits is sent.
                // Only on a real change (an app setting it to true at launch changes nothing).
                if (changed && isConfigured) {
                    safely("outbox enabled") { dev.pintiv.feedback.ui.OfflineOutbox.enabledChanged(value) }
                }
                // App Review: off stops it at once (nothing captured or sent); on again, the config in memory decides.
                if (changed) {
                    if (value) dev.pintiv.feedback.ui.BuildReview.refresh(askedToOpen) else dev.pintiv.feedback.ui.BuildReview.stop()
                }
                // "Is this fixed for you?": off drops the ask held or shown, and no saved answer is sent until it's on.
                if (changed && !value) safely("fix ask") { dev.pintiv.feedback.ui.FixAsks.reset(clearSaved = false) }
                // Off: whatever of pintiv's is on screen closes now, and nothing of it is sent (the network refuses too).
                if (!value) consentWithdrawn()
            }
    }

    /**
     * `isEnabled` set to false (main thread): an open feedback screen closes (a comment being written is kept on the
     * device; one held for Undo or queued is saved for its sender, unsent while off), and so do the chooser, My
     * feedback, the pick-a-screen pin, an open waiting for its config, the screenshot prompt and the where-to-find tip.
     */
    private fun consentWithdrawn() {
        val ticket = offTicket
        safely("off: waits") { configWaits.drop() }
        safely("off: entry") { EntryFlow.endAll() }
        safely("off: feedback") { FeedbackFlow.onConsentWithdrawn(ticket) }
        safely("off: banner") { dev.pintiv.feedback.ui.Triggers.removeBanner(dismissed = false) }
        safely("off: tip") { dev.pintiv.feedback.ui.Tour.turnedOff() }
    }

    /** Shows the floating "Send feedback" button on every screen that isn't excluded. Off by default. */
    @JvmStatic
    @Volatile
    public var isFloatingButtonEnabled: Boolean = false
        set(value) {
            field = value
            safely("floating button enabled") { refreshFloatingButton() }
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
     * - **Ask first?** A short menu first: "Point out something" (which then does the above) and, with an Ideas board
     *   URL, "Explore ideas".
     *
     * The settings come with the config this call asks for (3 seconds at most the first time, 600 ms after that, off the
     * main thread; the same request every open makes, which tells the server the button's name). A server without these
     * settings: what [open] did before (the dashboard's "Let them choose"). With pins off, a button that doesn't ask first
     * opens feedback mode on this screen. The same checks as before: configured, enabled, not already open.
     * Main-thread safe; never throws.
     */
    @JvmStatic
    @JvmOverloads
    public fun feedback(from: View? = null, placement: String? = null): Unit = safely("feedback") {
        appEntry()
        val name = try {
            EntryCalls.validPlacement(placement)
        } catch (_: Throwable) {
            null
        }
        enter(EntryCalls.entryFor(name), from, source = ButtonSource.APP, placement = name)
    }

    /** [feedback] from a Compose button (`Modifier.pintivFeedbackButton`): its [bounds] on screen instead of a view. */
    private fun feedbackFrom(bounds: Rect?, placement: String?): Unit = safely("compose feedback button") {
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
    public fun open(): Unit = safely("open") {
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
    public fun pointOut(from: View? = null): Unit = safely("point out") {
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
    public fun pinHere(from: View? = null): Unit = safely("pin here") {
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
            if (PintivFailSafe.isTripped) return@onMain UiLog.w("open ignored: pintiv hit an error of its own (off until the app restarts)")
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
                proceed = { safely("open") { openCountingShake(entry, fromRef?.get()?.let { screenRect(it) } ?: bounds, source, placement) } },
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
        // reset()'s flag and whether shake is off are in the same file: read on the tour's launch read, so neither
        // configure nor the first screen starts a thread for them.
        val shakeRead = dev.pintiv.feedback.ui.Triggers.shakeMemoryLaunchRead(context)
        t.store = dev.pintiv.feedback.ui.SettingsTourStore(context) {
            PintivNetwork.loadResetFlag()
            shakeRead?.invoke()
        }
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
        override fun allowed(): Boolean = isEnabled && isConfigured && !remotelyOff() && !PintivFailSafe.isTripped

        override fun pintivUiShowing(): Boolean = FeedbackFlow.isOpen || EntryFlow.isBusy ||
            dev.pintiv.feedback.ui.Triggers.isBannerShowing || configWaits.isWaiting || dev.pintiv.feedback.ui.FixAsks.isShowing

        override fun currentScope(): String? = PintivNetwork.activeScope ?: draftScope(projectKey.orEmpty(), null)

        override fun readConfig(): dev.pintiv.feedback.ui.TourConfigReading =
            dev.pintiv.feedback.ui.TourOverrides.readConfig?.invoke() ?: dev.pintiv.feedback.ui.TourOverrides.networkReading()

        override fun keyboardShowing(): Boolean = dev.pintiv.feedback.ui.PromptHold.keyboardShowing(resumed?.get())

        override fun promptsHeld(): Boolean = dev.pintiv.feedback.ui.PromptHold.held

        // Only while no pintiv UI shows (checked first): pintiv's own dialogs take the focus too.
        override fun appUiOver(): Boolean = resumed?.get()?.let { !it.hasWindowFocus() } == true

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

    /**
     * [openNow], once the config question is settled. A shake's open is counted here (`shakeOpened`), once, when it
     * opened feedback: the overlay, the chooser or "Go to the screen" (each is open when [openNow] returns). Main thread.
     */
    private fun openCountingShake(entry: OpenEntry, from: Rect?, source: ButtonSource?, placement: String?) {
        dev.pintiv.feedback.ui.ShakeOpenCount.open(
            shake = source == ButtonSource.SHAKE,
            // Not "Is this fixed for you?" (the shake's busy check has it): openNow opens nothing while it shows.
            busy = { FeedbackFlow.isOpen || EntryFlow.isBusy },
            open = { openNow(entry, from, source, placement) },
            count = { flowHost.emit(PintivEvent.SHAKE_OPENED) },
        )
    }

    /** Opens feedback over the resumed activity, once the config question is settled. Main thread. */
    private fun openNow(entry: OpenEntry, from: Rect?, source: ButtonSource? = null, placement: String? = null) {
        // The newest config decides from here (the open asked for it again, so a project turned back on is seen too).
        // The config's tour switches (or its off switch) are kept for this open's tips and the next launches.
        dev.pintiv.feedback.ui.Tour.rememberConfig()
        // Branding (theme and accent colors) from that config, for every screen of this open; not while one is open.
        if (PintivFailSafe.isTripped) return UiLog.w("open ignored: pintiv hit an error of its own (off until the app restarts)")
        if (!FeedbackFlow.isOpen) dev.pintiv.feedback.ui.BrandingEnvironment.refresh()
        if (!isEnabled) return UiLog.w("open ignored: pintiv is disabled")
        if (remotelyOff()) return UiLog.w("open ignored: feedback is off for this project")
        // Never pin mode under "Is this fixed for you?" (the card is answered or put off first).
        if (dev.pintiv.feedback.ui.FixAsks.isShowing) return UiLog.d("open ignored: \"Is this fixed for you?\" is showing")
        val activity = resumed?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return UiLog.w("open ignored: no resumed activity")
        }
        if (FeedbackFlow.isOpen) return UiLog.d("open ignored: feedback is already open")
        // Offline: pintiv opening (the chooser included) sends what waits.
        outboxGate.onFeedbackOpened()
        // App Review: an open (with the config it asked for) may start it in a tester build.
        dev.pintiv.feedback.ui.BuildReview.refresh(hasOpened = true)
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
        if (!isEnabled || !isConfigured || PintivFailSafe.isTripped) return UiLog.w("capture ignored: pintiv is disabled")
        if (remotelyOff()) return UiLog.w("capture ignored: feedback is off for this project")
        if (activity.isFinishing || activity.isDestroyed) return UiLog.w("capture ignored: the activity is gone")
        // Branding from the newest config for this open: every way into feedback mode (the screenshot feedback prompt's
        // Send too).
        if (!FeedbackFlow.isOpen) dev.pintiv.feedback.ui.BrandingEnvironment.refresh()
        // Offline: every way into feedback mode sends what waits (the screenshot feedback prompt and the waiting pin
        // too; a second trigger in the same open only asks for one more flush after the running one).
        outboxGate.onFeedbackOpened()
        val screen = screens.current(activity, activity.javaClass.simpleName)
        // A dialog or bottom sheet on show is a screen of its own for pins (its name, else its content's key).
        val pins = dev.pintiv.feedback.ui.SheetScreens.of(activity, screen, screens)
        FloatingButton.detach()
        // Every way into feedback mode (the screenshot feedback prompt and the waiting pin too): a where-to-find tip
        // goes.
        dev.pintiv.feedback.ui.Tour.feedbackWillOpen()
        val excluded = isExcludedScreen(screen) || isExcludedScreen(pins.key)
        FeedbackFlow.open(activity, excluded, pins.key, entry, from, spread, sharedScreen = pins.sharedKey, reviewScreen = screen)
    }

    /**
     * Names the current screen, for [excludeScreens] (and, later, for feedback). The name belongs to the activity
     * that is resumed when it's set (or, from `onCreate`, the one about to resume) and stays that activity's: when
     * another activity comes in front and goes, it's that screen's name (and exclusion) again. pintiv's own activities
     * never take one. Without one, or after null, the screen is the activity's class name.
     */
    @JvmStatic
    public fun setScreen(name: String?): Unit = safely("set screen") {
        val activity = resumed?.get()
        val turn = screens.set(name, activity)
        refreshFloatingButton()
        // Where users may get stuck sees the move (nothing while it doesn't count).
        onMain { dev.pintiv.feedback.ui.StuckSignals.screenNamed() }
        // A dialog or bottom sheet on show takes the name too (its pins are kept under it). Posted: a dialog shown just
        // before (a DialogFragment's onStart) is laid out by then, as its first layout runs before posted work.
        if (turn >= 0 && name != null) {
            val ref = activity?.let { WeakReference(it) }
            try {
                main.post {
                    safely("name sheet") {
                        // The activity resumed when it was given, else the one resumed now (named from onStart).
                        val a = ref?.get() ?: resumed?.get() ?: return@safely
                        dev.pintiv.feedback.core.SheetWindows.top(a)?.let { screens.nameSheet(turn, name, it) }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * The screens where pintiv never captures: feedback there is text-only and the floating button is hidden. Matches
     * names given to [setScreen], or activity class names (`CheckoutActivity`). Replaces the previous list.
     */
    @JvmStatic
    public fun excludeScreens(names: Collection<String>): Unit = safely("exclude screens") {
        excluded = names.toSet()
        refreshFloatingButton()
    }

    /** [excludeScreens] with names. */
    @JvmStatic
    public fun excludeScreens(vararg names: String): Unit = safely("exclude screens") {
        excludeScreens(names.toList())
    }

    /** The colors of the feedback UI. Applies the next time feedback opens. */
    @JvmStatic
    public fun setTheme(theme: PintivTheme): Unit = safely("set theme") {
        this.theme = theme
    }

    /** Receives the flow's events (counts only) on the main thread. Null stops them. Replaces the previous one. */
    @JvmStatic
    public fun onEvent(listener: PintivEventListener?): Unit = safely("set event listener") {
        eventListeners.set(listener)
    }

    /**
     * Receives the flow's events with their properties (counts only: `pinsShown`'s `count`, `pinsScopeChanged`'s
     * `scope`, `pickScreenCancelled`'s `sent`, …) on the main thread. Null stops them. Replaces the previous one; it
     * runs beside [onEvent]'s listener (and any listener a pintiv wrapper SDK added, which it never replaces).
     */
    @JvmStatic
    public fun onEventWithProperties(listener: PintivEventPropertiesListener?): Unit = safely("set event listener") {
        eventListeners.setWithProperties(listener)
    }

    /**
     * For pintiv's wrapper SDKs: adds a listener for the flow's events with their properties, beside the app's
     * [onEvent] and [onEventWithProperties] listeners (which never replace it) and any other wrapper's. It runs on the
     * main thread, after the app's, until [removeEventListener]. A listener that throws doesn't stop the others.
     *
     * Returns whether it was added: false when it was added already (it still runs once per event) or when 16 are.
     * Safe from any thread, and it never throws.
     */
    @JvmStatic
    @PintivWrapperApi
    public fun addEventListener(listener: PintivEventPropertiesListener): Boolean = safelyOr("add event listener", false) {
        eventListeners.add(listener)
    }

    /**
     * For pintiv's wrapper SDKs: removes a listener [addEventListener] added. Returns whether it was there. Safe from any
     * thread, and it never throws.
     */
    @JvmStatic
    @PintivWrapperApi
    public fun removeEventListener(listener: PintivEventPropertiesListener): Boolean = safelyOr("remove event listener", false) {
        eventListeners.remove(listener)
    }

    /**
     * Identifies the app's signed-in user with an identity token your backend issued (a JWT signed with one of the
     * project's identity secrets): their feedback is then verified as theirs. Null forgets it. Kept in memory only.
     *
     * Call it again with a new token before the one given expires: a renewed token for the same person (the same `sub`)
     * closes nothing, and feedback kept on the device because the old token was refused then sends.
     */
    @JvmStatic
    public fun identify(token: String?): Unit = safely("identify") {
        val personChanged = PintivNetwork.identifyPerson(token)
        onMain {
            // "Is this fixed for you?" is one person's: when the person changes, an ask held or shown for the one before
            // goes, and the config in memory's copy of it is never shown again (only a config fetched for this person
            // brings one). A renewed token for the same person leaves it open.
            if (personChanged) dev.pintiv.feedback.ui.FixAsks.identityChanged()
            // A token given: feedback kept for this person (one refused for an expired token included) is sent now,
            // once saved reports may be looked for at all (never at launch).
            if (token != null) dev.pintiv.feedback.ui.OfflineOutbox.identityGiven()
        }
    }

    /**
     * Key-value context for feedback, replacing the previous one: at most 20 entries, each key and value at most 100
     * characters; anything beyond is dropped silently. Kept in memory only. Never put personal data in it.
     */
    @JvmStatic
    public fun setContext(context: Map<String, String>?): Unit = safely("set context") {
        PintivNetwork.setContext(context)
    }

    /**
     * Separates the next person from the current one: makes a new installation ID, forgets the identity token, the
     * context and the sign-in session (also revoked on the server), closes feedback (an open draft is dropped) and
     * restarts the intro tour. Call it when your app's user signs out.
     *
     * Reports saved on the device that haven't been sent yet are kept, and still send as their sender (with the
     * installation ID and identity they were saved under); they're never listed to the next person. To withdraw
     * consent, set [isEnabled] to false.
     *
     * It does nothing at all only when nothing was set since the last reset (no [identify] with a token, no non-empty
     * [setContext], no feedback sign-in) and this install sent or saved no feedback since (no report, pin reply,
     * reaction or upvote).
     */
    @JvmStatic
    public fun reset() {
        // Something unsent in the feedback UI (an open flow, a kept draft, a comment held for Undo or queued) is
        // something to forget: the reset is a full one.
        safely("reset check") { if (dev.pintiv.feedback.ui.FeedbackFlow.hasSomethingToForget()) PintivNetwork.noteSomethingToForget() }
        // App Review (tester builds): always stops and deletes the screens waiting to be sent, whether or not the rest of
        // the reset has anything to forget (its recording doesn't mark the install, as on iOS).
        onMain { dev.pintiv.feedback.ui.BuildReview.reset() }
        // "Is this fixed for you?": the ask held or on screen goes, and so do the answers waiting offline (the next
        // person never sends the last one's).
        onMain { dev.pintiv.feedback.ui.FixAsks.reset(clearSaved = true) }
        // App Review's tip: the builds whose "Got it" was tapped are forgotten (the next person sees the tip again).
        safely("review tip reset") { dev.pintiv.feedback.net.ReviewAskStore.clear() }
        // The emoji picker's Frequently used and skin tone are forgotten (as the web's and iOS's reset do), and its
        // catalog leaves memory (the next picker decodes it again).
        safely("emoji picker reset") { dev.pintiv.feedback.net.EmojiPickerStore.clear() }
        onMain { dev.pintiv.feedback.ui.EmojiPickerData.release() }
        safely("reset") { PintivNetwork.resetIfNeeded(Runnable { safely("reset") { resetNow() } }) }
    }

    private fun resetNow() {
        // Whom the comments the flow still holds belong to, taken before the network forgets them.
        val ticket = try {
            PintivNetwork.senderTicket()
        } catch (_: Throwable) {
            -1
        }
        // The usage events waiting go first, before the install ID changes; what the teardown below sets off about
        // the user before (a flow closing) isn't counted under the next one's ID.
        safely("usage reset") { UsageAnalytics.resetStarted() }
        // The composer's kept draft and any open flow go too (main thread), so the next user never sees them.
        onMain {
            try {
                // An open waiting for its config never opens for the next user.
                configWaits.drop()
                EntryFlow.endAll()
                dev.pintiv.feedback.ui.BrandingEnvironment.clear()
                dev.pintiv.feedback.ui.LiveConfig.clear()
                dev.pintiv.feedback.ui.Triggers.reset()
                FeedbackFlow.onReset(ticket)
                // Offline: a flush under way stops after the report on its way (the saved reports stay, and send later).
                dev.pintiv.feedback.ui.OfflineOutbox.onReset()
                // The intro tour starts over (no visits, nothing seen, no config kept); this visit counts as the first.
                dev.pintiv.feedback.ui.Tour.reset()
                // Where users may get stuck: what was counted goes, and its kept settings (the next look starts again).
                safely("stuck signals") { dev.pintiv.feedback.ui.StuckSignals.reset() }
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

    /**
     * Whether [name] is excluded: in code ([excludeScreens]) or in the dashboard. Until this launch's config is in
     * memory, the dashboard's list is the one the last config gave (kept on the device).
     */
    private fun isExcludedScreen(name: String): Boolean =
        OpenRules.isExcluded(name, excluded) ||
            dev.pintiv.feedback.ui.LastSettings.projectExcludes(name, PintivNetwork.config?.excludedScreenIds)

    /**
     * The project's remote off switch: the config in memory's (or a `403`), else, until this launch's config, the last
     * one's (kept on the device).
     */
    private fun remotelyOff(): Boolean =
        PintivNetwork.isRemotelyDisabled || (PintivNetwork.config == null && dev.pintiv.feedback.ui.LastSettings.remoteOff())

    /** The scope the last settings are kept under: the project key and server in use. */
    private fun keptScope(): String = PintivNetwork.activeScope ?: draftScope(this.projectKey.orEmpty(), null)

    /** A config arrived: its settings are kept for the next launches' first moments ([remotelyOff], exclusions, triggers). */
    private fun rememberSettings(config: dev.pintiv.feedback.net.SdkConfig) {
        if (dev.pintiv.feedback.ui.FeaturesEnvironment.override != null) return
        // Only the config in use: a late answer of a project or server switched away from is never kept for the new one.
        if (config !== PintivNetwork.config) return
        val ctx = dev.pintiv.feedback.ui.BuildReview.appContext ?: return
        dev.pintiv.feedback.ui.LastSettings.remember(
            ctx,
            keptScope(),
            dev.pintiv.feedback.ui.KeptSettings.of(
                enabled = config.enabled,
                excluded = config.excludedScreenIds,
                hiding = config.screenshotHiding,
                shake = dev.pintiv.feedback.ui.FeaturesEnvironment.isOn(dev.pintiv.feedback.ui.Feature.SHAKE),
                screenshotPrompt = dev.pintiv.feedback.ui.FeaturesEnvironment.isOn(dev.pintiv.feedback.ui.Feature.SCREENSHOT_PROMPT),
            ),
        )
    }

    /** The network layer's events, as iOS maps them (the flow doesn't count these itself on the real network). */
    private fun NetEvent.toPintivEvent(): PintivEvent = when (this) {
        NetEvent.SUBMITTED -> PintivEvent.SUBMITTED
        NetEvent.SUBMIT_FAILED, NetEvent.SUBMIT_FAILED_IDENTITY -> PintivEvent.SUBMIT_FAILED
        NetEvent.RETRIED -> PintivEvent.RETRIED
        NetEvent.SIGN_IN_STARTED -> PintivEvent.SIGN_IN_STARTED
        NetEvent.SIGN_IN_COMPLETED -> PintivEvent.SIGN_IN_COMPLETED
        NetEvent.SIGN_IN_FAILED -> PintivEvent.SIGN_IN_FAILED
    }

    /** The properties of a network layer's event: why a submission failed, when it's known. */
    private fun NetEvent.properties(): PintivEventProperties = dev.pintiv.feedback.ui.SubmitFailure.properties(this)

    private val flowHost = object : FeedbackFlow.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun emit(event: PintivEvent) = emit(event, PintivEventProperties.NONE)

        override fun emit(event: PintivEvent, properties: PintivEventProperties) {
            // Queued for pintiv's anonymous usage counts (unless the app opted out), before the app's listeners run, so
            // the flow's state is the event's.
            safely("usage") { UsageAnalytics.record(event, properties) }
            // The app's own listeners are the app's code: what they throw is the app's. It is never reported and never
            // turns pintiv off, and it reaches the app unchanged, thrown on the main thread's next turn
            // ([hostErrorPoster]), so pintiv's own state change finishes and its calls (`feedback()`, …) still never
            // throw. A wrapper SDK's listener is dropped for that event when it throws (see [PintivEventListeners]).
            eventListeners.emit(event, properties) { block -> hostCall(block) }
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

    /** Runs the app's own [block]; what it throws goes to [hostErrorPoster], never through pintiv's guards. */
    private inline fun hostCall(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            try {
                hostErrorPoster(t)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Where the app's own listener's throwable goes: thrown on the main thread's next turn, outside every pintiv guard, so
     * it reaches the app as it would without pintiv. Tests replace it.
     */
    @Volatile
    internal var hostErrorPoster: (Throwable) -> Unit = { t -> main.post { throw t } }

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

        override fun allowed(): Boolean = isEnabled && isConfigured && !remotelyOff() && !PintivFailSafe.isTripped

        override fun onStateChanged() = refreshFloatingButton()
    }

    /** Where users may get stuck's view of the SDK. */
    private val stuckHost = object : dev.pintiv.feedback.ui.StuckHost {
        // After pintiv's own error it counts nothing more (as with `isEnabled` false) until the app restarts.
        override fun consent(): Pair<Boolean, Boolean> = usageAnalytics to (isEnabled && !PintivFailSafe.isTripped)

        override fun isConfigured(): Boolean = this@Pintiv.isConfigured

        override fun resumedActivity(): Activity? = resumed?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        override fun screenName(activity: Activity): String = screens.current(activity, activity.javaClass.simpleName)

        override fun appExcludedScreens(): Set<String> = excluded

        override fun isFeedbackBusy(): Boolean = FeedbackFlow.isOpen || EntryFlow.isBusy ||
            dev.pintiv.feedback.ui.Triggers.isBannerShowing || configWaits.isWaiting

        override fun isAppInFront(): Boolean = foreground.isInForeground

        override fun appContext(): Context? = dev.pintiv.feedback.ui.Connectivity.appContext
    }

    private val buildReviewHost = object : dev.pintiv.feedback.ui.BuildReview.Host {
        // Never after pintiv's own error (feedback is off until the app restarts).
        override fun allowed(): Boolean = isEnabled && isConfigured && !PintivFailSafe.isTripped

        override fun pintivUiShowing(): Boolean = FeedbackFlow.isOpen || EntryFlow.isBusy ||
            dev.pintiv.feedback.ui.Triggers.isBannerShowing || configWaits.isWaiting ||
            dev.pintiv.feedback.ui.Tour.showingTip != null || dev.pintiv.feedback.ui.FixAsks.isShowing

        override fun inForeground(): Boolean = foreground.isInForeground

        override fun resumedActivity(): Activity? = resumed?.get()

        override fun screenName(activity: Activity): String = screens.current(activity, activity.javaClass.simpleName)

        override fun excluded(name: String): Boolean = isExcludedScreen(name)

        override fun emit(event: PintivEvent, properties: PintivEventProperties) = flowHost.emit(event, properties)
    }

    /** "Is this fixed for you?"'s view of the SDK: its switches, the screen, pin mode and pintiv's other UI. Main thread. */
    private val fixAskHost = object : dev.pintiv.feedback.ui.FixAsks.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun allowed(): Boolean = isEnabled && isConfigured && !remotelyOff() && !PintivFailSafe.isTripped

        override fun inForeground(): Boolean = foreground.isInForeground || resumed?.get() != null

        override fun resumedActivity(): Activity? = resumed?.get()

        // Pin mode: feedback mode on this screen, or pintiv's pin following them to the screen they want.
        override fun pinMode(): Boolean = FeedbackFlow.isOpen || EntryFlow.isPickActive

        // Any other pintiv screen: the chooser, My feedback, a tip, the screenshot feedback prompt, an open on its way.
        override fun pintivUiShowing(): Boolean = EntryFlow.isBusy ||
            dev.pintiv.feedback.ui.Triggers.isBannerShowing || configWaits.isWaiting ||
            dev.pintiv.feedback.ui.Tour.showingTip != null || dev.pintiv.feedback.ui.PickScreenPin.isShowing

        override fun excluded(activity: Activity): Boolean = currentScreenExcluded(activity)

        override fun emit(event: PintivEvent, properties: PintivEventProperties) = flowHost.emit(event, properties)

        override fun held(): Boolean = dev.pintiv.feedback.ui.PromptHold.held

        override fun foreign(activity: Activity): Boolean = dev.pintiv.feedback.ui.PromptHold.isForeign(activity)

        override fun appUiOver(activity: Activity): Boolean = dev.pintiv.feedback.ui.PromptHold.appCovers(activity)
    }

    private val triggersHost = object : dev.pintiv.feedback.ui.Triggers.Host {
        override val theme: PintivTheme get() = this@Pintiv.theme

        override fun emit(event: PintivEvent) = flowHost.emit(event)

        override fun allowed(): Boolean = isEnabled && isConfigured && !remotelyOff() && !PintivFailSafe.isTripped

        override fun busy(): Boolean = FeedbackFlow.isOpen || EntryFlow.isBusy || dev.pintiv.feedback.ui.FixAsks.isShowing

        override fun excluded(activity: Activity): Boolean = currentScreenExcluded(activity)

        // The shake's trigger asked for the config already: the open goes on with the newest at once.
        override fun open() {
            safely("usage") { UsageAnalytics.hintEntry("shake") }
            // Always the screen they're on, never asking first (or the config's `entry` on an older server).
            enter(OpenEntry.OPEN, null, asksFresh = false, source = ButtonSource.SHAKE)
        }

        override fun capture(activity: Activity) = safely("capture") {
            // The screenshot feedback prompt's Send: counted as `other` (it isn't the app's button).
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
        isExcludedScreen(screens.current(activity, activity.javaClass.simpleName))

    private fun refreshFloatingButton() {
        onMain {
            // Turned off (here or remotely): the chooser and the pick-a-screen pin go too.
            EntryFlow.refresh()
            val activity = resumed?.get()
            val visible = activity != null && isFloatingButtonEnabled && isEnabled && isConfigured && !PintivFailSafe.isTripped &&
                !remotelyOff() && !FeedbackFlow.isOpen && !EntryFlow.isBusy && !currentScreenExcluded(activity)
            // Always the screen they're on, never asking first (or the config's `entry` on an older server).
            FloatingButton.update(activity, visible, recheck = { refreshFloatingButtonIfReady() }) { floatingButtonTapped() }
        }
    }

    /**
     * The fail-safe's shutdown, at pintiv's first error of its own (main thread): whatever pintiv shows closes (an open
     * waiting for its config, the chooser and "Go to the screen", feedback mode, the screenshot prompt, a tour tip, a
     * pill, "Is this fixed for you?") and the floating button hides; shake, App Review's recording and the stuck-signal
     * counting stop. Each step on its own, so one that fails doesn't keep the others
     * from running. The gates ([isEnabled]'s checks and the hosts' `allowed`) keep everything shut until the app restarts.
     */
    private fun failSafeShutDown() {
        // Android's screenshot detection goes at once (allowed() is false from now on), and so does the shake listener.
        UiFailSafe.step { dev.pintiv.feedback.ui.Triggers.refreshScreenCaptureCallbacks() }
        UiFailSafe.step { dev.pintiv.feedback.ui.Triggers.refreshShake() }
        UiFailSafe.step { configWaits.drop() }
        UiFailSafe.step { EntryFlow.endAll() }
        UiFailSafe.step { FeedbackFlow.closeForFailSafe() }
        UiFailSafe.step { dev.pintiv.feedback.ui.Triggers.removeBanner(dismissed = false) }
        UiFailSafe.step { dev.pintiv.feedback.ui.Triggers.refreshShake() }
        UiFailSafe.step { dev.pintiv.feedback.ui.Tour.onActivityPaused(false) }
        UiFailSafe.step { dev.pintiv.feedback.ui.PillPresenter.dismiss() }
        UiFailSafe.step { FloatingButton.detach() }
        // The change signal stops (the gates keep it stopped until the app restarts).
        UiFailSafe.step { PintivNetwork.setInForeground(false) }
        // "Is this fixed for you?": the card and its thanks close, and the held ask goes (its saved answers stay).
        UiFailSafe.step { dev.pintiv.feedback.ui.FixAsks.closeForFailSafe() }
        // Where users may get stuck: counting stops and pintiv's window callbacks come off (the counts kept stay).
        UiFailSafe.step { dev.pintiv.feedback.ui.StuckSignals.stop(dropping = false) }
        // App Review (tester builds): recording stops and its tap watchers come off (the screens waiting stay).
        UiFailSafe.step { dev.pintiv.feedback.ui.BuildReview.stop() }
        // The emoji picker's catalog leaves memory.
        UiFailSafe.step { dev.pintiv.feedback.ui.EmojiPickerData.release() }
    }

    /** A config fetch ended (main thread): [config] is null when none came. */
    private fun configArrived(config: dev.pintiv.feedback.net.SdkConfig?) {
        refreshFloatingButton()
        onMain {
            // A change made in the dashboard: what shows of pintiv's takes it now (the floating button above).
            safely("live config") { dev.pintiv.feedback.ui.LiveConfig.fetched(config, PintivNetwork.activeScope) }
            // Kept for the next launches, before the triggers look (they read it until a config is in memory).
            if (config != null) safely("keep settings") { rememberSettings(config) }
            dev.pintiv.feedback.ui.Triggers.refreshShake()
            safely("screenshot callbacks") { dev.pintiv.feedback.ui.Triggers.refreshScreenCaptureCallbacks() }
            // App Review: a config saying `reviewBuild.capture` starts it (only after an open in this launch).
            dev.pintiv.feedback.ui.BuildReview.refresh(askedToOpen)
            // "Is this fixed for you?": a due ask is held for this session, shown at the next eligible moment. No
            // config at all (a first fetch that failed) says nothing about asks: only a config without one drops it.
            if (config != null) safely("fix ask") { dev.pintiv.feedback.ui.FixAsks.onConfig(config.fixAsk) }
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
     * Whether the system counts this process as in the foreground: for a configure() made after the app's activity had
     * started (its start never reached the callbacks). Asked only when the saved reports' wait ends (3 s after it began,
     * never at launch); false when it can't tell. Main thread.
     */
    private fun appInForegroundBySystem(): Boolean = try {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    } catch (_: Throwable) {
        false
    }

    /**
     * Offline: saved reports are looked for and sent once the app has been in the foreground
     * [dev.pintiv.feedback.ui.OutboxLaunchGate.IN_FRONT_MILLIS], or when feedback opens: never at launch. Main thread.
     */
    internal val outboxGate: dev.pintiv.feedback.ui.OutboxLaunchGate by lazy {
        dev.pintiv.feedback.ui.OutboxLaunchGate(
            scheduler = object : dev.pintiv.feedback.ui.Scheduler {
                override fun post(r: Runnable) {
                    main.post(r)
                }

                override fun postDelayed(r: Runnable, delayMillis: Long) {
                    main.postDelayed(r, delayMillis)
                }

                override fun cancel(r: Runnable) = main.removeCallbacks(r)
            },
            inFront = { foreground.isInForeground || resumed?.get() != null || appInForegroundBySystem() },
            look = {
                safely("outbox") { if (isConfigured) dev.pintiv.feedback.ui.OfflineOutbox.start() }
                // Where users may get stuck starts (or sends its finished days) with the same look, never at launch.
                safely("stuck signals") { if (isConfigured) dev.pintiv.feedback.ui.StuckSignals.gateLooked() }
                // "Is this fixed for you?": answers saved offline send with the same look. A late configure() (from the
                // application, after the activity started) never saw the session start: it counts from this look.
                safely("fix answers") {
                    if (isConfigured && isEnabled) {
                        dev.pintiv.feedback.ui.FixAsks.sessionStartedIfUnknown()
                        dev.pintiv.feedback.ui.FixAsks.flushSaved()
                    }
                }
            },
        )
    }

    /**
     * An activity started. The first after the app was in the background brings it back to the foreground: the config
     * is asked for again then, whatever its age, in the background, within the requests' bounds, when feedback was
     * asked to open in this process or the app shows the floating button (nothing without a config), and the change
     * signal may wait again.
     */
    private fun onStarted(id: Int) {
        val returned = foreground.onStarted(id)
        if (returned) syncChangeSignal()
        // Settings kept from an earlier launch and none read in this one: asked for on the way back to the foreground, so
        // a project turned back on (or a trigger turned on) in the dashboard reaches an app whose only ways in are the
        // triggers the kept settings hold off.
        val keptOnly = PintivNetwork.config == null && dev.pintiv.feedback.ui.LastSettings.kept != null
        if (returned && keptOnly && isConfigured && isEnabled) {
            // No config in memory to refresh: asked for now (within the bounds), as the floating button's launch does.
            PintivNetwork.refreshConfigNow()
        } else if (returned && (askedToOpen || isFloatingButtonEnabled) && isConfigured && isEnabled) {
            PintivNetwork.refreshConfigOnForeground()
        }
        // Offline: saved reports send once the app has been in the foreground a few seconds (never at its launch).
        if (returned && isConfigured) outboxGate.onForeground()
        if (returned) safely("stuck signals") { dev.pintiv.feedback.ui.StuckSignals.appForegrounded() }
        // "Is this fixed for you?": a session starts (an ask waits its first seconds).
        if (returned) safely("fix ask") { dev.pintiv.feedback.ui.FixAsks.sessionStarted() }
    }

    private fun onStopped(id: Int, changingConfigurations: Boolean) {
        val wasInForeground = foreground.isInForeground
        foreground.onStopped(id, changingConfigurations)
        // The app went to the background: the usage events waiting are sent now (on the SDK's executor).
        if (wasInForeground && !foreground.isInForeground && !changingConfigurations) {
            // The change signal's request is cancelled: nothing is asked in the background.
            syncChangeSignal()
            UsageAnalytics.appBackgrounded()
            // Offline: no look at the saved reports until the app is back in the foreground.
            outboxGate.onBackground()
            // The app left: a comment held behind the Sent toast uploads now.
            FeedbackFlow.releaseHeldNow()
            // A comment being written stays open, and is kept on the device in case the app is ended meanwhile.
            safely("draft checkpoint") { FeedbackFlow.appLeft() }
            // Where users may get stuck: the session's gap starts, and the counts are written.
            safely("stuck signals") { dev.pintiv.feedback.ui.StuckSignals.appBackgrounded() }
            // "Is this fixed for you?": the session ends; an ask still held is dropped (the config offers it again).
            safely("fix ask") { dev.pintiv.feedback.ui.FixAsks.sessionEnded() }
        }
    }

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            safely("lifecycle") {
                resumed = WeakReference(activity)
                screens.onResumed(activity)
                // A late configure() saw no start: the first resume tells the change signal the app is in front.
                syncChangeSignal()
                FeedbackFlow.onActivityResumed(activity)
                EntryFlow.onActivityResumed(activity)
                dev.pintiv.feedback.ui.Triggers.onActivityResumed(activity)
                refreshFloatingButton()
                dev.pintiv.feedback.ui.Tour.onActivityResumed()
                dev.pintiv.feedback.ui.BuildReview.onActivityResumed(activity)
            }
            // Where users may get stuck: the window's taps and its screen (nothing while it doesn't count).
            safely("stuck signals") { dev.pintiv.feedback.ui.StuckSignals.activityResumed(activity) }
            // "Is this fixed for you?": a card carried over a rotation comes back; a held ask looks again. A late
            // configure() never saw the session start: it counts from here.
            safely("fix ask") {
                dev.pintiv.feedback.ui.FixAsks.sessionStartedIfUnknown()
                dev.pintiv.feedback.ui.FixAsks.onActivityResumed(activity)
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
                // Its screen name goes with it (a live activity's name is never the one dropped for room).
                screens.onDestroyed(activity)
                foreground.onDestroyed(System.identityHashCode(activity))
                FeedbackFlow.onActivityDestroyed(activity)
                EntryFlow.onActivityDestroyed(activity)
                dev.pintiv.feedback.ui.PillPresenter.onActivityDestroyed(activity)
                dev.pintiv.feedback.ui.FixAsks.onActivityDestroyed(activity)
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            // The pins' filter choices come back after process death (the activity's saved state; never a file).
            if (savedInstanceState != null) safely("lifecycle") { dev.pintiv.feedback.ui.PinsSessionStore.restoreFrom(savedInstanceState) }
        }
        override fun onActivityStarted(activity: Activity) {
            safely("lifecycle") { onStarted(System.identityHashCode(activity)) }
            // The screenshot feedback prompt's callback (Android 14+): registered only when the prompt is known to be on
            // (the config in memory, else the last one's, kept on the device); it does nothing until a screenshot.
            safely("lifecycle") { if (isConfigured) dev.pintiv.feedback.ui.Triggers.onActivityStarted(activity) }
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
