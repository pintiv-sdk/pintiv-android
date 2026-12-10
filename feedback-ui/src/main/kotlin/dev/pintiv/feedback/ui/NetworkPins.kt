@file:OptIn(PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.net.Author
import dev.pintiv.feedback.net.FeatureLevel
import dev.pintiv.feedback.net.PinScope
import dev.pintiv.feedback.net.PinsQuery
import dev.pintiv.feedback.net.PintivError
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.PintivResult
import dev.pintiv.feedback.net.SdkPin

/**
 * The pins API on the SDK's network layer (`feedback-net`): `GET /v1/sdk/pins`, the thread, replies and upvotes, with
 * `X-Pintiv-Build` and the caller's identity as the network sends them. Answers come on the main thread.
 */
internal object NetworkPins : PinsClient {
    /** The network config's pins setup, or null before the first config. */
    fun setup(): PinsSetup? {
        val c = PintivNetwork.config ?: return null
        val level = when (c.features.pins) {
            FeatureLevel.OFF -> PinsLevel.OFF
            FeatureLevel.TESTERS -> PinsLevel.TESTERS
            FeatureLevel.EVERYONE -> PinsLevel.EVERYONE
        }
        val statuses = c.statuses.map { PinStatus(it.id, it.name, parseStatusColor(it.color)) }
        return PinsSetup(level, PintivNetwork.isTester(), statuses, this)
    }

    override fun pins(request: PinsRequest, done: (PinsAnswer<PinsPage>) -> Unit) {
        val q = PinsQuery(
            screen = request.screen,
            scope = if (request.scope == PinsScope.MINE) PinScope.MINE else PinScope.ALL,
            versions = request.versions,
            sinceMillis = request.sinceMillis,
            statusIds = request.statusIds,
            types = request.types.map { toNet(it) }.toSet(),
        )
        call({ cb -> PintivNetwork.fetchPins(q, cb) }, done) { list ->
            PinsPage(list.pins.map { pin(it) }, list.versions)
        }
    }

    override fun thread(id: String, done: (PinsAnswer<PinThread>) -> Unit) {
        // The thread's dates are parsed off the main thread.
        call({ cb -> PintivNetwork.fetchThread(id, cb) }, done, mapOffMain = true) { t ->
            PinThread(
                t.id, author(t.author), t.comment, t.statusId, t.type?.let { fromNet(it) }, t.version, parseIsoMillis(t.createdAt),
                t.upvotes, t.upvoted, t.replies.map { PinReply(it.id, author(it.author), it.text, parseIsoMillis(it.createdAt), it.imageUrls) },
                reactions(t.reactions), t.imageUrls,
            )
        }
    }

    override fun reply(id: String, text: String, done: (PinsAnswer<PinReply>) -> Unit) {
        call({ cb -> PintivNetwork.sendReply(id, text, cb) }, done, mapOffMain = true) { r -> PinReply(r.id, author(r.author), r.text, parseIsoMillis(r.createdAt)) }
    }

    override fun upvote(id: String, upvoted: Boolean, done: (PinsAnswer<UpvoteState>) -> Unit) {
        call({ cb -> PintivNetwork.setUpvote(id, upvoted, cb) }, done) { s -> UpvoteState(s.upvotes, s.upvoted) }
    }

    override fun react(id: String, key: String, on: Boolean, done: (PinsAnswer<ReactionsState>) -> Unit) {
        val k = dev.pintiv.feedback.net.ReactionKey.fromWire(key) ?: return done(PinsAnswer.Failed(PinsFailure.FAILED))
        call({ cb -> PintivNetwork.setReaction(id, k, on, cb) }, done) { s -> ReactionsState(reactions(s.reactions), s.upvotes, s.upvoted) }
    }

    override fun image(url: String, done: (ByteArray?) -> Unit) {
        try {
            PintivNetwork.fetchOwnImage(url) { r -> done((r as? dev.pintiv.feedback.net.PintivResult.Success)?.value) }
        } catch (_: Throwable) {
            done(null)
        }
    }

    private fun reactions(list: List<dev.pintiv.feedback.net.SdkReaction>): List<PinReaction> =
        list.map { PinReaction(it.key.wire, it.count, it.reacted) }

    /**
     * Runs a network call and maps its answer. With [mapOffMain] (a thread's and a reply's dates), the mapping
     * runs on the SDK's background thread and [done] comes back on the main thread.
     */
    private fun <N, U> call(
        start: (dev.pintiv.feedback.net.PintivCallback<N>) -> Unit,
        done: (PinsAnswer<U>) -> Unit,
        mapOffMain: Boolean = false,
        map: (N) -> U,
    ) {
        try {
            start(dev.pintiv.feedback.net.PintivCallback { result ->
                fun answerOf(): PinsAnswer<U> = when (result) {
                    is PintivResult.Success -> try {
                        PinsAnswer.Ok(map(result.value))
                    } catch (_: Throwable) {
                        PinsAnswer.Failed(PinsFailure.FAILED)
                    }
                    is PintivResult.Failure -> PinsAnswer.Failed(failure(result.error.kind))
                }
                if (mapOffMain && result is PintivResult.Success) {
                    FeedbackFlow.offMain(Runnable {
                        val answer = answerOf()
                        FeedbackFlow.onMain(Runnable { safely("pins answer") { done(answer) } })
                    })
                } else {
                    val answer = answerOf()
                    safely("pins answer") { done(answer) }
                }
            })
        } catch (t: Throwable) {
            UiLog.d("pins call failed: ${t.javaClass.simpleName}")
            FeedbackFlow.onMain(Runnable { done(PinsAnswer.Failed(PinsFailure.FAILED)) })
        }
    }

    /** `403 feature_off` turns pins off quietly; `404` closes the thread; anything else is the failure state. */
    fun failure(kind: PintivError.Kind): PinsFailure = when (kind) {
        PintivError.Kind.FEATURE_OFF -> PinsFailure.FEATURE_OFF
        PintivError.Kind.NOT_FOUND -> PinsFailure.NOT_FOUND
        else -> PinsFailure.FAILED
    }

    private fun pin(p: SdkPin) = PinItem(
        p.id, p.number, p.x, p.y, p.statusId, p.type?.let { fromNet(it) }, p.version, p.upvotes, p.replies, p.mine, p.upvoted, p.preview,
        anchor = p.anchor?.let { a ->
            dev.pintiv.feedback.core.PinAnchor(
                a.target, a.offsetX, a.offsetY,
                a.container?.let { c -> dev.pintiv.feedback.core.ScrollAnchor(c, a.scrollX, a.scrollY, a.contentWidth, a.contentHeight) },
            )
        },
    )

    fun author(a: Author): ThreadAuthor = when (a) {
        Author.YOU -> ThreadAuthor.YOU
        Author.TEAM -> ThreadAuthor.TEAM
        Author.TESTER -> ThreadAuthor.TESTER
    }

    private fun toNet(t: FeedbackType) = if (t == FeedbackType.IDEA) dev.pintiv.feedback.net.FeedbackType.IDEA else dev.pintiv.feedback.net.FeedbackType.PROBLEM

    private fun fromNet(t: dev.pintiv.feedback.net.FeedbackType) = if (t == dev.pintiv.feedback.net.FeedbackType.IDEA) FeedbackType.IDEA else FeedbackType.PROBLEM
}
