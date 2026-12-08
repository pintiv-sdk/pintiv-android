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

    private val core: NetCore? get() = holder.core

    @Volatile
    private var appContext: Context? = null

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
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    public fun configure(context: Context, projectKey: String, host: NetHost = NetHost.PRODUCTION) {
        try {
            val app = context.applicationContext ?: context
            appContext = app
            NetLog.debuggable = isDebuggable(app)
            holder.configure(projectKey, host, baseUrlOverride, NetLog.debuggable) { key, base, slot -> build(app, key, base, slot) }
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
            // Debug when the app is debuggable (a debug base URL included), internal on staging, else store.
            build = SdkBuild.of(NetLog.debuggable, base),
        ).also {
            it.events = { e -> events?.invoke(e) }
            it.draftListener = DraftListener { d -> draftListener?.onDraftChanged(d) }
            it.configListener = { c ->
                c?.callbackScheme?.let { scheme -> warmRedirect(scheme) }
                configListener?.invoke(c)
            }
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
     * Fetches the config unless a fresh copy is in memory (10 minutes): call it when feedback opens, never at
     * configure. [callback] gets the config (or the last copy, or null) on the main thread.
     */
    @JvmStatic
    public fun refreshConfig(callback: PintivCallback<SdkConfig?>?) {
        val c = core ?: return failNotConfigured(callback)
        c.refreshConfig(callback)
    }

    /** Told on the main thread after each config fetch. */
    @JvmStatic
    public fun setConfigListener(listener: ((SdkConfig?) -> Unit)?) {
        configListener = listener
    }

    // --- In-app features ---

    /**
     * Whether this caller is a tester, as the server decides it: a debug or internal (staging) build, or an identity
     * token ([identify]) whose payload has `tester: true` (read unverified). False before [configure].
     */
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

    /** The person asked for update emails (signed in for them), or null for no choice: `meta.updates`. */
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

    /** Receives the draft's state on the main thread. */
    @JvmStatic
    public fun setDraftListener(listener: DraftListener?) {
        draftListener = listener
    }

    // --- Identity ---

    @JvmStatic
    public fun identify(token: String?) {
        core?.identify(token) ?: NetLog.d("identify ignored: call Pintiv.configure first")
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
        core?.reset()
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

    /** Signs out: the session is forgotten at once, and revoked on the server (best effort). */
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
