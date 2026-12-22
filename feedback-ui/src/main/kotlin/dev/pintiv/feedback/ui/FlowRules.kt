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
     * The round Cancel, top left on every screen of the flow but review (which has its own close): it closes
     * the flow at any point, even mid-send, and a draft with a comment is kept (24 hours). On the success sheet it
     * just closes.
     */
    fun onCancelButton(stage: Stage): FlowAction = if (stage == Stage.SUCCESS) FlowAction.CLOSE else FlowAction.CANCEL

    /** Where the round Cancel shows: every screen but review (which has its own close button). */
    fun cancelVisible(stage: Stage): Boolean = stage != Stage.REVIEW

    /** pintiv's own browser sign-in activities, which come over the flow without ending it. */
    fun isSdkAuthActivity(className: String): Boolean =
        className == "dev.pintiv.feedback.net.PintivAuthActivity" || className == "dev.pintiv.feedback.net.PintivAuthRedirectActivity" ||
            // The image picker's holder (the flow stays while the system picker is in front).
            className == "dev.pintiv.feedback.ui.PintivImagePickerActivity"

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
        val wantsUpdates = UpdatesRules.submissionUpdates(d.updatesChoice, d.wantsUpdates)
        val source = d.screenshotJpeg
        val cached = d.finalJpeg
        val masks = ArrayList(d.paintedMasks)
        val annotations = d.drawing.marks
        val scope = d.scope
        val anchor = d.anchorJson
        val images = d.images.map { it.jpeg }
        d.markSent()
        fun build(jpeg: ByteArray?) = Submission(
            key, comment, type, screenId, if (jpeg != null) pin else null, jpeg, wantsUpdates,
            capture = if (jpeg != null) d.capture else null,
            screenshotHiding = if (jpeg != null) d.screenshotHiding else null,
            imageWidth = if (jpeg != null) d.imageWidth else 0,
            imageHeight = if (jpeg != null) d.imageHeight else 0,
            scope = scope,
            annotations = if (jpeg != null) annotations else emptyList(),
            anchorJson = if (jpeg != null && pin != null) anchor else null,
            images = images,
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
 * What an open waits for before it goes on (main thread), as iOS and the web SDK do:
 *
 * - With no config yet (the first open), up to [timeoutMillis] for the first one (its remote exclusions and off
 *   switch), then it goes on with the app's own settings.
 * - With a config in memory, every open asks for it again ([run]'s `fresh`, while the UI gets ready) and waits up to
 *   [freshWaitMillis] for the answer: in time, the open uses it; otherwise the open goes on with the config it has
 *   (read when it goes on, so one that came after the wait but before then is used) and the fresh one is the next
 *   open's. No request due (the bounds): it goes on at once.
 *
 * One open waits at a time: another meanwhile does nothing. [drop] drops the waiting open (a reset, another project).
 */
internal class FirstConfigGate(
    private val scheduler: Scheduler,
    private val timeoutMillis: Long = TIMEOUT_MILLIS,
    private val freshWaitMillis: Long = FRESH_WAIT_MILLIS,
) {
    private var waiting = false

    /** The waiting open's number: [drop] moves it on, so that open's answer or timeout does nothing. */
    private var generation = 0
    private var pending: Runnable? = null

    /** An open is waiting for a config (the intro tour shows no tip meanwhile). */
    val isWaiting: Boolean get() = waiting

    /**
     * Runs [proceed] once. Without a config ([hasConfig] false): when [fetch] calls back or [timeoutMillis] passes,
     * whichever comes first. With one: at once when [fresh] is null or returns false (no request due); else when it
     * calls back or [freshWaitMillis] passes, whichever comes first. Returns false (doing nothing) while an earlier open
     * is still waiting. Nothing [fetch] or [fresh] throws stops the open. [scope] (the project key and server in use):
     * when it's another one by the time the wait ends, the open is dropped, never going on with another project's
     * config or none.
     */
    fun run(
        hasConfig: Boolean,
        fetch: (done: () -> Unit) -> Unit,
        proceed: () -> Unit,
        fresh: ((done: () -> Unit) -> Boolean)? = null,
        scope: (() -> String?)? = null,
    ): Boolean {
        if (waiting) return false
        if (hasConfig && fresh == null) {
            proceed()
            return true
        }
        val gen = ++generation
        waiting = true
        var finished = false
        val scopeAtStart = scope?.invoke()
        val finish = Runnable {
            if (finished || gen != generation) return@Runnable
            finished = true
            waiting = false
            pending = null
            // Another project key or server meanwhile: this open was the old one's.
            if (scope != null && scope() != scopeAtStart) return@Runnable
            proceed()
        }
        pending = finish
        val done = {
            scheduler.cancel(finish)
            scheduler.post(finish)
        }
        scheduler.postDelayed(finish, if (hasConfig) freshWaitMillis else timeoutMillis)
        try {
            if (fresh != null && hasConfig) {
                // No request due (the bounds, or one the open mustn't wait for): it goes on at once.
                if (!fresh(done)) {
                    scheduler.cancel(finish)
                    finish.run()
                }
            } else {
                fetch(done)
            }
        } catch (_: Throwable) {
            done()
        }
        return true
    }

    /** Drops the waiting open, if any (a reset, another project key or server): it never goes on. */
    fun drop() {
        if (!waiting) return
        generation++
        waiting = false
        pending?.let { scheduler.cancel(it) }
        pending = null
    }

    companion object {
        /** The first open's longest wait for the first config. */
        const val TIMEOUT_MILLIS: Long = 3_000

        /** An open's longest wait for the fresh config, with one in memory (as the web SDK's `OPEN_WAIT_MS`). */
        const val FRESH_WAIT_MILLIS: Long = 600
    }
}

/**
 * Whether the app came back to the foreground, from its activities' starts and stops (main thread), by identity: a stop
 * of an activity whose start wasn't seen (it started before `configure`) changes nothing, so at worst the first start
 * after a late `configure` counts as a return once (one bounded request, for a config a minute old). The first start with none
 * started brings the app back, unless the last stop was an activity being recreated (a rotation). Pure, for the JVM
 * tests.
 */
internal class ForegroundTracker {
    private val started = HashSet<Int>()
    private var stoppedForRecreation = false

    /** Activity [id] started: true when that brought the app back to the foreground. */
    fun onStarted(id: Int): Boolean {
        val returned = started.isEmpty() && !stoppedForRecreation
        if (started.size < MAX_TRACKED) started.add(id)
        stoppedForRecreation = false
        return returned
    }

    /** Activity [id] stopped ([changingConfigurations]: it's being recreated). */
    fun onStopped(id: Int, changingConfigurations: Boolean) {
        if (!started.remove(id)) return
        if (started.isEmpty()) stoppedForRecreation = changingConfigurations
    }

    /** Whether an activity of the app is started now (the app is in the foreground). */
    val isInForeground: Boolean get() = started.isNotEmpty()

    /** Activity [id] was destroyed: it's never counted as started again (one finished without a stop). */
    fun onDestroyed(id: Int) {
        started.remove(id)
    }

    private companion object {
        /** Bounded: an app never has this many activities started at once. */
        const val MAX_TRACKED = 64
    }
}

/**
 * The config waits (main thread): an open's (`open()`, `pinHere`, `pointOut`) and a trigger's (shake, screenshot
 * prompt), each with its own gate, so a trigger's wait never turns an open away.
 */
internal class ConfigWaits(scheduler: Scheduler) {
    val open = FirstConfigGate(scheduler)
    val trigger = FirstConfigGate(scheduler)

    /** Some wait is on (the intro tour shows no tip meanwhile). */
    val isWaiting: Boolean get() = open.isWaiting || trigger.isWaiting

    /** A reset or another project: both waits are dropped. */
    fun drop() {
        open.drop()
        trigger.drop()
    }
}
