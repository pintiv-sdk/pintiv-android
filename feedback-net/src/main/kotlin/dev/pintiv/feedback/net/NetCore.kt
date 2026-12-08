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
    private val projectKey: String,
    val baseUrl: String,
    private val transport: HttpTransport,
    private val scheduler: Scheduler,
    private val main: MainThread,
    private val clock: Clock,
    private val store: SecureStore,
    private val device: () -> DeviceInfo,
    /** The host app's application ID, for the config's `X-Pintiv-App-Id`: read on the executor, at the first fetch. */
    private val appId: () -> String? = { null },
    private val retry: RetryPolicy = RetryPolicy(),
    private val pkce: Pkce = Pkce(),
    /** What kind of build is calling ([SdkBuild.of]): sent as `X-Pintiv-Build` on every request. */
    val build: SdkBuild = SdkBuild.STORE,
) {
    val api = ApiClient(baseUrl, build)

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
        }
        disabledByServer = false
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

    fun identify(token: String?) {
        identityToken = token?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_IDENTITY_TOKEN && isHeaderToken(it) }
        if (token != null && identityToken == null) NetLog.d("identify: token ignored (empty, too long or not a header value)")
    }

    /**
     * At most 20 entries; an entry whose key is empty, whose key or value is over 100 code points, or that holds a NUL
     * is dropped, silently (the spec's limits). Kept in memory and sent as `meta.context` with each new draft.
     */
    fun setContext(values: Map<String, String>?) {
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
     * Clears identity, context, the session (also revoking it on the server, best effort) and the draft, and forgets
     * what is kept for the other API hosts.
     */
    fun reset() {
        identityToken = null
        context = emptyMap()
        // A new installation ID: nothing sent after a reset links back to the user before it. In memory at once (every
        // request reads it from here), saved on the executor.
        val fresh = UUID.randomUUID().toString()
        synchronized(installIdLock) { installId = fresh }
        scheduler.execute {
            store.replaceInstallId(fresh)
            // The other hosts' sessions and IDs go too (locally): nothing kept for this user survives a reset.
            store.forgetOtherHosts()
        }
        cancelPendingSignIn(PintivError(PintivError.Kind.CANCELLED), emitFailed = false)
        discardDraft()
        clearSession(revoke = true)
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
    private fun clearSession(revoke: Boolean, done: (() -> Unit)? = null) {
        val epoch = sessionEpoch.incrementAndGet()
        val known = if (sessionLoaded) session else null
        val wasLoaded = sessionLoaded
        session = null
        sessionLoaded = true
        signedInCustomer = null
        scheduler.execute {
            val old = synchronized(sessionLock) {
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
            if (revoke && old != null) {
                try {
                    val r = transport.execute(api.deleteSession(credentials(), old.token))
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
    private var configInFlight = false
    private val configWaiters = ArrayList<PintivCallback<SdkConfig?>>()

    /** Set by a `403` on any route (but `feature_off`), until a config says feedback is on. */
    @Volatile
    private var disabledByServer = false

    fun cachedConfig(): SdkConfig? = synchronized(configLock) { config }

    /** The remote off switch: the last config said `enabled: false`, or a route answered `403`. */
    val isRemotelyDisabled: Boolean
        get() = disabledByServer || synchronized(configLock) { config?.enabled == false }

    /**
     * Fetches `GET /v1/sdk/config` unless a fresh copy is in memory (10 minutes, or `cacheSeconds` when shorter).
     * On failure the last copy (even stale) is kept and reported. [cb] (optional) gets the config or null.
     */
    fun refreshConfig(cb: PintivCallback<SdkConfig?>?) {
        val fresh = synchronized(configLock) {
            val c = config
            if (c != null && clock.nowMillis() - configAt < ttlMillis(c)) {
                c
            } else {
                if (cb != null && configWaiters.size < MAX_CONFIG_WAITERS) configWaiters.add(cb)
                if (configInFlight) return
                configInFlight = true
                null
            }
        }
        if (fresh != null) {
            cb?.let { deliver(it, PintivResult.Success(fresh)) }
            return
        }
        scheduler.execute { fetchConfig() }
    }

    private fun ttlMillis(c: SdkConfig): Long = minOf(CONFIG_TTL_MILLIS, c.cacheSeconds * 1000L)

    private fun fetchConfig() {
        var fetched: SdkConfig? = null
        try {
            val id = try {
                appId()
            } catch (_: Throwable) {
                null
            }
            val r = transport.execute(api.config(credentials(), id))
            if (r.isSuccess) {
                fetched = ApiClient.parseConfig(r.body)
                if (fetched == null) NetLog.d("config: malformed answer (kept the last copy)")
            } else {
                NetLog.d("config: ${r.status} ${ApiClient.errorCode(r.body) ?: ""}")
                if (PintivError.turnsFeedbackOff(r.status, ApiClient.errorCode(r.body))) disabledByServer = true
            }
        } catch (_: IOException) {
            NetLog.d("config: network error (kept the last copy)")
        } catch (t: Throwable) {
            NetLog.d("config: failed (${t.javaClass.simpleName})")
        }
        val (result, waiters) = synchronized(configLock) {
            if (fetched != null) {
                config = fetched
                configAt = clock.nowMillis()
                disabledByServer = !fetched.enabled
            }
            configInFlight = false
            val w = ArrayList(configWaiters)
            configWaiters.clear()
            config to w
        }
        for (w in waiters) deliver(w, PintivResult.Success(result))
        configListener?.let { l -> main.post(guarded(Runnable { l(result) })) }
    }

    /** Told (on the main thread) after each config fetch, with the config now in use. */
    @Volatile
    var configListener: ((SdkConfig?) -> Unit)? = null

    // --- Draft ---

    fun newDraft(screenshot: DraftScreenshot?, screenId: String?): PintivDraft {
        val d = drafts.create(screenshot, screenId, context)
        notifyDraft(d, d.version)
        // Gone at 24 hours even if nothing reads it, and the composer is told.
        val id = d.id
        scheduler.schedule(DraftStore.MAX_AGE_MILLIS, Runnable { drafts.expireIfOld(id)?.let { v -> notifyDraft(null, v) } })
        return d
    }

    fun updateDraft(change: (DraftContent) -> Unit): PintivDraft? {
        val d = drafts.update(change)
        if (d != null) notifyDraft(d, d.version)
        return d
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
    fun submit(cb: PintivCallback<String?>?) {
        val begun = drafts.beginSend()
        if (begun == null) {
            val error = if (drafts.current() == null) PintivError(PintivError.Kind.EXPIRED) else PintivError(PintivError.Kind.INVALID_REQUEST)
            cb?.let { deliver(it, PintivResult.Failure(error)) }
            return
        }
        drafts.current()?.let { notifyDraft(it, it.version) }
        val (key, content) = begun
        scheduler.execute { firstAttempt(key, content, cb) }
    }

    private fun firstAttempt(key: String, content: DraftContent, cb: PintivCallback<String?>?) {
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
        val request = try {
            api.submission(credentials(), key, content, device())
        } catch (t: Throwable) {
            NetLog.d("submit: couldn't build the request (${t.javaClass.simpleName})")
            return finish(key, PintivError(PintivError.Kind.UNKNOWN), null, cb)
        }
        attempt(key, request, 0, cb)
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
    private fun attempt(key: String, base: HttpRequest, retries: Int, cb: PintivCallback<String?>?) {
        if (!drafts.isLive(key)) {
            NetLog.d("submit: draft gone (discarded or expired), stopped")
            return finish(key, PintivError(PintivError.Kind.EXPIRED), null, cb)
        }
        // The session and identity token as they are now (a 401 or reset() may have cleared them between tries).
        val c = credentials(withSession = true, withIdentity = true)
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
                return finish(key, null, ApiClient.parseSubmissionId(r.body), cb)
            }
            status = r.status
            retryAfter = r.header("Retry-After")
            val code = ApiClient.errorCode(r.body)
            error = PintivError.fromHttp(r.status, code)
            NetLog.d("submit: ${r.status} ${code ?: ""}")
            if (error.kind == PintivError.Kind.INVALID_SESSION) c.sessionToken?.let { dropSession(it) }
            if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
        } catch (_: IOException) {
            NetLog.d("submit: network error")
            error = PintivError.network()
        } catch (t: Throwable) {
            // Not a network failure (a refused header value, a missing permission): retrying can't help.
            NetLog.d("submit: failed (${t.javaClass.simpleName})")
            return finish(key, PintivError(PintivError.Kind.UNKNOWN), null, cb)
        }
        if (!retry.isRetriable(status)) return finish(key, error, null, cb)
        val delay = retry.delayMillis(retries + 1, retryAfter) ?: return finish(key, error, null, cb)
        emit(NetEvent.RETRIED)
        scheduler.schedule(delay, Runnable { attempt(key, base, retries + 1, cb) })
    }

    private fun finish(key: String, error: PintivError?, submissionId: String?, cb: PintivCallback<String?>?) {
        val snapshot = drafts.endSend(key, error, submissionId)
        // A sent draft's last change is its SENT snapshot; then there's no draft.
        if (snapshot != null) notifyDraft(snapshot, snapshot.version)
        if (error == null) {
            emit(NetEvent.SUBMITTED)
            cb?.let { deliver(it, PintivResult.Success(submissionId)) }
        } else {
            emit(NetEvent.SUBMIT_FAILED)
            cb?.let { deliver(it, PintivResult.Failure(error)) }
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
        scheduler.execute {
            call(api.emailStart(credentials(), address), cb) { ApiClient.parseEmailCodeSent(it) }
        }
    }

    /** `POST /v1/auth/email/verify`: signs in with the emailed code and keeps the session. */
    fun verifyEmailCode(email: String, code: String, cb: PintivCallback<SignedInCustomer>?) {
        val address = email.trim()
        val digits = code.trim()
        if (!ApiClient.isPlausibleEmail(address)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_REQUEST))
        if (!Regex("^[0-9]{6}$").matches(digits)) return signInFailed(cb, PintivError(PintivError.Kind.INVALID_CODE))
        val epoch = sessionEpoch.get()
        scheduler.execute { signInCall(api.emailVerify(credentials(), address, digits), epoch, cb) }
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
        clearSession(revoke = true) { cb?.onResult(PintivResult.Success(Unit)) }
    }

    /** Worker only. */
    private fun signInCall(request: HttpRequest, epoch: Int, cb: PintivCallback<SignedInCustomer>?) {
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                val s = ApiClient.parseSessionCreated(r.body)
                    ?: return signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN, httpStatus = r.status))
                if (!keepSession(s, epoch)) {
                    return signInFailed(cb, PintivError(PintivError.Kind.CANCELLED))
                }
                emit(NetEvent.SIGN_IN_COMPLETED)
                cb?.let { deliver(it, PintivResult.Success(SignedInCustomer(s.method, s.email))) }
                return
            }
            val code = ApiClient.errorCode(r.body)
            if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
            signInFailed(cb, PintivError.fromHttp(r.status, code))
        } catch (_: IOException) {
            signInFailed(cb, PintivError.network())
        } catch (t: Throwable) {
            NetLog.d("sign-in call failed (${t.javaClass.simpleName})")
            signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN))
        }
    }

    /** Worker only: a sign-in call that returns no session (the email start). */
    private fun <T> call(request: HttpRequest, cb: PintivCallback<T>?, parse: (ByteArray) -> T) {
        try {
            val r = transport.execute(request)
            if (r.isSuccess) {
                cb?.let { deliver(it, PintivResult.Success(parse(r.body))) }
                return
            }
            val code = ApiClient.errorCode(r.body)
            if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
            signInFailed(cb, PintivError.fromHttp(r.status, code))
        } catch (_: IOException) {
            signInFailed(cb, PintivError.network())
        } catch (t: Throwable) {
            NetLog.d("sign-in call failed (${t.javaClass.simpleName})")
            signInFailed(cb, PintivError(PintivError.Kind.UNKNOWN))
        }
    }

    private fun <T> signInFailed(cb: PintivCallback<T>?, error: PintivError) {
        NetLog.d("sign-in failed: ${error.kind} ${error.httpStatus ?: ""}")
        emit(NetEvent.SIGN_IN_FAILED)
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
        sdkCall("reply", cb, PinsParser::reply) { c -> api.reply(c, id, text) }
    }

    /** `PUT` ([upvoted]) or `DELETE` `/v1/sdk/feedback/{id}/upvote`. [cb] gets the upvotes now. */
    fun setUpvote(id: String, upvoted: Boolean, cb: PintivCallback<UpvoteState>) {
        if (!PinsParser.isUuid(id)) return failLocally("upvote", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("upvote", cb, PinsParser::upvote) { c -> api.upvote(c, id, upvoted) }
    }

    /**
     * `POST /v1/sdk/similar`: up to 3 items like [text] on [screen]. An empty screen or text fails
     * [PintivError.Kind.INVALID_REQUEST] with nothing sent. The text is never logged.
     */
    fun findSimilar(screen: String?, text: String?, cb: PintivCallback<List<SimilarItem>>) {
        sdkCall("similar", cb, FeedbackParser::similar) { c -> api.similar(c, screen, text) }
    }

    /** `GET /v1/sdk/me/feedback`: the caller's own feedback, newest first. */
    fun fetchMyFeedback(cb: PintivCallback<List<MyFeedbackItem>>) {
        sdkCall("my feedback", cb, { body -> FeedbackParser.myFeedback(body, baseUrl) }) { c -> api.myFeedback(c) }
    }

    /** `POST /v1/sdk/me/feedback/{id}/seen`. */
    fun markSeen(id: String, cb: PintivCallback<Unit>) {
        if (!PinsParser.isUuid(id)) return failLocally("seen", cb, PintivError.Kind.NOT_FOUND)
        sdkCall("seen", cb, { Unit }) { c -> api.seen(c, id) }
    }

    /** A My feedback thumbnail's bytes (the API's own server only, no redirects, capped). */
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
    private fun <T> sdkCall(route: String, cb: PintivCallback<T>, parse: (ByteArray) -> T?, request: (Credentials) -> HttpRequest?) {
        if (isRemotelyDisabled) return failLocally(route, cb, PintivError.Kind.DISABLED)
        scheduler.execute {
            val result: PintivResult<T> = try {
                val c = credentials(withSession = true, withIdentity = true)
                val req = request(c)
                if (req == null) {
                    NetLog.d("$route: not sent (invalid request)")
                    PintivResult.Failure(PintivError(PintivError.Kind.INVALID_REQUEST))
                } else {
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
                        if (PintivError.turnsFeedbackOff(r.status, code)) disabledByServer = true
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

    // --- Delivery ---

    private fun emit(event: NetEvent) {
        val sink = events ?: return
        main.post(guarded(Runnable { sink(event) }))
    }

    private fun <T> deliver(cb: PintivCallback<T>, result: PintivResult<T>) {
        main.post(guarded(Runnable { cb.onResult(result) }))
    }

    companion object {
        const val CONFIG_TTL_MILLIS: Long = 10 * 60 * 1000
        const val PENDING_MAX_MILLIS: Long = 10 * 60 * 1000
        const val MAX_COMMENT: Int = 5000
        const val MAX_CONTEXT_KEYS: Int = 20
        const val MAX_CONTEXT_CHARS: Int = 100
        const val MAX_IDENTITY_TOKEN: Int = 8 * 1024
        private const val MAX_CONFIG_WAITERS = 16

        /** Visible ASCII only: what an HTTP header value may hold without the platform refusing it. */
        fun isHeaderToken(s: String): Boolean = s.all { it.code in 0x21..0x7E }
    }
}
