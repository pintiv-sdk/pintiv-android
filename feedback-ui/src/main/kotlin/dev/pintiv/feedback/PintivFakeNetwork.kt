@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback

import android.app.Activity
import android.os.Handler
import android.os.Looper
import dev.pintiv.feedback.core.PintivDebugApi
import dev.pintiv.feedback.ui.FeedbackFlow
import dev.pintiv.feedback.ui.FeedbackSender
import dev.pintiv.feedback.ui.SendOutcome
import dev.pintiv.feedback.ui.SignInClient
import dev.pintiv.feedback.ui.SignInOutcome
import dev.pintiv.feedback.ui.Submission

/** Debug only: one submission a [PintivFakeNetwork] received. Never logged. */
@PintivDebugApi
public class PintivFakeSubmission internal constructor(
    public val idempotencyKey: String,
    public val comment: String,
    /** "idea", "problem" or null. */
    public val type: String?,
    /** The uploaded JPEG (masks painted in), or null for text-only. */
    public val screenshotJpeg: ByteArray?,
    public val wantsUpdates: Boolean,
)

/**
 * Debug only: a stand-in for the network, for pintiv's samples and device tests (the SDK's own network layer,
 * isn't wired yet). Install it with [PintivDebug.useFakeNetwork]. It keeps everything in memory, answers after
 * [delayMillis], and holds at most 20 submissions (oldest dropped first). Not for apps.
 */
@PintivDebugApi
public class PintivFakeNetwork {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val statuses = ArrayDeque<Int>()
    private val received = ArrayList<PintivFakeSubmission>()

    /** How long each answer takes, in milliseconds. */
    @Volatile
    public var delayMillis: Long = 800

    /** The status answered when nothing is queued with [enqueueStatus]. 0 means no answer (offline). */
    @Volatile
    public var defaultStatus: Int = 201

    /** The config's `signIn.methods`. Empty hides "Get updates on this". */
    @Volatile
    public var signInMethods: List<String> = listOf("email", "google")

    /** The email code the fake accepts. */
    @Volatile
    public var acceptedCode: String = "123456"

    /** Whether "Continue with Google" succeeds. */
    @Volatile
    public var googleSucceeds: Boolean = true

    /**
     * The config's `entry` while this fake is installed, as JSON (for example
     * `{"mode":"choose","options":[{"kind":"capture","behavior":"pick_screen"}]}`), read like the server's; null uses the
     * real config's. The samples' toggle for the feedback chooser.
     */
    @Volatile
    public var entry: String? = null

    /**
     * The config's `display` while this fake is installed, as JSON (for example `{"tint":0.06,"border":true}`), read like
     * the server's; null uses the real config's (or the SDK's defaults).
     */
    @Volatile
    public var display: String? = null

    /** Queues the status of the next answer (0: no answer). */
    public fun enqueueStatus(status: Int) {
        synchronized(lock) { statuses.addLast(status) }
    }

    /** The submissions received so far, oldest first. */
    public val submissions: List<PintivFakeSubmission> get() = synchronized(lock) { ArrayList(received) }

    /** Forgets the queued answers and the submissions received. */
    public fun reset() {
        synchronized(lock) {
            statuses.clear()
            received.clear()
        }
    }

    internal val sender = object : FeedbackSender {
        override fun send(submission: Submission, done: (SendOutcome) -> Unit) {
            val status = synchronized(lock) {
                if (received.size >= 20) received.removeAt(0)
                received.add(
                    PintivFakeSubmission(
                        submission.idempotencyKey, submission.comment, submission.type?.apiValue,
                        submission.screenshotJpeg, submission.wantsUpdates,
                    ),
                )
                statuses.removeFirstOrNull() ?: defaultStatus
            }
            main.postDelayed({ done(if (status == 0) SendOutcome.NoResponse else SendOutcome.Response(status)) }, delayMillis)
        }
    }

    internal val signIn = object : SignInClient {
        override fun methods(): List<String> = signInMethods

        override fun startGoogle(activity: Activity, done: (SignInOutcome) -> Unit) {
            main.postDelayed({ done(if (googleSucceeds) SignInOutcome.Success else SignInOutcome.Cancelled) }, delayMillis)
        }

        override fun requestEmailCode(email: String, done: (SignInOutcome) -> Unit) {
            main.postDelayed({ done(SignInOutcome.Success) }, delayMillis)
        }

        override fun verifyEmailCode(email: String, code: String, done: (SignInOutcome) -> Unit) {
            val ok = code == acceptedCode
            main.postDelayed({ done(if (ok) SignInOutcome.Success else SignInOutcome.Failed(SignInOutcome.Kind.WRONG_CODE)) }, delayMillis)
        }
    }

    internal fun install() {
        FeedbackFlow.sender = sender
        FeedbackFlow.signInClient = signIn
        dev.pintiv.feedback.ui.EntryFlow.entryOverride = { entry?.let { dev.pintiv.feedback.net.EntryParser.fromJson(it) } }
        dev.pintiv.feedback.ui.EntryFlow.displayOverride = {
            display?.let { json -> dev.pintiv.feedback.net.DisplayParser.parse(runCatching { org.json.JSONObject(json) }.getOrNull()) }
        }
    }
}
