package dev.pintiv.feedback.net

import java.util.UUID

/**
 * A masked screenshot for a draft: the JPEG bytes (masks already painted in memory) and how it was taken
 * (`CaptureInfo` in the spec). Held in memory only.
 */
@PintivInternalApi
public class DraftScreenshot(
    jpeg: ByteArray,
    public val width: Int,
    public val height: Int,
    /** True for landscape. */
    public val landscape: Boolean,
    /** Pixels per density-independent pixel. */
    public val scale: Double,
    public val safeAreaTop: Double,
    public val safeAreaBottom: Double,
    public val keyboardVisible: Boolean,
    /**
     * The Screenshot privacy level the screenshot was masked at ([ScreenshotHidingValue]), sent as
     * `meta.screenshotHiding` with it, for pintiv's product analytics only; null: not sent.
     */
    public val screenshotHiding: String? = null,
) {
    internal val jpeg: ByteArray = jpeg.copyOf()
    public val byteCount: Int get() = jpeg.size
}

/** Where a draft is. */
@PintivInternalApi
public enum class DraftState {
    /** Being written; not sent yet (or sending failed and it may be sent again). */
    EDITING,

    /** Being sent (with automatic retries). */
    SENDING,

    /** The server accepted it. The draft is gone. */
    SENT,

    /** The last send failed ([PintivDraft.lastError]); it may be sent again. */
    FAILED,
}

/**
 * An immutable view of the draft, for the composer. The draft itself lives in memory only, until it's sent, discarded
 * or 24 hours old; it is never written to disk or to saved instance state, and is gone if the process dies.
 */
@PintivInternalApi
public class PintivDraft internal constructor(
    /** The draft's ID, which is also its idempotency key (it changes when the content changes after a failed send). */
    public val id: String,
    public val state: DraftState,
    public val comment: String,
    public val type: FeedbackType?,
    public val screenId: String?,
    public val contactEmail: String?,
    /** The pin, 0 to 1 across and down the screenshot, or null. */
    public val pinX: Double?,
    public val pinY: Double?,
    public val hasScreenshot: Boolean,
    public val lastError: PintivError?,
    /** The submission's ID once [DraftState.SENT]. */
    public val submissionId: String?,
    /** Orders the draft's changes: a listener never gets an older one after a newer one. */
    internal val version: Long = 0,
)

/** Receives the draft's changes on the main thread: a sent draft's last change is its [DraftState.SENT] snapshot; null when it was discarded. */
@PintivInternalApi
public fun interface DraftListener {
    public fun onDraftChanged(draft: PintivDraft?)
}

/** The draft's content, kept apart from its state. Mutable only inside [DraftStore]'s lock. */
internal class DraftContent(
    var comment: String = "",
    var type: FeedbackType? = null,
    var screenId: String? = null,
    var contactEmail: String? = null,
    var pinX: Double? = null,
    var pinY: Double? = null,
    var screenshot: DraftScreenshot? = null,
    /** `meta.updates`: true (asked for update emails), false (turned off for this feedback) or null (no choice). */
    var wantsUpdates: Boolean? = null,
    /** `meta.context`: the app's context when the draft was made (fixed, so every retry sends the same body). */
    var context: Map<String, String> = emptyMap(),
    /** `meta.annotations`: the marks drawn on the screenshot (sent only with it). */
    var annotations: List<AnnotationMark> = emptyList(),
    /** `meta.anchor`: the pin's anchor as the API's JSON (at most 1,024 bytes), sent only with the pin. */
    var anchorJson: String? = null,
    /** Up to 3 images the person added (JPEG, already shrunk and stripped on the device), sent as `image` parts. */
    var images: List<ByteArray> = emptyList(),
) {
    fun copy(): DraftContent =
        DraftContent(comment, type, screenId, contactEmail, pinX, pinY, screenshot, wantsUpdates, context, annotations, anchorJson, images)

    /** The same content (the screenshot by identity: it's never edited). */
    fun sameAs(o: DraftContent): Boolean = comment == o.comment && type == o.type && screenId == o.screenId &&
        contactEmail == o.contactEmail && pinX == o.pinX && pinY == o.pinY && screenshot === o.screenshot &&
        wantsUpdates == o.wantsUpdates && context == o.context && annotations == o.annotations && anchorJson == o.anchorJson &&
        images.size == o.images.size && images.indices.all { images[it] === o.images[it] }
}

/**
 * Holds the one draft, in memory. Thread-safe. A draft expires 24 hours after it was created ([clock] is monotonic).
 */
internal class DraftStore(private val clock: Clock, private val newId: () -> String = { UUID.randomUUID().toString() }) {
    internal class Entry(
        var id: String,
        val createdAt: Long,
        val content: DraftContent,
        var state: DraftState = DraftState.EDITING,
        var lastError: PintivError? = null,
        /** A send was attempted with [id]: an edit after it needs a new key. */
        var attempted: Boolean = false,
        var submissionId: String? = null,
    )

    private val lock = Any()
    private var entry: Entry? = null

    /** Bumped on every change (under [lock]), so the draft's notifications can be ordered. */
    private var version = 0L

    /** The ID of a draft [live] dropped for its age, not yet reported. */
    private var expiredId: String? = null

    fun create(screenshot: DraftScreenshot?, screenId: String?, context: Map<String, String> = emptyMap()): PintivDraft = synchronized(lock) {
        val shot = screenshot?.takeIf { it.byteCount in 1..MAX_SCREENSHOT_BYTES && it.width in 1..10_000 && it.height in 1..10_000 }
        if (screenshot != null && shot == null) NetLog.d("draft: screenshot dropped (over the limits)")
        val e = Entry(
            newId(),
            clock.nowMillis(),
            DraftContent(screenshot = shot, screenId = screenId?.takeIf { it.isNotEmpty() }?.take(200), context = LinkedHashMap(context)),
        )
        entry = e
        expiredId = null
        version++
        snapshot(e)
    }

    /** The live draft, or null (none, or expired: then it's dropped). */
    fun current(): PintivDraft? = synchronized(lock) { live()?.let { snapshot(it) } }

    /** Applies [change] unless the draft is sending; returns the new snapshot, or null when there's no live draft. */
    fun update(change: (DraftContent) -> Unit): PintivDraft? = synchronized(lock) {
        val e = live() ?: return@synchronized null
        if (e.state == DraftState.SENDING) return@synchronized snapshot(e)
        val before = e.content.copy()
        change(e.content)
        val changed = !e.content.sameAs(before)
        if (changed && e.attempted) {
            // The content changed after a send: a new submission, with a new idempotency key.
            e.id = newId()
            e.attempted = false
        }
        if (changed && e.state == DraftState.FAILED) {
            e.state = DraftState.EDITING
        }
        version++
        snapshot(e)
    }

    /** Marks the draft sending and returns its ID and a copy of its content, or null when it can't be sent now. */
    fun beginSend(): Pair<String, DraftContent>? = synchronized(lock) {
        val e = live() ?: return@synchronized null
        if (e.state == DraftState.SENDING || e.state == DraftState.SENT) return@synchronized null
        e.state = DraftState.SENDING
        e.lastError = null
        e.attempted = true
        version++
        e.id to e.content.copy()
    }

    /** Ends a send of draft [id]. A success drops the draft. Returns the final snapshot, or null when it's gone. */
    fun endSend(id: String, error: PintivError?, submissionId: String?): PintivDraft? = synchronized(lock) {
        val e = entry
        if (e == null || e.id != id) return@synchronized null
        version++
        if (error == null) {
            e.state = DraftState.SENT
            e.submissionId = submissionId
            entry = null
        } else {
            e.state = DraftState.FAILED
            e.lastError = error
        }
        snapshot(e)
    }

    /** Whether draft [id] is still the live one (not discarded, replaced or expired). */
    fun isLive(id: String): Boolean = synchronized(lock) { live()?.id == id }

    /** Drops the draft; returns the change's version. */
    fun discard(): Long = synchronized(lock) {
        entry = null
        expiredId = null
        ++version
    }

    /**
     * At draft [id]'s 24-hour mark: drops it if it's still there. Returns the change's version when draft [id] expired
     * (now, or earlier on a read) and nobody was told yet, else null.
     */
    fun expireIfOld(id: String): Long? = synchronized(lock) {
        val e = live()
        if (e == null && expiredId == id) {
            expiredId = null
            return@synchronized ++version
        }
        null
    }

    private fun live(): Entry? {
        val e = entry ?: return null
        if (clock.nowMillis() - e.createdAt >= MAX_AGE_MILLIS) {
            NetLog.d("draft: expired")
            expiredId = e.id
            entry = null
            return null
        }
        return e
    }

    private fun snapshot(e: Entry): PintivDraft = PintivDraft(
        id = e.id,
        state = e.state,
        comment = e.content.comment,
        type = e.content.type,
        screenId = e.content.screenId,
        contactEmail = e.content.contactEmail,
        pinX = e.content.pinX,
        pinY = e.content.pinY,
        hasScreenshot = e.content.screenshot != null,
        lastError = e.lastError,
        submissionId = e.submissionId,
        version = version,
    )

    companion object {
        const val MAX_AGE_MILLIS: Long = 24L * 60 * 60 * 1000

        /** The API's screenshot limit (`upload.maxBytes`, 5,242,880 bytes): a larger one is never held. */
        const val MAX_SCREENSHOT_BYTES: Int = 5_242_880
    }
}
