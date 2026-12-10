package dev.pintiv.feedback.net

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Where the uploader's requests go: the network core in use when a batch is sent. */
internal fun interface UsageChannel {
    /**
     * Worker only: the request carrying [body] with the credentials in use now (the install ID read here), and the
     * transport to send it with; null when the network is off or not configured (the batch is dropped).
     */
    fun prepare(body: ByteArray): Prepared?

    class Prepared(val request: HttpRequest, val transport: HttpTransport)
}

/**
 * Sends the SDK's usage events (anonymous counts of the feedback flow) to pintiv, `POST /v1/sdk/events`, in batches.
 *
 * - **Batched:** a send runs [FLUSH_INTERVAL_MILLIS] (10 s) after the first event waits, and again every 10 s while
 *   events wait. While [setHolding] is on (feedback open, or nothing asked feedback to open yet in this process) the
 *   timed send waits (no timer runs) unless a full batch ([MAX_BATCH], 50) waits, so one flow arrives as one batch. [flushSoon]
 *   (feedback closed) and [flushNow] (the app went to the background: it keeps sending batch after batch for
 *   [DRAIN_MILLIS]) send at once. At most 50 events a request, one request at a time.
 * - **Bounded:** at most [MAX_QUEUED] (100) events wait, in memory only; past that the oldest go. Nothing is written
 *   to disk.
 * - **Failures:** a network error, `408`, `429` or `5xx` is tried once more (after [RETRY_DELAY_MILLIS], or the
 *   `Retry-After` asked, up to [MAX_RETRY_AFTER_MILLIS]), then the batch is dropped; any other answer drops it at once.
 *   A longer `Retry-After` drops the batch and pauses every send until then (an hour at most).
 * - **Within the API's limits** (120 requests an hour per install): at most [MAX_REQUESTS_PER_HOUR] (60) requests in
 *   any hour, retries included; past it the events wait (still bounded) for the next free slot.
 * - **Off:** [setEnabled] false drops what waits and takes nothing more; [reset] drops what waits. A send running then
 *   isn't sent if it hasn't started, and never retries.
 *
 * Every member may be called from any thread and returns at once (a short lock): the JSON, the install ID and the
 * network run on [scheduler] (the SDK's executor). Nothing throws.
 */
internal class UsageUploader(
    private val scheduler: Scheduler,
    /** Monotonic milliseconds. */
    private val clock: Clock,
    private val channel: UsageChannel,
) {
    private val lock = Any()

    // Guarded by lock, as is everything below.
    private val queue = ArrayDeque<UsageEvent>()
    private var enabled = true

    /** Bumped by [reset] and [setEnabled] false: a batch taken before isn't sent, nor retried. */
    private var generation = 0

    /** A timed send is scheduled. */
    private var timerPending = false

    /** A request (with its retry) is running. */
    private var sending = false

    /** A send was asked for while one ran: it runs once that one ends. */
    private var sendAgain = false

    /** When each request of the last hour started (at most [MAX_REQUESTS_PER_HOUR]). */
    private val requestTimes = ArrayDeque<Long>()
    private var pausedUntil: Long? = null
    private var holding = false

    /** Until then (the app went to the background), each send that ends starts the next at once. */
    private var drainUntil = Long.MIN_VALUE

    /** Events dropped because the queue was full (debug logs only). */
    private var overflowed = 0

    // --- The queue ---

    /**
     * Queues [event] (dropping the oldest past [MAX_QUEUED]) and makes sure a send is scheduled: the 10 s timer, or,
     * while holding, none until the hold ends (no timer, so no thread, before feedback opens) unless a full batch waits,
     * which is sent at once. Nothing when off.
     */
    fun record(event: UsageEvent) {
        val next: Long? = synchronized(lock) {
            if (!enabled) return
            queue.addLast(event)
            while (queue.size > MAX_QUEUED) {
                queue.removeFirst()
                overflowed++
            }
            when {
                holding && queue.size >= MAX_BATCH -> 0L
                holding -> null
                takeTimerLocked() -> FLUSH_INTERVAL_MILLIS
                else -> null
            }
        }
        when (next) {
            null -> Unit
            0L -> scheduler.execute { flush(timed = false) }
            else -> scheduleTimed(next)
        }
    }

    /** On (the default) or off. Off drops what waits and takes nothing until on again. */
    fun setEnabled(on: Boolean) {
        synchronized(lock) {
            if (enabled == on) return
            enabled = on
            if (!on) {
                queue.clear()
                generation++
            }
        }
    }

    /**
     * While on, timed sends wait (for [flushSoon] or [flushNow]) unless a full batch waits. Turned off with events
     * waiting, the 10 s timer starts.
     */
    fun setHolding(hold: Boolean) {
        val schedule = synchronized(lock) {
            val released = holding && !hold
            holding = hold
            released && enabled && queue.isNotEmpty() && takeTimerLocked()
        }
        if (schedule) scheduleTimed(FLUSH_INTERVAL_MILLIS)
    }

    /** Drops every waiting event (`Pintiv.reset()`, another key or host); a batch taken already isn't sent or retried. */
    fun reset() {
        synchronized(lock) {
            queue.clear()
            generation++
            drainUntil = Long.MIN_VALUE
        }
    }

    val queued: List<UsageEvent> get() = synchronized(lock) { queue.toList() }
    val isEnabled: Boolean get() = synchronized(lock) { enabled }
    val isHolding: Boolean get() = synchronized(lock) { holding }
    val isSending: Boolean get() = synchronized(lock) { sending }

    /** How many requests started in the hour before now (tests). */
    fun requestsInLastHour(): Int = synchronized(lock) {
        val now = clock.nowMillis()
        requestTimes.count { now - it < HOUR_MILLIS }
    }

    // --- Sending ---

    /** Sends what waits soon, on the executor (feedback closed). Returns at once. */
    fun flushSoon() {
        if (synchronized(lock) { !enabled || queue.isEmpty() }) return
        scheduler.execute { flush(timed = false) }
    }

    /**
     * The app went to the background: what waits is sent now, batch after batch, for [DRAIN_MILLIS] (within the hourly
     * allowance and any pause). A send already running is followed at once by the next. Returns at once.
     */
    fun flushNow() {
        val start = synchronized(lock) {
            if (!enabled) return
            drainUntil = clock.nowMillis() + DRAIN_MILLIS
            queue.isNotEmpty()
        }
        if (start) scheduler.execute { flush(timed = false) }
    }

    private sealed class Step {
        object Nothing : Step()
        class Wait(val millis: Long) : Step()
        class Send(val batch: List<UsageEvent>, val generation: Int) : Step()
    }

    /**
     * One send (executor): up to [MAX_BATCH] of the oldest waiting events. A [timed] send while holding sends nothing
     * unless a full batch waits.
     */
    fun flush(timed: Boolean) {
        val now = clock.nowMillis()
        val step: Step = synchronized(lock) {
            when {
                !enabled || queue.isEmpty() -> Step.Nothing
                timed && holding && queue.size < MAX_BATCH && now >= drainUntil -> Step.Nothing
                sending -> {
                    sendAgain = true
                    Step.Nothing
                }
                else -> {
                    val wait = waitLocked(now)
                    if (wait != null) {
                        Step.Wait(wait)
                    } else {
                        val batch = ArrayList<UsageEvent>(minOf(MAX_BATCH, queue.size))
                        while (batch.size < MAX_BATCH && queue.isNotEmpty()) batch.add(queue.removeFirst())
                        sending = true
                        Step.Send(batch, generation)
                    }
                }
            }
        }
        when (step) {
            is Step.Nothing -> Unit
            // Over the hourly allowance or paused: the events wait (bounded) for the next free slot.
            is Step.Wait -> if (synchronized(lock) { takeTimerLocked() }) scheduleTimed(step.millis)
            is Step.Send -> attempt(step.batch, step.generation, 0)
        }
    }

    /** Try number [attempt] (0, then 1 at most) of [batch], on the executor; ends with [finish] unless it retries. */
    private fun attempt(batch: List<UsageEvent>, started: Int, attempt: Int) {
        var retryAfter: Long? = null
        try {
            // The body and the install ID are read before the generation is checked: reset() bumps it before the
            // install ID changes, so a batch that passes the check goes with the ID it was recorded under.
            val body = body(batch)
            val prepared = if (body == null) null else channel.prepare(body)
            val allowed = prepared != null && synchronized(lock) {
                val now = clock.nowMillis()
                if (generation != started || !enabled || waitLocked(now) != null) {
                    false
                } else {
                    requestTimes.addLast(now)
                    true
                }
            }
            if (prepared == null || !allowed) {
                NetLog.d("usage: ${batch.size} events dropped (off, reset, no key or no body)")
            } else {
                val response = try {
                    prepared.transport.execute(prepared.request)
                } catch (_: IOException) {
                    null
                }
                when (val outcome = decide(response?.status, response?.header("Retry-After"), clock.nowMillis())) {
                    Outcome.Done -> NetLog.d("usage: ${batch.size} events sent")
                    is Outcome.Retry -> if (attempt == 0) retryAfter = outcome.afterMillis else NetLog.d("usage: ${batch.size} events dropped")
                    is Outcome.Pause -> {
                        synchronized(lock) { pausedUntil = maxOf(pausedUntil ?: outcome.untilMillis, outcome.untilMillis) }
                        NetLog.d("usage: ${batch.size} events dropped (paused)")
                    }
                    Outcome.Drop -> NetLog.d("usage: ${batch.size} events dropped (${response?.status})")
                }
            }
        } catch (t: Throwable) {
            NetLog.d("usage: send failed (${t.javaClass.simpleName})")
        }
        val wait = retryAfter
        if (wait != null) {
            scheduler.schedule(wait, Runnable { attempt(batch, started, 1) })
        } else {
            finish()
        }
    }

    /** A send ended: the next runs at once (asked meanwhile, or draining), on the timer, or not at all. */
    private fun finish() {
        val next: Long? = synchronized(lock) {
            sending = false
            val again = sendAgain
            sendAgain = false
            when {
                !enabled || queue.isEmpty() -> null
                again || clock.nowMillis() < drainUntil -> 0L
                takeTimerLocked() -> FLUSH_INTERVAL_MILLIS
                else -> null
            }
        }
        when {
            next == null -> Unit
            next == 0L -> scheduler.execute { flush(timed = false) }
            else -> scheduleTimed(next)
        }
    }

    /** What a send's answer means. */
    sealed class Outcome {
        object Done : Outcome()
        object Drop : Outcome()
        class Retry(val afterMillis: Long) : Outcome()

        /** Dropped, and no send before this (monotonic) time. */
        class Pause(val untilMillis: Long) : Outcome()
    }

    /**
     * Null when the request may start at [now]; otherwise how long until one may (the pause, or the oldest request of
     * the last hour leaving it). Caller holds [lock].
     */
    private fun waitLocked(now: Long): Long? {
        while (requestTimes.isNotEmpty() && now - requestTimes.first() >= HOUR_MILLIS) requestTimes.removeFirst()
        pausedUntil?.let { until ->
            if (until > now) return until - now
            pausedUntil = null
        }
        if (requestTimes.size < MAX_REQUESTS_PER_HOUR) return null
        return maxOf(1_000L, HOUR_MILLIS - (now - requestTimes.first()))
    }

    /** Claims the one timed send (false when one is pending already). Caller holds [lock]. */
    private fun takeTimerLocked(): Boolean {
        if (timerPending) return false
        timerPending = true
        return true
    }

    private fun scheduleTimed(delayMillis: Long) {
        scheduler.schedule(delayMillis, Runnable {
            synchronized(lock) { timerPending = false }
            flush(timed = true)
        })
    }

    companion object {
        const val MAX_QUEUED: Int = 100
        const val MAX_BATCH: Int = 50
        const val FLUSH_INTERVAL_MILLIS: Long = 10_000
        const val MAX_REQUESTS_PER_HOUR: Int = 60
        const val RETRY_DELAY_MILLIS: Long = 2_000

        /** The longest `Retry-After` the one retry waits for; past it the batch is dropped and sends pause until then. */
        const val MAX_RETRY_AFTER_MILLIS: Long = 30_000

        /** The longest pause a `Retry-After` can ask for. */
        const val MAX_PAUSE_MILLIS: Long = 60 * 60 * 1000

        /** How long a background flush keeps sending batch after batch. */
        const val DRAIN_MILLIS: Long = 25_000

        /** The API's largest body. */
        const val MAX_BODY_BYTES: Int = 64 * 1024

        /** Each request's connect and read timeouts. */
        const val TIMEOUT_MILLIS: Int = 10_000
        private const val HOUR_MILLIS: Long = 60 * 60 * 1000

        /** What a send's answer ([status], null for no answer) means. */
        fun decide(status: Int?, retryAfterHeader: String?, now: Long): Outcome {
            if (status == null) return Outcome.Retry(RETRY_DELAY_MILLIS)
            if (status in 200..299) return Outcome.Done
            if (status != 408 && status != 429 && status !in 500..599) return Outcome.Drop
            val asked = RetryPolicy.parseRetryAfter(retryAfterHeader) ?: return Outcome.Retry(RETRY_DELAY_MILLIS)
            if (asked <= MAX_RETRY_AFTER_MILLIS) return Outcome.Retry(maxOf(RETRY_DELAY_MILLIS, asked))
            return Outcome.Pause(now + minOf(asked, MAX_PAUSE_MILLIS))
        }

        /**
         * `{"events": [...]}` for [events] (at most [MAX_BATCH]), at most the API's 64 KB: events that would take it
         * past are left out (the newest first). Null when there's nothing to send.
         */
        fun body(events: List<UsageEvent>): ByteArray? {
            var list = events.take(MAX_BATCH)
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            while (list.isNotEmpty()) {
                val items = JSONArray()
                for (e in list) {
                    val item = JSONObject()
                    item.put("event", e.name)
                    if (e.props.isNotEmpty()) {
                        val props = JSONObject()
                        for ((k, v) in e.props) props.put(k, v)
                        item.put("props", props)
                    }
                    item.put("sentAt", format.format(Date(e.sentAtMillis)))
                    items.put(item)
                }
                val bytes = JSONObject().put("events", items).toString().toByteArray(Charsets.UTF_8)
                if (bytes.size <= MAX_BODY_BYTES) return bytes
                list = list.take(list.size - maxOf(1, list.size / 2))
            }
            return null
        }
    }
}
