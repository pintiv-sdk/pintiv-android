package dev.pintiv.feedback.ui

/**
 * The networking the flow needs, as a small internal interface: [NetworkSender] puts it on `feedback-net`; the
 * samples and tests install a fake through the debug API (`PintivFakeNetwork`).
 */
internal interface FeedbackSender {
    /**
     * Sends [submission] (`POST /v1/submissions`, with its `Idempotency-Key`) off the main thread and calls [done]
     * once, on any thread, with the HTTP status (or a failure). Never throws.
     */
    fun send(submission: Submission, done: (SendOutcome) -> Unit)

    /** Whether it reports "submitted" and "submitFailed" itself (the real network does); else the flow does. */
    val countsItsOwnEvents: Boolean get() = false

    /**
     * `Pintiv.reset()` reached [submission] before it was sent (held for Undo, or queued): keep it for the person of
     * [ticket] (sent later as them, quietly). Senders without an outbox drop it.
     */
    fun keepForSender(ticket: Int, submission: Submission) = Unit

    /**
     * Whether it deletes, itself, a report the person withdrew that lands anyway (the network does, on the project and
     * server it was sent to, and reports it to the outbox's events); else the flow deletes it with the pins client.
     */
    val deletesWithdrawnItself: Boolean get() = false

    /** Offline: where its sends that found no connection wait ([SendOutcome.SavedOffline]); null: none are saved. */
    val outbox: OutboxAccess? get() = null
}

/** What one send produced. */
internal sealed class SendOutcome {
    /** The server answered with [status]. Only a 2xx counts as sent; [submissionId] is the new feedback's, when known (for Undo). */
    data class Response(val status: Int, val submissionId: String? = null) : SendOutcome()

    /** No answer: offline, a timeout, a refused connection, an internal error. */
    object NoResponse : SendOutcome()

    /** It failed before reaching the network (painting the masks, building the request): nothing else counts it. */
    object LocalFailure : SendOutcome()

    /**
     * Offline: it found no connection (no answer, or `408`, `429` or `5xx` once the retries were spent), and the report
     * (its screenshot already masked) was saved on the device: it sends itself when the connection is back.
     */
    object SavedOffline : SendOutcome()

    /**
     * Saved on the device as [SavedOffline], but the server answered (`408`, `429` or `5xx` once the retries were spent):
     * online, so it sends itself in a little while, not "when you're back online".
     */
    object SavedLater : SendOutcome()

    val isSuccess: Boolean get() = this is Response && status in 200..299

    /** Saved on the device to send itself later ([SavedOffline] or [SavedLater]). */
    val isSaved: Boolean get() = this == SavedOffline || this == SavedLater
}

/** One submission as it is sent: the `meta` fields the UI owns and the finished screenshot. */
internal class Submission(
    val idempotencyKey: String,
    val comment: String,
    val type: FeedbackType?,
    val screenId: String?,
    val pin: NormalizedPoint?,
    /** The JPEG with every mask painted in, or null for text-only. */
    val screenshotJpeg: ByteArray?,
    /** `meta.updates`: true (asked for them), false (turned off for this feedback) or null (no choice: absent). */
    val wantsUpdates: Boolean?,
    /** How the screenshot was taken (`meta.capture`), or null. */
    val capture: CaptureFacts? = null,
    /** The Screenshot privacy level it was masked at (`meta.screenshotHiding`), only with a screenshot. */
    val screenshotHiding: String? = null,
    /** The screenshot's size in pixels (0 when there's none). */
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    /** The draft's scope (project key and API server, [draftScope]): it's only ever sent to that server. */
    val scope: String? = null,
    /** The drawing's marks (`meta.annotations`), only with a screenshot. */
    val annotations: List<DrawnMark> = emptyList(),
    /** The pin's anchor (`meta.anchor`) as JSON, sent only with the pin. */
    val anchorJson: String? = null,
    /** The images added to the comment (JPEGs, shrunk and stripped), in order; at most 3. */
    val images: List<ByteArray> = emptyList(),
)

/** Runs code later on the main thread (Handler in the app, a fake in tests). */
internal interface Scheduler {
    fun post(r: Runnable)
    fun postDelayed(r: Runnable, delayMillis: Long)
    fun cancel(r: Runnable)
}

/** Where a send is. */
internal enum class SendState { IDLE, SENDING, STILL_SENDING, SENT, FAILED, SAVED }

/**
 * The send button's state machine: Send is enabled only with a comment, a send ignores taps until it ends, "Still
 * sending…" shows after [STILL_SENDING_AFTER_MILLIS], success only after a 2xx, and "Try again" sends the same
 * submission with the same idempotency key. Main thread; the sender's callback is brought back to it.
 */
internal class SendController(
    private val scheduler: Scheduler,
    private val listener: Listener,
) {
    interface Listener {
        fun onSendState(state: SendState)
    }

    var state: SendState = SendState.IDLE
        private set

    /** Each send gets a generation: a late answer to an abandoned send is ignored. */
    private var generation = 0
    private var stillSending: Runnable? = null

    val isBusy: Boolean get() = state == SendState.SENDING || state == SendState.STILL_SENDING

    /** Whether Send may be tapped for a comment of [comment]. */
    fun canSend(comment: String): Boolean = !isBusy && state != SendState.SENT && state != SendState.SAVED && comment.isNotBlank()

    /**
     * Starts a send. [prepare] builds the submission off the main thread when it needs to (painting masks) and calls
     * back with it, or with null when it can't (the flow then shows the failure). Returns false, doing nothing, when a
     * send is already running, has succeeded, or the comment is empty.
     */
    fun send(comment: String, sender: FeedbackSender, prepare: (done: (Submission?) -> Unit) -> Unit): Boolean {
        if (!canSend(comment)) return false
        val gen = ++generation
        setState(SendState.SENDING)
        val still = Runnable { if (gen == generation && state == SendState.SENDING) setState(SendState.STILL_SENDING) }
        stillSending = still
        scheduler.postDelayed(still, STILL_SENDING_AFTER_MILLIS)
        try {
            prepare { submission ->
                scheduler.post {
                    if (gen != generation) return@post
                    if (submission == null) {
                        finish(gen, SendOutcome.LocalFailure)
                        return@post
                    }
                    try {
                        sender.send(submission) { outcome -> scheduler.post { finish(gen, outcome) } }
                    } catch (_: Throwable) {
                        finish(gen, SendOutcome.LocalFailure)
                    }
                }
            }
        } catch (_: Throwable) {
            finish(gen, SendOutcome.LocalFailure)
        }
        return true
    }

    /** The last send's outcome, or null. */
    var lastOutcome: SendOutcome? = null
        private set

    private fun finish(gen: Int, outcome: SendOutcome) {
        if (gen != generation || !isBusy) return
        lastOutcome = outcome
        stillSending?.let { scheduler.cancel(it) }
        stillSending = null
        setState(
            when {
                outcome.isSuccess -> SendState.SENT
                outcome.isSaved -> SendState.SAVED
                else -> SendState.FAILED
            },
        )
    }

    /** Leaves the failure banner (the person edited the draft). */
    fun clearFailure() {
        if (state == SendState.FAILED) setState(SendState.IDLE)
    }

    /**
     * A comment that failed elsewhere (a pin-mode upload) is back in the dock: this controller shows its failure (Try
     * again) without telling the listener again (it was already counted).
     */
    fun showFailedQuietly() {
        if (!isBusy) state = SendState.FAILED
    }

    /** Forgets any send in flight: its answer, if it comes, changes nothing. */
    fun abandon() {
        generation++
        stillSending?.let { scheduler.cancel(it) }
        stillSending = null
        if (isBusy) state = SendState.IDLE
    }

    private fun setState(s: SendState) {
        state = s
        listener.onSendState(s)
    }

    companion object {
        const val STILL_SENDING_AFTER_MILLIS: Long = 10_000

        /** How long the success sheet stays before the flow closes. */
        const val SUCCESS_CLOSE_MILLIS: Long = 1_500
    }
}
