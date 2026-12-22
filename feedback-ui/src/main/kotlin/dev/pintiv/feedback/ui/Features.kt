@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.net.FeatureLevel
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.PintivResult

// The Feedback experience features (drawing, similar, My feedback, the screenshot feedback prompt, shake) and
// "Powered by pintiv": each is on per the config's `features` level and whether this install is a tester.

/** A switchable Feedback experience feature: drawing, similar, My feedback, the screenshot feedback prompt or shake. */
internal enum class Feature { DRAWING, SIMILAR, MY_FEEDBACK, SCREENSHOT_PROMPT, SHAKE }

/**
 * The config's levels for the Feedback experience features, whether this install is a tester, the statuses, and the
 * footer.
 */
internal class FeaturesSetup(
    val levels: Map<Feature, PinsLevel>,
    val tester: Boolean,
    val statuses: List<PinStatus> = emptyList(),
    /** `branding.poweredBy` (true when absent). */
    val poweredBy: Boolean = true,
) {
    fun isOn(f: Feature): Boolean = FeatureGates.isOn(levels[f] ?: PinsLevel.OFF, tester)

    companion object {
        /** No config: every feature off, the footer on (its default). */
        val NONE = FeaturesSetup(emptyMap(), tester = false)
    }
}

/** The gate: `everyone` on, `testers` on for testers only, `off` (or unknown) off. Pure. */
internal object FeatureGates {
    fun isOn(level: PinsLevel, tester: Boolean): Boolean = when (level) {
        PinsLevel.EVERYONE -> true
        PinsLevel.TESTERS -> tester
        PinsLevel.OFF -> false
    }

    fun level(l: FeatureLevel): PinsLevel = when (l) {
        FeatureLevel.OFF -> PinsLevel.OFF
        FeatureLevel.TESTERS -> PinsLevel.TESTERS
        FeatureLevel.EVERYONE -> PinsLevel.EVERYONE
    }
}

/** A similar item as the comment sheet shows it. */
internal data class SimilarEntry(val id: String, val preview: String, val statusId: String?, val upvotes: Int, val upvoted: Boolean)

/** An item of My feedback as the sheet shows it. */
internal data class MyFeedbackEntry(
    val id: String,
    val preview: String,
    val statusId: String?,
    val shippedVersion: String?,
    val teamReplies: Int,
    val hasNewReply: Boolean,
    val createdAtMillis: Long?,
    val thumbnailUrl: String? = null,
    val upvoteCount: Int? = null,
    val newReplyCount: Int? = null,
    val fixedAtMillis: Long? = null,
    /** When you archived it (only on your archived list, `?archived=true`). */
    val archivedAtMillis: Long? = null,
    /** Until when it stays on your archived list. */
    val listUntilMillis: Long? = null,
)

/** The routes the similar and My feedback features call. Answers come on the main thread. */
internal interface FeaturesClient {
    fun similar(screen: String, text: String, done: (PinsAnswer<List<SimilarEntry>>) -> Unit)
    fun myFeedback(done: (PinsAnswer<List<MyFeedbackEntry>>) -> Unit)
    fun seen(id: String, done: (Boolean) -> Unit)

    /** A My feedback thumbnail's bytes, or null. */
    fun thumbnail(url: String, done: (ByteArray?) -> Unit)

    /** What you archived (`GET /v1/sdk/me/feedback?archived=true`), newest archived first. */
    fun archivedFeedback(done: (PinsAnswer<List<MyFeedbackEntry>>) -> Unit) = done(PinsAnswer.Failed(PinsFailure.FAILED))
}

/** The features' setup and client: the network's, or the debug fake's (`PintivFakeNetwork`). */
internal object FeaturesEnvironment {
    @Volatile
    var override: (() -> FeaturesSetup?)? = null

    @Volatile
    var clientOverride: FeaturesClient? = null

    /** The setup now, from the config in memory; [FeaturesSetup.NONE] before the first config. */
    fun setup(): FeaturesSetup = try {
        override?.invoke() ?: NetworkFeatures.setup() ?: FeaturesSetup.NONE
    } catch (t: Throwable) {
        UiLog.d("features setup failed: ${t.javaClass.simpleName}")
        FeaturesSetup.NONE
    }

    /** Whether a config (or the fake's override) is known, so a feature's level can be read. */
    fun hasConfig(): Boolean = override?.invoke() != null || PintivNetwork.config != null

    fun isOn(f: Feature): Boolean = setup().isOn(f)

    val client: FeaturesClient get() = clientOverride ?: NetworkFeatures

    /** The pins client to upvote with (the fake's, or the network's). */
    @Volatile
    var upvoteClient: (() -> PinsClient)? = null

    fun upvoter(): PinsClient = upvoteClient?.invoke() ?: NetworkPins
}

/** The features on the SDK's network layer. */
internal object NetworkFeatures : FeaturesClient {
    fun setup(): FeaturesSetup? {
        val c = PintivNetwork.config ?: return null
        val f = c.features
        return FeaturesSetup(
            levels = mapOf(
                Feature.DRAWING to FeatureGates.level(f.drawing),
                Feature.SIMILAR to FeatureGates.level(f.similar),
                Feature.MY_FEEDBACK to FeatureGates.level(f.myFeedback),
                Feature.SCREENSHOT_PROMPT to FeatureGates.level(f.screenshotPrompt),
                Feature.SHAKE to FeatureGates.level(f.shake),
            ),
            tester = PintivNetwork.isTester(),
            statuses = c.statuses.map { PinStatus(it.id, it.name, parseStatusColor(it.color)) },
            poweredBy = c.poweredBy,
        )
    }

    override fun similar(screen: String, text: String, done: (PinsAnswer<List<SimilarEntry>>) -> Unit) = guard(done) {
        PintivNetwork.findSimilar(screen, text) { r ->
            safely("similar answer") {
                done(
                    when (r) {
                        is PintivResult.Success -> PinsAnswer.Ok(r.value.map { SimilarEntry(it.id, it.preview, it.statusId, it.upvotes, it.upvoted) })
                        is PintivResult.Failure -> PinsAnswer.Failed(NetworkPins.failure(r.error.kind))
                    },
                )
            }
        }
    }

    override fun myFeedback(done: (PinsAnswer<List<MyFeedbackEntry>>) -> Unit) = guard(done) {
        PintivNetwork.fetchMyFeedback { r -> safely("my feedback answer") { done(entries(r)) } }
    }

    override fun archivedFeedback(done: (PinsAnswer<List<MyFeedbackEntry>>) -> Unit) = guard(done) {
        PintivNetwork.fetchArchivedFeedback { r -> safely("archived answer") { done(entries(r)) } }
    }

    private fun entries(r: PintivResult<List<dev.pintiv.feedback.net.MyFeedbackItem>>): PinsAnswer<List<MyFeedbackEntry>> = when (r) {
        is PintivResult.Success -> PinsAnswer.Ok(
            r.value.map {
                MyFeedbackEntry(
                    it.id, it.preview, it.statusId, it.shippedVersion, it.teamReplies, it.hasNewReply,
                    parseIsoMillis(it.createdAt), it.thumbnailUrl, it.upvoteCount, it.newReplyCount,
                    it.fixedAt?.let { f -> parseIsoMillis(f) },
                    it.archivedAt?.let { a -> parseIsoMillis(a) },
                    it.listUntil?.let { u -> parseIsoMillis(u) },
                )
            },
        )
        is PintivResult.Failure -> PinsAnswer.Failed(NetworkPins.failure(r.error.kind))
    }

    override fun seen(id: String, done: (Boolean) -> Unit) {
        try {
            PintivNetwork.markSeen(id) { r -> safely("seen answer") { done(r is PintivResult.Success) } }
        } catch (_: Throwable) {
            FeedbackFlow.onMain(Runnable { done(false) })
        }
    }

    override fun thumbnail(url: String, done: (ByteArray?) -> Unit) {
        try {
            PintivNetwork.fetchThumbnail(url) { r -> safely("thumbnail answer") { done((r as? PintivResult.Success)?.value) } }
        } catch (_: Throwable) {
            FeedbackFlow.onMain(Runnable { done(null) })
        }
    }

    private fun <T> guard(done: (PinsAnswer<T>) -> Unit, start: () -> Unit) {
        try {
            start()
        } catch (t: Throwable) {
            UiLog.d("features call failed: ${t.javaClass.simpleName}")
            FeedbackFlow.onMain(Runnable { done(PinsAnswer.Failed(PinsFailure.FAILED)) })
        }
    }
}
