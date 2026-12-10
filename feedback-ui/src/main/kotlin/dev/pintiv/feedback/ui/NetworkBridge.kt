@file:OptIn(PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import dev.pintiv.feedback.net.DraftScreenshot
import dev.pintiv.feedback.net.PintivError
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.PintivResult

/**
 * The composer's [FeedbackSender] on the SDK's network layer (`feedback-net`): `POST /v1/submissions` with its retries.
 *
 * The network layer keeps one draft whose ID is the `Idempotency-Key`. A send of an unchanged submission (Try again,
 * or a restored draft) reuses that draft, so the server sees the same key and body; a changed one starts a new draft.
 * Main thread.
 */
internal object NetworkSender : FeedbackSender {
    /** The composer's key the network draft was made for. */
    private var draftFor: String? = null

    /** Sends in flight, by the composer's key: a second send of the same key (Cancel, reopen, Send) shares the answer. */
    private val inFlight = HashMap<String, MutableList<(SendOutcome) -> Unit>>()

    /** Keys the server accepted (the last 20): sending one again answers at once and never submits twice. */
    private val sent = LinkedHashSet<String>()

    override val countsItsOwnEvents: Boolean get() = true

    override val outbox: OutboxAccess get() = NetworkOutbox

    override fun send(submission: Submission, done: (SendOutcome) -> Unit) {
        try {
            val key = submission.idempotencyKey
            if (key in sent) return done(SendOutcome.Response(201))
            // Only to the server the draft was written for: a configure() with another host or key (on another
            // thread, before the flow closes) never gets this draft.
            val scope = submission.scope
            if (scope == null || scope != PintivNetwork.activeScope) {
                UiLog.w("send refused: pintiv was configured for another server or key")
                return done(SendOutcome.LocalFailure)
            }
            inFlight[key]?.let { waiting ->
                waiting.add(done)
                return
            }
            // A screen the project's config excludes (it may have arrived after the capture) goes text-only, decided
            // here so the network draft (and its key) matches what is sent.
            val excluded = submission.screenId != null && submission.screenId in PintivNetwork.config?.excludedScreenIds.orEmpty()
            val shot = if (excluded) null else submission.screenshotJpeg?.let { jpeg -> screenshot(jpeg, submission) }
            val live = PintivNetwork.draft
            if (live == null || key != draftFor || live.hasScreenshot != (shot != null)) {
                if (PintivNetwork.newDraft(shot, submission.screenId, scope) == null) return done(SendOutcome.LocalFailure)
                draftFor = key
            }
            // Setting the same values again changes nothing, so the network draft keeps its key.
            PintivNetwork.setComment(submission.comment)
            PintivNetwork.setType(submission.type?.let { networkType(it) })
            val pin = submission.pin
            PintivNetwork.setPin(pin?.x, pin?.y)
            PintivNetwork.setAnchor(if (pin != null) submission.anchorJson else null)
            PintivNetwork.setWantsUpdates(if (submission.wantsUpdates) true else null)
            PintivNetwork.setAnnotations(if (shot != null) submission.annotations.map { it.toNet() } else emptyList())
            PintivNetwork.setImages(submission.images)
            inFlight[key] = mutableListOf(done)
            // Offline: a send that finds no connection is saved on the device (SAVED_OFFLINE) and sends itself later.
            PintivNetwork.submitOrSave(scope) { result ->
                val o = outcome(result)
                if (o.isSuccess) remember(key)
                inFlight.remove(key)?.forEach { cb -> safely("send answer") { cb(o) } }
            }
        } catch (t: Throwable) {
            UiLog.w("send failed: ${t.javaClass.simpleName}")
            inFlight.remove(submission.idempotencyKey)
            done(SendOutcome.LocalFailure)
        }
    }

    private fun remember(key: String) {
        sent.add(key)
        while (sent.size > 20) sent.remove(sent.first())
    }

    /** After `Pintiv.reset()`: nothing of the old drafts is reused. */
    fun forget() {
        draftFor = null
        inFlight.clear()
        sent.clear()
    }

    private fun screenshot(jpeg: ByteArray, s: Submission): DraftScreenshot? {
        if (s.imageWidth <= 0 || s.imageHeight <= 0) return null
        val c = s.capture
        return DraftScreenshot(
            jpeg,
            s.imageWidth,
            s.imageHeight,
            landscape = c?.landscape ?: (s.imageWidth > s.imageHeight),
            scale = c?.scale ?: 1.0,
            safeAreaTop = c?.safeAreaTop ?: 0.0,
            safeAreaBottom = c?.safeAreaBottom ?: 0.0,
            keyboardVisible = c?.keyboardVisible ?: false,
        )
    }

    private fun networkType(t: FeedbackType): dev.pintiv.feedback.net.FeedbackType = when (t) {
        FeedbackType.IDEA -> dev.pintiv.feedback.net.FeedbackType.IDEA
        FeedbackType.PROBLEM -> dev.pintiv.feedback.net.FeedbackType.PROBLEM
    }

    /** The network's result as the composer's outcome: success only on a 2xx (the network layer's own rule). */
    fun outcome(result: PintivResult<*>): SendOutcome = when (result) {
        is PintivResult.Success -> SendOutcome.Response(201)
        is PintivResult.Failure -> if (result.error.kind == PintivError.Kind.SAVED_OFFLINE) {
            SendOutcome.SavedOffline
        } else {
            result.error.httpStatus?.let { SendOutcome.Response(it) } ?: SendOutcome.NoResponse
        }
    }
}

/** The sign-in sheet's [SignInClient] on the SDK's network layer (the API's sign-in routes). */
internal object NetworkSignIn : SignInClient {
    override fun methods(): List<String> = try {
        PintivNetwork.offeredSignInMethods().map { it.wireName }
    } catch (_: Throwable) {
        emptyList()
    }

    override fun isSignedIn(): Boolean = PintivNetwork.signedInCustomer != null

    override fun loadSignedIn(done: (Boolean) -> Unit) {
        PintivNetwork.loadSignedInCustomer { r -> done(r is PintivResult.Success && r.value != null) }
    }

    override fun cancel() = PintivNetwork.cancelSignIn()

    override val countsItsOwnEvents: Boolean get() = true

    override fun startGoogle(activity: Activity, done: (SignInOutcome) -> Unit) {
        if (!sameServer(done)) return
        PintivNetwork.startGoogleSignIn(activity) { r -> done(signInOutcome(r)) }
    }

    override fun requestEmailCode(email: String, done: (SignInOutcome) -> Unit) {
        if (!sameServer(done)) return
        PintivNetwork.requestEmailCode(email) { r -> done(signInOutcome(r)) }
    }

    override fun verifyEmailCode(email: String, code: String, done: (SignInOutcome) -> Unit) {
        if (!sameServer(done)) return
        PintivNetwork.verifyEmailCode(email, code) { r -> done(signInOutcome(r)) }
    }

    /**
     * Whether the network still uses the key and server the open flow belongs to (main thread). A configure() with
     * another host on another thread switches the network before the flow closes: a sign-in started in between fails
     * at once, so the person's email never goes to the other server.
     */
    private fun sameServer(done: (SignInOutcome) -> Unit): Boolean {
        val scope = FeedbackFlow.scope
        if (scope != null && scope == PintivNetwork.activeScope) return true
        UiLog.w("sign-in refused: pintiv was configured for another server or key")
        done(SignInOutcome.Failed(SignInOutcome.Kind.OTHER))
        return false
    }

    fun signInOutcome(r: PintivResult<*>): SignInOutcome = when (r) {
        is PintivResult.Success -> SignInOutcome.Success
        is PintivResult.Failure -> when (r.error.kind) {
            PintivError.Kind.CANCELLED -> SignInOutcome.Cancelled
            PintivError.Kind.INVALID_CODE -> SignInOutcome.Failed(SignInOutcome.Kind.WRONG_CODE)
            PintivError.Kind.INVALID_REQUEST -> SignInOutcome.Failed(SignInOutcome.Kind.INVALID_EMAIL)
            PintivError.Kind.NETWORK, PintivError.Kind.SERVER, PintivError.Kind.RATE_LIMITED -> SignInOutcome.Failed(SignInOutcome.Kind.NETWORK)
            else -> SignInOutcome.Failed(SignInOutcome.Kind.OTHER)
        }
    }
}
