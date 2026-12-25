package dev.pintiv.feedback.ui

import java.util.UUID

/** The kind of feedback the person picked, as the API names it (`meta.type`). */
internal enum class FeedbackType(val apiValue: String) { IDEA("idea"), PROBLEM("problem") }

/** A box the person drew to hide part of the screenshot, 0 to 1 across and down the image. */
internal data class NormalizedRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom

    companion object {
        /** The box between two points, ordered and kept inside the image; null when it has no area. */
        fun between(x1: Float, y1: Float, x2: Float, y2: Float): NormalizedRect? {
            if (!(x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite())) return null
            val l = minOf(x1, x2).coerceIn(0f, 1f)
            val r = maxOf(x1, x2).coerceIn(0f, 1f)
            val t = minOf(y1, y2).coerceIn(0f, 1f)
            val b = maxOf(y1, y2).coerceIn(0f, 1f)
            return if (r > l && b > t) NormalizedRect(l, t, r, b) else null
        }
    }
}

/** How the screenshot was taken (the submission's `meta.capture`), read on the main thread at capture time. */
internal data class CaptureFacts(
    val landscape: Boolean,
    /** Pixels per dp. */
    val scale: Double,
    /** The safe area's top and bottom, in dp. */
    val safeAreaTop: Double,
    val safeAreaBottom: Double,
    val keyboardVisible: Boolean,
)

/** Elapsed time in milliseconds, from a clock that never goes back (SystemClock.elapsedRealtime in the app). */
internal fun interface Clock {
    fun nowMillis(): Long
}

/**
 * One piece of feedback being written, in memory: never written to a cache or a log. Closed before Send, it's kept on
 * the device too ([DraftStore]), its screenshot masked first.
 *
 * The screenshot is the capture's masked JPEG; the person's own masks stay separate until [FeedbackSender] time,
 * when [ScreenshotFinalizer] paints them into a new JPEG. The idempotency key is made with the draft and kept for
 * every send and "Try again" of the same content; changing the content after a send gives it a new key, so the
 * server never sees one key used for two different bodies.
 */
internal class Draft(
    var screenshotJpeg: ByteArray?,
    val imageWidth: Int,
    val imageHeight: Int,
    /** The app's own masks, 0 to 1 across and down (shown in review as "Hidden by the app"). */
    val appMasks: List<NormalizedRect>,
    val screenId: String?,
    private val keys: () -> String = { UUID.randomUUID().toString() },
    /**
     * The scope (project key and API server, [draftScope]) the draft was written under: it is only ever
     * restored and sent under the same one.
     */
    val scope: String? = null,
    /** How the screenshot was taken, or null (text-only, or unknown). */
    val capture: CaptureFacts? = null,
    /**
     * The Screenshot privacy level the screenshot was masked at (`standard`, `secure_fields_only` or `none`), sent as
     * `meta.screenshotHiding` with it; null when there's no screenshot.
     */
    val screenshotHiding: String? = null,
) {
    var comment: String = ""
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }
    var type: FeedbackType? = null
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }
    var pin: NormalizedPoint? = null
        set(value) {
            if (field != value) {
                field = value
                if (value == null) anchorJson = null
                changed()
            }
        }

    /** The pin's anchor as the API's JSON (`meta.anchor`), read from the view tree when the pin was placed. */
    var anchorJson: String? = null
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }
    /** Whether the person signed in for update emails (the submission's `wantsUpdates`): part of the body. */
    var wantsUpdates: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }

    /**
     * A person the app identified, whose update emails its identity covers: their choice for this feedback (false:
     * turned off in the Updates popover; true: turned back on; null: none, on by default). Sent as `meta.updates`
     * ([UpdatesRules.submissionUpdates]): part of the body. Made only while the app's identity covers them.
     */
    var updatesChoice: Boolean? = null
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }

    /**
     * Whose choice [updatesChoice] is: [UpdatesRules.ownerKey] of the email the app's identity covered when it was made
     * (a salted hash, never the email itself). Memory only, never logged.
     */
    var updatesChoiceFor: String? = null
    private val masks = ArrayList<NormalizedRect>()

    /**
     * The drawing tools' marks (arrows, boxes, strokes), sent as `meta.annotations` with the screenshot, and their
     * hidden areas, painted black into its pixels with the person's masks before upload.
     */
    /**
     * The drawing this comment started with (kept from an earlier comment on the same screenshot) and its mark count:
     * only what's drawn after it counts as this comment's own, for "Discard your comment?".
     */
    var drawingAtStart: DrawingOutput = DrawingOutput.EMPTY
    var marksAtStart: Int = 0

    /**
     * A continued comment ("Continue your comment?"): its marks came back reordered, so a Discard keeps its hidden
     * areas (which may be an earlier comment's, not yet painted into the screenshot) and drops the rest.
     */
    var keepHidesOnDiscard: Boolean = false

    var drawing: DrawingOutput = DrawingOutput.EMPTY
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }

    /** Every area painted black before upload: review's masks, then the drawing's hidden areas. */
    val paintedMasks: List<NormalizedRect> get() = masks + drawing.hides

    /** The person's masks, oldest first. */
    val customerMasks: List<NormalizedRect> get() = masks

    var idempotencyKey: String = keys()
        private set

    /** Whether a send of the current content was attempted: the next change needs a new key. */
    private var sent = false

    /** The JPEG with the person's masks painted in, made for the last send; dropped when the content changes. */
    var finalJpeg: ByteArray? = null

    val hasScreenshot: Boolean get() = screenshotJpeg != null

    /** The images the person added (up to [ImageRules.MAX_IMAGES]), in order. Memory only. */
    private val pickedImages = ArrayList<PickedImage>()
    val images: List<PickedImage> get() = pickedImages

    /** Adds [list] after the images already there, up to the cap; returns how many were added. */
    fun addImages(list: List<PickedImage>): Int {
        val room = ImageRules.remaining(pickedImages.size)
        val add = list.take(room)
        if (add.isEmpty()) return 0
        pickedImages.addAll(add)
        changed()
        return add.size
    }

    fun removeImage(index: Int): PickedImage? {
        if (index !in pickedImages.indices) return null
        val gone = pickedImages.removeAt(index)
        changed()
        return gone
    }

    fun addMask(r: NormalizedRect): Boolean {
        if (masks.size >= MAX_CUSTOMER_MASKS) return false
        masks.add(r)
        changed()
        return true
    }

    fun removeMask(r: NormalizedRect): Boolean {
        val removed = masks.remove(r)
        if (removed) changed()
        return removed
    }

    fun replaceMasks(list: List<NormalizedRect>) {
        if (list == masks) return
        masks.clear()
        masks.addAll(list.take(MAX_CUSTOMER_MASKS))
        changed()
    }

    /** Drops the screenshot, its pin and masks: the draft goes on text-only. */
    fun removeScreenshot() {
        if (screenshotJpeg == null) return
        screenshotJpeg = null
        finalJpeg = null
        masks.clear()
        drawing = DrawingOutput.EMPTY
        pin = null
        changed()
    }

    /** A send of the current content started: its key stays until the content changes. */
    fun markSent() {
        sent = true
    }

    private fun changed() {
        finalJpeg = null
        if (sent) {
            sent = false
            idempotencyKey = keys()
        }
    }

    companion object {
        const val MAX_COMMENT_CHARS: Int = 2_000

        /** The person's masks are capped: a runaway gesture can't grow the draft without bound. */
        const val MAX_CUSTOMER_MASKS: Int = 50

        /** A closed draft lives this long from when it was kept (in memory, and on the disk). */
        const val TTL_MILLIS: Long = 24L * 60 * 60 * 1000
    }
}

/**
 * A kept draft's scope: the project key and the API base URL the network uses (null when it has none). Another key or
 * server is another scope, so a draft written for one never goes to the other.
 */
internal fun draftScope(projectKey: String, baseUrl: String?): String = "$projectKey|${baseUrl ?: "none"}"

/** Where a kept draft is also written, so it survives the app being ended ([KeptDraftDisk] in the app). Main thread. */
internal interface DraftDisk {
    /** Writes [draft] (in the background) in place of any other, kept [keptAgoMillis] ago (its 24 hours run from then). */
    fun save(draft: Draft, keptAgoMillis: Long = 0)

    /** Deletes the draft written (in the background); a save handed over before this never lands after it. */
    fun discard()

    /** Deletes a draft written that's 24 hours old (in the background). */
    fun sweep()
}

/**
 * Keeps one draft after the flow closes before Send (×, back, another screen, a failed send's Close), for 24 hours from
 * then, in memory and on [disk]. The next open offers it ("Continue your comment?"), under the same project key and
 * server only. A timer drops it at 24 hours even if feedback never opens again, so the comment and screenshot don't
 * stay in memory past then. Main thread.
 */
internal class DraftStore(private val clock: Clock, private val scheduler: Scheduler? = null, private val disk: DraftDisk? = null) {
    private var kept: Draft? = null
    private var keptAt: Long = 0

    /** The open flow's draft written to [disk] when the app left (it stays open): dropped when that flow ends unsent. */
    private var checkpointed: Draft? = null
    /**
     * The timer counts the main looper's uptime, which stops in deep sleep: when it fires, the age is checked on the
     * elapsed clock and it waits again for what's left. [sweep] (run when an activity resumes) drops a draft that
     * aged out while the device slept.
     */
    private val expire: Runnable = object : Runnable {
        override fun run() {
            if (kept == null) return
            val left = Draft.TTL_MILLIS - (clock.nowMillis() - keptAt)
            if (left <= 0) clear() else scheduler?.postDelayed(this, left)
        }
    }

    /** Drops the kept draft if it is 24 hours old (any project), on the disk too. */
    fun sweep() {
        disk?.sweep()
        if (kept == null) return
        val age = clock.nowMillis() - keptAt
        if (age < 0 || age >= Draft.TTL_MILLIS) clear()
    }

    fun keep(draft: Draft) {
        hold(draft, 0)
        checkpointed = null
        disk?.save(draft)
    }

    /** A draft read back from the disk, kept [ageMillis] ago: held in memory for what's left of its 24 hours. */
    fun adopt(draft: Draft, ageMillis: Long) {
        if (kept != null) return
        hold(draft, ageMillis.coerceIn(0, Draft.TTL_MILLIS - 1))
    }

    private fun hold(draft: Draft, ageMillis: Long) {
        kept = draft
        keptAt = clock.nowMillis() - ageMillis
        scheduler?.cancel(expire)
        scheduler?.postDelayed(expire, Draft.TTL_MILLIS - ageMillis)
    }

    /** The app left with a flow open on [draft] (typed): written to the disk only, in case the app is ended. */
    fun checkpoint(draft: Draft) {
        checkpointed = draft
        disk?.save(draft)
    }

    /** The flow [checkpoint] wrote for ended without keeping it (sent, emptied): the disk goes back to the kept one. */
    fun endCheckpoint() {
        if (checkpointed == null) return
        checkpointed = null
        val k = kept
        // The kept one written back keeps its own age (it isn't kept afresh).
        if (k != null) disk?.save(k, (clock.nowMillis() - keptAt).coerceIn(0, Draft.TTL_MILLIS)) else disk?.discard()
    }

    /** The kept draft for [scope], or null when there is none, it's 24 hours old or another project's or server's. */
    fun peek(scope: String?): Draft? {
        val d = kept ?: return null
        val age = clock.nowMillis() - keptAt
        if (age < 0 || age >= Draft.TTL_MILLIS || d.scope != scope) {
            clear()
            return null
        }
        return d
    }

    /**
     * A send of [idempotencyKey]'s content succeeded or started (or it was given up): the kept draft with that key is
     * dropped, and so is what the app's leaving wrote to the disk for it.
     */
    fun dropIfKey(idempotencyKey: String) {
        if (checkpointed?.idempotencyKey == idempotencyKey) endCheckpoint()
        if (kept?.idempotencyKey == idempotencyKey) clear()
    }

    /**
     * [draft] stopped being the open comment without being kept (sent, or set aside for an upvote): what the app's
     * leaving wrote to the disk for it goes (the disk goes back to the kept draft, if any).
     */
    fun endCheckpointOf(draft: Draft) {
        if (checkpointed === draft) endCheckpoint()
    }

    /**
     * Bumped each time the kept draft is dropped ([clear], [forgetMemory]: a reset, another project, another person):
     * work that took a draft out to restore it puts it back only while this hasn't changed.
     */
    var generation: Int = 0
        private set

    /** Bumped when another person is identified (or nobody any more): what was written before is never kept after. */
    var personGeneration: Int = 0
        private set

    /** Another person is identified (or nobody any more): their kept draft goes from memory (the disk's is gone). */
    fun personChanged() {
        personGeneration++
        forgetMemory()
    }

    /** Takes the live draft for [scope] out of the store (to restore it), or null. It's off the disk too from then. */
    fun take(scope: String?): Draft? = peek(scope).also { if (it != null) clear() }

    /** Drops the kept draft, in memory and on the disk. */
    fun clear() {
        forgetMemory()
        disk?.discard()
    }

    /** Drops the kept draft in memory only. */
    fun forgetMemory() {
        generation++
        kept = null
        keptAt = 0
        checkpointed = null
        scheduler?.cancel(expire)
    }

    /** Whether a draft is still held in memory, whatever its age (tests). */
    val holdsDraft: Boolean get() = kept != null
}

/**
 * The boxes being drawn in review, kept on the session (not the view) so a recreation keeps them. Done and the back
 * gesture commit them to the draft; the close button drops them. Main thread.
 */
internal class ReviewEdit {
    var masks: List<NormalizedRect>? = null
        private set

    val isOpen: Boolean get() = masks != null

    fun start(draft: Draft) {
        if (masks == null) masks = ArrayList(draft.customerMasks)
    }

    fun update(list: List<NormalizedRect>) {
        if (masks != null) masks = ArrayList(list.take(Draft.MAX_CUSTOMER_MASKS))
    }

    /** Leaves review: [keep] commits the boxes to the draft (Done, back), else drops them (close). */
    fun leave(draft: Draft?, keep: Boolean) {
        val m = masks ?: return
        masks = null
        if (keep) draft?.replaceMasks(m)
    }
}
