package dev.pintiv.feedback.net

/**
 * The bounds on `GET /v1/sdk/config` requests, as the web SDK's and iOS's: none within [MIN_GAP_MILLIS] of the
 * last (whatever the config's `cacheSeconds`), and at most [MAX_PER_HOUR] in any hour (half the API's
 * per-install limit, 120 an hour). With no config in use yet, a request is always allowed (the first open waits for
 * it); it still counts. Kept by `PintivNetwork` across project and host switches, so a switch never resets them.
 *
 * Holds at most [MAX_PER_HOUR] times. Thread-safe; never throws.
 */
internal class ConfigBounds {
    private val lock = Any()

    /** When the requests went out, the last hour's (at most [MAX_PER_HOUR]), oldest first. */
    private val times = ArrayDeque<Long>()

    /** The next request may skip the minimum gap (not the hourly cap): the app identified someone else. */
    private var skipGap = false

    /**
     * Whether a request may go out at [now], with [config] in use (null: none yet). [skipGapNow]: this request may
     * go out within the minimum gap (the change signal said the config changed), still within the hourly cap. Drops the
     * times older than an hour first, and any from the future (a clock that went back can't block requests for an hour).
     */
    fun mayStart(now: Long, config: SdkConfig?, skipGapNow: Boolean = false): Boolean = synchronized(lock) {
        trim(now)
        if (config == null) return true
        val last = times.lastOrNull()
        if (last != null && now - last < MIN_GAP_MILLIS && !skipGap && !skipGapNow) return false
        times.size < MAX_PER_HOUR
    }

    /** A request went out at [now]. */
    fun record(now: Long) {
        synchronized(lock) {
            trim(now)
            times.addLast(now)
            skipGap = false
            while (times.size > MAX_PER_HOUR) times.removeFirst()
        }
    }

    /**
     * The app identified someone else: the next request may go out within the minimum gap (still within the hourly
     * cap), so a config answer for this person (their `updates`) isn't held back by one made for the person before.
     */
    fun skipGapOnce() {
        synchronized(lock) { skipGap = true }
    }

    /** How many requests went out in the last hour (tests). */
    fun countForTests(now: Long): Int = synchronized(lock) {
        trim(now)
        times.size
    }

    private fun trim(now: Long) {
        times.removeAll { now - it >= HOUR_MILLIS || it > now }
    }

    companion object {
        /** No request within this long of the last, whatever the config's `cacheSeconds`. */
        const val MIN_GAP_MILLIS: Long = 5_000

        /** At most this many requests in any hour. */
        const val MAX_PER_HOUR: Int = 60

        /** A request that hasn't answered by then is dropped: its waiters go on with the config in use. */
        const val TIMEOUT_MILLIS: Long = 10_000

        private const val HOUR_MILLIS: Long = 3_600_000
    }
}
