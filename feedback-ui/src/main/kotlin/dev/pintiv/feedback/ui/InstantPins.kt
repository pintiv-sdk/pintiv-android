package dev.pintiv.feedback.ui

/**
 * Pins feel instant, as on the web: a pin you send looks sent at once and works at once (its thread
 * opens from its own words, with Archive and Delete), the upload and its quiet retries run out of sight, and a pin's
 * thread opens at once from what the pin layer has, its replies and reactions filling in quietly. The rules, pure, so
 * they run in plain JVM unit tests.
 */
internal object InstantPins {
    /** What Delete does to a comment sent in this pin mode, by where it is. */
    enum class Delete {
        /** Held for Undo: as Undo, nothing is sent (and the comment goes; it isn't put back in the field). */
        AS_UNDO,

        /** Released but not handed to the network yet: it leaves the queue, never sent. */
        DROP_UNSENT,

        /**
         * On its way, or saved on the device: hidden now, taken out of the outbox (never sent again, after a relaunch
         * too), and deleted on the server if it lands anyway.
         */
        WITHDRAW,

        /** Landed (its server ID is known): deleted on the server, as any of your pins. */
        ON_SERVER,

        /** Nothing to delete (undone, failed back into the field, or landed without an ID). */
        NONE,
    }

    fun delete(state: HoldState, serverId: String?, deleted: Boolean): Delete = when {
        deleted -> Delete.NONE
        serverId != null -> Delete.ON_SERVER
        state == HoldState.HOLDING -> Delete.AS_UNDO
        state == HoldState.QUEUED -> Delete.DROP_UNSENT
        state == HoldState.SENDING || state == HoldState.SAVED -> Delete.WITHDRAW
        else -> Delete.NONE
    }

    /**
     * Whether a pin's upload that was saved on the device says so (a toast or pill). Offline at Send: yes, today's
     * words ("Saved on your device…"). Online at Send (the server busy: `408`, `429`, `5xx` after the retries; or a
     * timeout): no, it's retried quietly and nothing shows.
     */
    fun savedShows(offlineAtSend: Boolean): Boolean = offlineAtSend

    /** Whether a sent pin can be opened (its thread): any not undone or deleted, before or after it lands. */
    fun opens(sent: SentComment): Boolean = sent.shown && sent.pin != null &&
        (sent.state == HoldState.HOLDING || sent.state == HoldState.QUEUED || sent.state == HoldState.SENDING ||
            sent.state == HoldState.SENT || sent.state == HoldState.SAVED)

    /** Sample feedback's "Your feedback" box stays its pin's only until the pin lands; then the real thread opens. */
    fun sampleBoxOpens(sent: SentComment): Boolean = sent.serverId == null

    /** The pin a sent comment is in the pin layer: yours, its own words, no number; its server ID once landed. */
    fun pinOf(sent: SentComment): PinItem? {
        val p = sent.pin ?: return null
        return PinItem(
            id = sent.serverId ?: localId(sent), number = 0, x = p.x, y = p.y, statusId = null, type = sent.type, version = null,
            upvotes = 0, replies = 0, mine = true, upvoted = false, preview = preview(sent.comment),
        )
    }

    /** A pin's preview, as the server's (`MAX_PREVIEW`, 140 characters): what its pin and its description carry. */
    fun preview(comment: String): String {
        val t = comment.trim()
        if (t.codePointCount(0, t.length) <= MAX_PREVIEW) return t
        val end = t.offsetByCodePoints(0, MAX_PREVIEW - 1)
        return t.substring(0, end).trimEnd() + "…"
    }

    const val MAX_PREVIEW: Int = 140

    /** A sent comment's ID before it lands: never sent to the server (every call waits for [SentComment.serverId]). */
    fun localId(sent: SentComment): String = LOCAL_PREFIX + (sent.key ?: System.identityHashCode(sent).toString())

    fun isLocal(id: String): Boolean = id.startsWith(LOCAL_PREFIX)

    /** Its thread from its own words, before the server's copy: you, now, no replies or reactions yet. */
    fun threadOf(sent: SentComment, id: String): PinThread = PinThread(
        id = id, author = ThreadAuthor.YOU, comment = sent.comment, statusId = null, type = sent.type, version = null,
        createdAtMillis = sent.sentAtMillis, upvotes = 0, upvoted = false, replies = emptyList(), reactions = emptyList(),
        imageUrls = sent.images.indices.map { LOCAL_IMAGE + it },
    )

    /** The index of a local image link ([threadOf]'s), or null for a server link. */
    fun localImageIndex(url: String): Int? = if (url.startsWith(LOCAL_IMAGE)) url.removePrefix(LOCAL_IMAGE).toIntOrNull() else null

    /**
     * Runs [action] with [sent]'s server ID: now when it has landed, else once it lands (null: it never will). At most
     * [MAX_WAITING] wait; past it, the oldest is told null.
     */
    fun withServerId(sent: SentComment, action: (String?) -> Unit) {
        val id = sent.serverId
        if (id != null) return action(id)
        // Only a comment still on its way can land here; one saved on the device lands later without its ID known.
        if (sent.undone || !mayLand(sent.state)) return action(null)
        sent.whenLanded.add(action)
        while (sent.whenLanded.size > MAX_WAITING) {
            val oldest = sent.whenLanded.removeAt(0)
            safely("instant pin wait") { oldest(null) }
        }
    }

    /** Whether a comment in [state] may still land with its server ID known to this session. */
    fun mayLand(state: HoldState): Boolean = state == HoldState.HOLDING || state == HoldState.QUEUED || state == HoldState.SENDING

    /** [sent] landed as [id] (or never will: null): what waited runs, once. */
    fun landed(sent: SentComment, id: String?) {
        if (id != null) sent.serverId = id
        val waiting = ArrayList(sent.whenLanded)
        sent.whenLanded.clear()
        for (w in waiting) safely("instant pin landed") { w(id) }
    }

    /** What a thread does after a load fails. */
    enum class LoadFailed {
        /** The first failure: nothing shows; the person's next touch on the card tries again, quietly. */
        QUIET,

        /** The second: today's line ("Couldn't load this thread."). */
        SHOW,
    }

    fun loadFailed(attempt: Int): LoadFailed = if (attempt <= 1) LoadFailed.QUIET else LoadFailed.SHOW

    /** How many threads are fetched ahead when pin mode opens: the first few on screen. */
    const val PREFETCH_COUNT: Int = 3

    /** The first [PREFETCH_COUNT] of [pins] (in their order) that [onScreen] says show on the screen now. */
    fun prefetchIds(pins: List<PinItem>, onScreen: (Int) -> Boolean): List<String> {
        val out = ArrayList<String>(PREFETCH_COUNT)
        for (i in pins.indices) {
            if (out.size >= PREFETCH_COUNT) break
            if (onScreen(i)) out.add(pins[i].id)
        }
        return out
    }

    /** How long after the first word of a thread load TalkBack hears "Loading…", when it hasn't come by then. */
    const val SPOKEN_LOADING_AFTER_MILLIS: Long = 300

    /** At most this many calls wait for one pin's server ID. */
    const val MAX_WAITING: Int = 8

    /** A landed pin deleted during its upload: its delete is tried this many times at most, then left. */
    const val DELETE_TRIES: Int = 3

    /** Between those tries. */
    fun deleteRetryMillis(attempt: Int): Long = if (attempt <= 1) 2_000L else 10_000L

    const val LOCAL_PREFIX: String = "pintiv-local:"
    private const val LOCAL_IMAGE: String = "pintiv-local-image:"
}

/**
 * The threads fetched ahead when pin mode opens (at most [InstantPins.PREFETCH_COUNT] at a time, [MAX] kept), each
 * used once: opening its pin binds it at once (or waits for the fetch on its way). A failure keeps nothing. Main thread.
 */
internal class ThreadPrefetch(private val clock: () -> Long) {
    private class Entry(val at: Long) {
        var thread: PinThread? = null
        var done = false
        var waiter: ((PinsAnswer<PinThread>) -> Unit)? = null
    }

    private val entries = LinkedHashMap<String, Entry>()

    /** The ids among [ids] to fetch now (those not fetched or on their way already). */
    fun begin(ids: List<String>): List<String> {
        val now = clock()
        val fresh = ids.filter { id -> entries[id]?.let { stale(it, now) } ?: true }
        for (id in fresh) {
            entries.remove(id)
            entries[id] = Entry(now)
        }
        while (entries.size > MAX) entries.remove(entries.keys.first())
        return fresh
    }

    /** A fetch ahead ended: kept when it worked; what waited for it (an opened thread) gets it either way. */
    fun arrived(id: String, answer: PinsAnswer<PinThread>) {
        val e = entries[id] ?: return
        e.done = true
        val waiter = e.waiter
        e.waiter = null
        if (waiter != null) {
            entries.remove(id)
            safely("pin thread prefetched") { waiter(answer) }
            return
        }
        if (answer is PinsAnswer.Ok) e.thread = answer.value else entries.remove(id)
    }

    sealed class Opened {
        class Ready(val thread: PinThread) : Opened()

        /** On its way: [waiter] gets its answer. */
        object Waiting : Opened()

        /** Not fetched ahead (or too old): fetch it now. */
        object Miss : Opened()
    }

    /** Opening [id]'s thread: the one fetched ahead (used once), or it's on its way, or none. */
    fun open(id: String, waiter: (PinsAnswer<PinThread>) -> Unit): Opened {
        val e = entries[id] ?: return Opened.Miss
        if (stale(e, clock())) {
            entries.remove(id)
            return Opened.Miss
        }
        if (!e.done) {
            e.waiter = waiter
            return Opened.Waiting
        }
        entries.remove(id)
        return e.thread?.let { Opened.Ready(it) } ?: Opened.Miss
    }

    /** A thread that was waited for closed first: its answer, when it comes, is only kept. */
    fun stopWaiting(id: String) {
        entries[id]?.waiter = null
    }

    /** What changed on the server (a reply, a reaction, a delete): the copy fetched ahead goes. */
    fun drop(id: String) {
        entries.remove(id)
    }

    fun clear() = entries.clear()

    val size: Int get() = entries.size

    private fun stale(e: Entry, now: Long): Boolean = now - e.at > FRESH_MILLIS || now < e.at

    companion object {
        const val MAX: Int = 8

        /** A thread fetched ahead is used within this long, else fetched again. */
        const val FRESH_MILLIS: Long = 60_000
    }
}
