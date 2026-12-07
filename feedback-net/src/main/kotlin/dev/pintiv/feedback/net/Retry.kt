package dev.pintiv.feedback.net

import kotlin.random.Random

/**
 * When a submission is tried again: 3 automatic retries after the first try, on a network error, a `5xx` or a `429`.
 * The wait doubles from 1 second (capped at 30), with jitter (half fixed, half random), and `Retry-After` wins when
 * the server sends it, up to [MAX_RETRY_AFTER_MILLIS]: a longer wait fails at once instead (the composer can send again
 * later), so no draft is held for an hour waiting.
 */
internal class RetryPolicy(
    private val random: Random = Random.Default,
    val maxRetries: Int = 3,
    private val baseMillis: Long = 1_000,
    private val capMillis: Long = 30_000,
) {
    /** Whether a failed try may be retried (before counting retries). */
    fun isRetriable(status: Int?): Boolean = status == null || status == 429 || status in 500..599

    /**
     * The wait before retry number [retry] (1-based), or null when there is none: [retry] past [maxRetries], or a
     * `Retry-After` over [MAX_RETRY_AFTER_MILLIS].
     */
    fun delayMillis(retry: Int, retryAfterHeader: String?): Long? {
        if (retry < 1 || retry > maxRetries) return null
        val retryAfter = parseRetryAfter(retryAfterHeader)
        if (retryAfter != null) {
            return if (retryAfter > MAX_RETRY_AFTER_MILLIS) null else retryAfter
        }
        val exp = (baseMillis shl (retry - 1).coerceAtMost(20)).coerceAtMost(capMillis)
        val half = exp / 2
        return half + (if (half > 0) random.nextLong(half + 1) else 0L)
    }

    companion object {
        const val MAX_RETRY_AFTER_MILLIS: Long = 60_000

        /** `Retry-After` in whole seconds (the spec's form); null when absent or not a non-negative integer. */
        fun parseRetryAfter(value: String?): Long? {
            val seconds = value?.trim()?.toLongOrNull() ?: return null
            if (seconds < 0 || seconds > 86_400) return if (seconds > 86_400) Long.MAX_VALUE else null
            return seconds * 1000
        }
    }
}
