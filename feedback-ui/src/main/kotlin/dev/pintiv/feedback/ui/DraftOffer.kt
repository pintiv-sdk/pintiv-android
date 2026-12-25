@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.net.KeptDraft
import dev.pintiv.feedback.net.KeptDraftCapture
import dev.pintiv.feedback.net.KeptDraftMark
import dev.pintiv.feedback.net.KeptDraftRect
import dev.pintiv.feedback.net.PintivKeptDraft

// "Continue your comment?". A comment closed before Send (×, back, another screen coming to the front, the app
// going to the background or being ended) is kept for 24 hours, on the device too. The next time pin mode opens within
// them, a card at the bottom offers it back: its first line and its screen's name, with Discard and Continue. Continue
// puts the pin and the field back as they were, on the comment's own masked screenshot; on another screen the card
// says "Go to <screen> to continue" and the comment stays kept. Discard deletes it. A project switch, `reset()` and
// another person identified drop it. Counts only: `draftOffered`, `draftRestored`, `draftDiscarded`.

/** The card's words and when it may show. Pure, for the JVM tests. */
internal object DraftOfferRules {
    /** The comment's first line, trimmed, at most [MAX_LINE] characters (the card ellipsizes it further). */
    fun firstLine(comment: String): String {
        val line = comment.trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return if (line.length > MAX_LINE) line.take(MAX_LINE) else line
    }

    /** Whether Continue on [here] must say "Go to <the comment's screen>" instead: another named screen. */
    fun otherScreen(draftScreen: String?, here: String?): Boolean =
        !draftScreen.isNullOrEmpty() && !here.isNullOrEmpty() && draftScreen != here

    /** What Continue does. */
    enum class ContinueAction {
        /** The comment went meanwhile (a reset, its 24 hours): the card just goes. */
        GONE,

        /** Another screen: "Go to <screen> to continue", and the comment stays kept. */
        GO_TO,

        /** Its own screen: the pin and the field come back. */
        RESTORE,
    }

    /** Continue's action for a comment still kept ([stillKept]) written on [draftScreen], tapped on [here]. */
    fun onContinue(stillKept: Boolean, draftScreen: String?, here: String?): ContinueAction = when {
        !stillKept -> ContinueAction.GONE
        otherScreen(draftScreen, here) -> ContinueAction.GO_TO
        else -> ContinueAction.RESTORE
    }

    /**
     * Whether pin mode is as it opened, so the card may show (or stay): the frozen screen, before any pin, nothing
     * typed, no tools open and no comment waiting to drop again or held behind Sent.
     */
    fun mayOffer(
        screenshotMode: Boolean,
        stage: Stage,
        hasPin: Boolean,
        typed: Boolean,
        toolsOpen: Boolean,
        redrop: Boolean,
        held: Boolean,
    ): Boolean = screenshotMode && stage == Stage.PLACING && !hasPin && !typed && !toolsOpen && !redrop && !held

    const val MAX_LINE: Int = 200
}

/**
 * The bridge to the kept draft on the device ([PintivKeptDraft]): what the flow keeps, written with its screenshot
 * masked first (the app's masks are in the capture; the person's own and the drawing's hidden areas are painted in on
 * the SDK's background thread, never on the main one), and read back as a [Draft]. Main thread.
 */
internal object KeptDraftDisk : DraftDisk {
    init {
        // Another person identified (or nobody any more): their kept comment goes (the file is deleted already).
        PintivKeptDraft.onPersonChanged = {
            safely("kept draft person") {
                FeedbackFlow.drafts.personChanged()
                DraftOffers.drop()
                // An open flow's comment was the person's before: it's never kept or written for the next one.
                FeedbackFlow.session?.personChanged = true
            }
        }
    }

    override fun save(draft: Draft, keptAgoMillis: Long) {
        val scope = draft.scope ?: return
        if (draft.comment.isBlank()) return
        val epoch = PintivKeptDraft.epoch
        val keptAt = System.currentTimeMillis() - keptAgoMillis.coerceAtLeast(0)
        val jpeg = draft.screenshotJpeg
        val masks = ArrayList(draft.paintedMasks)
        val marks = draft.drawing.marks.filter { it.tool != DrawTool.HIDE }.map { KeptDraftMark(it.tool.wire, it.color.rgb, it.xs.copyOf(), it.ys.copyOf()) }
        val appMasks = draft.appMasks.map { KeptDraftRect(it.left, it.top, it.right, it.bottom) }
        val images = draft.images.map { it.jpeg }
        val c = draft.capture
        val pin = draft.pin
        val comment = draft.comment
        val type = draft.type?.apiValue
        val screenId = draft.screenId
        val anchor = draft.anchorJson
        val width = draft.imageWidth
        val height = draft.imageHeight
        val hiding = draft.screenshotHiding
        val wantsUpdates = draft.wantsUpdates
        val key = draft.idempotencyKey
        FeedbackFlow.offMain(Runnable {
            // Never an unmasked image on the disk: the masks are painted in here, in memory, first. When that fails,
            // the comment is kept without its screenshot (nor its pin and marks).
            val painted = if (jpeg == null) null else try {
                ScreenshotFinalizer.finalize(jpeg, masks, AndroidImageCodec)
            } catch (_: Throwable) {
                null
            }
            val withShot = painted != null
            PintivKeptDraft.save(
                KeptDraft(
                    idempotencyKey = key, keptAt = keptAt, comment = comment, type = type, screenId = screenId, scope = scope,
                    screenshot = painted, imageWidth = if (withShot) width else 0, imageHeight = if (withShot) height else 0,
                    screenshotHiding = if (withShot) hiding else null,
                    capture = if (withShot && c != null) KeptDraftCapture(c.landscape, c.scale, c.safeAreaTop, c.safeAreaBottom, c.keyboardVisible) else null,
                    pinX = if (withShot) pin?.x else null, pinY = if (withShot) pin?.y else null,
                    anchorJson = if (withShot && pin != null) anchor else null,
                    appMasks = if (withShot) appMasks else emptyList(), marks = if (withShot) marks else emptyList(),
                    wantsUpdates = wantsUpdates, images = images,
                ),
                epoch,
            )
        })
        // Something kept on the device for this person: the next reset() is a full one (and deletes it).
        safely("reset note") { dev.pintiv.feedback.net.PintivNetwork.noteSomethingToForget() }
    }

    override fun discard() = PintivKeptDraft.discard()

    override fun sweep() = PintivKeptDraft.sweep()

    /**
     * The draft kept on the device for [scope] (this person's, within its 24 hours), as a [Draft], and how long ago it
     * was kept; [done] gets it on the main thread (null, 0 with none). Read in the background: the caller never waits.
     */
    fun load(scope: String, done: (Draft?, Long) -> Unit) {
        PintivKeptDraft.load(scope) { kept ->
            val d = if (kept == null) null else safelyOr<Draft?>("kept draft read", null) { toDraft(kept) }
            val age = if (kept == null) 0L else System.currentTimeMillis() - kept.keptAt
            FeedbackFlow.onMain(Runnable { done(d, age) })
        }
    }

    /**
     * [kept] as a draft to write on. Its screenshot is the masked one (nothing more to paint in: its hidden areas are in
     * its pixels); it gets a new idempotency key, since what was sent under the old one (if anything) can't be known.
     * Background thread (the images' thumbnails are made here).
     */
    fun toDraft(kept: KeptDraft): Draft {
        val c = kept.capture
        val d = Draft(
            kept.screenshot, kept.imageWidth, kept.imageHeight,
            kept.appMasks.mapNotNull { NormalizedRect.between(it.left, it.top, it.right, it.bottom) },
            kept.screenId, scope = kept.scope,
            capture = c?.let { CaptureFacts(it.landscape, it.scale, it.safeAreaTop, it.safeAreaBottom, it.keyboardVisible) },
            screenshotHiding = kept.screenshotHiding,
        )
        d.comment = kept.comment.take(Draft.MAX_COMMENT_CHARS)
        d.type = FeedbackType.entries.firstOrNull { it.apiValue == kept.type }
        val x = kept.pinX
        val y = kept.pinY
        if (kept.screenshot != null && x != null && y != null) {
            d.pin = NormalizedPoint(x, y)
            d.anchorJson = kept.anchorJson
        }
        if (kept.screenshot != null) {
            val marks = kept.marks.mapNotNull { m ->
                val tool = DrawTool.entries.firstOrNull { it.wire == m.tool && it != DrawTool.HIDE } ?: return@mapNotNull null
                DrawnMark(tool, DrawColor(m.rgb), m.xs, m.ys)
            }
            d.drawing = DrawingOutput(marks.take(DrawingModel.MAX_MARKS), emptyList())
        }
        d.wantsUpdates = kept.wantsUpdates
        d.addImages(kept.images.map { PickedImage(it, thumbnail(it)) })
        return d
    }

    /** A small thumbnail of an image for the dock ([ImageRules.thumbSize]), or null. */
    private fun thumbnail(jpeg: ByteArray): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val long = maxOf(bounds.outWidth, bounds.outHeight)
        if (long <= 0) {
            null
        } else {
            var sample = 1
            while (long / (sample * 2) >= ImageRules.THUMB_LONG_SIDE) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            })
            if (bmp == null) {
                null
            } else {
                val (tw, th) = ImageRules.thumbSize(bmp.width, bmp.height)
                val thumb = if (tw == bmp.width && th == bmp.height) bmp else Bitmap.createScaledBitmap(bmp, tw, th, true)
                if (thumb !== bmp) bmp.recycle()
                thumb
            }
        }
    } catch (_: Throwable) {
        null
    }
}

/**
 * The card on show in pin mode, one at most, kept apart from the overlay's views so a rebuild (a rotation, a fresh
 * config) shows it again. Main thread.
 */
internal object DraftOffers {
    private class Offer(val session: Session, val draft: Draft) {
        /** Continue was tapped on another screen: the card says where to go. */
        var goTo: String? = null
        var card: DraftOfferCard? = null
    }

    private var offer: Offer? = null

    /** Whether the card shows (or waits to) for [s] now. */
    fun isShowing(s: Session): Boolean = offer?.session === s

    /** Debug API and tests: the card's second line now, or null with no card. */
    fun detailText(s: Session): String? = offer?.takeIf { it.session === s }?.card?.detail?.text?.toString()

    /** Debug API: a tap on Continue ([continueIt]) or Discard; false with no card. */
    fun tapForDebug(s: Session, continueIt: Boolean): Boolean {
        val card = offer?.takeIf { it.session === s }?.card ?: return false
        return (if (continueIt) card.continueButton else card.discard).performClick()
    }

    /**
     * Pin mode is on screen for [s]: the kept comment (in memory, or else read from the device in the background) is
     * offered once it's known, unless the person started something meanwhile. Pin mode never waits for the disk.
     */
    fun pinModeShown(s: Session) {
        val scope = FeedbackFlow.scope ?: return
        val mem = FeedbackFlow.drafts.peek(scope)
        if (mem != null) return present(s, mem)
        KeptDraftDisk.load(scope) { d, age ->
            if (d == null) return@load
            // Kept in memory for what's left of its 24 hours whatever happens now: the next open offers it at once.
            FeedbackFlow.drafts.adopt(d, age)
            // Only if it's still the one kept (a reset or a new comment kept meanwhile wins).
            if (FeedbackFlow.drafts.peek(scope) === d) present(s, d)
        }
    }

    private fun eligible(s: Session): Boolean = !s.closed && FeedbackFlow.session === s && DraftOfferRules.mayOffer(
        s.mode == OverlayMode.SCREENSHOT && s.bitmap != null, s.stage, s.pins?.hasPin == true,
        s.draft?.comment?.isNotBlank() == true, s.toolboxOpen || s.drawingFromDock, s.redrop != null, s.held != null,
    )

    private fun present(s: Session, d: Draft) {
        if (!eligible(s) || d.comment.isBlank() || offer != null) return
        offer = Offer(s, d)
        val root = s.dialog?.root
        if (root != null) {
            attachTo(root, s, null)
            // The hint pill makes way for the card.
            root.applyStage(animate = false)
        }
        FeedbackFlow.host?.emit(PintivEvent.DRAFT_OFFERED)
    }

    /** The overlay was built (or rebuilt) for [s]: the card is added again when it shows. From `OverlayRootView.render`. */
    fun attach(root: OverlayRootView, s: Session, theme: PintivTheme) = safely("draft offer attach") { attachTo(root, s, theme) }

    private val themes = java.util.WeakHashMap<OverlayRootView, PintivTheme>()

    private fun attachTo(root: OverlayRootView, s: Session, given: PintivTheme?) {
        if (given != null) themes[root] = given
        val o = offer ?: return
        if (o.session !== s) return
        val theme = given ?: themes[root] ?: PintivTheme.DEFAULT
        o.card?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        val card = DraftOfferCard(root.context, theme, onDiscard = { safely("draft discard") { discard(s) } }, onContinue = { safely("draft continue") { continueTapped(s) } })
        card.bind(o.draft.comment, o.draft.screenId, o.goTo)
        o.card = card
        root.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        place(root, card)
        if (o.goTo == null) card.post { safely("draft offer announce") { card.announce() } }
    }

    /** The overlay showed a stage: the card goes for good once pin mode moves on (a new pin, the tools). */
    fun sync(root: OverlayRootView, s: Session) = safely("draft offer sync") {
        val o = offer ?: return@safely
        if (o.session !== s) return@safely
        if (!eligible(s)) return@safely drop()
        o.card?.let { place(root, it) }
    }

    private fun place(root: OverlayRootView, card: View) {
        val lp = card.layoutParams as? FrameLayout.LayoutParams ?: return
        val safe = root.currentSafe
        val side = root.dp(16)
        lp.setMargins(safe.left + side, 0, safe.right + side, safe.bottom + side)
        card.layoutParams = lp
    }

    /** The card goes (the kept comment stays). */
    fun drop() {
        val o = offer ?: return
        offer = null
        o.card?.let { c -> safely("draft offer remove") { (c.parent as? android.view.ViewGroup)?.removeView(c) } }
        o.card = null
    }

    /** The flow of [s] ended: its card goes with it. */
    fun sessionClosed(s: Session) {
        if (offer?.session === s) drop()
    }

    private fun discard(s: Session) {
        val o = offer ?: return
        if (o.session !== s) return
        drop()
        // Deleted, in memory and on the device; a save still on its way never lands after this.
        FeedbackFlow.drafts.clear()
        FeedbackFlow.host?.emit(PintivEvent.DRAFT_DISCARDED)
        // The hint pill comes back.
        s.dialog?.root?.applyStage(animate = false)
    }

    private fun continueTapped(s: Session) {
        val o = offer ?: return
        if (o.session !== s || !eligible(s)) return drop()
        // It may have gone meanwhile (a reset, its 24 hours).
        val stillKept = FeedbackFlow.drafts.peek(FeedbackFlow.scope) === o.draft
        val there = o.draft.screenId
        when (DraftOfferRules.onContinue(stillKept, there, s.draft?.screenId)) {
            DraftOfferRules.ContinueAction.GONE -> return drop()
            DraftOfferRules.ContinueAction.GO_TO -> {
                // Another screen: the card says where to go, and the comment stays kept.
                o.goTo = there
                o.card?.let { c ->
                    c.bind(o.draft.comment, there, there)
                    c.announceGoTo()
                }
                return
            }
            DraftOfferRules.ContinueAction.RESTORE -> Unit
        }
        drop()
        val d = FeedbackFlow.drafts.take(FeedbackFlow.scope) ?: return
        FeedbackFlow.host?.emit(PintivEvent.DRAFT_RESTORED)
        FeedbackFlow.continueDraft(s, d)
    }
}

/**
 * The card at the bottom of pin mode: "Continue your comment?", the comment's first line and its screen, and Discard
 * (outlined) beside Continue (filled), as Material 3 pill buttons. White (the sheet's surface), 18 dp corners, a soft
 * shadow.
 */
internal class DraftOfferCard(
    context: Context,
    private val theme: PintivTheme,
    onDiscard: () -> Unit,
    onContinue: () -> Unit,
) : LinearLayout(context) {
    val title = TextView(context)
    val detail = TextView(context)
    val discard = TextView(context)
    val continueButton = TextView(context)

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(theme.surface)
            cornerRadius = dpF(18f)
        }
        elevation = dpF(10f)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            outlineSpotShadowColor = Color.argb(46, 4, 8, 56)
            outlineAmbientShadowColor = Color.argb(46, 4, 8, 56)
        }
        setPadding(dp(18), dp(16), dp(18), dp(16))
        isClickable = true // a tap on the card never drops a pin under it
        title.apply {
            setText(R.string.pintiv_draft_offer_title)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setTextColor(theme.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        detail.apply {
            style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        pill(discard, R.string.pintiv_draft_offer_discard, filled = false)
        pill(continueButton, R.string.pintiv_draft_offer_continue, filled = true)
        discard.setOnClickListener { onDiscard() }
        continueButton.setOnClickListener { onContinue() }
        row.addView(discard, LayoutParams(0, dp(48), 1f))
        row.addView(continueButton, LayoutParams(0, dp(48), 1f).apply { marginStart = dp(10) })
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    /** A 40 dp pill inside a 48 dp touch target: outlined (Discard) or filled with the accent (Continue). */
    private fun pill(v: TextView, textRes: Int, filled: Boolean) {
        v.setText(textRes)
        v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        v.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        v.setTextColor(if (filled) theme.onPrimary else theme.onSurface)
        v.gravity = Gravity.CENTER
        v.maxLines = 1
        v.ellipsize = android.text.TextUtils.TruncateAt.END
        v.isClickable = true
        v.isFocusable = true
        val r = dpF(100f)
        val fill = if (filled) rounded(theme.primary, r) else rounded(theme.surface, r, theme.outlineVariant, dp(1))
        val inset = dp(4)
        v.background = ripple(
            android.graphics.drawable.InsetDrawable(fill, 0, inset, 0, inset),
            android.graphics.drawable.InsetDrawable(rounded(0xFF000000.toInt(), r), 0, inset, 0, inset),
            SheetTheme.ripple(theme),
        )
        v.setPadding(dp(20), 0, dp(20), 0)
        v.accessibilityDelegate = object : android.view.View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
            }
        }
    }

    /** The second line: “<first line>” · <screen>, or, after Continue on another screen, "Go to <screen> to continue". */
    fun bind(comment: String, screen: String?, goTo: String?) {
        val line = DraftOfferRules.firstLine(comment)
        // An unnamed sheet's key reads as the sheet on its screen ("a sheet on Home").
        val sheetOn = { base: String -> context.getString(R.string.pintiv_draft_offer_sheet, base) }
        detail.text = when {
            goTo != null -> context.getString(R.string.pintiv_draft_offer_go_to, SheetScreens.label(goTo, sheetOn))
            screen.isNullOrEmpty() -> context.getString(R.string.pintiv_draft_offer_detail_no_screen, line)
            else -> context.getString(R.string.pintiv_draft_offer_detail, line, SheetScreens.label(screen, sheetOn))
        }
    }

    fun announce() {
        @Suppress("DEPRECATION")
        announceForAccessibility("${title.text}. ${detail.text}")
    }

    fun announceGoTo() {
        @Suppress("DEPRECATION")
        announceForAccessibility(detail.text)
    }
}
