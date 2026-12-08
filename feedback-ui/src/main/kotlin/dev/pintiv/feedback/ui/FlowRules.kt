package dev.pintiv.feedback.ui

/** What the back gesture or a tap on the scrim does. */
internal enum class FlowAction { IGNORE, CLOSE, KEEP_AND_CLOSE, LEAVE_REVIEW, SKIP_SIGN_IN, COLLAPSE, CANCEL }

/** The flow's decisions about leaving a screen. Pure, so they run in plain JVM unit tests. */
internal object FlowRules {
    /**
     * The back gesture steps back one screen and cancels from the first. Ignored while sending. Review and sign-in
     * are left first (review keeping what the person hid), even after a failure; then a failure's Close.
     */
    fun onBack(stage: Stage, send: SendState, screenshotMode: Boolean): FlowAction = when {
        send == SendState.SENDING || send == SendState.STILL_SENDING -> FlowAction.IGNORE
        stage == Stage.SUCCESS -> FlowAction.CLOSE
        stage == Stage.REVIEW -> FlowAction.LEAVE_REVIEW
        stage == Stage.SIGN_IN -> FlowAction.SKIP_SIGN_IN
        send == SendState.FAILED -> FlowAction.KEEP_AND_CLOSE
        stage == Stage.COMPOSING && screenshotMode -> FlowAction.COLLAPSE
        else -> FlowAction.CANCEL
    }

    /** A tap on the scrim above the text-only sheet (and the Cancel button): as a modal sheet's scrim. */
    fun onScrimTap(stage: Stage, send: SendState): FlowAction = when {
        stage == Stage.SUCCESS -> FlowAction.CLOSE
        send == SendState.SENDING || send == SendState.STILL_SENDING -> FlowAction.IGNORE
        stage == Stage.REVIEW -> FlowAction.IGNORE
        stage == Stage.SIGN_IN -> FlowAction.SKIP_SIGN_IN
        send == SendState.FAILED -> FlowAction.KEEP_AND_CLOSE
        else -> FlowAction.CANCEL
    }

    /**
     * The round Cancel, top left in states 2 to 8 (the owner's decision, Dec 5): it closes the flow at any point, even
     * mid-send, and a draft with a comment is kept (24 hours). On the success sheet it just closes.
     */
    fun onCancelButton(stage: Stage): FlowAction = if (stage == Stage.SUCCESS) FlowAction.CLOSE else FlowAction.CANCEL

    /** Where the round Cancel shows: every screen but review (which has its own close button). */
    fun cancelVisible(stage: Stage): Boolean = stage != Stage.REVIEW

    /** pintiv's own browser sign-in activities, which come over the flow without ending it. */
    fun isSdkAuthActivity(className: String): Boolean =
        className == "dev.pintiv.feedback.net.PintivAuthActivity" || className == "dev.pintiv.feedback.net.PintivAuthRedirectActivity"

    /** Sending always happens from the full composer: from the compact sheet it opens first. */
    fun stageForSend(stage: Stage): Stage = if (stage == Stage.PINNED) Stage.COMPOSING else stage
}

/**
 * Builds a submission from a draft. The person's masks are painted in [offMain]; the finished JPEG is kept on the
 * draft (through [onMain]) while its key holds, so "Try again" sends the very same bytes under the same key.
 */
internal object SubmissionBuilder {
    fun prepare(
        d: Draft,
        codec: ImageCodec,
        offMain: (Runnable) -> Unit,
        onMain: (Runnable) -> Unit,
        done: (Submission?) -> Unit,
    ) {
        val key = d.idempotencyKey
        val comment = d.comment
        val type = d.type
        val pin = d.pin
        val screenId = d.screenId
        val wantsUpdates = d.wantsUpdates
        val source = d.screenshotJpeg
        val cached = d.finalJpeg
        val masks = ArrayList(d.paintedMasks)
        val annotations = d.drawing.marks
        val scope = d.scope
        val anchor = d.anchorJson
        d.markSent()
        fun build(jpeg: ByteArray?) = Submission(
            key, comment, type, screenId, if (jpeg != null) pin else null, jpeg, wantsUpdates,
            capture = if (jpeg != null) d.capture else null,
            imageWidth = if (jpeg != null) d.imageWidth else 0,
            imageHeight = if (jpeg != null) d.imageHeight else 0,
            scope = scope,
            annotations = if (jpeg != null) annotations else emptyList(),
            anchorJson = if (jpeg != null && pin != null) anchor else null,
        )
        if (source == null || cached != null) {
            done(build(cached))
            return
        }
        offMain(
            Runnable {
                val out = try {
                    ScreenshotFinalizer.finalize(source, masks, codec)
                } catch (_: Throwable) {
                    null
                }
                onMain(Runnable { if (d.idempotencyKey == key) d.finalJpeg = out })
                done(out?.let { build(it) })
            },
        )
    }
}

/**
 * Feedback's first open waits up to [timeoutMillis] for the first config (its remote exclusions and off switch) before
 * capturing, then goes ahead with the app's own settings, as iOS does. Later opens go at once. Main thread.
 */
internal class FirstConfigGate(private val scheduler: Scheduler, private val timeoutMillis: Long = TIMEOUT_MILLIS) {
    private var waiting = false

    /** An open is waiting for the first config (the intro tour shows no tip meanwhile). */
    val isWaiting: Boolean get() = waiting

    /**
     * Runs [proceed] once: at once when [hasConfig], else when [fetch] calls back or the timeout passes, whichever
     * comes first. Returns false (doing nothing) while an earlier open is still waiting.
     */
    fun run(hasConfig: Boolean, fetch: (done: () -> Unit) -> Unit, proceed: () -> Unit): Boolean {
        if (waiting) return false
        if (hasConfig) {
            proceed()
            return true
        }
        waiting = true
        var done = false
        val finish = Runnable {
            if (done) return@Runnable
            done = true
            waiting = false
            proceed()
        }
        scheduler.postDelayed(finish, timeoutMillis)
        try {
            fetch {
                scheduler.cancel(finish)
                scheduler.post(finish)
            }
        } catch (_: Throwable) {
            scheduler.cancel(finish)
            scheduler.post(finish)
        }
        return true
    }

    companion object {
        const val TIMEOUT_MILLIS: Long = 3_000
    }
}
