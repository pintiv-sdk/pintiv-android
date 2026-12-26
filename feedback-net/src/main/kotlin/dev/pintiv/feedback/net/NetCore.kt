package dev.pintiv.feedback.net

import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The networking engine: config, the draft and its submission, identity, and the sign-in client. Free of Android
 * classes so the JVM tests run it with a fake clock, scheduler and transport.
 *
 * Threads: public methods may be called from any thread and return at once; network and storage work runs on
 * [scheduler]; callbacks, events and draft changes are posted to [main]. Nothing here throws to the caller.
 */
internal class NetCore(
    val projectKey: String,
    val baseUrl: String,
    transport: HttpTransport,
    private val scheduler: Scheduler,
    private val main: MainThread,
    private val clock: Clock,
    private val store: SecureStore,
    private val device: () -> DeviceInfo,
    /** The host app's application ID, for the config's `X-Pintiv-App-Id`: read on the executor, at the first fetch. */
    private val appId: () -> String? = { null },
    private val retry: RetryPolicy = RetryPolicy(),
    private val pkce: Pkce = Pkce(),
    /** What kind of build is calling at first ([SdkBuild.of]): sent as `X-Pintiv-Build` on every request. */
    build: SdkBuild = SdkBuild.STORE,
    /** The config requests' bounds: `PintivNetwork` shares one across cores, so a project or host switch keeps them. */
    private val configBounds: ConfigBounds = ConfigBounds(),
    /**
     * Runs the config request's timeout after a delay, off the network threads (the main thread's timer in the app), so
     * the 10 s bound holds even while every network thread is busy with a blocking call.
     */
    private val configTimer: (delayMillis: Long, task: Runnable) -> Unit = { d, t -> scheduler.schedule(d, t) },
    /** Offline: the reports saved with no connection (one for every core: it keeps each report's project and server). */
    private val outbox: Outbox? = null,
    /**
     * Whether `reset()` has anything to forget: told when an identity token, a non-empty context or a sign-in session
     * (just before it's saved) is set, and before a submission, pin reply, reaction or upvote is staged or sent. Null:
     * not tracked (every reset is a full one).
     */
    private val resetState: ResetState? = null,
    /**
     * The host app's version and build number (App Review's `X-Pintiv-App-Version` and `X-Pintiv-App-Build`): read on
     * the executor, at the first config fetch (never at configure); null when they can't be read or don't fit.
     */
    private val appBuild: () -> AppBuild? = { null },
    /** App Review's requests: their own serial lane (the app: [ReviewExecutor]), never the config's and sends' threads. */
    private val reviewScheduler: Scheduler = scheduler,
) {
    /**
     * Every request this core makes goes through here: while the app has turned pintiv off (`isEnabled` false), each is
     * refused before it's made ([HostConsent]), as a request with no connection (a report stays saved on the device).
     */
    private val transport: HttpTransport = ConsentGatedTransport(transport)

    val api = ApiClient(baseUrl, build)

    /**
     * What kind of build is calling now (`X-Pintiv-Build`, and the tester checks): set again by `configure` with the
     * same key and server when the app's `PintivBuild` changes, for every request from then on.
     */
    var build: SdkBuild
        get() = api.build
        set(value) {
            if (api.build == value) return
            api.build = value
            // The config in use was answered for the old build (App Review's `reviewBuild.capture` reads the header):
            // it stays in use, and the next refresh asks again, for a whole answer (no If-None-Match).
            synchronized(configLock) {
                configAt = 0
                forgetETagLocked()
            }
        }

    fun matches(key: String, base: String): Boolean = projectKey == key && baseUrl == base

    /** The session belongs to one project on one server: it's never read or sent under another key or base URL. */
    private val sessionScope = "$projectKey|$baseUrl"

    /** This core's project key and server (`key|baseUrl`): the feedback UI keeps and sends its drafts under it. */
    val scope: String get() = sessionScope

    /**
     * Replaced by a core for another key or base URL: it keeps no new session and cancels its pending sign-in, so
     * nothing of this project reaches the next one.
     */
    fun retire() {
        // A send still running answers for the old project: its events are delivered as stale (never counted).
        retired = true
        sessionEpoch.incrementAndGet()
        session = null
        sessionLoaded = true
        signedInCustomer = null
        cancelPendingSignIn(PintivError(PintivError.Kind.CANCELLED), emitFailed = false)
        discardDraft()
        // Its config (and the off switch it set) was this project's or server's only.
        synchronized(configLock) {
            config = null
            configAt = 0
            forgetETagLocked()
            // A request still running answers for the old project: its answer is dropped, its waiters told now.
            if (configInFlight) configExpired = true
        }
        releaseConfigWaiters()
        disabledByServer = false
        // The change signal's long poll was this project's: it stops, and the next core's watcher takes over.
        try {
            changesWatcher?.retire()
        } catch (_: Throwable) {
        }
    }
    val drafts = DraftStore(clock)

    @Volatile
    var events: ((NetEvent) -> Unit)? = null

    @Volatile
    var draftListener: DraftListener? = null

    // --- Identity ---

    @Volatile
    private var identityToken: String? = null

    @Volatile
    private var context: Map<String, String> = emptyMap()

    /**
     * A new token since the last flush: the next flush sends the reports of the person identified now at once, even
     * while they back off (one the server refused for an expired token waits for this).
     */
    private val tokenRenewed = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Sets the identity token. Returns whether the person changed: another `sub`, or someone where there was nobody (or
     * the reverse). A renewed token for the same person returns false.
     */
    fun identify(token: String?): Boolean {
        if (token != null) resetState?.changed()
        val before = identityToken
        identityToken = token?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_IDENTITY_TOKEN && isHeaderToken(it) }
        if (token != null && identityToken == null) NetLog.d("identify: token ignored (empty, too long or not a header value)")
        // Someone else (or no one): what the config said about the person before is theirs alone.
        val now = identityToken
        if (before != null && (now == null || !samePerson(before, now))) forgetAppUpdates()
        // A new person: the next open asks for the config with their token, even within the minimum gap.
        if (now != null && (before == null || !samePerson(before, now))) configBounds.skipGapOnce()
        if (now != null && now != before) tokenRenewed.set(true)
        // The server reads `sub` as text only: a number, an empty one or none gets every request with this token refused.
        if (now != null && IdentityClaims.subject(now) == null) {
            NetLog.w(
                "identify: the token has no text `sub` (missing, empty or a number): pintiv's server refuses it, and " +
                    "feedback can't be kept for this person. Make `sub` a JSON string (a numeric ID as \"123\").",
            )
        }
        return if (before == null || now == null) before != now else !samePerson(before, now)
    }

    /** Whether two identity tokens are the same person: the same `sub`, or (without one) the same token. */
    private fun samePerson(a: String, b: String): Boolean {
        if (a == b) return true
        val sa = IdentityClaims.subject(a) ?: return false
        return sa == IdentityClaims.subject(b)
    }

    /**
     * At most 20 entries; an entry whose key is empty, whose key or value is over 100 code points, or that holds a NUL
     * is dropped, silently (the spec's limits). Kept in memory and sent as `meta.context` with each new draft.
     */
    fun setContext(values: Map<String, String>?) {
        if (!values.isNullOrEmpty()) resetState?.changed()
        val kept = LinkedHashMap<String, String>()
        for ((k, v) in values.orEmpty()) {
            if (kept.size >= MAX_CONTEXT_KEYS) break
            if (ApiClient.codePoints(k) !in 1..MAX_CONTEXT_CHARS || ApiClient.codePoints(v) > MAX_CONTEXT_CHARS) continue
            if (k.indexOf('\u0000') >= 0 || v.indexOf('\u0000') >= 0) continue
            kept[k] = v
        }
        context = kept
    }

    fun context(): Map<String, String> = context

    fun identityToken(): String? = identityToken

    /**
     * Whether this caller is a tester, as the server decides it: a debug or internal build, or an identity token whose
     * payload has `tester: true` (read unverified; the server checks the signature). Never throws.
     */
    fun isTester(): Boolean = build.isTester || IdentityClaims.isTester(identityToken)

    /**
     * Clears identity, context, the session (also revoking it on the server, best effort) and the draft, gives the
     * installation a new ID, and forgets what is kept for the other API hosts. The reports saved offline stay: each
     * keeps the identity and installation ID it was saved under, sends as its sender, and is never listed to the next
     * person (listing needs the installation ID of now). The outbox's hashing key stays too.
     */
    fun reset(done: () -> Unit = {}) {
        // [done] runs once all of the reset's file and Keystore work below has finished (any thread).
        val remaining = AtomicInteger(2)
        val finished = {
            if (remaining.decrementAndGet() == 0) {
                try {
                    done()
                } catch (_: Throwable) {
                }
            }
        }
        // The person before, as they were: a send of theirs that this reset reaches, and the comments their flow still
        // held, are kept in the outbox under them ([keepForSender]), never under the next person.
        val previousInstall = synchronized(installIdLock) { installId }
        val before = Sender(previousInstall, identityToken, context, if (sessionLoaded) session else null)
        rememberSender(resetEpoch.get(), before)
        // A send begun before is the user before's: its late events are delivered as stale (never counted). Bumped
        // before the identity goes, so a report staged meanwhile is never staged under nobody.
        resetEpoch.incrementAndGet()
        identityToken = null
        forgetAppUpdates()
        context = emptyMap()
        // A new installation ID: nothing sent after a reset links back to the user before it. In memory at once (every
        // request reads it from here), saved on the executor.
        val fresh = UUID.randomUUID().toString()
        synchronized(installIdLock) { installId = fresh }
        // The change signal's held request carried the ID before: cancelled, and asked again under the new one.
        try {
            changesWatcher?.onReset()
        } catch (_: Throwable) {
        }
        scheduler.execute {
            try {
                // Under the senders' lock: a keep for the person before reads their ID (not in memory) before this.
                synchronized(senderLock) {
                    store.replaceInstallId(fresh)
                    before.replaced = true
                    // A person taken by [senderSnapshot] before this reset: their ID isn't the store's any more either.
                    for (p in snapshots.values) p.replaced = true
                }
                // The other hosts' sessions and IDs go too (locally): nothing kept for this user survives a reset.
                store.forgetOtherHosts()
            } finally {
                finished()
            }
        }
        cancelPendingSignIn(PintivError(PintivError.Kind.CANCELLED), emitFailed = false)
        discardDraft()
        // The revoke goes with the installation ID before (or a throwaway one): never linking the person before's
        // session to the next person's ID.
        clearSession(revoke = true, cleared = finished, revokeInstallId = previousInstall ?: UUID.randomUUID().toString())
    }

    /** The person before a reset, as they were when it ran: what their kept reports are saved under. */
    private class Sender(
        /** Null when it wasn't in memory at the reset: read from the store, under [senderLock], until [replaced]. */
        @Volatile var installId: String?,
        val identityToken: String?,
        val context: Map<String, String>,
        val session: StoredSession?,
    ) {
        /** The reset's new ID is in the store: the one before can't be read from it any more. Under [senderLock]. */
        @Volatile var replaced: Boolean = false
    }

    /** The person before each recent reset, by the reset epoch they used (the last few only). */
    private val senders = java.util.concurrent.ConcurrentHashMap<Int, Sender>()

    /** Held while the reset replaces the stored install ID: the ID before is read from the store before that. */
    private val senderLock = Any()

    private fun rememberSender(epoch: Int, sender: Sender) {
        senders[epoch] = sender
        senders.keys.filter { it < epoch - MAX_SENDERS }.forEach { senders.remove(it) }
    }

    /** The reset epoch now: what [keepForSender] is told, taken before `reset()` runs. */
    fun senderTicket(): Int = resetEpoch.get()

    /** The persons taken by [senderSnapshot], by their ticket (the last few only). */
    private val snapshots = java.util.concurrent.ConcurrentHashMap<Int, Sender>()
    private val nextSnapshot = AtomicInteger(SNAPSHOT_TICKETS)

    /**
     * The person as they are now (install ID, identity token, sign-in, context), kept under a ticket of its own for
     * [keepForSender]: the app turning pintiv off keeps the comments held for Undo for whoever wrote them, even when
     * the app identifies someone else right after, before the comments are written to the outbox. Memory only (the
     * install ID when it's in memory, else read later until a reset replaces it). Any thread; never throws.
     */
    fun senderSnapshot(): Int = try {
        val ticket = nextSnapshot.getAndIncrement()
        val id = synchronized(installIdLock) { installId }
        snapshots[ticket] = Sender(id, identityToken, context, if (sessionLoaded) session else null)
        snapshots.keys.filter { it <= ticket - MAX_SENDERS }.forEach { snapshots.remove(it) }
        ticket
    } catch (_: Throwable) {
        resetEpoch.get()
    }

    /** Worker only: the outbox's user for the person of reset epoch [ticket] (now, when no reset came since), or null. */
    private fun outboxUserOf(ticket: Int): Pair<OutboxUser, Map<String, String>>? {
        if (ticket == resetEpoch.get()) return outboxUser() to context
        val p = senders[ticket] ?: snapshots[ticket] ?: return null
        // Not in memory at the reset: the store still has it until the reset's replace, which reads it first.
        val id = p.installId ?: synchronized(senderLock) {
            p.installId ?: if (p.replaced) null else store.installId().also { p.installId = it }
        } ?: return null
        return OutboxUser(
            projectKey = projectKey,
            scope = sessionScope,
            installId = id,
            identityToken = p.identityToken,
            customerId = p.session?.let { customerOf(it) },
            sessionToken = p.session?.token,
        ) to p.context
    }

    /**
     * A comment the person of reset epoch [ticket] sent (held for Undo, or queued) that a `reset()` reached before it
     * went: kept in the outbox under them (their install ID, identity and sign-in, their context), quietly. It sends
     * later as them and is never listed to the next person. Never throws.
     */
    fun keepForSender(ticket: Int, content: DraftContent) {
        val o = outbox ?: return
        try {
            scheduler.execute {
                try {
                    val (user, ctx) = outboxUserOf(ticket) ?: return@execute
                    val c = content.copy()
                    c.context = ctx
                    if (c.screenshot != null && c.screenId != null && c.screenId in cachedConfig()?.excludedScreenIds.orEmpty()) {
                        c.screenshot = null
                        c.pinX = null
                        c.pinY = null
                        c.anchorJson = null
                    }
                    if (c.comment.isBlank() || ApiClient.codePoints(c.comment) > MAX_COMMENT) return@execute
                    val meta = api.submissionMeta(c, device())
                    val kept = o.save(
                        user, UUID.randomUUID().toString(), meta, c.screenshot?.jpeg, c.comment, o.currentEpoch, c.images,
                        quiet = true,
                    )
                    NetLog.d("reset: a held comment ${if (kept) "kept for its sender" else "couldn't be kept"}")
                } catch (t: Throwable) {
                    NetLog.d("reset: keeping a held comment failed (${t.javaClass.simpleName})")
                }
            }
        } catch (_: Throwable) {
        }
    }

    // --- Session ---

    /**
     * Bumped by every sign-out and reset: a sign-in or a session read that started before one is dropped. The memory
     * copy ([session], [sessionLoaded]) is volatile so a sign-out takes effect at once on any thread, without waiting
     * for [sessionLock] (held on the executor during the slow Keystore work).
     */
    private val sessionEpoch = AtomicInteger()
    private val sessionLock = Any()

    @Volatile
    private var sessionLoaded = false

    @Volatile
    private var session: StoredSession? = null

    @Volatile
    private var installId: String? = null
    private val installIdLock = Any()

    /** The customer who signed in, as last known in memory (null before the session is first read). */
    @Volatile
    var signedInCustomer: SignedInCustomer? = null
        private set

    /** Worker only. */
    private fun currentSession(): StoredSession? {
        if (sessionLoaded) return session
        return synchronized(sessionLock) {
            if (!sessionLoaded) {
                val epoch = sessionEpoch.get()
                val s = store.loadSession(sessionScope)
                if (sessionEpoch.get() == epoch) {
                    session = s
                    sessionLoaded = true
                    signedInCustomer = s?.let { SignedInCustomer(it.method, it.email) }
                }
            }
            session
        }
    }

    /** Worker only: keeps [s] unless the session was reset or signed out since [epoch]. */
    private fun keepSession(s: StoredSession, epoch: Int): Boolean = synchronized(sessionLock) {
        if (sessionEpoch.get() != epoch) return false
        try {
            resetState?.changedNow()
        } catch (_: Throwable) {
        }
        if (!store.saveSession(s, sessionScope)) NetLog.d("session kept in memory only")
        session = s
        sessionLoaded = true
        signedInCustomer = SignedInCustomer(s.method, s.email)
        true
    }

    /** Worker only: a `401 invalid_session` clears the session it was sent with (not a newer one). */
    private fun dropSession(token: String) {
        synchronized(sessionLock) {
            if (session?.token != token) return
            session = null
            signedInCustomer = null
            store.clearSession()
        }
        NetLog.d("session refused (401): cleared")
    }

    /**
     * Forgets the session at once in memory (any thread), then clears the file and, with [revoke], revokes it on the
     * server (best effort) on the executor. [done] runs on the main thread after.
     */
    private fun clearSession(revoke: Boolean, cleared: () -> Unit = {}, done: (() -> Unit)? = null, revokeInstallId: String? = null) {
        val epoch = sessionEpoch.incrementAndGet()
        val known = if (sessionLoaded) session else null
        val wasLoaded = sessionLoaded
        session = null
        sessionLoaded = true
        signedInCustomer = null
        scheduler.execute {
            val old = try {
                synchronized(sessionLock) {
                    // Not read yet: read it now, only to revoke it.
                    val s = known ?: if (!wasLoaded) store.loadSession(sessionScope) else null
                    store.clearSession()
                    // A sign-in that passed its check just before this sign-out: undo it too.
                    if (sessionEpoch.get() == epoch) {
                        session = null
                        signedInCustomer = null
                    }
                    s
                }
            } finally {
                // Cleared on disk (the revoke below is the server's, best effort).
                try {
                    cleared()
                } catch (_: Throwable) {
                }
            }
            if (revoke && old != null) {
                try {
                    val c = revokeInstallId?.let { Credentials(projectKey, it) } ?: credentials()
                    val r = transport.execute(api.deleteSession(c, old.token))
                    NetLog.d("sign-out: ${r.status}")
                } catch (t: Throwable) {
                    NetLog.d("sign-out: ${t.javaClass.simpleName} (cleared locally)")
                }
            }
            done?.let { main.post(guarded(Runnable { it() })) }
        }
    }

    /** Worker only. */
    private fun credentials(withSession: Boolean = false, withIdentity: Boolean = false): Credentials {
        // The stored ID is loaded once; a reset() that ran meanwhile wins (its new ID is never overwritten).
        val id = installId ?: store.installId().let { loaded -> synchronized(installIdLock) { installId ?: loaded.also { installId = it } } }
        return Credentials(
            projectKey = projectKey,
            installId = id,
            identityToken = if (withIdentity) identityToken else null,
            sessionToken = if (withSession) currentSession()?.token else null,
        )
    }

    /** Reads the stored session (off the main thread) and reports who is signed in, or null. */
    fun loadSignedInCustomer(cb: PintivCallback<SignedInCustomer?>) {
        scheduler.execute {
            val s = currentSession()
            deliver(cb, PintivResult.Success(s?.let { SignedInCustomer(it.method, it.email) }))
        }
    }

    // --- Config ---

    private val configLock = Any()
    private var config: SdkConfig? = null
    private var configAt: Long = 0

    /** A request's thread is running (one at a time, even past its timeout: the executor keeps a thread for the rest). */
    private var configInFlight = false

    /** The running request has passed its timeout (or its core was retired): its waiters went on, its answer is dropped. */
    private var configExpired = false

    /** The running request's number: an answer or a timeout for another number is stale. */
    private var configRequestId = 0L

    /**
     * The config's `updates`: the email the app's identity covers update emails with, and the identity token the
     * answer was for. The person's own: memory only, never logged, never kept for the next launch, and shown only while
     * the app's identity is still that person ([appUpdatesEmail]). Under [configLock].
     */
    private var appUpdates: Pair<String, String>? = null

    /** The request [configRequestId] started with: its open's named button, or null. Under [configLock]. */
    private var configHints: ConfigHints? = null
    private val configWaiters = ArrayList<PintivCallback<SdkConfig?>>()

    /** Set by a `403` on any route (but `feature_off`), until a config says feedback is on. */
    @Volatile
    private var disabledByServer = false

    /** A route answered `403` turning feedback off: off until a config says it's on, and that config a whole answer. */
    private fun turnOffByServer() {
        disabledByServer = true
        synchronized(configLock) { forgetETagLocked() }
    }

    /**
     * The `ETag` of the `200` the config in use came with (sent back as `If-None-Match`), or null: none, one not worth
     * sending back, or the copy (or what it says of the person) changed here since. Under [configLock].
     */
    private var configETag: String? = null

    /** Bumped whenever [configETag] is forgotten: a request that began before keeps no ETag. Under [configLock]. */
    private var configETagEpoch = 0

    /** The lock held: the next config answer is a whole one (no If-None-Match). */
    private fun forgetETagLocked() {
        configETag = null
        configETagEpoch++
    }

    /** The ETag kept with the config in use (tests). */
    fun configETagForTests(): String? = synchronized(configLock) { configETag }

    fun cachedConfig(): SdkConfig? = synchronized(configLock) { config }

    /**
     * Where update emails go for the person the app identified, when the last config said their identity covers them
     * (`updates`, `via` `app`), and only while the app's identity is still that person (the same `sub`; a refreshed
     * token for them is the same person). Null otherwise: pintiv's own sign-in, as before. Never logged.
     */
    fun appUpdatesEmail(): String? {
        val kept = synchronized(configLock) { appUpdates } ?: return null
        val now = identityToken ?: return null
        return if (samePerson(kept.second, now)) kept.first else null
    }

    /**
     * Forgets the person's updates (a reset, or the app identified someone else), and the ETag: the next answer is a
     * whole one (a `304` would keep a copy without them).
     */
    private fun forgetAppUpdates() {
        synchronized(configLock) {
            appUpdates = null
            forgetETagLocked()
        }
    }

    /** The remote off switch: the last config said `enabled: false`, or a route answered `403`. */
    val isRemotelyDisabled: Boolean
        get() = disabledByServer || synchronized(configLock) { config?.enabled == false }

    /** How long ago the config in use was fetched, in milliseconds (null without one). */
    fun configAgeMillis(): Long? = synchronized(configLock) { if (config == null) null else clock.nowMillis() - configAt }

    /**
     * The config for the first open, the tour and a trigger with none in memory: the copy in memory while it's fresh
     * (10 minutes, or `cacheSeconds` when shorter), else the API's: the request already running, or a new one within
     * [ConfigBounds]. Past the bounds, or when a request fails, the last copy (even stale) is kept and reported. [cb]
     * (optional) gets the config or null, on the main thread. Every other open asks again through [requestConfig].
     */
    fun refreshConfig(cb: PintivCallback<SdkConfig?>?, hints: ConfigHints? = null) {
        var asked = Ask.REFUSED
        val inUse = synchronized(configLock) {
            val c = config
            if (c == null || clock.nowMillis() - configAt >= ttlMillis(c)) asked = askLocked(cb, joinRunning = true, hints)
            c
        }
        if (asked != Ask.REFUSED) return startIfNeeded(asked)
        cb?.let { deliver(it, PintivResult.Success(inUse)) }
    }

    /**
     * Asks the API for the config again, whatever the copy in memory's age, so a change made in the dashboard shows on
     * the next open: the request already running (unless [joinRunning] is false: a capture that continues a flow whose
     * open asked already), or a new one within [ConfigBounds]. True when it asked: [cb] (optional) then gets the config
     * now in use (the fresh one, or the last copy after a failure, a `429` or the 10-second timeout), on the main
     * thread. False when the bounds refuse (or a request is running and [joinRunning] is false): [cb] is never called
     * and the copy in memory stays. [skipGap]: a new request may go out within the minimum gap (the change signal said
     * the config changed), still within the hourly cap. Cheap on any thread: a lock and the bounds' check; the request
     * runs on [scheduler].
     */
    fun requestConfig(
        cb: PintivCallback<SdkConfig?>?,
        joinRunning: Boolean = true,
        hints: ConfigHints? = null,
        skipGap: Boolean = false,
    ): Boolean {
        val asked = synchronized(configLock) { askLocked(cb, joinRunning, hints, skipGap) }
        if (asked == Ask.REFUSED) return false
        startIfNeeded(asked)
        return true
    }

    /**
     * The app came back to the foreground: the config in memory is asked for again whatever its age, in the
     * background, within the bounds. Nothing without a config. True when it asked.
     */
    fun refreshConfigOnForeground(): Boolean {
        val asked = synchronized(configLock) {
            if (config == null) return false
            askLocked(null, joinRunning = true)
        }
        if (asked == Ask.REFUSED) return false
        startIfNeeded(asked)
        return true
    }

    /** Whether a config request is running now (its answer not yet in, nor past its timeout). */
    fun isConfigRequestRunning(): Boolean = synchronized(configLock) { configInFlight && !configExpired }

    private enum class Ask { REFUSED, JOINED, STARTED }

    /**
     * The lock held: joins the running request or starts one (recording it, with [hints]: an open's named button,
     * sent on the request it starts only), or refuses.
     */
    private fun askLocked(cb: PintivCallback<SdkConfig?>?, joinRunning: Boolean, hints: ConfigHints? = null, skipGap: Boolean = false): Ask {
        if (configInFlight) {
            // A timed-out request's answer is dropped: waiting for it would be waiting for nothing.
            if (!joinRunning || configExpired) return Ask.REFUSED
            if (cb != null && configWaiters.size < MAX_CONFIG_WAITERS) configWaiters.add(cb)
            return Ask.JOINED
        }
        val now = clock.nowMillis()
        if (!configBounds.mayStart(now, config, skipGap)) {
            NetLog.d("config request skipped: within the bounds")
            return Ask.REFUSED
        }
        configBounds.record(now)
        configInFlight = true
        configExpired = false
        configRequestId++
        configHints = hints
        if (cb != null) configWaiters.add(cb)
        return Ask.STARTED
    }

    /** Outside the lock: starts the request [askLocked] recorded, and its timeout. */
    private fun startIfNeeded(asked: Ask) {
        if (asked != Ask.STARTED) return
        val (id, hints) = synchronized(configLock) { configRequestId to configHints }
        scheduler.execute { fetchConfig(id, hints) }
        configTimer(ConfigBounds.TIMEOUT_MILLIS, guarded(Runnable { expireConfigRequest(id) }))
    }

    /** The request [id] hasn't answered within the timeout: its waiters go on with the config in use. */
    private fun expireConfigRequest(id: Long) {
        val (inUse, seq) = synchronized(configLock) {
            if (!configInFlight || configExpired || configRequestId != id) return
            configExpired = true
            config to ++configOutcomeSeq
        }
        NetLog.d("config: timed out (kept the last copy)")
        releaseConfigWaiters()
        // The change signal's watcher hears it as a failed fetch (its late answer, when it comes, is dropped). Off this
        // timer's thread (the main one in the app): a delivery under way may hold the lock for a preferences write.
        scheduler.execute { deliverInOrder(seq) { tellOutcome(ConfigOutcome(ok = false, config = inUse, retryAfterSeconds = null)) } }
    }

    /** Tells every waiter the config in use now. */
    private fun releaseConfigWaiters() {
        val (result, waiters) = synchronized(configLock) {
            val w = ArrayList(configWaiters)
            configWaiters.clear()
            config to w
        }
        for (w in waiters) deliver(w, PintivResult.Success(result))
    }

    private fun ttlMillis(c: SdkConfig): Long = minOf(CONFIG_TTL_MILLIS, c.cacheSeconds * 1000L)

    /** Numbers each request's end (an answer applied, or a timeout), in the order they were applied. Under [configLock]. */
    private var configOutcomeSeq = 0L

    /** Held while a request's end is delivered ([configFetched], [configListener], [configOutcome]), one at a time. */
    private val deliveryLock = Any()

    /** The newest end delivered: an older one is never delivered after it. Under [deliveryLock]. */
    private var deliveredSeq = 0L

    /** Runs [block] for the end numbered [seq], unless a newer one was delivered already. Never under [configLock]. */
    private fun deliverInOrder(seq: Long, block: () -> Unit) {
        synchronized(deliveryLock) {
            if (seq <= deliveredSeq) return
            deliveredSeq = seq
            block()
        }
    }

    private fun tellOutcome(o: ConfigOutcome) {
        configOutcome?.let { f ->
            try {
                f(o)
            } catch (_: Throwable) {
            }
        }
    }

    private fun fetchConfig(id: Long, hints: ConfigHints? = null) {
        // Whether reset() has anything to forget: read once, here on the worker the first open's config fetch runs on
        // anyway (never at configure, which starts no thread). The same preferences file as the
        // credentials below.
        try {
            resetState?.let { s -> if (s.isClean == null) s.load() }
        } catch (_: Throwable) {
        }
        var fetched: SdkConfig? = null
        var fetchedETag: String? = null
        var unchanged = false
        var retryAfter: Long? = null
        var updatesFetched: Pair<String, String>? = null
        // A reset() while this runs: its answer may be the person before's, so their updates are never kept.
        val epoch = resetEpoch.get()
        // The ETag sent (the copy in use's), and whether it's still kept when the answer comes.
        val (sentETag, etagEpoch) = synchronized(configLock) { configETag to configETagEpoch }
        var turnedOff = false
        try {
            val appIdValue = try {
                appId()
            } catch (_: Throwable) {
                null
            }
            val app = readAppBuild()
            // With the identity token and the session: the server finds a due "Is this fixed for you?" by them, and
            // says whether the identified person's update emails are covered (`updates`).
            val c = credentials(withSession = true, withIdentity = true)
            val r = transport.execute(api.config(c, appIdValue, hints, app, ifNoneMatch = sentETag))
            if (r.status == 200) {
                fetched = ApiClient.parseConfig(r.body)
                if (fetched == null) NetLog.d("config: malformed answer (kept the last copy)")
                fetchedETag = ApiClient.validETag(r.header("ETag"))
                // The person's updates, tied to the token the request carried (none without one, or after a reset).
                val token = c.identityToken
                val email = if (token != null && epoch == resetEpoch.get()) ApiClient.parseAppUpdatesEmail(r.body) else null
                updatesFetched = if (email != null && token != null) email to token else null
            } else if (r.status == 304 && sentETag != null) {
                // Not modified: the copy in use is still the API's.
                unchanged = true
                NetLog.d("config: 304 (kept the copy)")
            } else {
                // A 429 (the API's limit), a 304 to a request that named no ETag, or any other status: the config in
                // use stays.
                NetLog.d("config: ${r.status} ${ApiClient.errorCode(r.body) ?: ""}")
                turnedOff = PintivError.turnsFeedbackOff(r.status, ApiClient.errorCode(r.body))
                retryAfter = r.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            }
        } catch (_: IOException) {
            NetLog.d("config: network error (kept the last copy)")
        } catch (t: Throwable) {
            NetLog.d("config: failed (${t.javaClass.simpleName})")
        }
        var ok = false
        val (result, waiters, seq) = synchronized(configLock) {
            if (configRequestId != id) return
            configInFlight = false
            // Past its timeout (or retired): the answer comes too late and is dropped; its waiters were told.
            if (configExpired) return
            if (fetched != null) {
                config = fetched
                configAt = clock.nowMillis()
                appUpdates = if (epoch == resetEpoch.get()) updatesFetched else null
                configFetchedWall = System.currentTimeMillis()
                disabledByServer = !fetched.enabled
                // Kept only when nothing forgot the ETag while this ran (the person before's answer is never named).
                configETag = if (etagEpoch == configETagEpoch) fetchedETag else null
                ok = true
            } else if (unchanged && config != null) {
                // The copy stays, as if fetched again; the off switch a route set stays as it is.
                configAt = clock.nowMillis()
                configFetchedWall = System.currentTimeMillis()
                ok = true
            } else if (turnedOff) {
                disabledByServer = true
                forgetETagLocked()
            }
            Triple(config, ArrayList(configWaiters).also { configWaiters.clear() }, ++configOutcomeSeq)
        }
        for (w in waiters) deliver(w, PintivResult.Success(result))
        val stored = fetched
        val outcome = ConfigOutcome(ok, result, retryAfter)
        // In the order the answers were applied: an older one never reaches the listeners after a newer one.
        deliverInOrder(seq) {
            // Where users may get stuck keeps the newest `stuckSignals`, and the Branding is kept for the next launch
            // (this worker thread: their preferences files). A 304 changes nothing kept.
            if (stored != null) configFetched?.let { f -> try { f(stored) } catch (_: Throwable) { } }
            configListener?.let { l -> main.post(guarded(Runnable { l(result) })) }
            tellOutcome(outcome)
        }
    }

    /** Told on the worker thread after each config fetched and parsed (a `200`; never a `304`), in request order. */
    @Volatile
    var configFetched: ((SdkConfig) -> Unit)? = null

    /**
     * Told after each config request ends (an answer, a failure, or its timeout), in the order they were applied, on
     * the thread it ended on (a worker, or the timeout's timer): the change signal's watcher. Must be quick.
     */
    @Volatile
    var configOutcome: ((ConfigOutcome) -> Unit)? = null

    /** The change signal's long poll for this core, or null (retired with it). */
    @Volatile
    var changesWatcher: ConfigChangesWatcher? = null

    /**
     * Worker only (the watcher's own thread): `GET /v1/sdk/config/changes?since=[since]` with this core's project key
     * and install ID, held until the server answers or [cancel] ends it. Null when the network is off or this core was
     * replaced (nothing sent). A network error or a cancel throws [IOException].
     */
    @Throws(IOException::class)
    fun waitForConfigChange(since: String, cancel: CancelHandle): HttpResponse? {
        if (baseUrl == BaseUrls.OFF || retired) return null
        return transport.execute(api.configChanges(credentials(), since, cancel))
    }

    /** When the config in use was fetched, in wall-clock milliseconds (0 without one). Under [configLock]. */
    private var configFetchedWall = 0L

    /** The config in use and when it was fetched (wall-clock milliseconds), or null. */
    fun configWithWallTime(): Pair<SdkConfig, Long>? = synchronized(configLock) { config?.let { it to configFetchedWall } }

    /**
     * Worker only: `POST /v1/sdk/stuck-signals` carrying [body], with this core's credentials as they are now; null when
     * the network is off or this core was replaced (nothing sent). A network error throws [IOException].
     */
    @Throws(IOException::class)
    fun sendStuckSignals(body: ByteArray): StuckAnswer? {
        if (baseUrl == BaseUrls.OFF || retired) return null
        val appIdValue = try {
            appId()
        } catch (_: Throwable) {
            null
        }
        val r = transport.execute(api.stuckSignals(credentials(), body, appIdValue))
        return StuckAnswer(r.status, r.header("Retry-After"))
    }

    // --- App Review ---

    /** The app's build as read at the first config fetch (worker), or null before it or when it doesn't fit. */
    @Volatile
    private var appBuildRead: AppBuild? = null

    @Volatile
    private var appBuildLoaded = false

    /** Worker only: the app's build, read once. */
    private fun readAppBuild(): AppBuild? {
        if (!appBuildLoaded) {
            appBuildRead = try {
                appBuild()
            } catch (_: Throwable) {
                null
            }
            appBuildLoaded = true
        }
        return appBuildRead
    }

    /**
     * The build App Review saves screens under: a tester build ([build]) with its version and build number read (at
     * the first config fetch). Null for a store build, before the first fetch, or when they don't fit the spec.
     */
    fun reviewBuildRef(): BuildReviewRef? = BuildReviewRef.of(build, appBuildRead)

    /**
     * `POST /v1/sdk/review-build/screens` under [ref], one attempt (no retry here). [jpeg] null asks first; with the
     * masked image, sends it. [cb] gets the answer on the main thread. Never sends a session.
     */
    fun reviewBuildScreen(ref: BuildReviewRef, screenKey: String, jpeg: ByteArray?, cb: (BuildReviewResult) -> Unit) {
        reviewCall("review screen", cb, BuildReviewResult.Companion::parseScreen) { c -> api.reviewBuildScreen(c, ref, screenKey, jpeg) }
    }

    /** `POST /v1/sdk/review-build/taps` under [ref], one attempt. [cb] gets the answer on the main thread. */
    fun reviewBuildTaps(ref: BuildReviewRef, fromScreenKey: String, taps: List<BuildReviewTap>, cb: (BuildReviewResult) -> Unit) {
        reviewCall("review taps", cb, BuildReviewResult.Companion::parseTaps) { c -> api.reviewBuildTaps(c, ref, fromScreenKey, taps) }
    }

    private fun reviewCall(
        route: String,
        cb: (BuildReviewResult) -> Unit,
        parse: (ByteArray) -> BuildReviewResult,
        request: (Credentials) -> HttpRequest?,
    ) {
        val deliverResult = { r: BuildReviewResult -> main.post(guarded(Runnable { cb(r) })) }
        try {
            reviewScheduler.execute {
                val result: BuildReviewResult = try {
                    if (baseUrl == BaseUrls.OFF) {
                        BuildReviewResult.Failed(BuildReviewResult.FailureKind.OFFLINE)
                    } else {
                        val req = request(credentials(withIdentity = true))
                        if (req == null) {
                            NetLog.d("$route: not sent (invalid request)")
                            BuildReviewResult.Failed(BuildReviewResult.FailureKind.FAILED)
                        } else {
                            val r = transport.execute(req)
                            // Logs the status and code only: never the screen's key or its image.
                            NetLog.d("$route: ${r.status}")
                            if (r.status == 200 || r.status == 201) parse(r.body) else BuildReviewResult.ofStatus(r.status, r.body, r.header("Retry-After"))
                        }
                    }
                } catch (_: IOException) {
                    BuildReviewResult.Failed(BuildReviewResult.FailureKind.OFFLINE)
                } catch (t: Throwable) {
                    NetLog.d("$route: failed (${t.javaClass.simpleName})")
                    BuildReviewResult.Failed(BuildReviewResult.FailureKind.FAILED)
                }
                deliverResult(result)
            }
        } catch (_: Throwable) {
            deliverResult(BuildReviewResult.Failed(BuildReviewResult.FailureKind.FAILED))
        }
    }

    /**
     * Worker only: `POST /v1/sdk/events` carrying [body], with this core's credentials as they are now, and the transport
     * to send it with; null when the network is off (the batch is dropped).
     */
    fun usageRequest(body: ByteArray): UsageChannel.Prepared? {
        if (baseUrl == BaseUrls.OFF) return null
        val appIdValue = try {
            appId()
        } catch (_: Throwable) {
            null
        }
        return UsageChannel.Prepared(api.sdkEvents(credentials(), body, appIdValue), transport)
    }

    /** Told (on the main thread) after each config fetch, with the config now in use. */
    @Volatile
    var configListener: ((SdkConfig?) -> Unit)? = null

    // --- Draft ---

    fun newDraft(screenshot: DraftScreenshot?, screenId: String?): PintivDraft {
        // A draft is something to forget: the next reset() is a full one (in memory now, the file on the worker).
        resetState?.changed()
        val d = drafts.create(screenshot, screenId, context)
        notifyDraft(d, d.version)
        // Gone at 24 hours even if nothing reads it, and the composer is told.
        val id = d.id
        scheduler.schedule(DraftStore.MAX_AGE_MILLIS, Runnable { drafts.expireIfOld(id)?.let { v -> notifyDraft(null, v) } })
        return d
    }

    fun updateDraft(change: (DraftContent) -> Unit): PintivDraft? {
        val d = drafts.update(change)
        if (d != null) resetState?.changed()
        if (d != null) notifyDraft(d, d.version)
        return d
    }

    /**
     * The draft's images: at most [ApiClient.MAX_IMAGES], each 1 byte to 2 MB, in order (others left out). The
     * same bytes again change nothing, so the draft keeps its key (Try again resends the same body).
     */
    fun setImages(images: List<ByteArray>): PintivDraft? = updateDraft { d ->
        val next = images.filter { it.size in 1..ApiClient.MAX_IMAGE_BYTES }.take(ApiClient.MAX_IMAGES)
        val same = next.size == d.images.size && next.indices.all { next[it].contentEquals(d.images[it]) }
        // Not copied (review finding, memory): the SDK's own UI hands over JPEGs it made and never changes them.
        if (!same) d.images = next
    }

    fun discardDraft() {
        notifyDraft(null, drafts.discard())
    }

    /** Main thread only: the newest change delivered, so a late older one (from the executor) is dropped. */
    private var deliveredDraftVersion = -1L

    private fun notifyDraft(d: PintivDraft?, version: Long) {
        val l = draftListener ?: return
        main.post(guarded(Runnable {
            if (version < deliveredDraftVersion) return@Runnable
            deliveredDraftVersion = version
            l.onDraftChanged(d)
        }))
    }

    /**
     * Sends the draft: `POST /v1/submissions` with one idempotency key for the draft, the same on every retry. 3
     * automatic retries ([RetryPolicy]) on network errors, `5xx` and `429`; any other `4xx` fails at once. Success only
     * on a `2xx`, which drops the draft. [cb] gets the submission's ID (null when the server's answer had none).
     */
    fun submit(cb: PintivCallback<String?>?) = submit(saveOffline = false, cb = cb)

    /**
     * [submit]; with [saveOffline], a send that finds no connection (no answer at all, at once; `408`; `429` or
     * `5xx` once the retries are spent) is saved in the outbox exactly as sent and [cb] gets
     * [PintivError.Kind.SAVED_OFFLINE]. Any other refusal fails as before and is never saved.
     */
    fun submit(saveOffline: Boolean, cb: PintivCallback<String?>?) {
        val saving = saveOffline && outbox != null
        val outboxEpoch = outbox?.currentEpoch ?: 0
        val begun = drafts.beginSend()
        if (begun == null) {
            val error = if (drafts.current() == null) PintivError(PintivError.Kind.EXPIRED) else PintivError(PintivError.Kind.INVALID_REQUEST)
            cb?.let { deliver(it, PintivResult.Failure(error)) }
            return
        }
        // Send tapped: the next reset() is a full one, at once (the file says so before the report is staged or sent).
        resetState?.changed()
        drafts.current()?.let { notifyDraft(it, it.version) }
        val (key, content) = begun
        // The reset epoch the send began in: its events are stale once a reset() came after.
        if (sendEpochs.size < MAX_SEND_EPOCHS) sendEpochs[key] = resetEpoch.get()
        // Who was signed in at Send, as known in memory now (volatile reads, no disk): a sign-out after it ends the
        // session the report was made in.
        val sent = SentIn(sessionEpoch.get(), sessionLoaded, if (sessionLoaded) session else null)
        // Offline, the report is saved with its screenshot and images, and sends itself later.
        val save = if (saving) SaveOffline(outboxEpoch, resetEpoch.get(), sent) else null
        scheduler.execute { firstAttempt(key, content, cb, save, sent) }
    }

    /**
     * The session a send began in: [epoch] is [sessionEpoch] at Send, and [session] who was signed in then ([known]:
     * the session was in memory; otherwise it isn't known whether anyone was).
     */
    private class SentIn(val epoch: Int, val known: Boolean, val session: StoredSession?)

    /**
     * Worker: the outbox's user for a send that began in [sent], with no reset since. A sign-out (or reset) since
     * Send ended the session it was made in: it's saved for whoever was signed in at Send (listed to them only, and
     * sent signed out of pintiv unless they sign in again), or, when that isn't known, for nobody (listed to nobody,
     * still sent).
     */
    private fun senderUser(sent: SentIn): OutboxUser {
        val now = outboxUser()
        if (sessionEpoch.get() == sent.epoch) return now
        val customer = if (sent.known) sent.session?.let { customerOf(it) } else "ended:${UUID.randomUUID()}"
        return OutboxUser(
            projectKey = now.projectKey,
            scope = now.scope,
            installId = now.installId,
            identityToken = now.identityToken,
            customerId = customer,
            sessionToken = null,
        )
    }

    /**
     * What a send that may be saved offline keeps: the outbox epoch and the reset epoch it began in, the bytes it sent,
     * and the report written to the outbox before its first try ([Outbox.stage]), if it could be.
     */
    private class SaveOffline(val epoch: Int, val resetEpoch: Int, val sent: SentIn) {
        @Volatile
        var stagedId: String? = null

        /** The last answer's `Retry-After`, for the first wait of a report kept after the server was busy. */
        @Volatile
        var retryAfter: String? = null

        @Volatile
        var meta: ByteArray? = null

        @Volatile
        var jpeg: ByteArray? = null

        @Volatile
        var comment: String = ""

        @Volatile
        var images: List<ByteArray> = emptyList()
    }

    private fun firstAttempt(key: String, content: DraftContent, cb: PintivCallback<String?>?, save: SaveOffline?, sent: SentIn) {
        val remote = cachedConfig()?.excludedScreenIds.orEmpty()
        if (content.screenshot != null && content.screenId != null && content.screenId in remote) {
            // A screen the project excludes (its config may have arrived after the capture): text only.
            NetLog.d("submit: screenshot left out (excluded screen)")
            content.screenshot = null
            content.pinX = null
            content.pinY = null
            content.anchorJson = null
        }
        val problem = localProblem(content)
        if (problem != null) return finish(key, problem, null, cb)
        // Feedback sent or saved: the next reset() is a full one. On disk before the report is staged or sent.
        resetState?.changedNow()
        val request = try {
            val meta = api.submissionMeta(content, device())
            save?.meta = meta
            save?.jpeg = content.screenshot?.jpeg
            save?.images = content.images
            save?.comment = content.comment
            api.submission(credentials(), key, meta, content.screenshot?.jpeg, images = content.images)
        } catch (t: Throwable) {
            NetLog.d("submit: couldn't build the request (${t.javaClass.simpleName})")
            return finish(key, PintivError(PintivError.Kind.UNKNOWN), null, cb)
        }
        // Written to the outbox before the first try: if the process ends while it's sent (the app swiped away, killed
        // in the background), the next launch sends it, with the same key. Deleted once the send ends otherwise.
        if (save != null) stage(key, save)
        attempt(key, request, 0, cb, save, sent)
    }

    /** What makes a draft unsendable before any network call. */
    private fun localProblem(content: DraftContent): PintivError? {
        val chars = ApiClient.codePoints(content.comment)
        if (content.comment.isBlank() || chars > MAX_COMMENT) return PintivError(PintivError.Kind.INVALID_REQUEST)
        if (isRemotelyDisabled) return PintivError(PintivError.Kind.DISABLED)
        val shot = content.screenshot
        val c = cachedConfig()
        if (shot != null && c != null) {
            if (shot.byteCount > c.uploadMaxBytes) return PintivError(PintivError.Kind.TOO_LARGE)
            if ("image/jpeg" !in c.uploadAllowedTypes) return PintivError(PintivError.Kind.INVALID_REQUEST)
        }
        return null
    }

    /** Worker only. [retries] is how many retries were made before this try. */
    private fun attempt(key: String, base: HttpRequest, retries: Int, cb: PintivCallback<String?>?, save: SaveOffline?, sent: SentIn) {
        if (!drafts.isLive(key)) {
            NetLog.d("submit: draft gone (discarded or expired), stopped")
            return finish(key, PintivError(PintivError.Kind.EXPIRED), null, cb, save)
        }
        // The session and identity token as they are now (a 401 or reset() may have cleared them between tries). A
        // sign-out or reset since Send ended the session it was made in: it goes signed out of pintiv, never with a
        // session someone signed in with after.
        val c = credentials(withSession = sessionEpoch.get() == sent.epoch, withIdentity = true).let {
            if (it.sessionToken != null && sessionEpoch.get() != sent.epoch) Credentials(it.projectKey, it.installId, it.identityToken, null) else it
        }
        val headers = base.headers.toMutableMap()
        headers.remove("Authorization")
        headers.remove("X-Pintiv-Session")
        c.identityToken?.let { headers["Authorization"] = "Bearer $it" }
        c.sessionToken?.let { headers["X-Pintiv-Session"] = it }
        val request = HttpRequest(base.method, base.url, headers, base.body, base.contentType)

        var status: Int? = null
        var retryAfter: String? = null
        var error: PintivError
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                NetLog.d("submit: ${r.status} after $retries retries")
                return finish(key, null, ApiClient.parseSubmissionId(r.body), cb, save)
            }
            status = r.status
            retryAfter = r.header("Retry-After")
            save?.retryAfter = retryAfter
            val code = ApiClient.errorCode(r.body)
            error = PintivError.fromHttp(r.status, code)
            NetLog.d("submit: ${r.status} ${code ?: ""}")
            if (error.kind == PintivError.Kind.INVALID_SESSION) c.sessionToken?.let { dropSession(it) }
            if (PintivError.turnsFeedbackOff(r.status, code)) turnOffByServer()
        } catch (_: IOException) {
            NetLog.d("submit: network error")
            error = PintivError.network()
        } catch (t: Throwable) {
            // Not a network failure (a refused header value, a missing permission): retrying can't help.
            NetLog.d("submit: failed (${t.javaClass.simpleName})")
            return finish(key, PintivError(PintivError.Kind.UNKNOWN), null, cb, save)
        }
        // Saving offline: no answer at all is saved at once (the person isn't kept waiting through the retries).
        if (!retry.isRetriable(status) || (save != null && status == null)) return finish(key, error, null, cb, save)
        val delay = retry.delayMillis(retries + 1, retryAfter) ?: return finish(key, error, null, cb, save)
        emit(NetEvent.RETRIED, key)
        scheduler.schedule(delay, Runnable { attempt(key, base, retries + 1, cb, save, sent) })
    }

    /**
     * Worker: writes the send's report to the outbox before its first try (see [Outbox.stage]), under the user who
     * pressed Send: after a reset() since, the person before it (never the identity or installation ID of now).
     */
    private fun stage(key: String, save: SaveOffline) {
        val o = outbox ?: return
        val meta = save.meta ?: return
        // "Not clean" is on disk before this report is.
        resetState?.writeNow()
        // A reset() came since Send: it's staged under the person who pressed it (kept for them, see [finish]).
        val user = if (resetEpoch.get() != save.resetEpoch) {
            outboxUserOf(save.resetEpoch)?.first ?: return
        } else {
            // A sign-out since Send: saved for who was signed in then (or nobody), never for who is now.
            val now = senderUser(save.sent)
            if (resetEpoch.get() != save.resetEpoch) outboxUserOf(save.resetEpoch)?.first ?: return else now
        }
        save.stagedId = try {
            o.stage(user, key, meta, save.jpeg, save.comment, save.epoch, save.images)
        } catch (_: Throwable) {
            null
        }
    }

    /** Worker: saves the send in the outbox when it found no connection. True when it was saved (the draft is gone). */
    private fun savedOffline(key: String, error: PintivError, save: SaveOffline?): Boolean {
        val o = outbox ?: return false
        val staged = save?.stagedId
        if (save == null || !(isOffline(error) || keptForNewToken(error, staged))) {
            staged?.let { o.settle(it, keep = false, startedEpoch = save.epoch) }
            return false
        }
        val meta = save.meta ?: return false
        // Discarded, expired, or another project meanwhile: nothing is kept.
        if (!drafts.isLive(key)) {
            staged?.let { o.settle(it, keep = false, startedEpoch = save.epoch) }
            return false
        }
        // A reset() came while it was on its way: it sends later as its sender (the identity and install ID of now
        // are the next person's, so it isn't written again under them).
        if (resetEpoch.get() != save.resetEpoch) {
            staged?.let { o.settle(it, keep = true, startedEpoch = save.epoch, quiet = true) }
            return false
        }
        // The server answered (408, 429, 5xx after the retries): it waits before the next trigger sends it again, at
        // least 30 s, or the answer's Retry-After (an hour at most).
        val status = error.httpStatus
        val wait = if (status == null) 0L else maxOf(30_000L, minOf(RetryPolicy.parseRetryAfter(save.retryAfter) ?: 0L, 3_600_000L))
        // Written before the first try: it's a saved report from now on. Else (it couldn't be), it's written now.
        val saved = if (staged != null) {
            o.settle(staged, keep = true, startedEpoch = save.epoch, waitMillis = wait, rateLimited = status == 429)
        } else {
            resetState?.writeNow()
            o.save(senderUser(save.sent), key, meta, save.jpeg, save.comment, save.epoch, save.images, waitMillis = wait, rateLimited = status == 429)
        }
        if (saved) NetLog.d("submit: saved offline")
        return saved
    }

    /** Whether the server refused the identity token the send carried (expired or not valid): `401 invalid_identity_token`. */
    private fun identityRefused(error: PintivError): Boolean = error.httpStatus == 401 && error.code == IDENTITY_REFUSED_CODE

    /**
     * Worker: whether a send whose identity token was refused is kept for its sender, to go once the app gives a new
     * token for the same person ([identify] then lets the outbox send it at once). Only one saved for an identified
     * person ([staged], else the token of now has a `sub`): it can never go as anyone else, nor anonymously.
     */
    private fun keptForNewToken(error: PintivError, staged: String?): Boolean {
        if (!identityRefused(error)) return false
        val o = outbox ?: return false
        return if (staged != null) o.isForPerson(staged) else IdentityClaims.subject(identityToken) != null
    }

    /** Whether a failed send counts as "no connection": no answer, `408`, `429` or `5xx` (after the retries). */
    private fun isOffline(error: PintivError): Boolean {
        val status = error.httpStatus ?: return error.kind == PintivError.Kind.NETWORK
        return status == 408 || status == 429 || status in 500..599
    }

    private fun finish(key: String, error: PintivError?, submissionId: String?, cb: PintivCallback<String?>?, save: SaveOffline? = null) {
        // Stopped by a reset() (its draft gone) after it was staged: never lost, it stays a saved report of its sender
        // and sends later as them. Nothing of it is shown to the next person.
        if (error != null && save != null && resetEpoch.get() != save.resetEpoch) {
            // Kept only when it may still arrive (no connection, the server busy) or the reset stopped it (its draft
            // gone); a refusal is final, and its staged copy goes.
            val keep = isOffline(error) || error.kind == PintivError.Kind.EXPIRED || keptForNewToken(error, save.stagedId)
            save.stagedId?.let { id -> outbox?.settle(id, keep = keep, startedEpoch = save.epoch, quiet = true) }
            save.stagedId = null
        }
        if (error != null && savedOffline(key, error, save)) {
            // Saved: the draft goes (the outbox has it now), and the caller closes as sent. Its status (none: no
            // connection; 408, 429 or 5xx: the server was busy) tells the composer which words fit.
            drafts.endSend(key, error, null)
            discardDraft()
            // Kept because the identity token was refused: the app hears why (submitFailed, reason identityToken), so
            // it can give a new token.
            if (identityRefused(error)) emit(NetEvent.SUBMIT_FAILED_IDENTITY, key)
            cb?.let { deliver(it, PintivResult.Failure(PintivError(PintivError.Kind.SAVED_OFFLINE, httpStatus = error.httpStatus))) }
            sendEpochs.remove(key)
            return
        }
        // Sent: the copy written before the first try goes.
        if (error == null) save?.stagedId?.let { id -> outbox?.settle(id, keep = false, startedEpoch = save.epoch) }
        val snapshot = drafts.endSend(key, error, submissionId)
        // A sent draft's last change is its SENT snapshot; then there's no draft.
        if (snapshot != null) notifyDraft(snapshot, snapshot.version)
        if (error == null) {
            // "Is this fixed for you?": this install has sent feedback (the mark, kept on the device). Only for a send
            // begun by the person now (one a reset() reached is the person before's), its scope taken now, here.
            val began = sendEpochs[key]
            if (!retired && (began == null || began == resetEpoch.get())) {
                onSubmitted?.let { f -> try { f(sentMarkScope()) } catch (_: Throwable) { } }
            }
            emit(NetEvent.SUBMITTED, key)
            // Deleted by the person while it was on its way: it's deleted on the server now.
            noteLanded(key, submissionId)
            cb?.let { deliver(it, PintivResult.Success(submissionId)) }
        } else {
            // A send the person deleted on its way that found no connection or a busy server didn't fail: it was
            // withdrawn (never kept, never sent again). Only a refusal still counts as a failed submit.
            val withdrawnQuietly = save != null && isOffline(error) && outbox?.isWithdrawn(key) == true
            if (!withdrawnQuietly) emit(if (identityRefused(error)) NetEvent.SUBMIT_FAILED_IDENTITY else NetEvent.SUBMIT_FAILED, key)
            cb?.let { deliver(it, PintivResult.Failure(error)) }
        }
        sendEpochs.remove(key)
    }

    // --- Withdrawn reports ---

    /** The reports this core saw land, idempotency key to feedback ID (the newest [MAX_LANDED], memory only). */
    private val landedIds = LinkedHashMap<String, String>()

    /**
     * Worker: [key]'s report landed as [id] (its first send, or a flush). Remembered for a withdraw that comes after;
     * one already withdrawn is deleted on the server now.
     */
    private fun noteLanded(key: String, id: String?) {
        if (id == null) return
        try {
            synchronized(landedIds) {
                landedIds.remove(key)
                landedIds[key] = id
                while (landedIds.size > MAX_LANDED) landedIds.remove(landedIds.keys.first())
            }
            val o = outbox ?: return
            if (o.isWithdrawn(key)) deleteWithdrawn(o, key, id, 1)
        } catch (t: Throwable) {
            NetLog.d("withdrawn: ${t.javaClass.simpleName}")
        }
    }

    /**
     * The person deleted the report sent as [key] before it was known to have landed: it's taken out of the outbox for
     * good ([Outbox.withdraw]); if it had landed already (a flush sent it meanwhile), it's deleted on the server. Any
     * thread; the file and network work runs on the worker. Never throws.
     */
    fun withdraw(key: String) {
        val o = outbox ?: return
        try {
            o.markWithdrawn(key)
            scheduler.execute {
                o.withdraw(key)
                val id = synchronized(landedIds) { landedIds[key] }
                if (id != null) deleteWithdrawn(o, key, id, 1)
            }
        } catch (t: Throwable) {
            NetLog.d("withdraw failed: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Worker: deletes the withdrawn report that landed as [id] (`DELETE /v1/sdk/feedback/{id}`), on this core's own
     * project and server only. Its ID is kept on disk until the server took it, so a relaunch's flush tries again. Tried
     * [WITHDRAWN_DELETE_TRIES] times here (a `404` too: the server may not list it yet); [OutboxEvent.WithdrawnDeleted]
     * once it went.
     */
    private fun deleteWithdrawn(o: Outbox, key: String, id: String, attempt: Int) {
        // Kept first: a core retired meanwhile (another key or server) leaves it to this scope's next flush.
        o.store.withdrawn.landed(key, id, scope)
        if (retired) return
        deleteFeedback(id) { r ->
            try {
                when {
                    r is PintivResult.Success -> scheduler.execute {
                        o.store.withdrawn.deleted(key)
                        o.note(OutboxEvent.WithdrawnDeleted)
                    }
                    attempt < WITHDRAWN_DELETE_TRIES -> scheduler.schedule(
                        if (attempt == 1) 2_000L else 10_000L,
                        Runnable { deleteWithdrawn(o, key, id, attempt + 1) },
                    )
                    // Still not found after the tries: it's gone.
                    (r as? PintivResult.Failure)?.error?.kind == PintivError.Kind.NOT_FOUND -> scheduler.execute { o.store.withdrawn.deleted(key) }
                    // Otherwise kept: the next flush (a later trigger, or the next launch) tries again.
                    else -> NetLog.d("withdrawn: delete failed $attempt times")
                }
            } catch (t: Throwable) {
                NetLog.d("withdrawn: ${t.javaClass.simpleName}")
            }
        }
    }

    /** Worker: the withdrawn reports of this project and server that landed and still wait for their delete. */
    private fun deletePendingWithdrawn(o: Outbox) {
        for ((key, id) in o.store.withdrawn.landedIn(scope).take(MAX_LANDED)) deleteWithdrawn(o, key, id, WITHDRAWN_DELETE_TRIES)
    }

    // --- Outbox ---

    /** Worker only: who is using the app now, as the outbox matches it. */
    private fun outboxUser(): OutboxUser {
        val c = credentials()
        val s = currentSession()
        return OutboxUser(
            projectKey = projectKey,
            scope = sessionScope,
            installId = c.installId,
            identityToken = identityToken,
            // The person, not the session: a newer session of the same person sends their saved reports.
            customerId = s?.let { customerOf(it) },
            sessionToken = s?.token,
        )
    }

    private fun customerOf(s: StoredSession): String =
        s.email?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf { e -> e.isNotEmpty() } ?: "session:${s.token}"

    /**
     * Worker only: one resend, once, with the report's own key and install ID (the one it was saved under, even after
     * a reset), and the credentials given. For a flush begun in reset epoch [epoch] (its failures are stale after a
     * reset).
     */
    private fun outboxDeliverer(epoch: Int) = OutboxDeliverer { item, jpeg, images, identity, session ->
        val request = try {
            api.submission(Credentials(projectKey, item.installId, identity, session), item.idempotencyKey, item.meta, jpeg, images = images)
        } catch (_: IllegalArgumentException) {
            return@OutboxDeliverer Delivery.Invalid
        } catch (_: Throwable) {
            // Low memory building the body: this report waits a while, the others still go.
            return@OutboxDeliverer Delivery.Later
        }
        try {
            val r = transport.execute(request)
            if (r.isSuccess || r.status == 409) {
                NetLog.d("outbox: ${r.status}")
                // Its ID, for a withdraw that comes after (or one that came while it was on its way).
                if (r.isSuccess) noteLanded(item.idempotencyKey, ApiClient.parseSubmissionId(r.body))
                Delivery.Sent
            } else {
                val code = ApiClient.errorCode(r.body)
                NetLog.d("outbox: ${r.status} ${code ?: ""}")
                if (r.status == 401 && code == "invalid_session") session?.let { dropSession(it) }
                if (PintivError.turnsFeedbackOff(r.status, code)) turnOffByServer()
                val transient = r.status == 408 || r.status == 429 || r.status == 401 || r.status in 500..599
                if (!transient && !(r.status == 403 && code != PintivError.FEATURE_OFF_CODE)) emit(NetEvent.SUBMIT_FAILED, startEpoch = epoch)
                Delivery.Status(r.status, code)
            }
        } catch (_: IOException) {
            NetLog.d("outbox: network error")
            Delivery.NoNetwork
        } catch (t: Throwable) {
            // Not a refusal (low memory, the platform's HTTP stack): kept, and it backs off; the others still go.
            NetLog.d("outbox: failed (${t.javaClass.simpleName})")
            Delivery.Later
        }
    }

    /** Sends the saved reports this user made (see [Outbox.flush]); [cb] gets the number sent (-1: one is running). */
    fun flushOutbox(cb: PintivCallback<Int>?) {
        val o = outbox ?: return cb?.let { deliver(it, PintivResult.Success(0)) } ?: Unit
        scheduler.execute {
            // Withdrawn reports that landed and whose delete hasn't gone yet (one try each per flush).
            try {
                deletePendingWithdrawn(o)
            } catch (_: Throwable) {
            }
            // The flush's events are stale once a reset() or another key or host came after it began.
            val epoch = resetEpoch.get()
            val renewed = tokenRenewed.getAndSet(false)
            val n = o.flush({ outboxUser() }, outboxDeliverer(epoch), { isRemotelyDisabled || HostConsent.isWithdrawn }, { retired || resetEpoch.get() != epoch }, renewed)
            // Another flush was running: the next one still sends at once for the new token.
            if (n < 0 && renewed) tokenRenewed.set(true)
            cb?.let { deliver(it, PintivResult.Success(n)) }
        }
    }

    /** The current user's saved reports, oldest first, read from the device. */
    fun savedReports(cb: PintivCallback<List<SavedReport>>) {
        val o = outbox ?: return deliver(cb, PintivResult.Success(emptyList()))
        scheduler.execute { deliver(cb, PintivResult.Success(o.savedReports(outboxUser()))) }
    }

    /** A saved report's masked JPEG, for its thumbnail (in memory). */
    fun savedScreenshot(id: String, cb: PintivCallback<ByteArray?>) {
        val o = outbox ?: return deliver(cb, PintivResult.Success(null))
        scheduler.execute { deliver(cb, PintivResult.Success(o.screenshot(outboxUser(), id))) }
    }

    /** Discards a saved report (false: not this user's, gone, or on its way now). */
    fun discardSavedReport(id: String, cb: PintivCallback<Boolean>?) {
        val o = outbox ?: return cb?.let { deliver(it, PintivResult.Success(false)) } ?: Unit
        scheduler.execute {
            val done = o.discard(outboxUser(), id)
            cb?.let { deliver(it, PintivResult.Success(done)) }
        }
    }

    // --- Sign-in ---

    private class PendingSignIn(val verifier: String, val startedAt: Long, val epoch: Int, val cb: PintivCallback<SignedInCustomer>?)

    private val pendingLock = Any()
    private var pending: PendingSignIn? = null

    private fun offered(method: SignInMethod): Boolean {
        val c = cachedConfig() ?: return true // Unknown yet: the server decides.
        return method in c.signInMethods
    }

    /** `POST /v1/auth/email/start`: sends a 6-digit code to [email]. */
    fun requestEmailCode(email: String, cb: PintivCallback<EmailCodeSent>?) {
        val address = email.trim()
        if (!ApiClient.isPlausibleEmail(address)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_REQUEST))
        if (!offered(SignInMethod.EMAIL)) return signInFailed(cb, PintivError(PintivError.Kind.METHOD_UNAVAILABLE))
        emit(NetEvent.SIGN_IN_STARTED)
        val started = resetEpoch.get()
        scheduler.execute {
            call(api.emailStart(credentials(), address), cb, started) { ApiClient.parseEmailCodeSent(it) }
        }
    }

    /** `POST /v1/auth/email/verify`: signs in with the emailed code and keeps the session. */
    fun verifyEmailCode(email: String, code: String, cb: PintivCallback<SignedInCustomer>?) {
        val address = email.trim()
        val digits = code.trim()
        if (!ApiClient.isPlausibleEmail(address)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_REQUEST))
        if (!Regex("^[0-9]{6}$").matches(digits)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_CODE))
        val epoch = sessionEpoch.get()
        val started = resetEpoch.get()
        scheduler.execute { signInCall(api.emailVerify(credentials(), address, digits), epoch, cb, started) }
    }

    /**
     * Starts Google sign-in: a fresh PKCE verifier, kept in memory only, and the start URL for the in-app browser,
     * handed to [open] on the main thread ([open] returns false when no browser could open). The answer comes through
     * [handleRedirect], or [cancelPendingSignIn] when the user closes the browser.
     */
    fun startGoogleSignIn(open: (String) -> Boolean, cb: PintivCallback<SignedInCustomer>?) {
        if (!offered(SignInMethod.GOOGLE)) return signInFailed(cb, PintivError(PintivError.Kind.METHOD_UNAVAILABLE))
        val verifier = pkce.newVerifier()
        val p = PendingSignIn(verifier, clock.nowMillis(), sessionEpoch.get(), cb)
        val replaced = synchronized(pendingLock) { pending.also { pending = p } }
        replaced?.let { old -> old.cb?.let { deliver(it, PintivResult.Failure(PintivError(PintivError.Kind.CANCELLED))) } }
        emit(NetEvent.SIGN_IN_STARTED)
        scheduler.execute {
            val url = api.googleStartUrl(credentials(), Pkce.challenge(verifier))
            main.post(guarded(Runnable {
                val opened = try {
                    open(url)
                } catch (_: Throwable) {
                    false
                }
                if (!opened && takePending(p)) signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN))
            }))
        }
    }

    /** Whether a browser sign-in is waiting for its redirect. */
    fun hasPendingSignIn(): Boolean = synchronized(pendingLock) { pending != null }

    /**
     * The return URL's query, from the redirect activity. Only a pending, unexpired sign-in started by this process
     * takes it, once: anything else is ignored (returns false). `code` is traded with the pending verifier
     * (`POST /v1/auth/exchange`); `error` fails the sign-in.
     */
    fun handleRedirect(code: String?, error: String?): Boolean {
        val p = synchronized(pendingLock) { pending.also { pending = null } }
        if (p == null) {
            NetLog.d("sign-in redirect ignored: no sign-in pending")
            return false
        }
        if (clock.nowMillis() - p.startedAt > PENDING_MAX_MILLIS) {
            signInFailed(p.cb, PintivError(PintivError.Kind.EXPIRED))
            return true
        }
        if (error != null || code == null) {
            val kind = when (error) {
                "access_denied" -> PintivError.Kind.CANCELLED
                "server_error" -> PintivError.Kind.SERVER
                else -> PintivError.Kind.UNKNOWN
            }
            signInFailed(p.cb, PintivError(kind, code = error?.takeIf { it.length <= 64 }))
            return true
        }
        if (code.isEmpty() || code.length > 256) {
            signInFailed(p.cb, PintivError(PintivError.Kind.INVALID_CODE))
            return true
        }
        scheduler.execute { signInCall(api.exchange(credentials(), code, p.verifier), p.epoch, p.cb) }
        return true
    }

    /** The user left the browser without finishing: the pending sign-in fails (cancelled). */
    fun cancelPendingSignIn(error: PintivError = PintivError(PintivError.Kind.CANCELLED), emitFailed: Boolean = true) {
        val p = synchronized(pendingLock) { pending.also { pending = null } } ?: return
        if (emitFailed) {
            signInFailed(p.cb, error)
        } else {
            p.cb?.let { deliver(it, PintivResult.Failure(error)) }
        }
    }

    private fun takePending(p: PendingSignIn): Boolean = synchronized(pendingLock) {
        if (pending === p) {
            pending = null
            true
        } else {
            false
        }
    }

    /** Signs out: forgets the session at once and revokes it on the server (best effort). */
    fun signOut(cb: PintivCallback<Unit>?) {
        // The saved reports stay, as on reset(): each still sends as its sender (one made in this session goes signed
        // out of pintiv), and is listed only to them.
        // An open My feedback reads its list again: the signed-out customer's saved reports aren't listed any more.
        clearSession(revoke = true, cleared = { outbox?.listChanged() }, done = { cb?.onResult(PintivResult.Success(Unit)) })
    }

    /** Worker only. */
    private fun signInCall(request: HttpRequest, epoch: Int, cb: PintivCallback<SignedInCustomer>?, started: Int? = null) {
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                val s = ApiClient.parseSessionCreated(r.body)
                    ?: return signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN, httpStatus = r.status), started)
                if (!keepSession(s, epoch)) {
                    return signInFailed(cb, PintivError(PintivError.Kind.CANCELLED), started)
                }
                emit(NetEvent.SIGN_IN_COMPLETED, startEpoch = started)
                cb?.let { deliver(it, PintivResult.Success(SignedInCustomer(s.method, s.email))) }
                return
            }
            val code = ApiClient.errorCode(r.body)
            if (PintivError.turnsFeedbackOff(r.status, code)) turnOffByServer()
            signInFailed(cb, PintivError.fromHttp(r.status, code), started)
        } catch (_: IOException) {
            signInFailed(cb, PintivError.network(), started)
        } catch (t: Throwable) {
            NetLog.d("sign-in call failed (${t.javaClass.simpleName})")
            signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN), started)
        }
    }

    /** Worker only: a sign-in call that returns no session (the email start). */
    private fun <T> call(request: HttpRequest, cb: PintivCallback<T>?, started: Int?, parse: (ByteArray) -> T) {
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                cb?.let { deliver(it, PintivResult.Success(parse(r.body))) }
                return
            }
            val code = ApiClient.errorCode(r.body)
            if (PintivError.turnsFeedbackOff(r.status, code)) turnOffByServer()
            signInFailed(cb, PintivError.fromHttp(r.status, code), started)
        } catch (_: IOException) {
            signInFailed(cb, PintivError.network(), started)
        } catch (t: Throwable) {
            NetLog.d("sign-in call failed (${t.javaClass.simpleName})")
            signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN), started)
        }
    }

    /** [started]: the reset epoch the call began in (its failure is stale after a reset), or null. */
    private fun <T> signInFailed(cb: PintivCallback<T>?, error: PintivError, started: Int? = null) {
        NetLog.d("sign-in failed: ${error.kind} ${error.httpStatus ?: ""}")
        emit(NetEvent.SIGN_IN_FAILED, startEpoch = started)
        cb?.let { deliver(it, PintivResult.Failure(error)) }
    }

    // --- Pins, threads, replies, upvotes ---

    /**
     * `GET /v1/sdk/pins`: the pins on [query]'s screen. One attempt, no retries. [cb] gets the [PinList], or the
     * failure: [PintivError.Kind.INVALID_REQUEST] for an empty screen (nothing sent), [PintivError.Kind.FEATURE_OFF],
     * [PintivError.Kind.NETWORK] (no connection, or an unreadable answer) and the rest of [PintivError.fromHttp].
     */
    fun fetchPins(query: PinsQuery, cb: PintivCallback<PinList>) {
        sdkCall("pins", cb, PinsParser::pinList) { c -> api.pins(c, query) }
    }

    /** `GET /v1/sdk/feedback/{id}/thread`. An [id] that isn't a UUID fails [PintivError.Kind.NOT_FOUND], with nothing sent. */
    fun fetchThread(id: String, cb: PintivCallback<SdkThread>) {
        if (!PinsParser.isUuid(id)) return failLocally("thread", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("thread", cb, PinsParser::thread) { c -> api.thread(c, id) }
    }

    /**
     * `POST /v1/sdk/feedback/{id}/replies`. Text that isn't 1 to 2,000 characters, is only white space or holds a NUL
     * fails [PintivError.Kind.INVALID_REQUEST], and an [id] that isn't a UUID [PintivError.Kind.NOT_FOUND], with
     * nothing sent. [cb] gets the reply as the thread lists it.
     */
    fun sendReply(id: String, text: String, cb: PintivCallback<SdkThreadReply>) {
        if (!PinsParser.isUuid(id)) return failLocally("reply", cb, PintivError.Kind.NOT_FOUND)
        if (!PinsParser.isValidReply(text)) return failLocally("reply", cb, PintivError.Kind.INVALID_REQUEST)
        sdkCall("reply", cb, PinsParser::reply, sends = true) { c -> api.reply(c, id, text) }
    }

    /** `PUT` ([upvoted]) or `DELETE` `/v1/sdk/feedback/{id}/upvote`. [cb] gets the upvotes now. */
    fun setUpvote(id: String, upvoted: Boolean, cb: PintivCallback<UpvoteState>) {
        if (!PinsParser.isUuid(id)) return failLocally("upvote", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("upvote", cb, PinsParser::upvote, sends = true) { c -> api.upvote(c, id, upvoted) }
    }

    /**
     * `PUT` ([on]) or `DELETE` `/v1/sdk/feedback/{id}/reactions/{reaction}`. An [id] that isn't a UUID fails
     * [PintivError.Kind.NOT_FOUND], with nothing sent. [cb] gets the reactions and upvotes now.
     */
    fun setReaction(id: String, key: ReactionKey, on: Boolean, cb: PintivCallback<ReactionState>) {
        if (!PinsParser.isUuid(id)) return failLocally("reaction", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("reaction", cb, PinsParser::reactionState, sends = true) { c -> api.reaction(c, id, key, on) }
    }

    /**
     * Any one [emoji] on the feedback [id] ([replyId] null: `.../reactions/{emoji}`; 👍 too, never the upvote) or on
     * one of its replies (`.../replies/{replyId}/reactions/{emoji}`), added ([on]) or taken back. [from]: where it was picked (on an
     * added one). A bad ID fails [PintivError.Kind.NOT_FOUND], a bad emoji [PintivError.Kind.INVALID_REQUEST], with
     * nothing sent. [cb] gets the message's reactions now (on the feedback, with its upvotes).
     */
    fun setEmojiReaction(id: String, replyId: String?, emoji: String, on: Boolean, from: String?, cb: PintivCallback<ReactionState>) {
        if (!PinsParser.isUuid(id) || (replyId != null && !PinsParser.isUuid(replyId))) return failLocally("reaction", cb, PintivError.Kind.NOT_FOUND)
        if (!ReviewPinsParser.isEmoji(emoji)) return failLocally("reaction", cb, PintivError.Kind.INVALID_REQUEST)
        sdkCall("reaction", cb, PinsParser::emojiReactionState, sends = true) { c -> api.emojiReaction(c, id, replyId, emoji, on, from) }
    }

    // --- App Review's review pins ---

    /** App Review in pin mode, from the config in memory and the build read at the first fetch: null when it's off. */
    fun reviewPinsSetup(): ReviewPinsSetup? = ReviewPinsSetup.make(cachedConfig(), build, appBuildRead)

    /**
     * `GET /v1/sdk/review-build/pins` for [screen] of the build [app]: the team's review pins. One attempt. A screen key
     * the spec refuses fails [PintivError.Kind.INVALID_REQUEST] with nothing sent.
     */
    fun fetchReviewPins(screen: String, app: AppBuild, cb: PintivCallback<List<SdkReviewPin>>) {
        if (!BuildReviewKey.isValid(screen)) return failLocally("review pins", cb, PintivError.Kind.INVALID_REQUEST)
        sdkCall("review pins", cb, ReviewPinsParser::pins, ownGates = REVIEW_GATES) { c -> api.reviewPins(c, screen, app) }
    }

    /** A tester's reply on a review pin (text only), with the build's headers. [cb] gets the reply. */
    fun replyToReviewPin(pinId: String, text: String, app: AppBuild, cb: PintivCallback<ReviewPinReply>) {
        if (!PinsParser.isUuid(pinId)) return failLocally("review reply", cb, PintivError.Kind.NOT_FOUND)
        if (!PinsParser.isValidReply(text)) return failLocally("review reply", cb, PintivError.Kind.INVALID_REQUEST)
        sdkCall("review reply", cb, ReviewPinsParser::reply, sends = true, ownGates = REVIEW_GATES) { c -> api.reviewPinReply(c, pinId, text, app) }
    }

    /**
     * A tester's reaction [emoji] on a review pin ([replyId] null) or on one of its replies, added ([on]) or taken
     * back, with the build's headers. [cb] gets the message's reactions now. No votes: 👍 is an ordinary reaction.
     */
    fun setReviewPinReaction(pinId: String, replyId: String?, emoji: String, on: Boolean, app: AppBuild, cb: PintivCallback<List<ReviewReaction>>) {
        if (!PinsParser.isUuid(pinId) || (replyId != null && !PinsParser.isUuid(replyId))) return failLocally("review reaction", cb, PintivError.Kind.NOT_FOUND)
        if (!ReviewPinsParser.isEmoji(emoji)) return failLocally("review reaction", cb, PintivError.Kind.INVALID_REQUEST)
        sdkCall("review reaction", cb, ReviewPinsParser::reactionAnswer, sends = true, ownGates = REVIEW_GATES) { c ->
            api.reviewPinReaction(c, pinId, replyId, emoji, on, app)
        }
    }

    /**
     * `POST /v1/sdk/similar`: up to 3 items like [text] on [screen]. An empty screen or text fails
     * [PintivError.Kind.INVALID_REQUEST] with nothing sent. The text is never logged.
     */
    fun findSimilar(screen: String?, text: String?, cb: PintivCallback<List<SimilarItem>>) {
        sdkCall("similar", cb, FeedbackParser::similar) { c -> api.similar(c, screen, text) }
    }

    /**
     * `GET /v1/sdk/me/feedback`: the caller's own feedback, newest first. With [archived] (`?archived=true`), only what
     * they archived, newest archived first, each with `archivedAt` and `listUntil`.
     */
    fun fetchMyFeedback(cb: PintivCallback<List<MyFeedbackItem>>, archived: Boolean = false) {
        sdkCall(if (archived) "my feedback (archived)" else "my feedback", cb, { body -> FeedbackParser.myFeedback(body, baseUrl) }) { c ->
            api.myFeedback(c, archived)
        }
    }

    /**
     * `POST` ([on]) or `DELETE /v1/sdk/me/feedback/{id}/archive`: the caller's own feedback archived for them only, or
     * put back. One attempt, never saved to send later. An [id] that isn't a UUID fails [PintivError.Kind.NOT_FOUND],
     * with nothing sent.
     */
    fun setArchived(id: String, on: Boolean, from: String?, cb: PintivCallback<Unit>) {
        if (!PinsParser.isUuid(id)) return failLocally("archive", cb, PintivError.Kind.NOT_FOUND)
        sdkCall(if (on) "archive" else "restore", cb, { Unit }) { c -> api.archive(c, id, on, from) }
    }

    /** `DELETE /v1/sdk/feedback/{id}`: the caller's own feedback, for everyone. One attempt. */
    fun deleteFeedback(id: String, cb: PintivCallback<Unit>) {
        if (!PinsParser.isUuid(id)) return failLocally("delete", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("delete", cb, { Unit }) { c -> api.deleteFeedback(c, id) }
    }

    /**
     * `PATCH /v1/sdk/feedback/{id}`: the caller's own comment, edited. One attempt, never saved to send later. Text that
     * isn't 1 to 5,000 characters, is only white space or holds a NUL fails [PintivError.Kind.INVALID_REQUEST], and an
     * [id] that isn't a UUID [PintivError.Kind.NOT_FOUND], with nothing sent. Once the team has replied or set a status,
     * the server refuses it: `409` with the code `edit_closed`. The text is never logged.
     */
    fun editFeedback(id: String, text: String, cb: PintivCallback<FeedbackEdited>) {
        if (!PinsParser.isUuid(id)) return failLocally("edit", cb, PintivError.Kind.NOT_FOUND)
        if (!PinsParser.isValidComment(text)) return failLocally("edit", cb, PintivError.Kind.INVALID_REQUEST)
        sdkCall("edit", cb, PinsParser::feedbackEdited, sends = true) { c -> api.editFeedback(c, id, text) }
    }

    /** `DELETE /v1/sdk/feedback/{id}/replies/{replyId}`: the caller's own reply. One attempt. */
    fun deleteReply(id: String, replyId: String, cb: PintivCallback<Unit>) {
        if (!PinsParser.isUuid(id) || !PinsParser.isUuid(replyId)) return failLocally("delete reply", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("delete reply", cb, { Unit }) { c -> api.deleteReply(c, id, replyId) }
    }

    /** `POST /v1/sdk/me/feedback/{id}/seen`. */
    fun markSeen(id: String, cb: PintivCallback<Unit>) {
        if (!PinsParser.isUuid(id)) return failLocally("seen", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("seen", cb, { Unit }) { c -> api.seen(c, id) }
    }

    /** A My feedback thumbnail's bytes (the API's own server only, no redirects, capped). */
    /** An image on your own comment or reply, from the thread's link (the API's own server only, capped at 2 MB). */
    fun fetchOwnImage(url: String, cb: PintivCallback<ByteArray>) {
        sdkCall("image", cb, { body -> body.takeIf { it.isNotEmpty() } }) { c -> api.ownImage(c, url) }
    }

    fun fetchThumbnail(url: String, cb: PintivCallback<ByteArray>) {
        sdkCall("thumbnail", cb, { body -> body.takeIf { it.isNotEmpty() } }) { c -> api.thumbnail(c, url) }
    }

    private fun <T> failLocally(route: String, cb: PintivCallback<T>, kind: PintivError.Kind) {
        NetLog.d("$route: not sent ($kind)")
        deliver(cb, PintivResult.Failure(PintivError(kind)))
    }

    /**
     * Runs one SDK route on the executor, with the identity token and session as they are then: one attempt. A `404`
     * is [PintivError.Kind.NOT_FOUND] whatever its code; a `403` other than `feature_off` turns the remote off switch
     * on, as on every route; a `401 invalid_session` clears the session it was sent with.
     */
    /**
     * [sends]: a pin reply, reaction or upvote: the next reset() is a full one (on disk before it's sent). [ownGates]:
     * the `403` codes that refuse only this route (App Review's), which never turn feedback off.
     */
    private fun <T> sdkCall(
        route: String,
        cb: PintivCallback<T>,
        parse: (ByteArray) -> T?,
        sends: Boolean = false,
        ownGates: Set<String> = emptySet(),
        request: (Credentials) -> HttpRequest?,
    ) {
        if (isRemotelyDisabled || HostConsent.isWithdrawn) return failLocally(route, cb, PintivError.Kind.DISABLED)
        if (sends) resetState?.changed()
        scheduler.execute {
            val result: PintivResult<T> = try {
                val c = credentials(withSession = true, withIdentity = true)
                val req = request(c)
                if (req == null) {
                    NetLog.d("$route: not sent (invalid request)")
                    PintivResult.Failure(PintivError(PintivError.Kind.INVALID_REQUEST))
                } else {
                    if (sends) resetState?.changedNow()
                    val r = transport.execute(req)
                    if (r.isSuccess) {
                        val value = parse(r.body)
                        NetLog.d("$route: ${r.status}${if (value == null) " (malformed answer)" else ""}")
                        if (value == null) PintivResult.Failure(PintivError(PintivError.Kind.NETWORK, httpStatus = r.status)) else PintivResult.Success(value)
                    } else {
                        val code = ApiClient.errorCode(r.body)
                        NetLog.d("$route: ${r.status} ${code ?: ""}")
                        val error = if (r.status == 404) PintivError(PintivError.Kind.NOT_FOUND, code, 404) else PintivError.fromHttp(r.status, code)
                        if (error.kind == PintivError.Kind.INVALID_SESSION) c.sessionToken?.let { dropSession(it) }
                        if (PintivError.turnsFeedbackOff(r.status, code) && code !in ownGates) turnOffByServer()
                        PintivResult.Failure(error)
                    }
                }
            } catch (_: IOException) {
                NetLog.d("$route: network error")
                PintivResult.Failure(PintivError.network())
            } catch (t: Throwable) {
                NetLog.d("$route: failed (${t.javaClass.simpleName})")
                PintivResult.Failure(PintivError(PintivError.Kind.UNKNOWN))
            }
            deliver(cb, result)
        }
    }

    // --- "Is this fixed for you?" ---

    /**
     * Worker only: whom an answer is saved for in the offline outbox, so it's only ever sent as the person who gave it:
     * this project and server, the install ID, the identity token's `sub` and who signed in (the outbox keeps a SHA-256
     * of it, never these). A flush under anyone else (another user identified, signed out, not identified yet) leaves
     * it waiting.
     */
    fun fixAnswerScope(): String {
        val c = credentials()
        val sub = IdentityClaims.subject(identityToken).orEmpty()
        val who = currentSession()?.let { customerOf(it) }.orEmpty()
        return "$sessionScope|${c.installId}|sub:$sub|signedIn:$who"
    }

    /** Told on the worker when a submission went through (the sent-feedback mark). */
    @Volatile
    var onSubmitted: ((markScope: String) -> Unit)? = null

    /** Whether the app has identified someone (an identity token is set). */
    val hasIdentity: Boolean get() = identityToken != null

    /** Worker only: the sent-feedback mark's scope: this project, server and install ID. */
    fun sentMarkScope(): String = "$sessionScope|${credentials().installId}"

    /**
     * Worker only: the mark's scope when an install ID exists already, else null; never makes one (an install that has
     * no ID has never sent anything).
     */
    fun sentMarkScopeIfAny(): String? = (installId ?: store.peekInstallId())?.let { "$sessionScope|$it" }

    /** The app's version as the fix-ask routes send it (`X-Pintiv-App-Version`): read once, on the worker. */
    private fun fixAskAppVersion(): String? = readAppBuild()?.version

    /**
     * Worker only: `POST /v1/sdk/fix-asks/{id}/shown`, one attempt, with the identity token and session as they are
     * now. True when the server counted it (or had already).
     */
    fun sendFixAskShown(askId: String): Boolean {
        if (baseUrl == BaseUrls.OFF || retired || isRemotelyDisabled || HostConsent.isWithdrawn) return false
        return try {
            val req = api.fixAskShown(credentials(withSession = true, withIdentity = true), askId, fixAskAppVersion()) ?: return false
            val r = transport.execute(req)
            NetLog.d("fix ask shown: ${r.status}")
            if (PintivError.turnsFeedbackOff(r.status, ApiClient.errorCode(r.body))) turnOffByServer()
            r.isSuccess
        } catch (_: IOException) {
            NetLog.d("fix ask shown: network error")
            false
        } catch (t: Throwable) {
            NetLog.d("fix ask shown: failed (${t.javaClass.simpleName})")
            false
        }
    }

    /**
     * Worker only: the ask's thumbnail, one request (never tried again: a `404` means the link expired or the ask ended,
     * a `503` that the server can't make it now; either way the card shows without it). The bytes of a `200` image, else
     * null. Logs the status only, never the link.
     */
    fun fetchFixAskThumbnail(askId: String, url: String): ByteArray? {
        if (baseUrl == BaseUrls.OFF || retired || isRemotelyDisabled || HostConsent.isWithdrawn) return null
        return try {
            val req = api.fixAskThumbnail(askId, url)
            if (req == null) {
                NetLog.d("fix ask thumbnail: not sent (invalid link)")
                return null
            }
            val r = transport.execute(req)
            val type = r.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
            val image = type == null || type == "image/jpeg" || type == "image/png" || type == "image/webp"
            NetLog.d("fix ask thumbnail: ${r.status}")
            if (r.status == 200 && image && r.body.isNotEmpty()) r.body else null
        } catch (_: IOException) {
            NetLog.d("fix ask thumbnail: network error")
            null
        } catch (t: Throwable) {
            NetLog.d("fix ask thumbnail: failed (${t.javaClass.simpleName})")
            null
        }
    }

    /**
     * Worker only: one try at `POST /v1/sdk/fix-asks/{id}/answer`, with the identity token and session as they are now.
     * [FixSendOutcome.RETRY] for no connection, a `408`, a `429` or a `5xx` (the answer can wait); [FixSendOutcome.DROP]
     * for any other refusal (the ask isn't the caller's, it's malformed, feedback is off). Never logs the text.
     */
    fun sendFixAnswer(askId: String, answer: FixAnswer, text: String?, jpeg: ByteArray?): FixSendOutcome {
        if (baseUrl == BaseUrls.OFF || retired) return FixSendOutcome.DROP
        if (isRemotelyDisabled) return FixSendOutcome.DROP
        // The app turned pintiv off: the answer waits on the device (sent only once it's on again).
        if (HostConsent.isWithdrawn) return FixSendOutcome.OFFLINE
        return try {
            val c = credentials(withSession = true, withIdentity = true)
            val req = api.fixAskAnswer(c, askId, answer, text, jpeg, fixAskAppVersion()) ?: return FixSendOutcome.DROP
            val r = transport.execute(req)
            val code = if (r.isSuccess) null else ApiClient.errorCode(r.body)
            NetLog.d("fix answer: ${r.status} ${code ?: ""}")
            when {
                r.isSuccess -> FixSendOutcome.SENT
                FixAskRequests.retries(r.status, code) -> {
                    if (r.status == 401 && code == "invalid_session") c.sessionToken?.let { dropSession(it) }
                    FixSendOutcome.RETRY
                }
                else -> {
                    if (PintivError.turnsFeedbackOff(r.status, code)) turnOffByServer()
                    FixSendOutcome.DROP
                }
            }
        } catch (_: IOException) {
            NetLog.d("fix answer: network error")
            FixSendOutcome.OFFLINE
        } catch (t: Throwable) {
            NetLog.d("fix answer: failed (${t.javaClass.simpleName})")
            FixSendOutcome.DROP
        }
    }

    // --- Delivery ---

    /** Set by [retire]: this core's late events are stale. */
    @Volatile
    private var retired = false

    /** Bumped by [reset]: a send begun before it is the user before's. */
    private val resetEpoch = AtomicInteger()

    /** Each send under way: the reset epoch it began in. */
    private val sendEpochs = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Posts [event] to the sink. It's delivered as stale ([NetEvents.deliveringStale], read by the usage counts) when
     * this core was retired (another key or host), or when [sendKey]'s send (or the call begun in reset epoch
     * [startEpoch]) began before a [reset]: the host app still
     * gets it, pintiv's own counts don't.
     */
    private fun emit(event: NetEvent, sendKey: String? = null, startEpoch: Int? = null) {
        val sink = events ?: return
        val stale = retired || (sendKey != null && sendEpochs[sendKey].let { it != null && it != resetEpoch.get() }) ||
            (startEpoch != null && startEpoch != resetEpoch.get())
        main.post(guarded(Runnable { NetEvents.deliver(stale) { sink(event) } }))
    }

    private fun <T> deliver(cb: PintivCallback<T>, result: PintivResult<T>) {
        main.post(guarded(Runnable { cb.onResult(result) }))
    }

    companion object {
        /** Reports remembered as landed, for a withdraw that comes after. */
        const val MAX_LANDED: Int = 20

        /** A withdrawn report that landed: its delete is tried this many times, then left to the next flush. */
        const val WITHDRAWN_DELETE_TRIES: Int = 3

        /** The API's `401` code for an identity token that is expired or not valid. */
        const val IDENTITY_REFUSED_CODE: String = "invalid_identity_token"
        const val CONFIG_TTL_MILLIS: Long = 10 * 60 * 1000

        /**
         * App Review's own refusals on the review pin routes (the plan, the app's setting, a build that isn't a
         * tester's): they turn App Review off for this pin mode, never feedback (`project_archived` and
         * `feedback_disabled` still do, as on every route).
         */
        val REVIEW_GATES: Set<String> = setOf("plan_required", "review_builds_off", "not_a_tester_build")

        const val PENDING_MAX_MILLIS: Long = 10 * 60 * 1000
        const val MAX_COMMENT: Int = 5000
        const val MAX_CONTEXT_KEYS: Int = 20
        const val MAX_CONTEXT_CHARS: Int = 100
        const val MAX_IDENTITY_TOKEN: Int = 8 * 1024
        private const val MAX_CONFIG_WAITERS = 16

        /** Sends tracked for staleness at once (one draft sends at a time; a bound all the same). */
        private const val MAX_SEND_EPOCHS = 64

        /** How many resets back the person before is remembered (for a send or a held comment a reset reached). */
        private const val MAX_SENDERS = 8

        /** [senderSnapshot]'s first ticket: far above any reset epoch, so the two never meet. */
        private const val SNAPSHOT_TICKETS = 1_000_000_000

        /** Visible ASCII only: what an HTTP header value may hold without the platform refusing it. */
        fun isHeaderToken(s: String): Boolean = s.all { it.code in 0x21..0x7E }
    }
}
