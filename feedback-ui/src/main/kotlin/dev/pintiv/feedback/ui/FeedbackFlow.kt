@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class, dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.CaptureResult
import dev.pintiv.feedback.core.PintivCapture

/**
 * Runs the feedback flow: capture, the overlay over a frozen screenshot (or text-only), the pin, the composer, review,
 * sign-in, sending, success and failure. Main thread only. Every failure ends in text-only, a failure banner or a
 * closed overlay, never in the host app.
 */
internal object FeedbackFlow {
    interface Host {
        val theme: PintivTheme
        fun emit(event: PintivEvent)

        /** An event with its properties (counts only). */
        fun emit(event: PintivEvent, properties: dev.pintiv.feedback.PintivEventProperties)
        fun onFlowClosed()

        /** The resumed activity, or null between activities. */
        fun resumedActivity(): Activity?
    }

    var host: Host? = null
    var session: Session? = null
        private set

    /** The networking: `feedback-net` ([NetworkSender], [NetworkSignIn]), or the debug fake. */
    @Volatile
    var sender: FeedbackSender = NetworkSender

    @Volatile
    var signInClient: SignInClient = NetworkSignIn

    private val main = Handler(Looper.getMainLooper())

    val mainScheduler: Scheduler = object : Scheduler {
        override fun post(r: Runnable) {
            main.post { safely("flow") { r.run() } }
        }

        override fun postDelayed(r: Runnable, delayMillis: Long) {
            // Guarded, with [r] as the message's token so that [cancel] still finds it (postAtTime with a token is API 1).
            main.postAtTime(safeRunnable("flow") { r.run() }, r, SystemClock.uptimeMillis() + delayMillis)
        }

        override fun cancel(r: Runnable) {
            main.removeCallbacks(r)
            main.removeCallbacksAndMessages(r)
        }
    }

    /** The draft kept by Close after a failure: in memory, for 24 hours. */
    val drafts = DraftStore({ SystemClock.elapsedRealtime() }, mainScheduler)

    /** `Pintiv.reset()`: the kept draft goes, an open flow closes keeping nothing, and the network draft is forgotten. */
    fun onReset(ticket: Int = -1) {
        // The comments held for Undo or queued go to the outbox for the person who wrote them (sent later as them,
        // never listed to the next person); then nothing held or waiting is sent from this flow.
        keepHeldForSender(ticket)
        dropHeld()
        drafts.clear()
        PinsEnvironment.reset()
        // At once: the next user never sees the previous one's screen, not even while the app settles.
        session?.let { close(it, immediate = true) }
        NetworkSender.forget()
    }

    /**
     * The fail-safe's shutdown (an error of pintiv's own): an open flow closes at once (a comment held behind the Sent
     * toast still uploads, as at any close). Main thread.
     */
    fun closeForFailSafe() {
        val s = session ?: return
        // The window goes first, on its own, whatever the rest of the close does.
        try {
            s.dialog?.dismiss()
        } catch (_: Throwable) {
        }
        close(s, immediate = true)
    }

    /** Whether a reset has something of the flow's to forget: an open flow, a kept draft, a comment held or queued. */
    fun hasSomethingToForget(): Boolean =
        session != null || queue.isNotEmpty() || inFlight != null || drafts.holdsDraft

    /**
     * `Pintiv.reset()`: each comment still held for Undo or queued (not yet handed to the network) is kept for the
     * person who wrote it ([ticket]: the network's, taken before the reset), quietly.
     */
    private fun keepHeldForSender(ticket: Int) {
        if (ticket < 0) return
        val pending = ArrayList<Draft>()
        session?.held?.let { h -> if (h.state == HoldState.HOLDING) h.draft?.let { pending.add(it) } }
        for (q in queue) if (q.state == HoldState.QUEUED) q.draft?.let { pending.add(it) }
        if (pending.isEmpty()) return
        val current = sender
        for (d in pending) {
            try {
                SubmissionBuilder.prepare(
                    d, AndroidImageCodec, { r -> decoder().post(safeRunnable("keep held send") { r.run() }) },
                    { r -> main.post(safeRunnable("keep held send") { r.run() }) },
                ) { sub ->
                    if (sub != null) safely("keep held") { current.keepForSender(ticket, sub) }
                }
            } catch (t: Throwable) {
                UiLog.w("keeping a held comment failed: ${t.javaClass.simpleName}")
            }
        }
    }

    /**
     * The project key and API server from `Pintiv.configure` ([draftScope]): drafts are kept and restored under it only.
     */
    @Volatile
    var scope: String? = null

    /**
     * `Pintiv.configure` was called with another key or host: a kept draft is dropped, so it can't go to another
     * project or server.
     */
    fun onScopeChanged(newScope: String?) {
        if (newScope == scope) return
        val previous = scope
        scope = newScope
        drafts.clear()
        // Another project or server (not the first configure): pins are asked for again, the filters start over.
        if (previous != null) PinsEnvironment.reset()
        // An open flow belongs to the old project or server: it closes at once, and nothing of it is kept or sent.
        dropHeld()
        session?.let { close(it, immediate = true) }
        // Nor are the sends the old server answered (a key it accepted is sent afresh to the new one).
        NetworkSender.forget()
    }

    @Volatile
    private var decoder: Handler? = null

    /** The background thread (decoding, painting masks) starts on first use, never at app launch. */
    private fun decoder(): Handler = decoder ?: synchronized(this) {
        decoder ?: HandlerThread("pintiv-ui", Process.THREAD_PRIORITY_BACKGROUND).let { t ->
            t.start()
            Handler(t.looper).also { decoder = it }
        }
    }

    val isOpen: Boolean get() = session != null

    /** Runs [r] on the SDK's background thread (decoding, the pins' filters on disk), never the main thread. */
    fun offMain(r: Runnable) {
        try {
            decoder().post { safely("background") { r.run() } }
        } catch (_: Throwable) {
        }
    }

    /** [offMain], saying whether the work was handed to the background thread. */
    fun offMainPosted(r: Runnable): Boolean = try {
        decoder().post { safely("background") { r.run() } }
    } catch (_: Throwable) {
        false
    }

    /** Runs [r] on the main thread. */
    fun onMain(r: Runnable) {
        main.post { safely("main") { r.run() } }
    }

    /** Closed flows whose overlay is still waiting for the host to settle before it goes (HostSettle). */
    var exiting: Int = 0
        private set

    /**
     * Feedback mode over [activity]. [entry]: the call that opened it (the `opened` event's `entry`). [from]: for
     * `pinHere(from)`, the app's button on screen (pin mode spreads from it, and the prompt points at it).
     */
    fun open(
        activity: Activity,
        excluded: Boolean,
        screenId: String?,
        entry: OpenEntry = OpenEntry.OPEN,
        from: android.graphics.Rect? = null,
        spread: Boolean = entry == OpenEntry.PIN_HERE,
    ) {
        if (session != null) {
            UiLog.d("open ignored: feedback is already open")
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        val s = Session(activity)
        s.entry = entry
        s.spread = spread
        s.spreadFrom = if (spread) from else null
        session = s
        s.send = SendController(mainScheduler, object : SendController.Listener {
            override fun onSendState(state: SendState) = safely("send state") { onSendState(s, state) }
        })
        // Offline: the note above Send follows the network while the dock shows; saved reports send on opening.
        val onNetwork = {
            root(s)?.composerView?.setOffline(Connectivity.isOffline)
            root(s)?.dock?.setOffline(Connectivity.isOffline) ?: Unit
        }
        s.connectivityListener = onNetwork
        Connectivity.listeners.add(onNetwork)
        Connectivity.start("composer")
        lockOrientation(s, activity)
        s.signedIn = try {
            signInClient.isSignedIn()
        } catch (_: Throwable) {
            false
        }
        // The app's identity may cover the person's update emails (the config's `updates`): no pintiv sign-in then.
        s.appUpdatesEmail = appUpdatesEmail()
        readAppName(s, activity.applicationContext)
        // A session stored on an earlier launch is read off the main thread; the composer updates when it's known.
        if (!s.signedIn) {
            safely("signed in") {
                signInClient.loadSignedIn { signedIn ->
                    main.post {
                        safely("signed in") {
                            if (signedIn && !s.closed && session === s && !s.signedIn) {
                                s.signedIn = true
                                root(s)?.applyStage()
                            }
                        }
                    }
                }
            }
        }
        host?.emit(
            PintivEvent.OPENED,
            dev.pintiv.feedback.PintivEventProperties(entry = entry.wire, haptics = Haptics.enabled, placementNamed = entry.placementNamed),
        )
        // Pins: decided once per open, from the config and the install's level. The app's version is
        // read on the background thread, before anything pins does there.
        s.pinsSetup = PinsEnvironment.setup()
        // App Review (a tester build with it on): this screen's key as its captures send it, read from the config in
        // memory. Nothing is fetched until pin mode shows.
        s.reviewSetup = safelyOr<ReviewSetup?>("review pins open setup", null) {
            ReviewPinsEnvironment.setup(ScreenKeys.key(activity, screenId ?: activity.javaClass.simpleName))
        }
        s.features = FeaturesEnvironment.setup()
        if (s.pinsSetup != null) readAppVersion(s, activity.applicationContext)
        // Sample feedback: only with a sandbox key and the config's switch (on screen only, never sent). The app's tab
        // bar is looked for once, now, for its label (at most 2,000 views).
        s.samples = SandboxSamplesEnvironment.setup(activity.applicationContext)
        if (s.samples != null) {
            s.navBarTopOnScreen = try {
                TourAnchors.navBarTop(activity.window?.decorView)
            } catch (_: Throwable) {
                null
            }
        }
        val kept = drafts.take(scope)
        if (kept != null) {
            restore(s, kept)
            return
        }
        val reason = OpenRules.beforeCapture(excluded)
        if (reason != null) {
            s.draft = Draft(null, 0, 0, emptyList(), screenId, scope = scope)
            showTextOnly(s, reason)
            return
        }
        s.canvasOnScreen = activityBox(activity)
        s.captureFacts = captureFacts(activity)
        s.captureOrientation = activity.resources.configuration.orientation
        // The view tree's identities and frames in the same frame as the capture: one bounded walk.
        s.anchors = dev.pintiv.feedback.core.AnchorCapture.snapshot(activity)
        // Screenshot privacy: the level of the config in use now (the open asked for a fresh one first).
        s.screenshotHiding = ScreenshotHidingEnvironment.level()
        captureFor(s, java.lang.ref.WeakReference(activity), screenId, 0)
    }

    /**
     * Feedback's masked capture. One capture runs at a time: while another is running (App Review's, in a tester
     * build), this one waits for it (50 ms at a time, [BUSY_RETRIES] times at most) instead of going text-only.
     */
    private fun captureFor(s: Session, ref: java.lang.ref.WeakReference<Activity>, screenId: String?, attempt: Int) {
        val activity = ref.get()
        if (activity == null || s.closed || session !== s) return
        PintivCapture.capture(activity, ScreenshotHidingEnvironment.options(s.screenshotHiding)) { result ->
            safely("capture result") {
                val busy = result is CaptureResult.Unavailable && result.reason == dev.pintiv.feedback.core.UnavailableReason.BUSY
                if (busy && attempt < BUSY_RETRIES && !s.closed && session === s) {
                    mainScheduler.postDelayed(Runnable { safely("capture retry") { captureFor(s, ref, screenId, attempt + 1) } }, 50)
                } else {
                    onCaptured(s, result, screenId)
                }
            }
        }
    }

    /** The app's name, for the Updates popover ("From your … account"): read off the main thread, never logged. */
    private fun readAppName(s: Session, app: android.content.Context?) {
        val ctx = app ?: return
        offMain(Runnable {
            s.appName = try {
                UpdatesRules.appName(ctx.applicationInfo?.loadLabel(ctx.packageManager))
            } catch (_: Throwable) {
                null
            }
        })
    }

    /** Feedback's capture waits at most this many times 50 ms for another capture to end. */
    private const val BUSY_RETRIES: Int = 60

    private fun readAppVersion(s: Session, app: android.content.Context?) {
        val ctx = app ?: return
        offMain(Runnable {
            val v = try {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(ctx.packageName, 0)?.versionName?.takeIf { it.isNotEmpty() && it.length <= 64 }
            } catch (_: Throwable) {
                null
            }
            s.appVersion = v
        })
    }

    /** The capture's orientation, scale and safe area, for `meta.capture`. Cheap reads on the main thread. */
    @Suppress("DEPRECATION")
    private fun captureFacts(activity: Activity): CaptureFacts? = try {
        val res = activity.resources
        val density = res.displayMetrics.density.toDouble().takeIf { it > 0 } ?: 1.0
        val insets = activity.window?.peekDecorView()?.rootWindowInsets
        val safe = SafeInsets.of(insets)
        val ime = if (android.os.Build.VERSION.SDK_INT >= 30 && insets != null) {
            insets.isVisible(android.view.WindowInsets.Type.ime())
        } else {
            false
        }
        CaptureFacts(
            landscape = res.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE,
            scale = density,
            safeAreaTop = safe.top / density,
            safeAreaBottom = safe.bottom / density,
            keyboardVisible = ime,
        )
    } catch (_: Throwable) {
        null
    }

    private fun activityBox(activity: Activity): Box? = try {
        val decor = activity.window?.peekDecorView()
        if (decor == null || decor.width <= 0 || decor.height <= 0) {
            null
        } else {
            val loc = IntArray(2)
            decor.getLocationOnScreen(loc)
            Box(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + decor.width).toFloat(), (loc[1] + decor.height).toFloat())
        }
    } catch (_: Throwable) {
        null
    }

    private fun onCaptured(s: Session, result: CaptureResult, screenId: String?) {
        if (s.closed) return
        if (result !is CaptureResult.Success) {
            UiLog.d("no screenshot ($result); text-only")
            s.draft = Draft(null, 0, 0, emptyList(), screenId, scope = scope)
            showTextOnly(s, TextOnlyReason.UNAVAILABLE)
            return
        }
        val jpeg = result.jpeg
        val appMasks = normalizedMasks(result)
        val capturedNs = SystemClock.elapsedRealtimeNanos()
        UiLog.d("captured ${(capturedNs - s.openedAtNanos) / 1_000_000} ms after open")
        decodeOffMain(jpeg) { decoded ->
            if (s.closed || session !== s) {
                decoded?.recycle()
                return@decodeOffMain
            }
            UiLog.d("decoded in ${(SystemClock.elapsedRealtimeNanos() - capturedNs) / 1_000_000} ms")
            if (OpenRules.afterCapture(decoded != null) == OverlayMode.SCREENSHOT && decoded != null) {
                s.bitmap = decoded
                s.pins = PinState(decoded.width, decoded.height)
                s.mode = OverlayMode.SCREENSHOT
                s.stage = Stage.PLACING
                s.draft = Draft(
                    jpeg, result.width, result.height, appMasks, screenId, scope = scope, capture = s.captureFacts,
                    screenshotHiding = s.screenshotHiding,
                )
                FlowStats.lastScreenshotRecycled = false
                show(s)
            } else {
                s.draft = Draft(null, 0, 0, emptyList(), screenId, scope = scope)
                showTextOnly(s, TextOnlyReason.UNAVAILABLE)
            }
        }
    }

    /** The capture's own masks, 0 to 1 across and down the image, for review's "Hidden by the app". */
    private fun normalizedMasks(r: CaptureResult.Success): List<NormalizedRect> = try {
        val w = r.width.toFloat()
        val h = r.height.toFloat()
        if (w <= 0f || h <= 0f) emptyList() else r.stats.masks.take(200).mapNotNull {
            NormalizedRect.between(it.left / w, it.top / h, it.right / w, it.bottom / h)
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** Decodes [jpeg] on the background thread and hands the bitmap (or null) back on the main thread. */
    private fun decodeOffMain(jpeg: ByteArray, done: (Bitmap?) -> Unit) {
        decoder().post {
            safely("screenshot decode") {
                val bmp = try {
                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    })
                } catch (_: Throwable) {
                    null
                }
                main.post { safely("decoded") { done(bmp) } }
            }
        }
    }

    /** Opens with a kept draft: the composer over a scrim, with the draft's screenshot in the thumbnail. */
    private fun restore(s: Session, d: Draft) {
        s.draft = d
        s.signedIn = s.signedIn || d.wantsUpdates
        // A kept draft's choice was made under the app's identity for one person: for anyone else (or no one) now,
        // the server decides again.
        if (d.updatesChoiceFor != UpdatesRules.ownerKey(s.appUpdatesEmail)) {
            d.updatesChoice = null
            d.updatesChoiceFor = null
        }
        host?.emit(PintivEvent.DRAFT_RESTORED)
        val jpeg = d.screenshotJpeg
        if (jpeg == null) {
            showTextOnly(s, TextOnlyReason.USER_CHOSE)
            return
        }
        decodeOffMain(jpeg) { decoded ->
            if (s.closed || session !== s) {
                decoded?.recycle()
                return@decodeOffMain
            }
            if (decoded != null) {
                s.bitmap = decoded
                FlowStats.lastScreenshotRecycled = false
            }
            showTextOnly(s, TextOnlyReason.USER_CHOSE)
        }
    }

    private fun showTextOnly(s: Session, reason: TextOnlyReason) {
        s.mode = OverlayMode.TEXT_ONLY
        s.textOnlyReason = reason
        s.stage = Stage.COMPOSING
        show(s)
    }

    /** Shows the overlay for the session's state on its activity. */
    private fun show(s: Session) {
        val activity = s.activity
        // Only over the activity the user sees: if another one resumed meanwhile, the flow ends instead of opening
        // behind it (where it would block feedback app-wide and hold the screenshot).
        if (activity == null || activity.isFinishing || activity.isDestroyed || host?.resumedActivity() !== activity) {
            close(s)
            return
        }
        val hostTheme = host?.theme ?: PintivTheme.DEFAULT
        try {
            // A framework theme, not the host activity's: the host's fonts and text styles never reach the overlay.
            // In dark mode (the app's, or Branding's forced theme) the comment sheet is dark too; the frozen screen keeps
            // the app's theme, with Branding's accent of the mode on its pins, border and tint.
            val night = ChooserPalette.isNight(activity)
            val sheetTheme = SheetTheme.of(hostTheme, night)
            val theme = BrandingEnvironment.apply(hostTheme, night)
            val frameworkTheme = if (SheetTheme.isDark(sheetTheme)) {
                android.R.style.Theme_Material_NoActionBar
            } else {
                android.R.style.Theme_Material_Light_NoActionBar
            }
            val themed = BrandingEnvironment.themed(activity, frameworkTheme, night)
            // An app that hides the status bar itself keeps it hidden: pintiv neither hides nor shows it then.
            val hostShowsBar = try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    activity.window?.peekDecorView()?.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.statusBars()) != false
                } else {
                    true
                }
            } catch (_: Throwable) {
                true
            }
            startSimilar(s)
            val root = OverlayRootView(themed, s, sheetTheme, RootCallbacks(s), screenTheme = theme, hostShowsStatusBar = hostShowsBar)
            root.composerView.setSimilar(s.similar?.items.orEmpty(), s.features.statuses)
            val dialog = OverlayDialog(activity, root) { safely("back") { onBack(s) } }
            s.dialog = dialog
            dialog.show()
            countComposer(s)
            // With no screenshot the dock opens on the keyboard at once (there's no pin to drop first).
            if (s.stage == Stage.COMPOSING) root.post { safely("dock focus") { if (!s.closed) root.dock.focusField() } }
            // The design shows no reason for a missing screenshot; TalkBack users hear it.
            when {
                s.reasonAnnounced || s.mode != OverlayMode.TEXT_ONLY || s.draft?.hasScreenshot == true -> Unit
                s.textOnlyReason == TextOnlyReason.EXCLUDED -> {
                    s.reasonAnnounced = true
                    announce(s, themed.getString(R.string.pintiv_text_only_excluded))
                }
                s.textOnlyReason == TextOnlyReason.UNAVAILABLE -> {
                    s.reasonAnnounced = true
                    announce(s, themed.getString(R.string.pintiv_text_only_unavailable))
                }
                else -> Unit
            }
            UiLog.d("overlay shown ${(SystemClock.elapsedRealtimeNanos() - s.openedAtNanos) / 1_000_000} ms after open")
        } catch (t: Throwable) {
            UiLog.w("overlay failed: ${t.javaClass.simpleName}")
            close(s)
        }
    }

    private fun root(s: Session): OverlayRootView? = s.dialog?.root

    /**
     * Drag to scroll: pin mode leaves the frozen screen for "Go to the screen" (the app is live again, with the pin and
     * the scroll hint). The overlay fades out first; nothing of the flow is kept (no comment was written yet).
     */
    private fun leaveToScroll(s: Session, at: android.graphics.PointF? = null): Boolean {
        if (s.closed || s.stage != Stage.PLACING || s.mode != OverlayMode.SCREENSHOT) return false
        if (!EntryFlow.leaveToScroll(at)) return false
        host?.emit(PintivEvent.PIN_MODE_LEFT_TO_SCROLL)
        val r = root(s)
        Haptics.leftToScroll(r)
        if (r == null || !animationsEnabled(r.context)) {
            close(s, immediate = true)
        } else {
            r.isEnabled = false
            r.animate().alpha(0f).setDuration(180).withEndAction { safely("leave to scroll") { if (!s.closed) close(s, immediate = true) } }.start()
        }
        return true
    }

    /** Similar feedback, when `features.similar` is on for this install and the screen has a name. */
    private fun startSimilar(s: Session) {
        // The dock has no "Similar on this screen" section (the frames show none): nothing is asked for.
        if (!SIMILAR_IN_DOCK) return
        if (s.similar != null || !s.features.isOn(Feature.SIMILAR)) return
        s.similar = SimilarController(mainScheduler, { FeaturesEnvironment.client }, { s.draft?.screenId }) { items ->
            if (s.closed) return@SimilarController
            root(s)?.composerView?.setSimilar(items, s.features.statuses)
            s.draft?.let { d -> root(s)?.dock?.setSimilar(items, d.comment) }
            if (items.isNotEmpty()) host?.emit(PintivEvent.SIMILAR_SHOWN, dev.pintiv.feedback.PintivEventProperties(count = items.size))
        }
    }

    /** An upvote on a similar item: it's added, the sheet says so and the flow closes (nothing is kept or sent). */
    private fun upvoteSimilar(s: Session, item: SimilarEntry) {
        if (s.closed || !GestureRules.canUpvote(s.stage, s.send?.state ?: SendState.IDLE, s.upvoting)) {
            // Turned down: the buttons work again.
            root(s)?.composerView?.similar?.unlock()
            return
        }
        s.upvoting = true
        root(s)?.composerView?.setUpvoting(true)
        try {
            FeaturesEnvironment.upvoter().upvote(item.id, true) { answer ->
                safely("similar upvote answer") {
                    s.upvoting = false
                    root(s)?.composerView?.setUpvoting(false)
                    if (s.closed || session !== s) return@safely
                    // Only from the comment sheet with no send under way (iOS's rule): else the answer changes nothing.
                    if (!GestureRules.upvoteAnswerCloses(answer is PinsAnswer.Ok, s.stage, s.send?.state ?: SendState.IDLE)) {
                        root(s)?.composerView?.send?.isEnabled = s.draft?.comment?.isNotBlank() == true
                        // Failures stay quiet: the person can still send.
                        root(s)?.composerView?.similar?.unlock()
                        return@safely
                    }
                    host?.emit(PintivEvent.SIMILAR_UPVOTED)
                    s.similar?.close()
                    s.upvotedInstead = true
                    s.draft?.comment = ""
                    // Only this comment's own kept copy goes (one kept after a failed pin-mode upload stays).
                    s.draft?.let { drafts.dropIfKey(it.idempotencyKey) }
                    root(s)?.hideKeyboard()
                    setStage(s, Stage.SUCCESS)
                    announce(s, root(s)?.context?.getString(R.string.pintiv_similar_upvoted))
                    val closeLater = Runnable { safely("upvote close") { if (!s.closed) close(s) } }
                    s.successClose = closeLater
                    main.postDelayed(closeLater, SendController.SUCCESS_CLOSE_MILLIS)
                }
            }
        } catch (_: Throwable) {
            s.upvoting = false
            root(s)?.composerView?.setUpvoting(false)
            root(s)?.composerView?.similar?.unlock()
            root(s)?.composerView?.send?.isEnabled = s.draft?.comment?.isNotBlank() == true
        }
    }

    private fun setStage(s: Session, stage: Stage) {
        if (s.closed) return
        // The Updates popover belongs to the dock: any other stage closes it.
        if (stage != Stage.COMPOSING && stage != Stage.PINNED) s.updatesPopover = false
        s.stage = stage
        root(s)?.applyStage()
        countComposer(s)
    }

    private fun countComposer(s: Session) {
        if (s.stage == Stage.COMPOSING && !s.composerCounted && s.dialog != null) {
            s.composerCounted = true
            host?.emit(PintivEvent.COMPOSER_SHOWN)
        }
    }

    /** The back gesture: it steps back one screen, and cancels from the first. Ignored while sending. */
    private fun onBack(s: Session) {
        if (s.closed) return
        // Your feedback's ⋮ menu or Delete's question open: back closes it (Cancel) first.
        if (root(s)?.pinsLayer?.onBack() == true) return
        // App Review's review pin thread open: back closes it first.
        if (root(s)?.reviewLayer?.onBack() == true) return
        // "Send without the screenshot?" open: back keeps it (the default).
        if (root(s)?.closeScreenshotConfirm() == true) {
            host?.emit(PintivEvent.SCREENSHOT_REMOVE_CANCELLED, dev.pintiv.feedback.PintivEventProperties(via = "keep"))
            return
        }
        // After sends in pin mode, with nothing new written, back ends it like Done (not "cancelled").
        if (DockRules.backEndsLikeDone(s.stage, s.sent.count { !it.undone }, s.draft?.comment?.isNotBlank() == true)) {
            close(s)
            return
        }
        // "Discard this feedback?" open: back keeps editing.
        if (root(s)?.closeDiscard() == true) return
        // Lowered: back brings the full sheet back first.
        if (s.lowered && s.stage == Stage.PINNED) return restore(s)
        // With text typed, back asks first, as × does.
        if (DockRules.backAsksFirst(s.stage, s.draft?.comment?.isNotBlank() == true)) return onCancelButton(s)
        // The dock has no collapsed sheet: the keyboard's own back hides it, and back after that cancels.
        perform(s, DockRules.onBack(FlowRules.onBack(s.stage, s.send?.state ?: SendState.IDLE, s.mode == OverlayMode.SCREENSHOT)))
    }

    private fun perform(s: Session, action: FlowAction) {
        when (action) {
            FlowAction.IGNORE -> Unit
            FlowAction.CLOSE -> close(s)
            FlowAction.KEEP_AND_CLOSE -> keepAndClose(s)
            // Back from review keeps what the person hid, as Done does: it never quietly undoes a hide.
            FlowAction.LEAVE_REVIEW -> {
                s.review.leave(s.draft, keep = true)
                setStage(s, Stage.COMPOSING)
            }
            FlowAction.SKIP_SIGN_IN -> signInSkipped(s)
            FlowAction.COLLAPSE -> setStage(s, Stage.PINNED)
            FlowAction.CANCEL -> cancel(s)
        }
    }

    /** The comment sheet lowers to its bar; the keyboard closes; the pin can move. */
    private fun lower(s: Session) {
        if (s.closed || s.lowered || s.mode != OverlayMode.SCREENSHOT || s.pins?.hasPin != true) return
        if (s.send?.isBusy == true || s.send?.state == SendState.FAILED) return
        if (s.stage != Stage.COMPOSING && s.stage != Stage.PINNED) return
        s.lowered = true
        s.movedWhileLowered = false
        host?.emit(PintivEvent.COMPOSER_LOWERED)
        root(s)?.hideKeyboard()
        if (s.stage == Stage.PINNED) root(s)?.applyStage() else setStage(s, Stage.PINNED)
    }

    /** Debug API: [lower], as TalkBack's "Lower". */
    fun lowerForDebug(s: Session) = lower(s)

    /** The full sheet comes back with everything kept (text, type, screenshot and updates choices). */
    private fun restore(s: Session) {
        if (s.closed || !s.lowered) return
        s.lowered = false
        host?.emit(PintivEvent.COMPOSER_RESTORED)
        setStage(s, Stage.COMPOSING)
    }

    /**
     * The strip's ×: with something typed it asks "Discard this feedback?" first (Discard drops it: nothing is
     * kept); with nothing typed it cancels as before.
     */
    private fun onCancelButton(s: Session) {
        // A comment that couldn't go: × keeps it for the next open, as Close did.
        if (s.send?.state == SendState.FAILED) return keepAndClose(s)
        if (DockRules.backEndsLikeDone(s.stage, s.sent.count { !it.undone }, s.draft?.comment?.isNotBlank() == true)) {
            close(s)
            return
        }
        val action = FlowRules.onCancelButton(s.stage)
        val typed = s.draft?.comment?.isNotBlank() == true
        // The question is already showing: nothing more (and nothing counted twice).
        if (root(s)?.isDiscardAsking == true) return
        if (action == FlowAction.CANCEL && typed && s.send?.isBusy != true) {
            val root = root(s) ?: return perform(s, action)
            host?.emit(PintivEvent.FEEDBACK_DISCARD_ASKED)
            root.askDiscard {
                if (s.closed || session !== s) return@askDiscard
                host?.emit(PintivEvent.FEEDBACK_DISCARDED)
                close(s)
            }
            return
        }
        perform(s, action)
    }

    /** Cancels: the flow closes, and a draft with a comment is kept for 24 hours. */
    fun cancel(s: Session) {
        if (s.closed) return
        host?.emit(PintivEvent.CANCELLED)
        keepAndClose(s)
    }

    private fun dropScreenshot(s: Session) {
        root(s)?.release()
        s.releaseBitmap()
        s.pins = null
        s.draft?.removeScreenshot()
        s.mode = OverlayMode.TEXT_ONLY
    }

    // ---- Sending ----

    private fun send(s: Session, retry: Boolean) {
        // Not while "Discard this feedback?" asks.
        if (root(s)?.isDiscardAsking == true) return
        val d = s.draft ?: return
        // Pin mode: held behind the Sent toast (Undo stays on the device); text-only sends at once as before.
        if (DockRules.holdsOnSend(s.mode == OverlayMode.SCREENSHOT && s.bitmap != null)) return holdAndKeepCommenting(s, retry)
        // An upvote instead is on its way: its answer decides first.
        if (s.upvoting) return
        val controller = s.send ?: return
        if (controller.canSend(d.comment)) {
            val stage = FlowRules.stageForSend(s.stage)
            if (stage != s.stage) setStage(s, stage)
        }
        // A send that succeeds after the flow was closed mid-send drops the kept draft, so it's never sent twice.
        val current = sender
        val tracked = object : FeedbackSender {
            override fun send(submission: Submission, done: (SendOutcome) -> Unit) {
                current.send(submission) { outcome ->
                    // Sent, or saved on the device to send later: either way the kept draft goes.
                    if (outcome.isSuccess || outcome.isSaved) {
                        main.post { safely("sent draft") { drafts.dropIfKey(submission.idempotencyKey) } }
                    }
                    done(outcome)
                }
            }
        }
        val started = controller.send(d.comment, tracked) { done ->
            SubmissionBuilder.prepare(
                d, AndroidImageCodec, { r -> decoder().post(safeRunnable("send prepare") { r.run() }) },
                { r -> main.post(safeRunnable("send prepare") { r.run() }) }, done,
            )
        }
        if (!started) return
        SandboxSamples.noteReportSent(dev.pintiv.feedback.Pintiv.currentProjectKey)
        // Send tapped: the next reset() is a full one.
        safely("reset note") { dev.pintiv.feedback.net.PintivNetwork.noteSomethingToForget() }
        s.sendCountsItself = current.countsItsOwnEvents
        host?.emit(if (retry) PintivEvent.TRY_AGAIN_TAPPED else PintivEvent.SEND_TAPPED)
        if (!retry) emitCommentSent(s, d)
    }

    private fun onSendState(s: Session, state: SendState) {
        if (s.closed) return
        val root = root(s)
        when (state) {
            // Sending, "Still sending…" and the failure banner are live regions: TalkBack reads them once, there.
            SendState.SENDING, SendState.STILL_SENDING -> Unit
            SendState.SENT -> {
                // The real network counts "submitted" itself (even for a send that ends after the flow closed).
                if (!s.sendCountsItself) host?.emit(PintivEvent.SUBMITTED)
                // Only this comment's own kept copy goes (one kept after a failed pin-mode upload stays).
                s.draft?.let { drafts.dropIfKey(it.idempotencyKey) }
                // "Go to the screen": the hint hides after the first send in it.
                EntryFlow.onFeedbackSent()
                Haptics.sent(root)
                s.stage = Stage.SUCCESS
                announce(s, root?.context?.getString(R.string.pintiv_sent_announcement))
                val closeLater = Runnable { safely("success close") { if (!s.closed) close(s) } }
                s.successClose = closeLater
                main.postDelayed(closeLater, SendController.SUCCESS_CLOSE_MILLIS)
            }
            SendState.SAVED -> {
                // Offline: no connection, so the report was saved on the device: the sheet closes as after a send, and
                // "Saved on your device. We'll send it when you're back online." shows ("Saved. Sends in a little
                // while." when the server was busy: online, 429 or 5xx). It isn't "sent": "Go to the screen" doesn't
                // count it.
                // Only this comment's own kept copy goes (one kept after a failed pin-mode upload stays).
                val later = s.send?.lastOutcome == SendOutcome.SavedLater
                s.draft?.let { drafts.dropIfKey(it.idempotencyKey) }
                Haptics.sent(root)
                close(s)
                OfflineOutbox.reportSaved(later)
                return
            }
            SendState.FAILED -> {
                // The real network counts its own failures; one that never reached it is counted here.
                if (!s.sendCountsItself || s.send?.lastOutcome == SendOutcome.LocalFailure) host?.emit(PintivEvent.SUBMIT_FAILED)
                Haptics.failed(root)
            }
            SendState.IDLE -> Unit
        }
        root?.applyStage()
    }

    // ---- Images ----

    /** The Photo Picker for the images still allowed; what comes back is added to the draft it was opened for. */
    private fun pickImages(s: Session) {
        val d = s.draft ?: return
        val activity = s.activity ?: return
        if (s.closed || s.send?.isBusy == true) return
        val room = ImageRules.remaining(d.images.size)
        if (room <= 0) {
            host?.emit(PintivEvent.IMAGE_LIMIT_REACHED)
            return
        }
        root(s)?.hideKeyboard()
        ImagePicker.launch(activity, room) { picked ->
            safely("images picked") {
                if (s.closed || session !== s || s.draft !== d) {
                    UiLog.d("images dropped: the comment they were picked for is gone")
                    picked.forEach { it.thumbnail?.recycle() }
                    return@safely
                }
                val added = d.addImages(picked)
                picked.drop(added).forEach { it.thumbnail?.recycle() }
                if (picked.size > added) host?.emit(PintivEvent.IMAGE_LIMIT_REACHED)
                if (added > 0) {
                    host?.emit(PintivEvent.IMAGE_ATTACHED, dev.pintiv.feedback.PintivEventProperties(source = "picker", count = added))
                    s.send?.clearFailure()
                    announce(s, root(s)?.context?.getString(R.string.pintiv_images_added_spoken, d.images.size, ImageRules.MAX_IMAGES))
                }
                if (DockRules.dockVisible(s.stage)) {
                    // Images picked from the pinned dock reopen the comment field, as a tap on it does: before Android 9
                    // the field can still hold the focus, so its focus change wouldn't.
                    if (s.stage == Stage.PINNED && !s.lowered) setStage(s, Stage.COMPOSING) else root(s)?.applyStage(animate = false)
                    root(s)?.dock?.focusField()
                }
            }
        }
    }

    /** Remove anyway: the screenshot goes (the comment, images and type stay), and the comment goes on text-only. */
    private fun removeScreenshotNow(s: Session) {
        if (s.closed || s.draft?.hasScreenshot != true) return
        host?.emit(PintivEvent.SCREENSHOT_REMOVED)
        s.screenshotRemovedByPerson = true
        s.review.leave(s.draft, keep = false)
        // Any comment still held behind the toast goes now: it was written on this screenshot.
        s.held?.let { releaseHeld(it) }
        dropScreenshot(s)
        s.drawingFromDock = false
        s.textOnlyReason = TextOnlyReason.USER_CHOSE
        s.stage = Stage.COMPOSING
        root(s)?.render()
        root(s)?.let { r ->
            r.post {
                safely("dock announce") {
                    @Suppress("DEPRECATION")
                    r.announceForAccessibility(r.context.getString(R.string.pintiv_screenshot_removed))
                }
                safely("dock focus") { r.dock.focusField() }
            }
        }
    }

    // ---- Keep commenting: the held upload, Undo, Done ----

    /** The dock's Similar line (one line above the field, from 12 characters, once there's a match). */
    private const val SIMILAR_IN_DOCK = true

    /** Debug builds' device tests only (PintivDebug.setHoldMillis): another hold; null: the real one. */
    @Volatile
    var holdForTests: Long? = null

    /** Held comments released and waiting to upload, oldest first; [inFlight] is the one uploading. One at a time. */
    private val queue = ArrayDeque<SentComment>()
    private var inFlight: SentComment? = null


    /**
     * Send in pin mode: the dock closes, the comment's pin stays (yours), and it's held for [hold] ms behind
     * the Sent toast: Undo puts it back and nothing is sent. Meanwhile the next comment can start on the same frozen
     * screen (a new draft with the person's hidden areas and drawing kept); its pin releases the held one at once.
     */
    private fun holdAndKeepCommenting(s: Session, retry: Boolean) {
        val d = s.draft ?: return
        if (d.comment.isBlank() || s.upvoting || root(s)?.isDiscardAsking == true) return
        val root = root(s)
        host?.emit(if (retry) PintivEvent.TRY_AGAIN_TAPPED else PintivEvent.SEND_TAPPED)
        // Counted once per comment: a Try again isn't another one.
        if (!retry) emitCommentSent(s, d)
        // A comment still held from before goes now (only one waits behind the toast).
        s.held?.let { releaseHeld(it) }
        val sent = SentComment(d.pin, d)
        sent.owner = java.lang.ref.WeakReference(s)
        sent.offlineAtSend = Connectivity.isOffline
        DockRules.remember(s.sent, sent)
        s.held = sent
        // Only this comment's own kept copy goes (one kept after a failed upload stays for the next open).
        drafts.dropIfKey(d.idempotencyKey)
        EntryFlow.onFeedbackSent()
        Haptics.sent(root)
        s.draft = nextDraft(d)
        s.send = newController(s)
        s.screenshotRemovedByPerson = false
        s.stage = Stage.PLACING
        root?.hideKeyboard()
        root?.clearPinForNext()
        root?.refreshSentMarkers()
        root?.applyStage()
        // Sample feedback: a 🔥 and a sample reply land on it (on screen only; the comment goes as always).
        root?.samplesCommentSent(sent.pin, d.comment)
        // Send tapped: the next reset() is a full one.
        safely("reset note") { dev.pintiv.feedback.net.PintivNetwork.noteSomethingToForget() }
        val hold = when {
            retry -> 0L
            else -> holdForTests ?: DockRules.holdMillis(root?.context?.let { accessibilityOn(it) } == true)
        }
        if (hold <= 0L) {
            releaseHeld(sent)
            showNote(s, R.string.pintiv_toast_sent)
        } else {
            val r = Runnable { safely("hold ended") { releaseHeld(sent) } }
            sent.release = r
            main.postDelayed(r, hold)
            // Offline: the toast says it's saved (it will be, once the hold ends), with Undo as ever.
            showSentToast(s, withUndo = true, millis = hold, textRes = if (Connectivity.isOffline) R.string.pintiv_toast_saved_offline else R.string.pintiv_toast_sent)
        }
        announce(s, root?.context?.getString(if (Connectivity.isOffline) R.string.pintiv_toast_saved_offline else R.string.pintiv_toast_sent_spoken))
    }

    private fun newController(s: Session) = SendController(mainScheduler, object : SendController.Listener {
        override fun onSendState(state: SendState) = safely("send state") { onSendState(s, state) }
    })

    /** `commentSent`: counts and fixed words only (the length's bucket, never the text). */
    private fun emitCommentSent(s: Session, d: Draft) {
        host?.emit(
            PintivEvent.COMMENT_SENT,
            dev.pintiv.feedback.PintivEventProperties(
                charsBucket = DockRules.charsBucket(d.comment.codePointCount(0, d.comment.length)),
                screenshot = DockRules.screenshotProp(d.hasScreenshot, s.screenshotRemovedByPerson),
                imagesCount = d.images.size,
                drew = d.drawing.marks.isNotEmpty() || d.drawing.hides.isNotEmpty(),
                updates = UpdatesRules.commentSentUpdates(s.appUpdatesEmail != null, d.updatesChoice, d.wantsUpdates),
            ),
        )
    }

    /** Ends [sent]'s hold: it queues to upload (now, when nothing else is uploading). */
    private fun releaseHeld(sent: SentComment) {
        if (sent.state != HoldState.HOLDING) return
        sent.release?.let { main.removeCallbacks(it) }
        sent.release = null
        sent.state = HoldState.QUEUED
        sent.owner?.get()?.let { s -> if (s.held === sent) s.held = null }
        // Test feedback is on its way: Sample feedback is done for this key in this launch (the server's `sandboxSamples`
        // turns false; a cached config may still say true).
        SandboxSamples.noteReportSent(dev.pintiv.feedback.Pintiv.currentProjectKey)
        queue.addLast(sent)
        pump()
    }

    /** The uploading comment's send state, or null when none uploads (debug API). */
    val uploadingState: SendState? get() = inFlight?.controller?.state

    /** Held, queued or uploading comments (debug API). */
    val pendingUploads: Int get() = queue.size + (if (inFlight != null) 1 else 0) + (if (session?.held != null) 1 else 0)

    /** Every held comment uploads now (the app went to the background). */
    fun releaseHeldNow() {
        session?.held?.let { releaseHeld(it) }
    }

    /** `reset()` or another key or host: nothing held or queued is sent (it belonged to the user or server before). */
    private fun dropHeld() {
        session?.held?.let { h ->
            h.release?.let { main.removeCallbacks(it) }
            h.release = null
            h.state = HoldState.UNDONE
            h.draft = null
            h.images = emptyList()
            InstantPins.landed(h, null)
        }
        session?.held = null
        for (q in queue) {
            q.state = HoldState.UNDONE
            q.draft = null
            q.images = emptyList()
            InstantPins.landed(q, null)
        }
        queue.clear()
        // The one uploading: its answer changes nothing, and it's never kept for whoever comes next.
        inFlight?.let { f ->
            f.controller?.abandon()
            f.state = HoldState.UNDONE
            f.draft = null
            f.images = emptyList()
            InstantPins.landed(f, null)
        }
        inFlight = null
    }

    /** Starts the next queued upload when none is under way. */
    private fun pump() {
        if (inFlight != null) return
        while (true) {
            val next = queue.removeFirstOrNull() ?: return
            val d = next.draft ?: continue
            inFlight = next
            next.state = HoldState.SENDING
            val c = SendController(mainScheduler, object : SendController.Listener {
                override fun onSendState(state: SendState) = safely("held send state") { onHeldState(next, state) }
            })
            next.controller = c
            val current = sender
            next.countsItself = current.countsItsOwnEvents
            next.deletesItself = current.deletesWithdrawnItself
            val started = c.send(d.comment, tracked(current)) { done ->
                SubmissionBuilder.prepare(
                    d, AndroidImageCodec, { r -> decoder().post(safeRunnable("send prepare") { r.run() }) },
                    { r -> main.post(safeRunnable("send prepare") { r.run() }) }, done,
                )
            }
            if (started) return
            inFlight = null
            next.state = HoldState.FAILED
            heldFailed(next)
        }
    }

    /** [current] with the kept draft dropped once a send went out (so a kept draft is never sent twice). */
    private fun tracked(current: FeedbackSender) = object : FeedbackSender {
        override fun send(submission: Submission, done: (SendOutcome) -> Unit) {
            current.send(submission) { outcome ->
                if (outcome.isSuccess || outcome.isSaved) {
                    main.post { safely("sent draft") { drafts.dropIfKey(submission.idempotencyKey) } }
                }
                done(outcome)
            }
        }
    }

    private fun onHeldState(sent: SentComment, state: SendState) {
        // Dropped (a reset, another key or host): nothing more of it.
        if (sent.state == HoldState.UNDONE) return
        if (state == SendState.IDLE || state == SendState.SENDING || state == SendState.STILL_SENDING) return
        // Its upload has ended: its images were only for its thread until then.
        sent.images = emptyList()
        if (sent.deleted) {
            deletedUploadEnded(sent, state)
        } else {
            when (state) {
                SendState.SENT -> {
                    sent.state = HoldState.SENT
                    if (!sent.countsItself) host?.emit(PintivEvent.SUBMITTED)
                    sent.draft = null
                    // Landed: its server ID opens its real thread from now on, and what waited for it goes now.
                    landedNow(sent, submissionIdOf(sent))
                }
                SendState.SAVED -> {
                    // No connection: saved on the device (images too), it sends itself when the connection is back.
                    sent.state = HoldState.SAVED
                    sent.draft = null
                    InstantPins.landed(sent, null)
                    // Online at Send: retried quietly, nothing shown. Offline at Send: today's words
                    // ("Sends in a little while" when the server answered busy after all).
                    if (InstantPins.savedShows(sent.offlineAtSend)) {
                        val later = sent.controller?.lastOutcome == SendOutcome.SavedLater
                        val s = sent.owner?.get()
                        if (s != null && !s.closed && session === s) {
                            showNote(s, if (later) R.string.pintiv_toast_saved_later else R.string.pintiv_toast_saved_offline)
                        } else {
                            OfflineOutbox.reportSaved(later)
                        }
                    } else {
                        OfflineOutbox.reportSavedQuietly()
                    }
                }
                SendState.FAILED -> {
                    sent.state = HoldState.FAILED
                    if (!sent.countsItself || sent.controller?.lastOutcome == SendOutcome.LocalFailure) host?.emit(PintivEvent.SUBMIT_FAILED)
                    InstantPins.landed(sent, null)
                    heldFailed(sent)
                }
                else -> Unit
            }
        }
        if (inFlight === sent) inFlight = null
        pump()
    }

    /** The server's ID for [sent]'s feedback, from its send's answer, or null. */
    private fun submissionIdOf(sent: SentComment): String? = (sent.controller?.lastOutcome as? SendOutcome.Response)?.submissionId

    /** [sent] landed as [id]: what waited for it (an archive, a reply, a reaction, its open thread) goes now. */
    private fun landedNow(sent: SentComment, id: String?) {
        InstantPins.landed(sent, id)
        val s = sent.owner?.get() ?: return
        if (s.closed || session !== s) return
        // Sample feedback's "Your feedback" box was its pin's only until now: from here its real thread opens.
        if (id != null) root(s)?.samplesOwnLanded(sent)
    }

    /**
     * The person deleted [sent] while it was on its way, and its upload has now ended: landed, it's deleted on the
     * server (counted once the server took it); otherwise nothing of it is left (out of the outbox, never put back in
     * the field nor kept), counted as deleted now.
     */
    private fun deletedUploadEnded(sent: SentComment, state: SendState) {
        sent.draft = null
        when (state) {
            SendState.SENT -> {
                sent.state = HoldState.SENT
                if (!sent.countsItself) host?.emit(PintivEvent.SUBMITTED)
                val id = submissionIdOf(sent)
                InstantPins.landed(sent, null)
                // The network deletes it itself (on the server it was sent to, and counts it then); else it's done here.
                if (sent.deletesItself) return
                if (id != null) deleteLanded(id, 1) else UiLog.d("deleted pin landed without an ID")
            }
            SendState.SAVED -> {
                // Saved after all (the outbox didn't know yet): taken out again; it never sends (counted then).
                sent.state = HoldState.SAVED
                InstantPins.landed(sent, null)
                sent.key?.let { k -> safely("withdraw") { sender.outbox?.withdraw(k) } }
            }
            else -> {
                sent.state = HoldState.FAILED
                // Refused by the server: counted as ever. Stopped here because it was deleted (never handed over): not.
                if (!sent.countsItself && sent.controller?.lastOutcome != SendOutcome.LocalFailure) host?.emit(PintivEvent.SUBMIT_FAILED)
                InstantPins.landed(sent, null)
                // Nothing of it reached the server: as Undo.
                host?.emit(PintivEvent.COMMENT_UNDONE)
            }
        }
    }

    /** A pin deleted during its upload landed as [id]: deleted on the server now, tried a few times at most. */
    private fun deleteLanded(id: String, attempt: Int) {
        val client = PinsEnvironment.client() ?: return UiLog.d("deleted pin: no pins client")
        try {
            client.deleteFeedback(id) { answer ->
                safely("delete landed") {
                    when {
                        answer is PinsAnswer.Ok -> host?.emit(PintivEvent.COMMENT_DELETED)
                        // Off for pins: nothing more. Not found may only mean the server doesn't list it yet: tried again.
                        (answer as? PinsAnswer.Failed)?.failure == PinsFailure.FEATURE_OFF -> UiLog.d("deleted pin: feature off")
                        attempt < InstantPins.DELETE_TRIES ->
                            main.postDelayed({ safely("delete landed") { deleteLanded(id, attempt + 1) } }, InstantPins.deleteRetryMillis(attempt))
                        else -> UiLog.d("deleted pin: delete failed $attempt times")
                    }
                }
            }
        } catch (t: Throwable) {
            failed("delete landed pin", t)
        }
    }

    /**
     * Delete on a comment sent in this pin mode that hasn't landed ([InstantPins.Delete]): its pin goes at once, and it's
     * never sent (held: as Undo; queued: out of the queue; on its way or saved: out of the outbox, and deleted on the
     * server if it lands anyway). False when there's nothing to delete this way (the caller shows today's failure).
     */
    fun deleteSent(sent: SentComment): Boolean {
        val s = sent.owner?.get()
        when (InstantPins.delete(sent.state, sent.serverId, sent.deleted)) {
            InstantPins.Delete.AS_UNDO -> {
                sent.release?.let { main.removeCallbacks(it) }
                sent.release = null
                sent.state = HoldState.UNDONE
                sent.draft = null
                if (s != null) {
                    if (s.held === sent) s.held = null
                    s.toastHide?.let { main.removeCallbacks(it) }
                    if (!s.closed) root(s)?.hideToast()
                }
                // As Undo: nothing was sent, and it's counted as Undo is.
                host?.emit(PintivEvent.COMMENT_UNDONE)
            }
            InstantPins.Delete.DROP_UNSENT -> {
                queue.remove(sent)
                sent.state = HoldState.UNDONE
                sent.draft = null
                // Never handed over: nothing was sent, as Undo.
                host?.emit(PintivEvent.COMMENT_UNDONE)
            }
            InstantPins.Delete.WITHDRAW -> {
                sent.deleted = true
                // Out of the outbox (on the device, after a relaunch too): never sent again. Saved on the device, the
                // outbox counts it (taken out unsent, or deleted on the server if a flush sent it meanwhile); on its way,
                // it's decided when its upload ends.
                sent.key?.let { k -> safely("withdraw") { sender.outbox?.withdraw(k) } }
                if (sent.state == HoldState.SAVED && !sent.offlineAtSend) OfflineOutbox.forgetQuiet()
            }
            InstantPins.Delete.ON_SERVER, InstantPins.Delete.NONE -> return false
        }
        sent.images = emptyList()
        InstantPins.landed(sent, null)
        if (s != null) {
            s.sent.remove(sent)
            if (!s.closed && session === s) {
                root(s)?.refreshSentMarkers()
                root(s)?.samplesSentGone(sent)
            }
        }
        return true
    }

    /** A sent comment's pin changed (archived, put back, deleted on the server): the frozen screen draws it again. */
    fun sentChanged(sent: SentComment) {
        val s = sent.owner?.get() ?: return
        if (s.closed || session !== s) return
        root(s)?.refreshSentMarkers()
    }

    /**
     * A comment sent in this pin mode was tapped: Sample feedback's "Your feedback" box while it's that box's pin and
     * hasn't landed; otherwise its thread, from its own words (pins on).
     */
    fun sentPinTapped(s: Session, sent: SentComment) {
        if (s.closed || session !== s || !InstantPins.opens(sent)) return
        val r = root(s) ?: return
        if (InstantPins.sampleBoxOpens(sent) && r.samplesOpenOwn(sent)) return
        r.pinsLayer?.openSent(sent)
    }

    /**
     * A held comment that couldn't go: back into its dock, its pin where it was, with the failure and Try again, when
     * the person hasn't started another; else kept (in memory, 24 hours) for the next time feedback opens.
     */
    private fun heldFailed(sent: SentComment) {
        val d = sent.draft ?: return
        val s = sent.owner?.get()
        Haptics.failed(s?.let { root(it) })
        if (s != null && !s.closed && session === s && s.stage == Stage.PLACING && s.pins?.hasPin != true && s.draft?.comment.isNullOrBlank()) {
            putBack(s, sent, d)
            // Its own controller from now on (the session's listener), showing the failure: a Try again, in pin mode
            // or text-only, reports its result in the dock.
            s.send = newController(s).also { it.showFailedQuietly() }
            root(s)?.applyStage()
            announce(s, root(s)?.context?.getString(R.string.pintiv_error_send))
        } else {
            drafts.keep(d)
            s?.let {
                if (!it.closed && session === it) {
                    showNote(it, R.string.pintiv_toast_kept)
                    // Kept for the next open, not sent: its pin and its thread go from this screen.
                    it.sent.remove(sent)
                    root(it)?.pinsLayer?.closeSentThread(sent)
                    root(it)?.refreshSentMarkers()
                }
            }
        }
        sent.draft = null
    }

    /** [sent] back in [s]'s dock: its text, type, pin, images and drawing; its "you" pin goes. */
    private fun putBack(s: Session, sent: SentComment, d: Draft) {
        s.draft = d
        if (s.held === sent) s.held = null
        // Its "you" pin goes: it's being written again, not sent (its thread, if open, closes).
        s.sent.remove(sent)
        root(s)?.pinsLayer?.closeSentThread(sent)
        root(s)?.hideToast()
        s.toastHide?.let { main.removeCallbacks(it) }
        sent.pin?.let { p -> root(s)?.restorePin(p) }
        root(s)?.refreshSentMarkers()
        // Sample feedback: the comment came back, so its card and the timed 🔥 and reply go.
        root(s)?.samplesCommentUndone()
        setStage(s, Stage.COMPOSING)
        root(s)?.dock?.focusField()
    }

    /** The next comment's draft: the same screenshot, masks, drawing and updates choice; no text, no pin. */
    private fun nextDraft(d: Draft): Draft = Draft(
        d.screenshotJpeg, d.imageWidth, d.imageHeight, d.appMasks, d.screenId, scope = d.scope, capture = d.capture,
        screenshotHiding = d.screenshotHiding,
    ).also { n ->
        n.replaceMasks(d.customerMasks)
        n.drawing = d.drawing
        n.wantsUpdates = d.wantsUpdates
        n.updatesChoice = d.updatesChoice
        n.updatesChoiceFor = d.updatesChoiceFor
    }

    private fun showSentToast(s: Session, withUndo: Boolean, millis: Long, textRes: Int = R.string.pintiv_toast_sent) {
        val root = root(s) ?: return
        root.showToast(textRes, withUndo)
        s.toastHide?.let { main.removeCallbacks(it) }
        val hide = Runnable { safely("toast hide") { if (!s.closed) root(s)?.hideToast() } }
        s.toastHide = hide
        main.postDelayed(hide, millis)
    }

    /** A toast without Undo ("Saved…", "Kept…"). */
    private fun showNote(s: Session, textRes: Int) {
        showSentToast(s, withUndo = false, millis = DockRules.NOTE_MILLIS, textRes = textRes)
        announce(s, root(s)?.context?.getString(textRes))
    }

    /** A screen reader (TalkBack: touch exploration) is on; any accessibility service alone isn't. */
    private fun accessibilityOn(ctx: android.content.Context): Boolean = try {
        (ctx.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager)?.isTouchExplorationEnabled == true
    } catch (_: Throwable) {
        false
    }

    /**
     * Undo (during the hold): nothing was uploaded, so nothing is sent; the comment comes back into the dock with its
     * pin, images and drawing.
     */
    private fun undo(s: Session) {
        val sent = s.held
        if (!DockRules.canUndo(sent) || sent == null) return
        val d = sent.draft ?: return
        sent.release?.let { main.removeCallbacks(it) }
        sent.release = null
        sent.state = HoldState.UNDONE
        sent.draft = null
        sent.images = emptyList()
        InstantPins.landed(sent, null)
        s.sent.remove(sent)
        host?.emit(PintivEvent.COMMENT_UNDONE)
        // The next comment hadn't started (its pin would have released this one): its empty draft goes.
        putBack(s, sent, d)
        s.send = newController(s)
        announce(s, root(s)?.context?.getString(R.string.pintiv_toast_undone_spoken))
    }

    private fun announce(s: Session, text: String?) {
        if (text == null) return
        val root = root(s) ?: return
        root.post {
            safely("sheet announce") {
                @Suppress("DEPRECATION")
                root.announceForAccessibility(text)
            }
        }
    }

    /** Close after a failure: the draft is kept for 24 hours, in memory, and restored the next time feedback opens. */
    private fun keepAndClose(s: Session) {
        val d = s.draft
        if (d != null && d.comment.isNotBlank()) drafts.keep(d)
        close(s)
    }

    // ---- Updates ----

    /** Where update emails go when the app's identity covers the person (the config's `updates`); null otherwise. */
    private fun appUpdatesEmail(): String? = try {
        signInClient.appUpdatesEmail()
    } catch (_: Throwable) {
        null
    }

    /**
     * Follows the app's identity while feedback is open: when it no longer covers the person (signed out of the app, or
     * someone else identified), the popover goes and a choice made under it is dropped (the server decides again;
     * pintiv's own sign-in is offered). When the person is now covered, Updates is on. True when it changed.
     */
    private fun syncAppUpdates(s: Session): Boolean {
        val now = appUpdatesEmail()
        val before = s.appUpdatesEmail
        if (!UpdatesRules.dropsChoice(before, now)) return false
        s.appUpdatesEmail = now
        s.updatesPopover = false
        s.draft?.updatesChoice = null
        s.draft?.updatesChoiceFor = null
        return true
    }

    /**
     * The dock's Updates chip. When the app's identity covers the person: while updates are on, the popover shows (or
     * goes, on a second tap); while they're off, the tap turns them back on and shows the popover. Never pintiv's
     * sign-in for them. Otherwise, as before: sign-in when not signed in, nothing when signed in.
     */
    private fun updatesTapped(s: Session) {
        if (s.closed || s.send?.isBusy == true) return
        syncAppUpdates(s)
        val d = s.draft
        when (UpdatesRules.chipTapped(s.appUpdatesEmail != null, d?.updatesChoice, s.updatesPopover, s.signedIn)) {
            UpdatesTap.OPEN_SIGN_IN -> return openSignIn(s)
            UpdatesTap.NOTHING -> Unit
            UpdatesTap.HIDE_POPOVER -> s.updatesPopover = false
            UpdatesTap.SHOW_POPOVER -> showUpdatesPopover(s)
            UpdatesTap.TURN_ON -> {
                d?.updatesChoice = true
                d?.updatesChoiceFor = UpdatesRules.ownerKey(s.appUpdatesEmail)
                host?.emit(PintivEvent.UPDATES_TOGGLED, dev.pintiv.feedback.PintivEventProperties(via = UpdatesRules.VIA_APP, on = true))
                // One announcement, so the popover's words don't cut "Updates on." off.
                showUpdatesPopover(s, prefix = root(s)?.context?.getString(R.string.pintiv_updates_on_spoken)?.let { "$it " }.orEmpty())
            }
        }
        root(s)?.applyStage(animate = false)
    }

    private fun showUpdatesPopover(s: Session, prefix: String = "") {
        s.updatesPopover = true
        host?.emit(PintivEvent.UPDATES_POPOVER_SHOWN)
        root(s)?.let { r ->
            r.applyStage(animate = false)
            r.post { safely("updates popover announce") { r.updatesPopover?.announce(prefix) } }
        }
    }

    /** A tap on the popover ("Tap to turn off"): update emails off for this feedback; the chip shows plain "Updates". */
    private fun updatesPopoverTapped(s: Session) {
        if (s.closed || !s.updatesPopover) return
        // Another person since it showed: the popover goes, and nothing is toggled for them.
        if (syncAppUpdates(s)) return root(s)?.applyStage(animate = false) ?: Unit
        val d = s.draft
        s.updatesPopover = false
        if (d != null && UpdatesRules.popoverTurnsOff(s.appUpdatesEmail != null, d.updatesChoice, popoverShown = true)) {
            d.updatesChoice = false
            d.updatesChoiceFor = UpdatesRules.ownerKey(s.appUpdatesEmail)
            host?.emit(PintivEvent.UPDATES_TOGGLED, dev.pintiv.feedback.PintivEventProperties(via = UpdatesRules.VIA_APP, on = false))
            announce(s, root(s)?.context?.getString(R.string.pintiv_updates_off_spoken))
        }
        root(s)?.applyStage(animate = false)
    }

    /** The popover closes without a change: a touch outside it, another chip, typing, Send. */
    private fun hideUpdatesPopover(s: Session) {
        if (!s.updatesPopover) return
        s.updatesPopover = false
        root(s)?.applyStage(animate = false)
    }

    /** The popover's two lines: "Updates go to <email>", "From your <app> account. Tap to turn off." */
    private fun updatesPopoverText(s: Session): Pair<String, String>? {
        val email = s.appUpdatesEmail ?: return null
        val ctx = root(s)?.context ?: return null
        val app = s.appName
        return ctx.getString(R.string.pintiv_updates_popover_title, email) to
            if (app != null) ctx.getString(R.string.pintiv_updates_popover_detail, app) else ctx.getString(R.string.pintiv_updates_popover_detail_no_app)
    }

    // ---- Sign-in ----

    private fun methods(): List<SignInMethod> = try {
        SignInMethod.forAndroid(signInClient.methods())
    } catch (_: Throwable) {
        emptyList()
    }

    private fun openSignIn(s: Session) {
        // Never for a person the app's identity covers: their updates go to the app's email.
        if (s.signedIn || s.appUpdatesEmail != null || appUpdatesEmail() != null || methods().isEmpty() || s.send?.isBusy == true) return
        s.signInStep = SignInView.Step.CHOOSE
        s.signInEmail = ""
        host?.emit(PintivEvent.SIGN_IN_SHOWN)
        setStage(s, Stage.SIGN_IN)
    }

    private fun signInSkipped(s: Session) {
        host?.emit(PintivEvent.SIGN_IN_SKIPPED)
        setStage(s, Stage.COMPOSING)
    }

    private fun signInDone(s: Session) {
        s.signedIn = true
        s.draft?.wantsUpdates = true
        if (!signInClient.countsItsOwnEvents) host?.emit(PintivEvent.SIGN_IN_COMPLETED)
        host?.emit(PintivEvent.UPDATES_TOGGLED, dev.pintiv.feedback.PintivEventProperties(via = UpdatesRules.VIA_PINTIV, on = true))
        announce(s, root(s)?.context?.getString(R.string.pintiv_signin_done))
        setStage(s, Stage.COMPOSING)
    }

    /** Brings a sign-in answer back to the main thread, for the same session and step. */
    private fun onSignIn(s: Session, step: SignInView.Step, then: (SignInOutcome) -> Unit): (SignInOutcome) -> Unit = { outcome ->
        main.post {
            safely("sign-in result") {
                if (!s.closed && session === s && s.stage == Stage.SIGN_IN && s.signInStep == step) then(outcome)
            }
        }
    }

    private fun signInError(s: Session, o: SignInOutcome) {
        val res = when ((o as? SignInOutcome.Failed)?.kind) {
            SignInOutcome.Kind.INVALID_EMAIL -> R.string.pintiv_signin_error_email
            SignInOutcome.Kind.WRONG_CODE -> R.string.pintiv_signin_error_code
            null -> null
            else -> R.string.pintiv_signin_error_network
        }
        val v = root(s)?.signInView ?: return
        if (res == null) v.setBusy(false) else v.showError(res)
    }

    // ---- The overlay's callbacks ----

    private class RootCallbacks(private val s: Session) : OverlayRootView.Callbacks {
        override fun onCancel() = perform(s, FlowRules.onScrimTap(s.stage, s.send?.state ?: SendState.IDLE))
        override fun onCancelButton() = onCancelButton(s)
        override fun onLower() = lower(s)
        override fun onRestore() = restore(s)
        override fun onPinMovedWhileLowered() {
            if (s.lowered && !s.movedWhileLowered) {
                s.movedWhileLowered = true
                host?.emit(PintivEvent.PIN_MOVED_BEFORE_SEND)
            }
        }

        override fun onPinPlaced() {
            host?.emit(PintivEvent.PIN_PLACED)
            // A tap drops the pin and the field rides up on the keyboard at once. A comment still held
            // behind the toast goes now.
            if (s.stage == Stage.PLACING) {
                s.held?.let { releaseHeld(it) }
                setStage(s, Stage.COMPOSING)
                host?.emit(PintivEvent.COMMENT_FIELD_OPENED)
                root(s)?.dock?.focusField()
            }
        }

        override fun onPinRemoved() {
            s.lowered = false
            // With nothing typed, the dock goes with its pin (the next tap drops a new one and opens it again).
            if (s.stage == Stage.PINNED || (s.stage == Stage.COMPOSING && s.draft?.comment.isNullOrBlank() && s.draft?.images.isNullOrEmpty())) {
                root(s)?.hideKeyboard()
                setStage(s, Stage.PLACING)
            }
        }

        override fun onCollapse() {
            when {
                s.send?.isBusy == true -> Unit
                s.stage == Stage.COMPOSING && s.mode == OverlayMode.SCREENSHOT && s.send?.state != SendState.FAILED -> setStage(s, Stage.PINNED)
                s.stage == Stage.SIGN_IN -> signInSkipped(s)
            }
        }

        override fun onFirstDraw() {
            if (s.measured) return
            s.measured = true
            val ms = (SystemClock.elapsedRealtimeNanos() - s.openedAtNanos) / 1_000_000
            FlowStats.lastOpenToVisibleMillis = ms
            UiLog.d("overlay visible $ms ms after open")
        }

        override fun signInMethods(): List<SignInMethod> = methods()
        override fun pinsSetup(): PinsSetup? = s.pinsSetup
        override fun reviewSetup(): ReviewSetup? = s.reviewSetup
        override fun pinsScreen(): String? = s.draft?.screenId
        override fun runningVersion(): String? = s.appVersion
        override fun emit(event: PintivEvent, properties: dev.pintiv.feedback.PintivEventProperties) {
            host?.emit(event, properties)
        }
        override fun updatesChip(): UpdatesChip {
            // Follows the app's identity on every render (it may have identified someone else, or the config's answer
            // for this person came in after feedback opened).
            syncAppUpdates(s)
            return UpdatesRules.chip(methods().isNotEmpty(), s.signedIn, s.appUpdatesEmail != null, s.draft?.updatesChoice)
        }

        override fun updatesPopoverText(): Pair<String, String>? {
            syncAppUpdates(s)
            return updatesPopoverText(s)
        }

        override fun onUpdatesPopoverTapped() = updatesPopoverTapped(s)

        override fun onUpdatesPopoverDismissed() = hideUpdatesPopover(s)

        // Composer
        override fun onCommentFocused() {
            if (s.lowered) return restore(s)
            if (s.stage == Stage.PINNED) setStage(s, Stage.COMPOSING)
        }

        override fun onCommentChanged(text: String) {
            val d = s.draft ?: return
            val typed = text != d.comment
            d.comment = text.take(Draft.MAX_COMMENT_CHARS)
            // Typing closes the Updates popover (nothing changes). After the draft took the text: the dock binds it.
            if (typed) hideUpdatesPopover(s)
            // The tour's comment-box tip: typing is its step.
            root(s)?.onCommentTyped(text)
            s.similar?.onTextChanged(d.comment)
            root(s)?.dock?.send?.isEnabled = DockRules.sendEnabled(d.comment, s.send?.isBusy == true, s.upvoting)
            root(s)?.dock?.setSimilar(s.similar?.items.orEmpty(), d.comment)
            // The chips come in with the first character (and go with the last).
            // ... and taps on the screen stop moving the pin.
            val blank = d.comment.isBlank()
            root(s)?.let { r ->
                if (DockRules.chipsVisible(d.comment, d.images.size) != r.dock.chipsShown || blank != s.commentWasBlank) r.applyStage(animate = false)
            }
            s.commentWasBlank = blank
            val composer = root(s)?.composerView ?: return
            composer.send.isEnabled = d.comment.isNotBlank() && !s.upvoting
            composer.tryAgain.isEnabled = d.comment.isNotBlank() && !s.upvoting
        }

        override fun onTypeChosen(type: FeedbackType?) {
            val d = s.draft ?: return
            hideUpdatesPopover(s)
            if (s.send?.isBusy == true) return
            d.type = type
            if (type != null) host?.emit(PintivEvent.TYPE_CHOSEN)
        }

        override fun onReview() {
            if (s.send?.isBusy == true || s.bitmap == null || s.draft?.hasScreenshot != true) return
            host?.emit(PintivEvent.REVIEW_OPENED)
            root(s)?.hideKeyboard()
            s.draft?.let { s.review.start(it) }
            setStage(s, Stage.REVIEW)
        }

        override fun onUpdates() = updatesTapped(s)

        /** The Screenshot chip opens the screenshot's review (Hide, Draw, Remove), as on the web and iOS. */
        override fun onMoreChip() = hideUpdatesPopover(s)

        override fun onScreenshotChip() {
            hideUpdatesPopover(s)
            val d = s.draft ?: return
            if (s.send?.isBusy == true || !d.hasScreenshot || s.bitmap == null) return
            host?.emit(PintivEvent.SCREENSHOT_REVIEWED)
            onReview()
        }

        override fun onScreenshotChoice(choice: ScreenshotChoice) {
            DockRules.cancelledVia(choice)?.let { via ->
                host?.emit(PintivEvent.SCREENSHOT_REMOVE_CANCELLED, dev.pintiv.feedback.PintivEventProperties(via = via))
            }
            when (choice) {
                ScreenshotChoice.REMOVE -> removeScreenshotNow(s)
                // In the review already: its Hide tool is right there. From elsewhere, the review opens.
                ScreenshotChoice.HIDE_PART -> if (s.stage != Stage.REVIEW) onReview()
                ScreenshotChoice.KEEP -> if (s.stage == Stage.COMPOSING) root(s)?.dock?.focusField()
            }
        }

        override fun onImagesChip() {
            hideUpdatesPopover(s)
            pickImages(s)
        }

        override fun onRemoveImage(index: Int) {
            val d = s.draft ?: return
            if (s.send?.isBusy == true) return
            val gone = d.removeImage(index) ?: return
            gone.thumbnail?.recycle()
            host?.emit(PintivEvent.IMAGE_REMOVED)
            s.send?.clearFailure()
            root(s)?.applyStage(animate = false)
            announce(s, root(s)?.context?.getString(R.string.pintiv_images_added_spoken, d.images.size, ImageRules.MAX_IMAGES))
        }

        override fun onUndo() = undo(s)
        override fun onToastDismissed() {
            s.toastHide?.let { main.removeCallbacks(it) }
            s.toastHide = null
            root(s)?.hideToast()
            // ✕ on the Sent toast: the held comment goes now.
            s.held?.let { releaseHeld(it) }
        }

        override fun onDoneCommenting() {
            if (s.closed || s.send?.isBusy == true) return
            close(s)
        }
        override fun onSimilarUpvote(item: SimilarEntry) = upvoteSimilar(s, item)
        override fun drawingOn(): Boolean = s.mode == OverlayMode.SCREENSHOT && s.features.isOn(Feature.DRAWING)

        override fun onDrawingNext() {
            // From the dock's Draw chip: the tools fold and the comment comes back on the keyboard.
            if (s.drawingFromDock) {
                s.drawingFromDock = false
                root(s)?.drawingLayer?.setOpen(false)
                setStage(s, Stage.COMPOSING)
                root(s)?.dock?.focusField()
                return
            }
            if (s.stage != Stage.PLACING || s.send?.isBusy == true) return
            // Drawing first (the pencil, before a pin): Next opens the comment field on the keyboard.
            setStage(s, Stage.COMPOSING)
            host?.emit(PintivEvent.COMMENT_FIELD_OPENED)
            root(s)?.dock?.focusField()
        }

        override fun onToolboxClosed() {
            // The tools' own × while drawing from the dock: back to the comment, as Next does.
            if (s.drawingFromDock) onDrawingNext()
        }

        override fun onDrawChip() {
            hideUpdatesPopover(s)
            val r = root(s) ?: return
            if (s.send?.isBusy == true || r.drawingLayer == null || s.draft?.hasScreenshot != true) return
            r.hideKeyboard()
            s.drawingFromDock = true
            r.drawingLayer?.setOpen(true)
            r.applyStage(animate = false)
        }

        override fun yourInitial(): String? = try {
            dev.pintiv.feedback.net.PintivNetwork.identityInitial()
        } catch (_: Throwable) {
            null
        }

        override fun onDragToScroll(at: android.graphics.PointF?): Boolean = leaveToScroll(s, at)
        override fun onPoweredBy() {
            val r = root(s) ?: return
            PoweredBy.open(r) { host?.emit(it) }
        }
        override fun onSend() {
            hideUpdatesPopover(s)
            // The choice sent is the person's now: another person since it was made drops it.
            syncAppUpdates(s)
            send(s, retry = false)
        }
        override fun onTryAgain() = send(s, retry = true)
        override fun onClose() = keepAndClose(s)

        // Review
        override fun onDone(masks: List<NormalizedRect>) {
            s.review.update(masks)
            s.review.leave(s.draft, keep = true)
            setStage(s, Stage.COMPOSING)
        }

        override fun onDiscard() {
            s.review.leave(s.draft, keep = false)
            setStage(s, Stage.COMPOSING)
        }

        override fun onMasksChanged(masks: List<NormalizedRect>) = s.review.update(masks)

        override fun onAreaHidden() {
            host?.emit(PintivEvent.AREA_HIDDEN)
        }

        override fun onRemoveShot() {
            if (s.send?.isBusy == true || s.draft?.hasScreenshot != true) return
            onRemoveScreenshot()
        }

        /** Remove (the review's, or the old thumbnail's) asks first: "Send without the screenshot?", Keep it the default. */
        override fun onRemoveScreenshot() {
            val d = s.draft ?: return
            if (s.send?.isBusy == true || !d.hasScreenshot) return
            host?.emit(PintivEvent.SCREENSHOT_REMOVE_ASKED)
            root(s)?.askScreenshot(DockRules.hidePartOffered(d.hasScreenshot, s.bitmap != null))
        }

        // Sign-in
        override fun onGoogle() {
            val activity = s.activity
            if (activity == null) {
                root(s)?.signInView?.setBusy(false)
                return
            }
            try {
                s.browserSignIn = true
                signInClient.startGoogle(activity, onSignIn(s, SignInView.Step.CHOOSE) { o ->
                    s.browserSignIn = false
                    when (o) {
                        SignInOutcome.Success -> signInDone(s)
                        SignInOutcome.Cancelled -> root(s)?.signInView?.setBusy(false)
                        is SignInOutcome.Failed -> signInError(s, o)
                    }
                })
            } catch (_: Throwable) {
                signInError(s, SignInOutcome.Failed(SignInOutcome.Kind.OTHER))
            }
        }

        override fun onEmail(email: String) {
            try {
                signInClient.requestEmailCode(email, onSignIn(s, SignInView.Step.CHOOSE) { o ->
                    if (o == SignInOutcome.Success) {
                        s.signInStep = SignInView.Step.CODE
                        s.signInEmail = email
                        root(s)?.signInView?.show(SignInView.Step.CODE, email)
                    } else {
                        signInError(s, o)
                    }
                })
            } catch (_: Throwable) {
                signInError(s, SignInOutcome.Failed(SignInOutcome.Kind.OTHER))
            }
        }

        override fun onCode(email: String, code: String) {
            try {
                signInClient.verifyEmailCode(email, code, onSignIn(s, SignInView.Step.CODE) { o ->
                    if (o == SignInOutcome.Success) signInDone(s) else signInError(s, o)
                })
            } catch (_: Throwable) {
                signInError(s, SignInOutcome.Failed(SignInOutcome.Kind.OTHER))
            }
        }

        override fun onNotNow() = signInSkipped(s)

        override fun onOtherEmail() {
            s.signInStep = SignInView.Step.CHOOSE
            s.signInEmail = ""
            root(s)?.signInView?.show(SignInView.Step.CHOOSE, "")
        }
    }

    /** Closes the overlay and returns the app as it was: the window goes, the bitmap is recycled at once. */
    /**
     * Ends the flow. Unless [immediate], an overlay that hid the status bar stays (inert) until the app has laid itself
     * out with the bar again, so nothing jumps (HostSettle).
     */
    fun close(s: Session, immediate: Boolean = false) {
        if (s.closed) return
        // A comment still held behind the Sent toast goes now (Done, ×, back, another screen): it keeps uploading.
        s.held?.let { releaseHeld(it) }
        s.closed = true
        if (session === s) session = null
        if (s.browserSignIn) {
            // A browser sign-in nobody waits for any more: it's cancelled (its tab closes).
            s.browserSignIn = false
            safely("cancel sign-in") { signInClient.cancel() }
        }
        s.send?.abandon()
        s.connectivityListener?.let { Connectivity.listeners.remove(it) }
        s.connectivityListener = null
        Connectivity.stop("composer")
        s.similar?.close()
        s.similar = null
        s.successClose?.let { main.removeCallbacks(it) }
        s.successClose = null
        s.toastHide?.let { main.removeCallbacks(it) }
        s.toastHide = null
        val d = s.dialog
        s.dialog = null
        val removeOverlay = {
            // Each on its own: a release that fails never leaves pintiv's overlay window on the app.
            try {
                dev.pintiv.feedback.core.PintivFailSafe.checkFault("overlay release")
                d?.root?.release()
            } catch (_: Throwable) {
            }
            try {
                d?.dismiss()
            } catch (_: Throwable) {
            }
            s.releaseBitmap()
            // After the overlay is gone: a rotation the lock held back can't recreate the activity under it.
            restoreOrientation(s)
        }
        val activity = s.activityRef.get()
        if (!immediate && d != null && d.isShowing && d.root.statusBarHiddenByUs && activity != null && !activity.isFinishing && !activity.isDestroyed) {
            // The status bar comes back while the frozen screen still covers the app, and the overlay goes once the
            // app has laid itself out with it again: no jump (HostSettle).
            d.root.showStatusBarForExit()
            exiting++
            HostSettle.await(activity) {
                exiting--
                removeOverlay()
            }
        } else {
            removeOverlay()
        }
        s.pins = null
        s.draft = null
        s.anchors = null
        // The flow ends here, after its last event: what follows (the pick-screen pin coming back, a tour tip) isn't
        // part of it. Its usage events are sent now.
        safely("usage") { UsageAnalytics.flowClosed(s) }
        host?.onFlowClosed()
    }

    // ---- Activity lifecycle ----

    fun onActivityResumed(activity: Activity) {
        drafts.sweep()
        if (session == null) applyPendingRestore(activity)
        val s = session ?: return
        if (!s.awaitingRecreation) {
            // Another activity came to the front (a notification, a deep link, navigation during the capture): the
            // flow on the one behind it ends, and the screenshot goes with it. A failed draft is kept.
            // pintiv's own sign-in activities (the browser sign-in) come and go over the flow, which stays.
            if (s.activity !== activity && !FlowRules.isSdkAuthActivity(activity.javaClass.name)) {
                if (s.send?.state == SendState.FAILED) keepAndClose(s) else close(s)
            }
            return
        }
        s.awaitingRecreation = false
        if (activity.javaClass == s.activityClass && (s.taskId == -1 || activity.taskId == s.taskId)) {
            // The same screen, recreated by a configuration change: the overlay comes back without a new capture.
            s.activityRef = java.lang.ref.WeakReference(activity)
            lockOrientation(s, activity)
            show(s)
        } else {
            close(s)
            applyPendingRestore(activity)
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        val s = session ?: return
        if (s.activity !== activity) return
        val d = s.dialog
        s.dialog = null
        try {
            d?.root?.release()
            d?.dismiss()
        } catch (_: Throwable) {
        }
        if (activity.isChangingConfigurations && s.mode != null) {
            s.awaitingRecreation = true
            s.activityRef = java.lang.ref.WeakReference<Activity>(null)
        } else if (s.browserSignIn) {
            // Destroyed behind the browser sign-in (memory pressure): the comment is kept, as Cancel keeps it.
            keepAndClose(s)
        } else {
            close(s)
        }
    }

    private fun lockOrientation(s: Session, activity: Activity) {
        try {
            if (s.savedOrientation == null) s.savedOrientation = activity.requestedOrientation
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } catch (_: Throwable) {
            // Translucent activities on API 26 refuse an orientation request: the overlay then follows the screen.
        }
    }

    /**
     * The orientation to give back to the next instance of an activity that was being recreated when its flow closed
     * (the lock lives in the system's record of the activity and survives the recreation).
     */
    private var pendingRestore: Triple<Class<out Activity>, Int, Int>? = null

    private fun restoreOrientation(s: Session) {
        val saved = s.savedOrientation ?: return
        val a = s.activity
        if (a == null || a.isDestroyed) {
            pendingRestore = Triple(s.activityClass, s.taskId, saved)
            return
        }
        try {
            if (a.requestedOrientation != saved) a.requestedOrientation = saved
        } catch (_: Throwable) {
        }
    }

    private fun applyPendingRestore(activity: Activity) {
        val p = pendingRestore ?: return
        pendingRestore = null
        if (activity.javaClass != p.first || (p.second != -1 && activity.taskId != p.second)) return
        try {
            if (activity.requestedOrientation != p.third) activity.requestedOrientation = p.third
        } catch (_: Throwable) {
        }
    }
}
