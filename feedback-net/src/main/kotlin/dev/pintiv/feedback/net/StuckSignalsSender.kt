package dev.pintiv.feedback.net

import java.io.IOException
import java.security.MessageDigest

/** An answer to `POST /v1/sdk/stuck-signals`: its status and `Retry-After`. */
@PintivInternalApi
public class StuckAnswer(public val status: Int, public val retryAfter: String? = null)

/** Sends one batch body. Worker thread only. */
@PintivInternalApi
public fun interface StuckPoster {
    /** The answer; null when the request can't be made (no key, the network off): nothing was sent. */
    @Throws(IOException::class)
    public fun post(body: ByteArray): StuckAnswer?
}

/** What a run of sends tells pintiv's usage counts (`stuckSignalsSent`, `stuckSignalsDropped`). */
@PintivInternalApi
public interface StuckSendEvents {
    /** A batch of [screens] screens was stored. */
    public fun sent(screens: Int)

    /** A day was dropped unsent, or maybe sent: `old`, `retries`, `refused` or `lost`. */
    public fun dropped(reason: String)
}

/**
 * Sends the finished days of Where users may get stuck, at most once each.
 *
 * A batch has no ID, so one sent twice is counted twice: a day is marked as sending (and saved) before its request goes,
 * and sent again only after an answer that says nothing was stored (`429`, a `5xx`), at most
 * [StuckSignalsStore.MAX_FAILURES] times, never sooner than the `Retry-After` asked (or a backoff from 5 minutes,
 * doubling, at most 6 hours). A timeout, a lost connection or any other answer drops it. Nothing is sent while the
 * network is unusable (offline, or Data Saver on a metered network: checked first, the days wait). A `403` (consent, an
 * archived or switched-off app, a plan without it) drops the day and stops counting until a config says
 * `stuckSignals: true` again.
 */
@PintivInternalApi
public object StuckSignalsSender {
    public const val FIRST_BACKOFF_MILLIS: Long = 5 * 60 * 1000L
    public const val MAX_BACKOFF_MILLIS: Long = 6 * 60 * 60 * 1000L

    /** How far ahead the 7-day check looks as a request goes. */
    public const val AGE_MARGIN_MILLIS: Long = 5 * 60 * 1000L

    /** What a run found. */
    public enum class Result {
        /** Sent, or nothing to send. */
        OK,

        /** The server refused with `403`: counting stops until a config says `true` again. */
        STOP,

        /** Not tried: the network is unusable, or there are no credentials. */
        WAITING,
    }

    /** What one answer means for the day: its outcome, whether counting stops, and the drop reason (null: none). */
    public class Decision(public val outcome: StuckSignalsStore.Outcome, public val stop: Boolean, public val dropped: String?)

    /** [answer] null: no answer (a timeout or a lost connection: it may have been stored). */
    public fun decide(answer: StuckAnswer?, failures: Int, nowMillis: Long): Decision {
        if (answer == null) return Decision(StuckSignalsStore.Outcome.Done, false, "lost")
        val s = answer.status
        if (s in 200..299) return Decision(StuckSignalsStore.Outcome.Done, false, null)
        if (s == 429 || s in 500..599) {
            val backoff = minOf(MAX_BACKOFF_MILLIS, FIRST_BACKOFF_MILLIS shl failures.coerceIn(0, 10))
            val asked = RetryPolicy.parseRetryAfter(answer.retryAfter)?.let { minOf(MAX_BACKOFF_MILLIS, it) } ?: 0L
            return Decision(StuckSignalsStore.Outcome.Again(nowMillis + maxOf(backoff, asked)), false, null)
        }
        return Decision(StuckSignalsStore.Outcome.Done, s == 403, "refused")
    }

    /**
     * Sends every finished day due now for the project and API [scope] (a scope ID), one request at a time. Before each
     * request: [consent] must still be on, [isCurrent] true (no other project or API since), and the day still claimed
     * (not dropped meanwhile). [isNetworkUsable] is asked once, and only when a day is due. Nothing goes unless the days
     * were marked as sending on disk first. Worker thread only; never throws.
     */
    public fun sendDue(
        store: StuckSignalsStore,
        scope: String?,
        poster: StuckPoster?,
        nowMillis: () -> Long,
        isCurrent: () -> Boolean,
        consent: () -> Pair<Boolean, Boolean>,
        excluded: () -> Set<String>,
        isNetworkUsable: () -> Boolean,
        events: StuckSendEvents? = null,
    ): Result {
        try {
            store.load()
            if (scope == null || poster == null) return Result.WAITING
            // Another project's or API's days (an earlier launch's key or host) never go here.
            store.keepOnly(scope)
            val today = StuckSignalRules.utcDay(nowMillis())
            if (!store.isAnyDue(today, nowMillis(), scope)) {
                // Days too old still go (claimDue drops them).
                store.claimDue(today, nowMillis(), scope) { n -> repeat(minOf(n, 10)) { events?.dropped("old") } }.forEach { store.finish(it, StuckSignalsStore.Outcome.NotSent) }
                store.save()
                return Result.OK
            }
            if (!isNetworkUsable()) {
                NetLog.d("stuck signals: waiting (offline or Data Saver)")
                return Result.WAITING
            }
            val due = store.claimDue(today, nowMillis(), scope) { n -> repeat(minOf(n, 10)) { events?.dropped("old") } }
            // Marked as sending on disk before any request goes: an app ended mid-send drops them. Not written: none goes.
            if (!store.save()) {
                for (d in due) store.finish(d, StuckSignalsStore.Outcome.NotSent)
                return Result.WAITING
            }
            var result = Result.OK
            for (day in due) {
                val (usage, enabled) = consent()
                if (result != Result.OK || !usage || !enabled || !isCurrent() || !store.isClaimed(day)) {
                    store.finish(day, if (result == Result.OK) StuckSignalsStore.Outcome.NotSent else StuckSignalsStore.Outcome.Done)
                    continue
                }
                // The API's 7 days, checked again as the request goes (with a few minutes' margin for the server's
                // clock and the requests before it): a day past them would be refused.
                val age = StuckSignalRules.daysBetween(day.day, StuckSignalRules.utcDay(nowMillis() + AGE_MARGIN_MILLIS))
                if (age == null || age > StuckSignalsStore.MAX_DAY_AGE) {
                    store.finish(day, StuckSignalsStore.Outcome.Done)
                    events?.dropped("old")
                    continue
                }
                val body = StuckSignalsStore.batchBody(day, usage, enabled, excluded())
                if (body == null) {
                    store.finish(day, StuckSignalsStore.Outcome.Done)
                    continue
                }
                val now = nowMillis()
                var notSent = false
                val answer: StuckAnswer? = try {
                    poster.post(body).also { if (it == null) notSent = true }
                } catch (_: IOException) {
                    // A timeout or a lost connection: it may have been stored.
                    null
                } catch (_: Throwable) {
                    null
                }
                if (notSent) {
                    // No request was made (no key, the network off): it waits, nothing counted against it.
                    store.finish(day, StuckSignalsStore.Outcome.NotSent)
                    continue
                }
                // Dropped meanwhile (consent withdrawn, another project): nothing more to do with it.
                if (!store.isClaimed(day)) continue
                val decision = decide(answer, day.failures, now)
                val tooMany = store.finish(day, decision.outcome)
                if (decision.stop) result = Result.STOP
                when {
                    decision.dropped != null -> events?.dropped(decision.dropped)
                    tooMany -> events?.dropped("retries")
                    decision.outcome == StuckSignalsStore.Outcome.Done -> events?.sent(screensIn(body))
                }
                NetLog.d("stuck signals: a day sent (${answer?.status ?: "no answer"})")
            }
            store.save()
            return result
        } catch (e: IOException) {
            NetLog.d("stuck signals: send failed (${e.javaClass.simpleName})")
            return Result.WAITING
        } catch (t: Throwable) {
            // The request's and the counts' own network and disk failures are caught where they happen: this is pintiv's own.
            NetLog.d("stuck signals: send failed (${t.javaClass.simpleName})")
            NetFailSafe.report(t)
            return Result.WAITING
        }
    }

    private fun screensIn(body: ByteArray): Int = try {
        org.json.JSONObject(String(body, Charsets.UTF_8)).getJSONArray("screens").length()
    } catch (_: Throwable) {
        0
    }

    /** A scope (`key|baseUrl`) as the counts and the flag keep it: its SHA-256, hex. Never the key itself. */
    public fun scopeId(scope: String): String {
        // The last answer is kept: the scope changes only with configure(), and the main thread asks on each tap.
        lastScopeId?.let { (s, id) -> if (s == scope) return id }
        val digest = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for ((i, b) in digest.withIndex()) {
            out[i * 2] = HEX[(b.toInt() shr 4) and 0xf]
            out[i * 2 + 1] = HEX[b.toInt() and 0xf]
        }
        return String(out).also { lastScopeId = scope to it }
    }

    @Volatile
    private var lastScopeId: Pair<String, String>? = null

    private val HEX = "0123456789abcdef".toCharArray()
}
