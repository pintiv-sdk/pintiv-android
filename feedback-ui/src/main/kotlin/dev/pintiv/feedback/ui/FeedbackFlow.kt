@file:OptIn(dev.pintiv.feedback.core.PintivDebugApi::class)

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
            main.postDelayed(r, delayMillis)
        }

        override fun cancel(r: Runnable) {
            main.removeCallbacks(r)
        }
    }

    /** The draft kept by Close after a failure: in memory, for 24 hours. */
    val drafts = DraftStore({ SystemClock.elapsedRealtime() }, mainScheduler)

    /** `Pintiv.reset()`: the kept draft goes, an open flow closes keeping nothing, and the network draft is forgotten. */
    fun onReset() {
        drafts.clear()
        PinsEnvironment.reset()
        // At once: the next user never sees the previous one's screen, not even while the app settles.
        session?.let { close(it, immediate = true) }
        NetworkSender.forget()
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
        // An open flow belongs to the old project or server: it closes at once, and nothing of it is kept.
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
    fun open(activity: Activity, excluded: Boolean, screenId: String?, entry: OpenEntry = OpenEntry.OPEN, from: android.graphics.Rect? = null) {
        if (session != null) {
            UiLog.d("open ignored: feedback is already open")
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        val s = Session(activity)
        s.entry = entry
        s.spreadFrom = if (entry == OpenEntry.PIN_HERE) from else null
        session = s
        s.send = SendController(mainScheduler, object : SendController.Listener {
            override fun onSendState(state: SendState) = safely("send state") { onSendState(s, state) }
        })
        lockOrientation(s, activity)
        s.signedIn = try {
            signInClient.isSignedIn()
        } catch (_: Throwable) {
            false
        }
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
        host?.emit(PintivEvent.OPENED, dev.pintiv.feedback.PintivEventProperties(entry = entry.wire, haptics = Haptics.enabled))
        // Pins: decided once per open, from the config and the install's level. The app's version is
        // read on the background thread, before anything pins does there.
        s.pinsSetup = PinsEnvironment.setup()
        s.features = FeaturesEnvironment.setup()
        if (s.pinsSetup != null) readAppVersion(s, activity.applicationContext)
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
        // The view tree's identities and frames in the same frame as the capture (M2q2): one bounded walk.
        s.anchors = dev.pintiv.feedback.core.AnchorCapture.snapshot(activity)
        PintivCapture.capture(activity) { result -> safely("capture result") { onCaptured(s, result, screenId) } }
    }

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
                s.draft = Draft(jpeg, result.width, result.height, appMasks, screenId, scope = scope, capture = s.captureFacts)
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

    /** Opens with a kept draft: the composer over a scrim, with the draft's screenshot in the thumbnail. */
    private fun restore(s: Session, d: Draft) {
        s.draft = d
        s.signedIn = s.signedIn || d.wantsUpdates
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
        val theme = host?.theme ?: PintivTheme.DEFAULT
        try {
            // A framework theme, not the host activity's: the host's fonts and text styles never reach the overlay.
            // In dark mode the comment sheet is dark too (round 3); the frozen screen keeps the app's theme.
            val night = ChooserPalette.isNight(activity)
            val sheetTheme = SheetTheme.of(theme, night)
            val frameworkTheme = if (sheetTheme === SheetTheme.DARK) {
                android.R.style.Theme_Material_NoActionBar
            } else {
                android.R.style.Theme_Material_Light_NoActionBar
            }
            val themed = android.view.ContextThemeWrapper(activity, frameworkTheme)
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
            // The frames show no reason for a missing screenshot; TalkBack users hear it.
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

    /** Similar feedback (§5), when `features.similar` is on for this install and the screen has a name. */
    private fun startSimilar(s: Session) {
        if (s.similar != null || !s.features.isOn(Feature.SIMILAR)) return
        s.similar = SimilarController(mainScheduler, { FeaturesEnvironment.client }, { s.draft?.screenId }) { items ->
            if (s.closed) return@SimilarController
            root(s)?.composerView?.setSimilar(items, s.features.statuses)
            if (items.isNotEmpty()) host?.emit(PintivEvent.SIMILAR_SHOWN, dev.pintiv.feedback.PintivEventProperties(count = items.size))
        }
    }

    /** An upvote on a similar item: it's added, the sheet says so and the flow closes (nothing is kept or sent). */
    private fun upvoteSimilar(s: Session, item: SimilarEntry) {
        if (s.closed || !M2sRules.canUpvote(s.stage, s.send?.state ?: SendState.IDLE, s.upvoting)) {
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
                    if (!M2sRules.upvoteAnswerCloses(answer is PinsAnswer.Ok, s.stage, s.send?.state ?: SendState.IDLE)) {
                        root(s)?.composerView?.send?.isEnabled = s.draft?.comment?.isNotBlank() == true
                        // Failures stay quiet: the person can still send.
                        root(s)?.composerView?.similar?.unlock()
                        return@safely
                    }
                    host?.emit(PintivEvent.SIMILAR_UPVOTED)
                    s.similar?.close()
                    s.upvotedInstead = true
                    s.draft?.comment = ""
                    drafts.clear()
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
        // "Discard this feedback?" open: back keeps editing.
        if (root(s)?.closeDiscard() == true) return
        // Lowered (part C): back brings the full sheet back first.
        if (s.lowered && s.stage == Stage.PINNED) return restore(s)
        perform(s, FlowRules.onBack(s.stage, s.send?.state ?: SendState.IDLE, s.mode == OverlayMode.SCREENSHOT))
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

    /** Part C: the comment sheet lowers to its bar; the keyboard closes; the pin can move. */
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

    /** Part C: the full sheet comes back with everything kept (text, type, screenshot and updates choices). */
    private fun restore(s: Session) {
        if (s.closed || !s.lowered) return
        s.lowered = false
        host?.emit(PintivEvent.COMPOSER_RESTORED)
        setStage(s, Stage.COMPOSING)
    }

    /**
     * The strip's × (part C): with something typed it asks "Discard this feedback?" first (Discard drops it: nothing is
     * kept); with nothing typed it cancels as before.
     */
    private fun onCancelButton(s: Session) {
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

    /** Cancels: the flow closes, and a draft with a comment is kept for 24 hours (the owner's decision, Dec 5). */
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
                    if (outcome.isSuccess) main.post { safely("sent draft") { drafts.dropIfKey(submission.idempotencyKey) } }
                    done(outcome)
                }
            }
        }
        val started = controller.send(d.comment, tracked) { done ->
            SubmissionBuilder.prepare(d, AndroidImageCodec, { decoder().post(it) }, { main.post(it) }, done)
        }
        if (!started) return
        s.sendCountsItself = current.countsItsOwnEvents
        host?.emit(if (retry) PintivEvent.TRY_AGAIN_TAPPED else PintivEvent.SEND_TAPPED)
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
                drafts.clear()
                // "Go to the screen": the hint hides after the first send in it.
                EntryFlow.onFeedbackSent()
                Haptics.sent(root)
                s.stage = Stage.SUCCESS
                announce(s, root?.context?.getString(R.string.pintiv_sent_announcement))
                val closeLater = Runnable { safely("success close") { if (!s.closed) close(s) } }
                s.successClose = closeLater
                main.postDelayed(closeLater, SendController.SUCCESS_CLOSE_MILLIS)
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

    private fun announce(s: Session, text: String?) {
        if (text == null) return
        val root = root(s) ?: return
        root.post {
            @Suppress("DEPRECATION")
            root.announceForAccessibility(text)
        }
    }

    /** Close after a failure: the draft is kept for 24 hours, in memory, and restored the next time feedback opens. */
    private fun keepAndClose(s: Session) {
        val d = s.draft
        if (d != null && d.comment.isNotBlank()) drafts.keep(d)
        close(s)
    }

    // ---- Sign-in ----

    private fun methods(): List<SignInMethod> = try {
        SignInMethod.forAndroid(signInClient.methods())
    } catch (_: Throwable) {
        emptyList()
    }

    private fun openSignIn(s: Session) {
        if (s.signedIn || methods().isEmpty() || s.send?.isBusy == true) return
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
            if (s.stage == Stage.PLACING) setStage(s, Stage.PINNED)
        }

        override fun onPinRemoved() {
            s.lowered = false
            if (s.stage == Stage.PINNED) setStage(s, Stage.PLACING)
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
        override fun pinsScreen(): String? = s.draft?.screenId
        override fun runningVersion(): String? = s.appVersion
        override fun emit(event: PintivEvent, properties: dev.pintiv.feedback.PintivEventProperties) {
            host?.emit(event, properties)
        }
        override fun showUpdatesRow(): Boolean = methods().isNotEmpty()

        // Composer
        override fun onCommentFocused() {
            if (s.lowered) return restore(s)
            if (s.stage == Stage.PINNED) setStage(s, Stage.COMPOSING)
        }

        override fun onCommentChanged(text: String) {
            val d = s.draft ?: return
            d.comment = text.take(Draft.MAX_COMMENT_CHARS)
            // The tour's T3: typing is its step.
            root(s)?.onCommentTyped(text)
            s.similar?.onTextChanged(d.comment)
            val composer = root(s)?.composerView ?: return
            composer.send.isEnabled = d.comment.isNotBlank() && !s.upvoting
            composer.tryAgain.isEnabled = d.comment.isNotBlank() && !s.upvoting
        }

        override fun onTypeChosen(type: FeedbackType?) {
            val d = s.draft ?: return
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

        override fun onUpdates() = openSignIn(s)
        override fun onSimilarUpvote(item: SimilarEntry) = upvoteSimilar(s, item)
        override fun drawingOn(): Boolean = s.mode == OverlayMode.SCREENSHOT && s.features.isOn(Feature.DRAWING)

        override fun onDrawingNext() {
            if (s.stage != Stage.PLACING || s.send?.isBusy == true) return
            setStage(s, Stage.PINNED)
        }

        override fun onDragToScroll(at: android.graphics.PointF?): Boolean = leaveToScroll(s, at)
        override fun onPoweredBy() {
            val r = root(s) ?: return
            PoweredBy.open(r) { host?.emit(it) }
        }
        override fun onSend() = send(s, retry = false)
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

        override fun onRemoveScreenshot() {
            host?.emit(PintivEvent.SCREENSHOT_REMOVED)
            s.review.leave(s.draft, keep = false)
            dropScreenshot(s)
            s.textOnlyReason = TextOnlyReason.USER_CHOSE
            s.stage = Stage.COMPOSING
            root(s)?.render()
            root(s)?.let { r ->
                r.post {
                    @Suppress("DEPRECATION")
                    r.announceForAccessibility(r.context.getString(R.string.pintiv_screenshot_removed))
                }
            }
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
        s.closed = true
        if (session === s) session = null
        if (s.browserSignIn) {
            // A browser sign-in nobody waits for any more: it's cancelled (its tab closes).
            s.browserSignIn = false
            safely("cancel sign-in") { signInClient.cancel() }
        }
        s.send?.abandon()
        s.similar?.close()
        s.similar = null
        s.successClose?.let { main.removeCallbacks(it) }
        s.successClose = null
        val d = s.dialog
        s.dialog = null
        val removeOverlay = {
            try {
                d?.root?.release()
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
