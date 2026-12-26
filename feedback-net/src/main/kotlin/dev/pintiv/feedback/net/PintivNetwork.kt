package dev.pintiv.feedback.net

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Build
import java.util.Locale

/**
 * The networking module's entry point, for pintiv's own modules (the `Pintiv` object and the composer). Apps use
 * `Pintiv`, never this.
 *
 * [configure] only stores the key: no thread, no file, no network. The first network or storage work runs when the
 * feedback flow needs it (the config on the first open), on the SDK's own executor. Every method may be called from
 * any thread, never throws, and calls back on the main thread.
 */
@PintivInternalApi
public object PintivNetwork {
    private val holder = CoreHolder()

    /** The config requests' bounds, across every core: a project or host switch never resets them. */
    private val configBounds = ConfigBounds()

    /** The core in use (internal: the device tests read the build its requests carry). */
    internal val core: NetCore? get() = holder.core

    @Volatile
    private var appContext: Context? = null

    /** The app's context once [configure] ran: where the kept draft's folder is ([PintivKeptDraft]). */
    internal val draftContext: Context? get() = appContext

    /** The base URL a debug build asked for (as given), or null. */
    @Volatile
    private var baseUrlOverride: String? = null

    @Volatile
    private var events: ((NetEvent) -> Unit)? = null

    @Volatile
    private var draftListener: DraftListener? = null

    @Volatile
    private var configListener: ((SdkConfig?) -> Unit)? = null

    /**
     * Stores the project key and the API host. Calling it again with another key or host starts over: no draft, no
     * config, and the session and installation ID of that host (each host keeps its own, so they never mix).
     *
     * [testing]: `Pintiv.configure`'s `PintivBuild.TESTING`, a testing build on any host (`X-Pintiv-Build: internal`
     * unless the app is debuggable). Another value with the same key and host keeps everything and applies to every
     * request from then on.
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    public fun configure(context: Context, projectKey: String, host: NetHost = NetHost.PRODUCTION, testing: Boolean = false) {
        try {
            val app = context.applicationContext ?: context
            appContext = app
            // App Review's tip: its preferences file, read only when a tip would show.
            ReviewAskStore.attach(app)
            EmojiPickerStore.attach(app)
            NetLog.debuggable = isDebuggable(app)
            holder.configure(
                projectKey, host, baseUrlOverride, NetLog.debuggable,
                build = { key, base, slot -> build(app, key, base, slot) },
                // Another project or host: the usage events waiting were the old one's, and go before the switch.
                beforeSwitch = {
                    usageUploader?.reset()
                    // The old one's saved reports stop sending after the one on its way.
                    outboxInstance?.cancelFlush()
                },
                testing = testing,
            )
            // Whether reset() has anything to forget is read later, on a thread already running then (the tour's read of
            // the same file just after launch, the first config fetch, the outbox's first look: [loadResetFlag]): never
            // here, so configure starts no thread. Until it's read, a reset is a full one.
        } catch (t: Throwable) {
            NetLog.d("network configure failed: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Debug builds only: the API's base URL for pintiv's samples and tests (HTTPS, or HTTP to 127.0.0.1, localhost or
     * the emulator's 10.0.2.2). It wins over the host given to [configure]; null goes back to that host. Fails closed:
     * in a release (non-debuggable) app, or with a URL that isn't allowed, the network stays off rather than reaching
     * pintiv's servers. Applies from the next [configure].
     */
    @JvmStatic
    public fun setBaseUrlForDebug(url: String?) {
        baseUrlOverride = url
    }

    /**
     * The API base URL the network uses now (a pintiv host's, a debug build's own server, or `off:`), or null before
     * [configure] or with an unusable key.
     */
    @JvmStatic
    public val activeBaseUrl: String? get() = core?.baseUrl

    /**
     * The project key and base URL in use now (`key|baseUrl`), or null: the feedback UI keeps its drafts under it, and
     * [newDraft] and [submit] given a scope refuse to work under another.
     */
    @JvmStatic
    public val activeScope: String? get() = core?.scope

    /**
     * Offline: the reports saved with no connection, one outbox for every project and host (each report keeps its own):
     * made with the first core, its folder and key only when it first saves or reads.
     */
    @Volatile
    private var outboxInstance: Outbox? = null

    private fun outbox(app: Context): Outbox = outboxInstance ?: synchronized(this) {
        outboxInstance ?: Outbox(
            OutboxStore({ outboxDir(app) }, System::currentTimeMillis),
            KeystoreOutboxKey(),
            System::currentTimeMillis,
        ).also { o ->
            o.events = { e ->
                // A saved report sent: this install has sent feedback ("Is this fixed for you?"'s mark).
                // (Its event comes only for a report of the install ID now; the scope is taken here, at once.)
                if (e is OutboxEvent.Sent && !o.isEmittingStale) core?.let { c -> markFeedbackSent(c.sentMarkScope()) }
                // A stale flush's events (a reset or another key or host came after it began) reach the app; pintiv's
                // usage counts skip them.
                val stale = o.isEmittingStale
                outboxEvents?.let { sink -> AndroidMainThread.post(Runnable { try { NetEvents.deliver(stale) { sink(e) } } catch (_: Throwable) { } }) }
            }
            outboxInstance = o
        }
    }

    @Volatile
    private var outboxEvents: ((OutboxEvent) -> Unit)? = null

    private fun build(app: Context, projectKey: String, base: String, slot: StoreSlot): NetCore {
        return NetCore(
            projectKey = projectKey,
            baseUrl = base,
            transport = if (base == BaseUrls.OFF) OffTransport else UrlConnectionTransport,
            scheduler = NetExecutor,
            main = AndroidMainThread,
            clock = SystemClockSource,
            store = KeystoreStore(app, slot),
            device = deviceInfo(app),
            appId = appId(app),
            // Debug when the app is debuggable (a debug base URL included), else store; the holder sets it again for
            // configure's testing flag before any request.
            build = SdkBuild.of(NetLog.debuggable),
            configBounds = configBounds,
            // The timeout on the main thread's timer: it only takes a lock and posts the waiters.
            configTimer = { delay, task -> AndroidMainThread.postDelayed(delay, task) },
            outbox = outbox(app),
            resetState = resetState,
            appBuild = appBuild(app),
            reviewScheduler = ReviewExecutor,
        ).also {
            it.events = { e -> events?.invoke(e) }
            it.onSubmitted = { scope -> markFeedbackSent(scope) }
            it.draftListener = DraftListener { d -> draftListener?.onDraftChanged(d) }
            // Where users may get stuck: the newest `stuckSignals` (and excluded screens) kept for the next launches.
            it.configFetched = { c ->
                val scopeId = StuckSignalsSender.scopeId(it.scope)
                stuckFlags(app).save(scopeId, c.stuckSignals, StuckSignalRules.utcDay(System.currentTimeMillis()), c.excludedScreenIds)
                // The Branding, for the next launch's button before any config (and in memory at once).
                brandingKeeper.fetched(scopeId, c)
            }
            // The change signal: one watcher per core (the core retires it with itself). It starts nothing until a
            // config allowing it is in memory and the app is in the foreground.
            val watcher = ConfigChangesWatcher(
                core = it,
                lane = ConfigChangesExecutor,
                clock = SystemClockSource,
                // The cancel disconnects a socket: never on the main thread, and never queued behind the executor's
                // config fetches and uploads (the request must stop at once in the background): a short-lived thread
                // of its own, one per cancel (a background, a reset, a retire).
                cancelRunner = CancelThreads::run,
            )
            it.changesWatcher = watcher
            it.configOutcome = { o -> watcher.onConfigOutcome(o) }
            watcher.setForeground(inForeground)
            it.configListener = { c ->
                c?.callbackScheme?.let { scheme -> warmRedirect(scheme) }
                configListener?.invoke(c)
            }
        }
    }

    // --- Diagnostics: the SDK's own error reports ---

    /**
     * pintiv's own errors, reported to pintiv (`POST /v1/sdk/diagnostics`): made on the first error, never at configure.
     * The project key and base URL in use when an error is recorded; none with the network off.
     */
    @Volatile
    private var diagnosticsReporter: DiagnosticsReporter? = null

    private val diagnostics: DiagnosticsReporter
        get() = diagnosticsReporter ?: synchronized(this) {
            diagnosticsReporter ?: DiagnosticsReporter(
                target = {
                    val c = core
                    if (c == null || c.baseUrl == BaseUrls.OFF) null else DiagnosticsReporter.Target(c.projectKey, c.baseUrl, UrlConnectionTransport)
                },
                scheduler = NetExecutor,
                // Not while the app has turned pintiv off (the transport refuses too).
                allowed = { diagnosticsOn && !HostConsent.isWithdrawn },
            ).also {
                it.setEnabled(diagnosticsOn)
                diagnosticsReporter = it
            }
        }

    @Volatile
    private var diagnosticsOn = true

    /** `configure`'s `diagnostics`: whether pintiv's own errors are reported (on by default). Off drops what waits. */
    @PintivInternalApi
    @JvmStatic
    public fun setDiagnosticsEnabled(on: Boolean) {
        try {
            diagnosticsOn = on
            diagnosticsReporter?.setEnabled(on)
        } catch (_: Throwable) {
        }
    }

    /**
     * Receives what pintiv's own background tasks throw (the feedback UI's fail-safe, which reports it and turns feedback
     * off; it must not throw). Null: dropped (logged in debug builds).
     */
    @PintivInternalApi
    @JvmStatic
    public fun setBackgroundErrorSink(sink: ((Throwable) -> Unit)?) {
        NetFailSafe.sink = sink
    }

    /** Tests only: a fresh process's reporter (nothing recorded, on). */
    @PintivInternalApi
    @JvmStatic
    public fun resetDiagnosticsForTests() {
        // What the old one still has waiting is never sent.
        diagnosticsReporter?.setEnabled(false)
        diagnosticsReporter = null
        diagnosticsOn = true
    }

    /** Whether pintiv's own errors are reported. */
    @PintivInternalApi
    @JvmStatic
    public val isDiagnosticsEnabled: Boolean get() = diagnosticsOn

    /**
     * Reports an error of pintiv's own ([error], caught at [site] in the SDK part [part], the API's `where`): its type,
     * pintiv's own frames and the SDK and Android versions only, once per fingerprint per process, sent in the
     * background a few seconds later; dropped when off, before [configure], with the network off, or when it can't be
     * sent. Cheap on any thread; never throws.
     */
    @PintivInternalApi
    @JvmStatic
    public fun reportSdkError(part: String, error: Throwable, site: String) {
        try {
            if (!diagnosticsOn) return
            diagnostics.record(DiagnosticsReport.of(error, part, site))
        } catch (_: Throwable) {
        }
    }

    /** Receives the module's events (counts only) on the main thread. Null stops them. */
    @JvmStatic
    public fun setEventSink(sink: ((NetEvent) -> Unit)?) {
        events = sink
    }

    // --- Config ---

    /** The config in memory, or null before the first fetch. */
    @JvmStatic
    public val config: SdkConfig? get() = core?.cachedConfig()

    /** The remote off switch: the last config said feedback is off (or a route answered `403`). */
    @JvmStatic
    public val isRemotelyDisabled: Boolean get() = core?.isRemotelyDisabled ?: false

    /**
     * The config for the first open (and the tour): the copy in memory while it's fresh (10 minutes, or `cacheSeconds`
     * when shorter), else a request within the bounds (none within 5 seconds of the last, 60 an hour at most; always
     * with no copy yet). Never at configure. [callback] gets the config (or the last copy, or null) on the main thread.
     */
    @JvmStatic
    public fun refreshConfig(callback: PintivCallback<SdkConfig?>?) {
        refreshConfigFor(placement = null, screen = null, callback = callback)
    }

    /**
     * [refreshConfig] for an open from a named Send feedback button: a request it starts carries [placement] as
     * `X-Pintiv-Placement` (only a valid name) and [screen] as `X-Pintiv-Screen` (only with it). One that's running
     * already, or no request, sends nothing more.
     */
    @JvmStatic
    public fun refreshConfigFor(placement: String?, screen: String?, callback: PintivCallback<SdkConfig?>?) {
        val c = core ?: return failNotConfigured(callback)
        c.refreshConfig(callback, hintsOf(placement, screen))
    }

    private fun hintsOf(placement: String?, screen: String?): ConfigHints? =
        if (ButtonsParser.isValidPlacement(placement)) ConfigHints(placement, screen) else null

    /**
     * An open with a config in memory asks for it again, whatever its age, so a change made in the dashboard shows:
     * the request already running (unless [joinRunning] is false), or a new one within the bounds. True when it asked:
     * [callback] then gets the config in use once the request answers, fails or passes its 10-second timeout (the last
     * copy after a failure or a `429`), on the main thread. False (before [configure] too) when no request is due:
     * [callback] is never called. Cheap on the main thread: the request runs on the SDK's executor.
     */
    @JvmStatic
    @JvmOverloads
    public fun requestConfig(joinRunning: Boolean = true, callback: PintivCallback<SdkConfig?>?): Boolean = try {
        core?.requestConfig(callback, joinRunning) ?: false
    } catch (t: Throwable) {
        NetLog.d("config request failed: ${t.javaClass.simpleName}")
        false
    }

    /**
     * [requestConfig] for an open from a named Send feedback button: a request it starts carries [placement] as
     * `X-Pintiv-Placement` (only a valid name) and [screen] as `X-Pintiv-Screen` (only with it). Joining one that's
     * running already sends nothing more (the spec: the placement is recorded on a later open that makes one).
     */
    @JvmStatic
    public fun requestConfigFor(placement: String?, screen: String?, joinRunning: Boolean, callback: PintivCallback<SdkConfig?>?): Boolean = try {
        core?.requestConfig(callback, joinRunning, hintsOf(placement, screen)) ?: false
    } catch (t: Throwable) {
        NetLog.d("config request failed: ${t.javaClass.simpleName}")
        false
    }

    /**
     * The app came back to the foreground: the config in memory is asked for again in the background, whatever its
     * age, within the bounds (none within 5 seconds of the last, 60 an hour). Nothing without one (or before
     * [configure]).
     */
    @JvmStatic
    public fun refreshConfigOnForeground() {
        try {
            core?.refreshConfigOnForeground()
        } catch (t: Throwable) {
            NetLog.d("config refresh failed: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Asks the API for the config now, in the background, within the bounds (none within 5 seconds of the last, 60 an
     * hour), with or without a config in memory: the floating button's launch moment. Joins a request already running.
     * The answer reaches [setConfigListener]'s listener. Nothing before [configure]. Any thread; cheap; never throws.
     */
    @JvmStatic
    public fun refreshConfigNow() {
        try {
            core?.requestConfig(null, joinRunning = true)
        } catch (t: Throwable) {
            NetLog.d("config refresh failed: ${t.javaClass.simpleName}")
        }
    }

    /** Whether the app is in the foreground, as the feedback UI last said ([setInForeground]). */
    @Volatile
    private var inForeground = false

    /**
     * The app came to the foreground (true; also once at startup when it's in the foreground already) or went to the
     * background (false). The change signal waits only in the foreground, and only once a config allowing it is in
     * memory; the background cancels its request at once. Main thread; cheap: no I/O. Not in the foreground until told.
     */
    @JvmStatic
    public fun setInForeground(foreground: Boolean) {
        try {
            inForeground = foreground
            core?.changesWatcher?.setForeground(foreground)
        } catch (t: Throwable) {
            NetLog.d("foreground change failed: ${t.javaClass.simpleName}")
        }
    }

    /** True while the change signal's request is held (waiting for a config change). */
    @JvmStatic
    public val isWaitingForConfigChange: Boolean
        get() = try {
            core?.changesWatcher?.isWaiting ?: false
        } catch (_: Throwable) {
            false
        }

    // --- Kept Branding ---

    /**
     * The Branding the last config came with, kept for the next launch: [theme] as [BrandingThemeValue.parse] gives it,
     * and each accent `#RRGGBB` or null (pintiv's blue).
     */
    @PintivInternalApi
    public class KeptBranding(public val theme: String, public val accentColor: String?, public val accentColorDark: String?)

    private val brandingKeeper = KeptBrandingKeeper(
        store = { appContext?.let { keptBrandingStore(it) } },
        worker = NetExecutor,
        main = AndroidMainThread,
    )

    @Volatile
    private var brandingStore: KeptBrandingStore? = null

    private fun keptBrandingStore(app: Context): KeptBrandingStore = brandingStore ?: synchronized(this) {
        brandingStore ?: KeptBrandingStore.of(app).also { brandingStore = it }
    }

    /**
     * The kept Branding for the project and server in use, from memory: null until [loadKeptBranding] read it (or a
     * config came), when what is kept is another project's or server's, and before [configure].
     */
    @JvmStatic
    public val keptBranding: KeptBranding?
        get() = try {
            core?.let { brandingKeeper.current(StuckSignalsSender.scopeId(it.scope)) }
        } catch (_: Throwable) {
            null
        }

    /**
     * Reads the kept Branding (the SDK's preferences) on a background thread, keeps it in memory ([keptBranding]), and
     * calls [callback] on the main thread with it for the project and server in use, or null (nothing kept, another
     * project's, or before [configure]: then nothing is read). Never throws.
     */
    @JvmStatic
    public fun loadKeptBranding(callback: (KeptBranding?) -> Unit) {
        try {
            val c = core
            if (c == null || appContext == null) {
                AndroidMainThread.post(guarded(Runnable { callback(null) }))
                return
            }
            brandingKeeper.load(StuckSignalsSender.scopeId(c.scope), callback)
        } catch (t: Throwable) {
            NetLog.d("kept branding failed: ${t.javaClass.simpleName}")
        }
    }

    /** Told on the main thread after each config fetch. */
    @JvmStatic
    public fun setConfigListener(listener: ((SdkConfig?) -> Unit)?) {
        configListener = listener
    }

    // --- Feedback experience ---

    /**
     * Whether this caller is a tester, as the server decides it: a debug or internal (testing) build, or an identity
     * token ([identify]) whose payload has `tester: true` (read unverified). False before [configure].
     */
    /**
     * Your initial for your pins: from the identity token's `name` (else `email`), one upper-case letter or digit;
     * null when you aren't identified (a person icon then). Display only. Never throws.
     */
    @JvmStatic
    public fun fetchOwnImage(url: String, callback: PintivCallback<ByteArray>) {
        val c = core ?: return failNotConfigured(callback)
        c.fetchOwnImage(url, callback)
    }

    /**
     * Where update emails go for the person the app identified, when the last config said the app's identity covers
     * them (`updates`, `via` `app`) and that identity is still theirs; null otherwise (pintiv's own sign-in, as
     * before). Memory only; never log it.
     */
    @JvmStatic
    public fun appUpdatesEmail(): String? = try {
        core?.appUpdatesEmail()
    } catch (_: Throwable) {
        null
    }

    @JvmStatic
    public fun identityInitial(): String? = try {
        IdentityClaims.initial(core?.identityToken())
    } catch (_: Throwable) {
        null
    }

    @JvmStatic
    public fun isTester(): Boolean = try {
        core?.isTester() ?: false
    } catch (_: Throwable) {
        false
    }

    /**
     * Whether pins are on for this caller under [config] (the one in memory by default): feedback on, and its
     * `features.pins` on for everyone, or for testers and this caller is one ([isTester]). False with no config.
     */
    @JvmStatic
    @JvmOverloads
    public fun pinsEnabled(config: SdkConfig? = this.config): Boolean =
        config != null && config.enabled && FeatureGate.isOn(config.features.pins, isTester())

    /**
     * The pins on a screen (`GET /v1/sdk/pins`), one attempt. [callback] gets the [PinList] or the failure on the main
     * thread: [PintivError.Kind.FEATURE_OFF] when pins are off for this caller, [PintivError.Kind.INVALID_REQUEST] for an
     * empty screen (nothing sent).
     */
    @JvmStatic
    public fun fetchPins(query: PinsQuery, callback: PintivCallback<PinList>) {
        val c = core ?: return failNotConfigured(callback)
        c.fetchPins(query, callback)
    }

    /** A piece of feedback and its thread (`GET /v1/sdk/feedback/{id}/thread`). [PintivError.Kind.NOT_FOUND] when it's gone. */
    @JvmStatic
    public fun fetchThread(id: String, callback: PintivCallback<SdkThread>) {
        val c = core ?: return failNotConfigured(callback)
        c.fetchThread(id, callback)
    }

    /**
     * Replies to a thread (`POST /v1/sdk/feedback/{id}/replies`). [text] must be 1 to 2,000 characters, not only white
     * space, with no NUL: otherwise [PintivError.Kind.INVALID_REQUEST] and nothing is sent. Never logged.
     */
    @JvmStatic
    public fun sendReply(id: String, text: String, callback: PintivCallback<SdkThreadReply>) {
        val c = core ?: return failNotConfigured(callback)
        c.sendReply(id, text, callback)
    }

    /** Adds ([upvoted]) or removes the caller's upvote (`PUT`/`DELETE /v1/sdk/feedback/{id}/upvote`). */
    @JvmStatic
    public fun setUpvote(id: String, upvoted: Boolean, callback: PintivCallback<UpvoteState>) {
        val c = core ?: return failNotConfigured(callback)
        c.setUpvote(id, upvoted, callback)
    }

    /**
     * Adds ([on]) or removes the caller's [key] reaction (`PUT`/`DELETE /v1/sdk/feedback/{id}/reactions/{reaction}`).
     * [ReactionKey.THUMBS_UP] is 👍, an ordinary reaction ([setUpvote] alone upvotes). [callback] gets all five reactions
     * and the upvotes now.
     */
    @JvmStatic
    public fun setReaction(id: String, key: ReactionKey, on: Boolean, callback: PintivCallback<ReactionState>) {
        val c = core ?: return failNotConfigured(callback)
        c.setReaction(id, key, on, callback)
    }

    /**
     * Adds ([on]) or removes the caller's reaction, any one [emoji], on the feedback [id] ([replyId] null; 👍 too, an
     * ordinary reaction: [setUpvote] alone upvotes) or on one of its replies (`PUT`/`DELETE .../reactions/{emoji}`). [from]: where it was picked, for the
     * server's counts. [callback] gets the message's reactions now (`emojiReactions`; on the feedback, its upvotes too).
     */
    @JvmStatic
    public fun setEmojiReaction(id: String, replyId: String?, emoji: String, on: Boolean, from: String?, callback: PintivCallback<ReactionState>) {
        val c = core ?: return failNotConfigured(callback)
        c.setEmojiReaction(id, replyId, emoji, on, from, callback)
    }

    /**
     * App Review in pin mode: the build and the screens the team asked testers to open, from the
     * config in memory. Null unless the config says this tester build saves its screens (`reviewBuild.capture`), the
     * build isn't a store install and the app's version and build number were read. Memory only; any thread.
     */
    @JvmStatic
    public fun reviewPinsSetup(): ReviewPinsSetup? = try {
        core?.reviewPinsSetup()
    } catch (_: Throwable) {
        null
    }

    /**
     * The team's review pins on [screen] of the build [app] (`GET /v1/sdk/review-build/pins`), one attempt, with the
     * build's headers. [callback] gets them on the main thread, oldest first, at most 500.
     */
    @JvmStatic
    public fun fetchReviewPins(screen: String, app: AppBuild, callback: PintivCallback<List<SdkReviewPin>>) {
        val c = core ?: return failNotConfigured(callback)
        c.fetchReviewPins(screen, app, callback)
    }

    /** A tester's reply on a review pin (`POST /v1/sdk/feedback/{id}/replies`, text only), with the build's headers. Never logged. */
    @JvmStatic
    public fun replyToReviewPin(pinId: String, text: String, app: AppBuild, callback: PintivCallback<ReviewPinReply>) {
        val c = core ?: return failNotConfigured(callback)
        c.replyToReviewPin(pinId, text, app, callback)
    }

    /**
     * A tester's reaction on a review pin ([replyId] null) or one of its replies (`PUT`/`DELETE
     * .../reactions/{emoji}`), with the build's headers. [callback] gets the message's reactions now. No votes.
     */
    @JvmStatic
    public fun setReviewPinReaction(pinId: String, replyId: String?, emoji: String, on: Boolean, app: AppBuild, callback: PintivCallback<List<ReviewReaction>>) {
        val c = core ?: return failNotConfigured(callback)
        c.setReviewPinReaction(pinId, replyId, emoji, on, app, callback)
    }

    /**
     * Feedback like [text] on [screen] (`POST /v1/sdk/similar`), at most 3, most alike first. One attempt; the text is
     * used for this request only, never logged or kept.
     */
    @JvmStatic
    public fun findSimilar(screen: String?, text: String?, callback: PintivCallback<List<SimilarItem>>) {
        val c = core ?: return failNotConfigured(callback)
        c.findSimilar(screen, text, callback)
    }

    /** The caller's own feedback (`GET /v1/sdk/me/feedback`), newest first. */
    @JvmStatic
    public fun fetchMyFeedback(callback: PintivCallback<List<MyFeedbackItem>>) {
        val c = core ?: return failNotConfigured(callback)
        c.fetchMyFeedback(callback)
    }

    /**
     * What the caller archived (`GET /v1/sdk/me/feedback?archived=true`), newest archived first, each with its
     * [MyFeedbackItem.archivedAt] and [MyFeedbackItem.listUntil].
     */
    @JvmStatic
    public fun fetchArchivedFeedback(callback: PintivCallback<List<MyFeedbackItem>>) {
        val c = core ?: return failNotConfigured(callback)
        c.fetchMyFeedback(callback, archived = true)
    }

    /**
     * Archives ([archived]) the caller's own feedback [id] for them only, or puts it back
     * (`POST`/`DELETE /v1/sdk/me/feedback/{id}/archive`). [from] (`menu`, `toast` or `my_feedback`) is for pintiv's counts.
     */
    @JvmStatic
    public fun setArchived(id: String, archived: Boolean, from: String?, callback: PintivCallback<Unit>) {
        val c = core ?: return failNotConfigured(callback)
        c.setArchived(id, archived, from, callback)
    }

    /** Deletes the caller's own feedback [id] for everyone (`DELETE /v1/sdk/feedback/{id}`). */
    @JvmStatic
    public fun deleteFeedback(id: String, callback: PintivCallback<Unit>) {
        val c = core ?: return failNotConfigured(callback)
        c.deleteFeedback(id, callback)
    }

    /**
     * Edits the caller's own comment on feedback [id] (`PATCH /v1/sdk/feedback/{id}` with `{text}`), one attempt. Once
     * the team has replied or set a status, it fails with the error code `edit_closed`.
     */
    @JvmStatic
    public fun editFeedback(id: String, text: String, callback: PintivCallback<FeedbackEdited>) {
        val c = core ?: return failNotConfigured(callback)
        c.editFeedback(id, text, callback)
    }

    /** Deletes the caller's own reply [replyId] on feedback [id] (`DELETE /v1/sdk/feedback/{id}/replies/{replyId}`). */
    @JvmStatic
    public fun deleteReply(id: String, replyId: String, callback: PintivCallback<Unit>) {
        val c = core ?: return failNotConfigured(callback)
        c.deleteReply(id, replyId, callback)
    }

    /** Marks the caller's feedback [id] as seen (`POST /v1/sdk/me/feedback/{id}/seen`). */
    @JvmStatic
    public fun markSeen(id: String, callback: PintivCallback<Unit>) {
        val c = core ?: return failNotConfigured(callback)
        c.markSeen(id, callback)
    }

    /** A My feedback thumbnail's bytes: only from the API's own server, never through a redirect, at most 256 KB. */
    @JvmStatic
    public fun fetchThumbnail(url: String, callback: PintivCallback<ByteArray>) {
        val c = core ?: return failNotConfigured(callback)
        c.fetchThumbnail(url, callback)
    }

    /** [marks] as `meta.annotations` sends them (capped and clamped), or `[]` (debug fake and tests). */
    @JvmStatic
    public fun annotationsJson(marks: List<AnnotationMark>): String = Annotations.json(marks)?.toString() ?: "[]"

    /** The marks drawn on the screenshot (`meta.annotations`), replacing any earlier ones. */
    @JvmStatic
    public fun setAnnotations(marks: List<AnnotationMark>): PintivDraft? = core?.updateDraft { it.annotations = marks.toList() }

    // --- Draft ---

    /**
     * Starts a new draft (replacing any other), with the masked screenshot or none (text only). With [scope], only on
     * the core of that key and server (null otherwise, so a draft never goes to another server).
     */
    @JvmStatic
    @JvmOverloads
    public fun newDraft(screenshot: DraftScreenshot?, screenId: String?, scope: String? = null): PintivDraft? =
        holder.coreFor(scope)?.newDraft(screenshot, screenId)

    /** The live draft, or null. */
    @JvmStatic
    public val draft: PintivDraft? get() = core?.drafts?.current()

    @JvmStatic
    public fun setComment(comment: String): PintivDraft? = core?.updateDraft { it.comment = comment }

    @JvmStatic
    public fun setType(type: FeedbackType?): PintivDraft? = core?.updateDraft { it.type = type }

    /**
     * Deprecated: the server accepts the draft's contact email and ignores it (it isn't stored, and the team never sees
     * it); this version still sends it, until the next release. To let the team reply, give an identity token with an
     * `email` claim (`identify`), or use pintiv's sign-in for updates.
     */
    @Deprecated("The server ignores a contact email. Use an identity token with an email claim, or sign-in for updates.")
    @JvmStatic
    public fun setContactEmail(email: String?): PintivDraft? = core?.updateDraft { it.contactEmail = email?.trim()?.takeIf { e -> e.isNotEmpty() } }

    /** The pin, 0 to 1 across and down the screenshot; null removes it. */
    @JvmStatic
    public fun setPin(x: Double?, y: Double?): PintivDraft? = core?.updateDraft {
        val ok = x != null && y != null && x.isFinite() && y.isFinite()
        it.pinX = if (ok) x?.coerceIn(0.0, 1.0) else null
        it.pinY = if (ok) y?.coerceIn(0.0, 1.0) else null
        if (!ok) it.anchorJson = null
    }

    /**
     * The pin's anchor (`meta.anchor`), as the API's JSON; null removes it. One over 1,024 bytes is dropped. Sent only
     * with the pin.
     */
    @JvmStatic
    public fun setAnchor(json: String?): PintivDraft? = core?.updateDraft {
        it.anchorJson = json?.takeIf { j -> j.toByteArray(Charsets.UTF_8).size <= ApiClient.MAX_ANCHOR_BYTES }
    }

    /**
     * The images the person added to the comment (JPEGs the SDK already shrank and stripped), in order: at most
     * [ApiClient.MAX_IMAGES], each 1 byte to 2 MB; others are left out. The arrays are kept as given, not copied
     * (memory): the caller must not change them afterwards.
     */
    @JvmStatic
    public fun setImages(images: List<ByteArray>): PintivDraft? = core?.setImages(images)

    /** `meta.updates`: true (asked for update emails), false (turned off for this feedback), or null for no choice. */
    @JvmStatic
    public fun setWantsUpdates(wants: Boolean?): PintivDraft? = core?.updateDraft { it.wantsUpdates = wants }

    @JvmStatic
    public fun discardDraft() {
        core?.discardDraft()
    }

    /** Sends the draft (see [NetCore.submit]). [callback] gets the submission's ID. */
    @JvmStatic
    public fun submit(callback: PintivCallback<String?>?) {
        submit(null, callback)
    }

    /**
     * [submit], only on the core of [scope] (key and server; any when null): after a switch to another, the callback
     * gets "not configured" and nothing is sent.
     */
    @JvmStatic
    public fun submit(scope: String?, callback: PintivCallback<String?>?) {
        val c = holder.coreFor(scope) ?: return failNotConfigured(callback)
        c.submit(callback)
    }

    /**
     * [submit] with saving offline: a send that finds no connection is saved on the device and [callback] gets
     * [PintivError.Kind.SAVED_OFFLINE]; it sends itself later ([flushOutbox]).
     */
    @JvmStatic
    public fun submitOrSave(scope: String?, callback: PintivCallback<String?>?) {
        val c = holder.coreFor(scope) ?: return failNotConfigured(callback)
        c.submit(saveOffline = true, cb = callback)
    }

    // --- Outbox ---

    /** Receives the outbox's events (counts only) on the main thread. Null stops them. */
    @JvmStatic
    public fun setOutboxEventSink(sink: ((OutboxEvent) -> Unit)?) {
        outboxEvents = sink
    }

    /** Whether reports wait on the device, for any project: lists the folder only. Worker thread only. */
    @JvmStatic
    public fun hasSavedReports(): Boolean = try {
        // The outbox's first look (the launch gate, or feedback opening) reads reset()'s flag too, on this worker.
        loadResetState()
        outboxInstance?.hasWaiting() ?: appContext?.let { outbox(it).hasWaiting() } ?: false
    } catch (_: Throwable) {
        false
    }

    /** Sends this user's saved reports, oldest first; [callback] gets the number sent (-1: a flush is running). */
    @JvmStatic
    public fun flushOutbox(callback: PintivCallback<Int>?) {
        val c = core ?: return failNotConfigured(callback)
        c.flushOutbox(callback)
    }

    /** Asks a running flush to stop after the report on its way. */
    @JvmStatic
    public fun cancelFlush() {
        outboxInstance?.cancelFlush()
    }

    /** This user's saved reports, oldest first (My feedback's "Waiting to send"). */
    @JvmStatic
    public fun savedReports(callback: PintivCallback<List<SavedReport>>) {
        val c = core ?: return failNotConfigured(callback)
        c.savedReports(callback)
    }

    /** A saved report's masked JPEG, for its thumbnail. Keep it in memory only. */
    @JvmStatic
    public fun savedScreenshot(id: String, callback: PintivCallback<ByteArray?>) {
        val c = core ?: return failNotConfigured(callback)
        c.savedScreenshot(id, callback)
    }

    /** Discards a saved report: false when it isn't this user's, is gone, or is being sent now. */
    @JvmStatic
    public fun discardSavedReport(id: String, callback: PintivCallback<Boolean>?) {
        val c = core ?: return failNotConfigured(callback)
        c.discardSavedReport(id, callback)
    }

    /**
     * The person deleted the report they just sent ([idempotencyKey]: its draft's [PintivDraft.id]) while it's on its way
     * or waiting on the device: it's taken out of the outbox and never kept nor sent again, after a relaunch too (its
     * key is kept on the device for 7 days, 50 keys at most). One the server takes anyway still reports its submission ID
     * to [submitOrSave]'s callback (the caller deletes it there); one that fails isn't saved (never
     * [PintivError.Kind.SAVED_OFFLINE]). Any thread; returns at once (the file work runs on the network's worker), never
     * throws. `reset()` keeps the list.
     */
    @JvmStatic
    public fun withdrawSubmission(idempotencyKey: String) {
        try {
            // Building the outbox touches no file (its folder is resolved on first use).
            // The core it was sent with deletes it on its own server if it landed; without one, the outbox alone.
            val c = core
            if (c != null) return c.withdraw(idempotencyKey)
            val o = outboxInstance ?: appContext?.let { outbox(it) } ?: return
            o.markWithdrawn(idempotencyKey)
            NetExecutor.execute(Runnable { o.withdraw(idempotencyKey) })
        } catch (t: Throwable) {
            NetLog.d("withdraw failed: ${t.javaClass.simpleName}")
        }
    }

    /** Receives the draft's state on the main thread. */
    @JvmStatic
    public fun setDraftListener(listener: DraftListener?) {
        draftListener = listener
    }

    // --- Identity ---

    @JvmStatic
    public fun identify(token: String?) {
        identifyPerson(token)
    }

    /**
     * As [identify], and returns whether the person changed (another `sub`, someone where there was nobody, or the
     * reverse): false for a renewed token of the same person. True when pintiv isn't configured (nothing to compare).
     */
    @JvmStatic
    public fun identifyPerson(token: String?): Boolean {
        val c = core
        if (c == null) {
            NetLog.d("identify ignored: call Pintiv.configure first")
            return true
        }
        val before = c.identityToken()
        val changed = c.identify(token)
        // Someone else, or nobody any more: the comment kept on the device for the person before is never offered on.
        try {
            PintivKeptDraft.identityChanged(before, c.identityToken())
        } catch (_: Throwable) {
        }
        return changed
    }

    @JvmStatic
    public fun setContext(values: Map<String, String>?) {
        core?.setContext(values) ?: NetLog.d("setContext ignored: call Pintiv.configure first")
    }

    /** The context kept by [setContext]. */
    @JvmStatic
    public val context: Map<String, String> get() = core?.context() ?: emptyMap()

    /** Clears identity, context, the session (revoked on the server, best effort) and the draft. */
    @JvmStatic
    public fun reset() {
        // Inside [resetIfNeeded]: clean is recorded once the reset's file, Keystore and outbox work has finished.
        val done = pendingResetDone.get()?.also { pendingResetDone.remove() } ?: {}
        // The kept Branding goes too (memory at once, the file on the executor).
        try {
            if (appContext != null) brandingKeeper.reset()
        } catch (_: Throwable) {
        }
        core?.reset(done) ?: done()
    }

    /**
     * Something unsent the feedback UI holds (an open flow, a kept draft, a comment held for Undo or queued): the next
     * `reset()` is a full one. In memory at once (main thread is fine), written to the SDK's file off it.
     */
    @JvmStatic
    public fun noteSomethingToForget() {
        try {
            resetState.changed()
        } catch (_: Throwable) {
        }
    }

    /**
     * The person now, kept for [keepForSender] (the app turning pintiv off keeps the comments held for Undo for whoever
     * wrote them, whoever is identified after). -1 with no network core.
     */
    @JvmStatic
    public fun senderSnapshot(): Int = try {
        core?.senderSnapshot() ?: -1
    } catch (_: Throwable) {
        -1
    }

    /** Taken before `reset()` runs: whom [keepForSender] keeps a comment for. -1 with no network core. */
    @JvmStatic
    public fun senderTicket(): Int = try {
        core?.senderTicket() ?: -1
    } catch (_: Throwable) {
        -1
    }

    /**
     * A comment the feedback UI held (for Undo, or queued) when `reset()` ran: kept in the outbox for the person who
     * wrote it ([ticket], from [senderTicket] before the reset), quietly; it sends later as them and is never listed to
     * the next person. Only for the project and server it was written for ([scope]). Never throws.
     */
    @JvmStatic
    public fun keepForSender(
        ticket: Int,
        scope: String?,
        screenshot: DraftScreenshot?,
        screenId: String?,
        comment: String,
        type: FeedbackType?,
        pinX: Double?,
        pinY: Double?,
        anchorJson: String?,
        wantsUpdates: Boolean?,
        annotations: List<AnnotationMark>,
        images: List<ByteArray>,
    ) {
        try {
            val c = core ?: return
            if (ticket < 0 || scope == null || scope != c.scope) return
            val withPin = screenshot != null && pinX != null && pinY != null
            c.keepForSender(
                ticket,
                DraftContent(
                    comment = comment, type = type, screenId = screenId,
                    pinX = if (withPin) pinX else null, pinY = if (withPin) pinY else null,
                    screenshot = screenshot, wantsUpdates = wantsUpdates,
                    annotations = if (screenshot != null) annotations else emptyList(),
                    anchorJson = if (withPin) anchorJson else null,
                    images = images.filter { it.size in 1..ApiClient.MAX_IMAGE_BYTES }.take(ApiClient.MAX_IMAGES),
                ),
            )
        } catch (t: Throwable) {
            NetLog.d("keepForSender failed: ${t.javaClass.simpleName}")
        }
    }

    /** The running [resetIfNeeded]'s completion, for the [reset] its `full` calls (same thread). */
    private val pendingResetDone = ThreadLocal<(() -> Unit)?>()

    /**
     * Whether `reset()` has anything to forget since the last full one: an identity token, a non-empty context or a
     * sign-in session set since. One boolean in the SDK's file (`resetClean`), cached in memory, read off the main
     * thread on a worker already running: the tour's read of the same file just after launch ([loadResetFlag]), the
     * first config fetch's ([NetCore]) or the outbox's first look at its folder ([hasSavedReports]); never by
     * [configure], which starts no thread. Before it's read, a reset is a full one.
     */
    private val resetState = ResetState(
        read = { appContext?.let { ResetFlagFile.read(it) } },
        write = { clean -> appContext?.let { ResetFlagFile.write(it, clean) } },
        worker = { r -> NetExecutor.execute(r) },
    )

    /** Reads reset()'s flag once, on the calling worker thread (never the main one); never throws. */
    private fun loadResetState() {
        try {
            if (resetState.isClean == null) resetState.load()
        } catch (_: Throwable) {
        }
    }

    /** Whether [loadResetFlag] (or a change since launch) made `reset()`'s flag known in this process. */
    @PintivInternalApi
    @JvmStatic
    public val isResetFlagRead: Boolean get() = resetState.isClean != null

    /**
     * Reads `reset()`'s flag (`resetClean`) now, once per process, on the calling thread: a background thread already
     * running, never the main one. The feedback UI calls it from the tour's read of the same file just after launch, so
     * a `reset()` soon after launch knows whether it has anything to forget, with no thread of its own. Never throws.
     */
    @PintivInternalApi
    @JvmStatic
    public fun loadResetFlag() {
        if (appContext == null) return
        loadResetState()
    }

    /**
     * `Pintiv.reset()`: runs [full] (the whole reset, at once, on this thread; it must call [reset]) unless known to
     * have nothing to forget since the last full one, when it does nothing at all (a debug log line). Never throws.
     */
    @JvmStatic
    public fun resetIfNeeded(full: Runnable) {
        // The kept Branding goes with every reset, even one with nothing else to forget (memory at once, the file on
        // the executor), as the docs say.
        try {
            if (appContext != null) brandingKeeper.reset()
        } catch (_: Throwable) {
        }
        try {
            resetState.reset { done ->
                pendingResetDone.set(done)
                try {
                    full.run()
                } finally {
                    pendingResetDone.remove()
                }
            }
        } catch (t: Throwable) {
            NetLog.d("reset failed: ${t.javaClass.simpleName}")
        }
    }

    // --- Sign-in ---

    /** Who signed in, as known in memory; null when signed out or before the session was read ([loadSignedInCustomer]). */
    @JvmStatic
    public val signedInCustomer: SignedInCustomer? get() = core?.signedInCustomer

    /** Reads the stored session off the main thread; [callback] gets who signed in, or null. */
    @JvmStatic
    public fun loadSignedInCustomer(callback: PintivCallback<SignedInCustomer?>) {
        val c = core ?: return failNotConfigured(callback)
        c.loadSignedInCustomer(callback)
    }

    @JvmStatic
    public fun requestEmailCode(email: String, callback: PintivCallback<EmailCodeSent>?) {
        val c = core ?: return failNotConfigured(callback)
        c.requestEmailCode(email, callback)
    }

    @JvmStatic
    public fun verifyEmailCode(email: String, code: String, callback: PintivCallback<SignedInCustomer>?) {
        val c = core ?: return failNotConfigured(callback)
        c.verifyEmailCode(email, code, callback)
    }

    /**
     * Signs in with Google in a Custom Tab, with PKCE. The host app must route its return URL to
     * [PintivAuthRedirectActivity] (see the README). [callback] gets who signed in, or the failure (cancelled when the
     * user closes the tab).
     */
    @JvmStatic
    public fun startGoogleSignIn(activity: Activity, callback: PintivCallback<SignedInCustomer>?) {
        val c = core ?: return failNotConfigured(callback)
        c.startGoogleSignIn({ url -> PintivAuthActivity.launch(activity, url) }, callback)
    }

    /**
     * The sign-in methods to offer now: the config's, with Google only when the config names a callback scheme and the
     * host app routes it to [PintivAuthRedirectActivity] (else email only, with a debug log line). Empty before the
     * first config.
     */
    @JvmStatic
    public fun offeredSignInMethods(): List<SignInMethod> {
        val c = config ?: return emptyList()
        val scheme = c.callbackScheme
        // The manifest check is a PackageManager call: made on the executor when the config arrives, read here.
        val known = declaredCache?.takeIf { it.first == scheme }?.second
        if (scheme != null && known == null) warmRedirect(scheme)
        // Logged once per answer, and not before the check has run.
        val log = known != null && (scheme to known) != lastLogged
        lastLogged = scheme to known
        return SignInOffer.methods(c.signInMethods, scheme, log) { known == true }
    }

    @Volatile
    private var declaredCache: Pair<String, Boolean>? = null

    @Volatile
    private var lastLogged: Pair<String?, Boolean?>? = null

    /** Works out, on the executor, whether the host routes [scheme] to [PintivAuthRedirectActivity]. */
    private fun warmRedirect(scheme: String) {
        val app = appContext ?: return
        if (declaredCache?.first == scheme) return
        try {
            NetExecutor.execute { declaredCache = scheme to redirectDeclared(app, scheme) }
        } catch (_: Throwable) {
        }
    }

    /** Whether the host app's manifest routes `<scheme>://pintiv-auth` to [PintivAuthRedirectActivity]. Executor only. */
    private fun redirectDeclared(app: Context, scheme: String): Boolean = try {
        val probe = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("$scheme://${SignInOffer.REDIRECT_HOST}"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .setPackage(app.packageName)
        @Suppress("DEPRECATION")
        val found = app.packageManager.queryIntentActivities(probe, 0)
        found.any { it.activityInfo?.name == PintivAuthRedirectActivity::class.java.name }
    } catch (_: Throwable) {
        false
    }

    /**
     * Signs out: the session is forgotten at once, and revoked on the server (best effort). Reports saved on the device
     * stay: each still sends as its sender, one made in this session signed out of pintiv.
     */
    @JvmStatic
    public fun signOut(callback: PintivCallback<Unit>?) {
        val c = core ?: return failNotConfigured(callback)
        c.signOut(callback)
    }

    internal fun handleRedirect(code: String?, error: String?): Boolean = core?.handleRedirect(code, error) ?: false

    /** Cancels a browser sign-in under way (the flow that asked for it closed). Its callback gets "cancelled". */
    @JvmStatic
    public fun cancelSignIn() {
        core?.cancelPendingSignIn()
    }

    internal fun cancelPendingSignIn() {
        core?.cancelPendingSignIn()
    }

    internal fun hasPendingSignIn(): Boolean = core?.hasPendingSignIn() ?: false

    /**
     * Opens a chooser link (the ideas board) in a Custom Tab from [activity], as sign-in does, with nothing added to the
     * URL. A browser without Custom Tabs ignores the request's extras and opens the page itself; with no browser that
     * takes the Custom Tab intent, a plain view intent is tried. False (nothing opened) for a URL [EntryParser.isValidLink]
     * refuses, or when no app can open it. Main thread; never throws.
     */
    @JvmStatic
    public fun openLink(activity: Activity, url: String): Boolean {
        if (!EntryParser.isValidLink(url)) return false
        return try {
            activity.startActivity(customTabIntent(url))
            true
        } catch (_: android.content.ActivityNotFoundException) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                true
            } catch (t: Throwable) {
                NetLog.d("link: no browser (${t.javaClass.simpleName})")
                false
            }
        } catch (t: Throwable) {
            NetLog.d("link: couldn't open (${t.javaClass.simpleName})")
            false
        }
    }

    // --- Usage counts ---

    /**
     * The usage events' uploader (anonymous counts of the feedback flow, `POST /v1/sdk/events`): made with the first
     * event, never at configure. Each batch goes to the core in use when it's sent.
     */
    @Volatile
    private var usageUploader: UsageUploader? = null

    @Volatile
    private var usageEnabled = true

    @Volatile
    private var usageHolding = true

    private fun usage(): UsageUploader = usageUploader ?: synchronized(this) {
        usageUploader ?: UsageUploader(UsageExecutor, SystemClockSource) { body -> holder.core?.usageRequest(body) }.also {
            it.setEnabled(usageEnabled)
            it.setHolding(usageHolding)
            usageUploader = it
        }
    }

    /**
     * Queues the SDK event [name] for pintiv's usage counts, with the properties its spec allows of [candidates]
     * ([UsageEventSpec]), at the device time [wallMillis]. False (nothing queued) when it isn't an event the API takes,
     * a required property is missing, or the counts are off. Cheap: safe on the main thread.
     */
    @JvmStatic
    public fun recordUsage(name: String, candidates: Map<String, Any?>, wallMillis: Long): Boolean = try {
        if (!usageEnabled) {
            false
        } else {
            val event = UsageEventSpec.event(name, candidates, wallMillis)
            if (event == null) NetLog.d("usage: $name not sent (not an API event, or a property missing)")
            event != null && usage().let { it.record(event); true }
        }
    } catch (t: Throwable) {
        NetLog.d("usage: record failed (${t.javaClass.simpleName})")
        false
    }

    /** On (the default) or off (`usageAnalytics = false`, or pintiv turned off): off drops what waits. */
    @JvmStatic
    public fun setUsageEnabled(on: Boolean) {
        usageEnabled = on
        try {
            usageUploader?.setEnabled(on)
        } catch (_: Throwable) {
        }
    }

    /** While on, timed sends wait for [flushUsage] unless a full batch waits (one feedback flow, one batch). */
    @JvmStatic
    public fun setUsageHolding(hold: Boolean) {
        usageHolding = hold
        try {
            usageUploader?.setHolding(hold)
        } catch (_: Throwable) {
        }
    }

    /** Sends the usage events waiting now: feedback closed, or (with [background]) the app went to the background. */
    @JvmStatic
    public fun flushUsage(background: Boolean) {
        try {
            val u = usageUploader ?: return
            if (background) u.flushNow() else u.flushSoon()
        } catch (_: Throwable) {
        }
    }

    /**
     * Whether the network event being delivered now (main thread, inside the [setEventSink] sink) is stale: a retired
     * core's (another key or host) or a send's begun before `reset()`. The app still gets it; pintiv's counts don't.
     */
    @JvmStatic
    public val isDeliveringStaleEvent: Boolean get() = NetEvents.deliveringStale

    /** Drops the usage events waiting (`Pintiv.reset()`, before the install ID changes). */
    @JvmStatic
    public fun resetUsage() {
        try {
            usageUploader?.reset()
        } catch (_: Throwable) {
        }
    }

    // --- Where users may get stuck ---

    @Volatile
    private var stuckFlagStore: StuckSignalsFlagStore? = null

    private fun stuckFlags(app: Context): StuckSignalsFlagStore = stuckFlagStore ?: synchronized(this) {
        stuckFlagStore ?: StuckSignalsFlagStore.of(app).also { stuckFlagStore = it }
    }

    /**
     * A full `Pintiv.reset()`: Where users may get stuck's kept settings (`shared_prefs/pintiv_stuck_signals.xml`) are
     * deleted, file and all; the next look asks the API again. Worker thread only (disk work). Never throws.
     */
    @JvmStatic
    public fun clearStuckSignalSettings() {
        try {
            val app = appContext ?: return
            stuckFlags(app).clear()
        } catch (_: Throwable) {
        }
    }

    /** Whether Where users may get stuck may count, and whether that answer is from today (UTC; else ask again). */
    public class StuckState(public val on: Boolean, public val fresh: Boolean)

    /**
     * Whether Where users may get stuck may count for the current project and API, from the newest config known: the
     * one in memory when there is one (unless the API refused a batch with `403` since it was fetched), else the one kept
     * from an earlier launch. Worker thread (the first call reads the preferences file). Off without a project key.
     */
    @JvmStatic
    public fun stuckSignalsState(): StuckState = try {
        val c = core
        val app = appContext
        if (c == null || app == null || c.baseUrl == BaseUrls.OFF) {
            StuckState(on = false, fresh = false)
        } else {
            val scopeId = StuckSignalsSender.scopeId(c.scope)
            val now = System.currentTimeMillis()
            val today = StuckSignalRules.utcDay(now)
            val flags = stuckFlags(app)
            val inMemory = c.configWithWallTime()
            val refused = flags.refusedAt(scopeId)
            if (inMemory != null) {
                val (config, fetchedAt) = inMemory
                if (refused != null && refused >= fetchedAt) {
                    StuckState(on = false, fresh = StuckSignalRules.utcDay(refused) == today)
                } else {
                    StuckState(on = config.stuckSignals, fresh = StuckSignalRules.utcDay(fetchedAt) == today)
                }
            } else {
                val kept = flags.entry(scopeId)
                if (kept == null || (refused != null)) StuckState(on = false, fresh = refused != null && StuckSignalRules.utcDay(refused) == today)
                else StuckState(on = kept.on, fresh = kept.day == today)
            }
        }
    } catch (_: Throwable) {
        StuckState(on = false, fresh = false)
    }

    /**
     * Whether the config in memory turns Where users may get stuck off now (it says `false`, or a batch was refused with
     * `403` since it was fetched). Memory only: cheap on the main thread. False without a config in memory.
     */
    @JvmStatic
    public fun stuckSignalsOffInMemory(): Boolean = try {
        val c = core
        val inMemory = c?.configWithWallTime()
        when {
            c == null -> true
            inMemory == null -> false
            !inMemory.first.stuckSignals -> true
            else -> stuckFlagStore?.refusedAt(StuckSignalsSender.scopeId(c.scope))?.let { it >= inMemory.second } ?: false
        }
    } catch (_: Throwable) {
        true
    }

    /**
     * The screens the project excludes from screenshots (`excludedScreenIds` of the config in memory, else of the last
     * one kept): never counted either. Worker thread.
     */
    @JvmStatic
    public fun stuckExcludedScreens(): Set<String> = try {
        val c = core
        val app = appContext
        when {
            c == null || app == null -> emptySet()
            else -> c.cachedConfig()?.excludedScreenIds ?: stuckFlags(app).entry(StuckSignalsSender.scopeId(c.scope))?.excluded ?: emptySet()
        }
    } catch (_: Throwable) {
        emptySet()
    }

    /** The current project and API as the counts keep them (a SHA-256 of `key|baseUrl`), or null. Cheap. */
    @JvmStatic
    public fun stuckScopeId(): String? = try {
        core?.takeIf { it.baseUrl != BaseUrls.OFF }?.scope?.let { StuckSignalsSender.scopeId(it) }
    } catch (_: Throwable) {
        null
    }

    // --- App Review (tester builds save each screen once per build) ---

    /**
     * The build App Review saves under: a tester build (debuggable, or configured as a testing build) whose version and
     * build number were read at the first config fetch and fit the spec. Null otherwise (a Google Play install with the
     * production server included), before [configure] and before the first config fetch.
     */
    @JvmStatic
    public fun reviewBuildRef(): BuildReviewRef? = try {
        core?.reviewBuildRef()
    } catch (_: Throwable) {
        null
    }

    /** The API refused a batch for [scopeId] with `403`: counting stops until a config says `true` again. */
    @JvmStatic
    public fun stuckSignalsRefused(scopeId: String) {
        try {
            val c = core ?: return
            val app = appContext ?: return
            if (StuckSignalsSender.scopeId(c.scope) != scopeId) return
            val now = System.currentTimeMillis()
            stuckFlags(app).turnOff(scopeId, StuckSignalRules.utcDay(now), now)
        } catch (_: Throwable) {
        }
    }

    /**
     * Asks the API for the config once (within the requests' bounds) and waits for it, at most [timeoutMillis]. Worker
     * thread only (never the main thread: the answer is delivered there).
     */
    @JvmStatic
    public fun fetchConfigForStuckSignals(timeoutMillis: Long) {
        try {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return
            val c = core ?: return
            val latch = java.util.concurrent.CountDownLatch(1)
            val asked = c.requestConfig(PintivCallback { latch.countDown() }, joinRunning = true)
            if (asked) latch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    /** What sends a batch for the project and API in use now ([stuckScopeId]): null without one. */
    @JvmStatic
    public fun stuckPoster(): StuckPoster? {
        val c = core ?: return null
        return StuckPoster { body -> if (holder.core === c) c.sendStuckSignals(body) else null }
    }

    /**
     * `POST /v1/sdk/review-build/screens` for [screenKey] under [ref], one attempt: [jpeg] null asks whether the build
     * needs the screen; else sends the masked JPEG. Only under [scope] (the project and server in use): another one
     * fails at once with nothing sent. [callback] gets the answer on the main thread. Never throws.
     */
    @JvmStatic
    public fun reviewBuildScreen(scope: String, ref: BuildReviewRef, screenKey: String, jpeg: ByteArray?, callback: (BuildReviewResult) -> Unit) {
        try {
            val c = core
            if (c == null || c.scope != scope) return refuseReview(callback)
            c.reviewBuildScreen(ref, screenKey, jpeg, callback)
        } catch (_: Throwable) {
            refuseReview(callback)
        }
    }

    /** `POST /v1/sdk/review-build/taps` from [fromScreenKey] under [ref] (1 to 20 [taps]), as [reviewBuildScreen]. */
    @JvmStatic
    public fun reviewBuildTaps(scope: String, ref: BuildReviewRef, fromScreenKey: String, taps: List<BuildReviewTap>, callback: (BuildReviewResult) -> Unit) {
        try {
            val c = core
            if (c == null || c.scope != scope) return refuseReview(callback)
            c.reviewBuildTaps(ref, fromScreenKey, taps, callback)
        } catch (_: Throwable) {
            refuseReview(callback)
        }
    }

    private fun refuseReview(callback: (BuildReviewResult) -> Unit) {
        AndroidMainThread.post(guarded(Runnable { callback(BuildReviewResult.Failed(BuildReviewResult.FailureKind.FAILED)) }))
    }

    @Volatile
    private var reviewOutboxInstance: BuildReviewOutbox? = null

    private fun reviewOutbox(): BuildReviewOutbox? {
        val app = appContext ?: return null
        return reviewOutboxInstance ?: synchronized(this) {
            reviewOutboxInstance ?: BuildReviewOutbox({ outboxDir(app, "build-review") }, System::currentTimeMillis).also { reviewOutboxInstance = it }
        }
    }

    /** Saves a masked screen [jpeg] that couldn't be sent, off the main thread; [done] (main thread) says whether it was. */
    @JvmStatic
    public fun reviewOutboxSave(scope: String, ref: BuildReviewRef, screenKey: String, jpeg: ByteArray, done: ((Boolean) -> Unit)?) {
        reviewOutboxWork(done, false) { o -> o.save(scope, ref, screenKey, jpeg) }
    }

    /** [scope]'s saved screens, oldest first, read off the main thread; [done] gets them on the main thread. */
    @JvmStatic
    public fun reviewOutboxItems(scope: String, done: (List<BuildReviewSavedScreen>) -> Unit) {
        reviewOutboxWork(done, emptyList()) { o -> o.items(scope) }
    }

    /** A saved screen's JPEG (null when it's gone), read off the main thread. */
    @JvmStatic
    public fun reviewOutboxImage(item: BuildReviewSavedScreen, done: (ByteArray?) -> Unit) {
        reviewOutboxWork(done, null) { o -> o.image(item) }
    }

    /** Deletes a saved screen, off the main thread. */
    @JvmStatic
    public fun reviewOutboxDelete(id: String) {
        reviewOutboxWork(null, Unit) { o -> o.delete(id) }
    }

    /** Deletes every saved screen (`Pintiv.reset()`), off the main thread. */
    @JvmStatic
    public fun reviewOutboxClear() {
        reviewOutboxWork(null, Unit) { o -> o.deleteAll() }
    }

    private fun <T> reviewOutboxWork(done: ((T) -> Unit)?, fallback: T, work: (BuildReviewOutbox) -> T) {
        val reply = { v: T -> if (done != null) AndroidMainThread.post(guarded(Runnable { done(v) })) }
        try {
            // The same serial lane as App Review's requests: saves and deletes run in the order they were asked for.
            ReviewExecutor.execute(Runnable {
                val v = try {
                    reviewOutbox()?.let(work) ?: fallback
                } catch (t: Throwable) {
                    // The outbox catches its own storage failures: this one is pintiv's own.
                    NetFailSafe.report(t)
                    fallback
                }
                reply(v)
            })
        } catch (_: Throwable) {
            reply(fallback)
        }
    }

    // --- "Is this fixed for you?" ---

    @Volatile
    private var fixOutboxInstance: FixAnswerOutbox? = null

    private fun fixOutbox(): FixAnswerOutbox? {
        val app = appContext ?: return null
        return fixOutboxInstance ?: synchronized(this) {
            fixOutboxInstance ?: FixAnswerOutbox({ outboxDir(app, "fix-answers") }, System::currentTimeMillis).also { fixOutboxInstance = it }
        }
    }

    /**
     * The ask was put in front of the person: `POST /v1/sdk/fix-asks/{id}/shown`, once, off the main thread (a failure
     * is dropped: a Not now counts as the showing too). Never throws.
     */
    @JvmStatic
    public fun fixAskShown(askId: String) {
        val c = core ?: return
        try {
            FixAskExecutor.execute(Runnable { c.sendFixAskShown(askId) })
        } catch (_: Throwable) {
        }
    }

    /**
     * The ask's thumbnail ([SdkFixAsk.thumbnail]'s link), loaded once off the main thread with no credentials: its bytes
     * on the main thread, or null (a `404`, a `503`, no connection, not an image, another host). Never retried, never
     * cached, never logged. Never throws.
     */
    @JvmStatic
    public fun fetchFixAskThumbnail(askId: String, url: String, done: (ByteArray?) -> Unit) {
        val reply = { b: ByteArray? -> AndroidMainThread.post(guarded(Runnable { done(b) })) }
        val c = core ?: return reply(null)
        try {
            FixAskExecutor.execute(Runnable { reply(c.fetchFixAskThumbnail(askId, url)) })
        } catch (_: Throwable) {
            reply(null)
        }
    }

    /**
     * Sends the person's [answer] (with [text] and the masked screen [jpeg], for a still-happening answer only), off the
     * main thread: at once, or, with no connection (or a server that asks to wait), saved on the device and sent later
     * ([flushFixAnswers]), as reports are. [done] gets what became of it on the main thread. Never throws.
     */
    @JvmStatic
    public fun answerFixAsk(askId: String, answer: FixAnswer, text: String?, jpeg: ByteArray?, done: ((FixAnswerResult) -> Unit)?) {
        val reply = { r: FixAnswerResult -> if (done != null) AndroidMainThread.post(guarded(Runnable { done(r) })) }
        val c = core ?: return reply(FixAnswerResult.DROPPED)
        try {
            // Something on disk, or sent, for this person: the next reset() is a full one.
            resetState.changed()
            FixAskExecutor.execute(Runnable {
                val queue = fixQueue(c)
                val scope = c.fixAnswerScope()
                val result = queue.answer(scope, askId, answer, text, jpeg)
                NetLog.d("fix answer: $result")
                reply(result)
                // Sent: the answers waiting from before go too.
                if (result == FixAnswerResult.SENT) queue.flush(scope) { core === c }
            })
        } catch (_: Throwable) {
            reply(FixAnswerResult.DROPPED)
        }
    }

    /**
     * Sends the answers waiting on the device for this project and server, oldest first, off the main thread: one at a
     * time, stopping at the first that must wait again (no connection). Each sent or refused is deleted; each that
     * waits counts a try (dropped after [FixAnswerOutbox.MAX_ATTEMPTS], or 7 days). Never throws.
     */
    @JvmStatic
    public fun flushFixAnswers() {
        val c = core ?: return
        try {
            FixAskExecutor.execute(Runnable { fixQueue(c).flush(c.fixAnswerScope()) { core === c } })
        } catch (_: Throwable) {
        }
    }

    /** [c]'s way of sending answers, with the outbox shared by every core (it keeps each answer's project and server). */
    private fun fixQueue(c: NetCore): FixAnswerQueue = FixAnswerQueue({ fixOutbox() }) { id, a, t, j -> c.sendFixAnswer(id, a, t, j) }

    @Volatile
    private var sentMarkInstance: FixAskSentMark? = null

    private fun sentMark(): FixAskSentMark? {
        val app = appContext ?: return null
        return sentMarkInstance ?: synchronized(this) {
            sentMarkInstance ?: FixAskSentMark { outboxDir(app, "fix-mark") }.also { sentMarkInstance = it }
        }
    }

    /** This install has sent feedback: the mark is kept (off the main thread). Never throws. */
    private fun markFeedbackSent(scope: String) {
        try {
            FixAskExecutor.execute(Runnable { sentMark()?.set(scope) })
        } catch (_: Throwable) {
        }
    }

    /**
     * Whether "Is this fixed for you?" may ask for the config by itself this session: the app has identified someone
     * (an identity token), or this install has sent feedback before (the mark). Read off the main thread; [done] gets
     * it on the main thread. False before configure. Never throws.
     */
    @JvmStatic
    public fun fixAskMayFetchConfig(done: (Boolean) -> Unit) {
        val reply = { b: Boolean -> AndroidMainThread.post(guarded(Runnable { done(b) })) }
        val c = core ?: return reply(false)
        try {
            FixAskExecutor.execute(Runnable {
                val may = try {
                    fixAskMayFetch(c, sentMark())
                } catch (t: Throwable) {
                    // The mark catches its own storage failures: this one is pintiv's own.
                    NetFailSafe.report(t)
                    false
                }
                reply(may)
            })
        } catch (_: Throwable) {
            reply(false)
        }
    }

    /**
     * Whether an answer to [askId] waits on the device for this person (an ask answered offline is never shown again
     * when the config serves it before the answer went). [done] gets it on the main thread. Never throws.
     */
    @JvmStatic
    public fun isFixAnswerWaiting(askId: String, done: (Boolean) -> Unit) {
        val reply = { w: Boolean -> AndroidMainThread.post(guarded(Runnable { done(w) })) }
        val c = core ?: return reply(false)
        try {
            FixAskExecutor.execute(Runnable {
                val waiting = try {
                    fixOutbox()?.items(c.fixAnswerScope())?.any { it.askId.equals(askId, ignoreCase = true) } == true
                } catch (t: Throwable) {
                    // The outbox catches its own storage failures: this one is pintiv's own.
                    NetFailSafe.report(t)
                    false
                }
                reply(waiting)
            })
        } catch (_: Throwable) {
            reply(false)
        }
    }

    /** Deletes every answer waiting on the device (`Pintiv.reset()`), off the main thread. */
    @JvmStatic
    public fun clearFixAnswers() {
        try {
            FixAskExecutor.execute(Runnable {
                fixOutbox()?.deleteAll()
                // And the sent-feedback mark: the next person starts with "nothing runs until feedback opens".
                sentMark()?.clear()
            })
        } catch (_: Throwable) {
        }
    }

    // --- Support ---

    private fun <T> failNotConfigured(callback: PintivCallback<T>?) {
        NetLog.d("ignored: call Pintiv.configure first")
        if (callback != null) {
            AndroidMainThread.post(guarded(Runnable { callback.onResult(PintivResult.Failure(PintivError(PintivError.Kind.NOT_CONFIGURED))) }))
        }
    }

    private fun isDebuggable(context: Context): Boolean = try {
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    } catch (_: Throwable) {
        false
    }

    /**
     * The app's application ID (its package name), for the config's `X-Pintiv-App-Id`: read once, on the executor, at
     * the first config fetch (never at configure).
     */
    private fun appId(app: Context): () -> String? = ApiClient.readOnce { app.packageName }

    /** The app's version name and version code, for App Review: read on the executor at the first config fetch. */
    private fun appBuild(app: Context): () -> AppBuild? = {
        val info: PackageInfo? = try {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo(app.packageName, 0)
        } catch (_: Throwable) {
            null
        }
        if (info == null) {
            null
        } else {
            val number = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toString() else @Suppress("DEPRECATION") info.versionCode.toString()
            AppBuild.of(info.versionName, number)
        }
    }

    /** The app and device facts, read once on the executor when the first submission is built. */
    private fun deviceInfo(app: Context): () -> DeviceInfo {
        val cached = lazy {
            val info: PackageInfo? = try {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0)
            } catch (_: Throwable) {
                null
            }
            val build = when {
                info == null -> "0"
                Build.VERSION.SDK_INT >= 28 -> info.longVersionCode.toString()
                else -> @Suppress("DEPRECATION") info.versionCode.toString()
            }
            DeviceInfo(
                appVersion = info?.versionName ?: "unknown",
                build = build,
                osVersion = Build.VERSION.RELEASE ?: "unknown",
                deviceModel = listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.joinToString(" "),
                locale = try {
                    app.resources.configuration.locales[0].toLanguageTag()
                } catch (_: Throwable) {
                    Locale.getDefault().toLanguageTag()
                },
            )
        }
        return { cached.value }
    }
}

/** Starts the in-app browser (a Custom Tab, when the browser has them) for a sign-in or a chooser link. */
internal fun customTabIntent(url: String): Intent {
    val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
    // The Custom Tabs protocol without the androidx.browser library: a session extra (null binder) asks for a Custom
    // Tab; share-state off.
    val extras = android.os.Bundle()
    extras.putBinder("android.support.customtabs.extra.SESSION", null)
    intent.putExtras(extras)
    intent.putExtra("androidx.browser.customtabs.extra.SHARE_STATE", 2)
    intent.addCategory(Intent.CATEGORY_BROWSABLE)
    return intent
}
