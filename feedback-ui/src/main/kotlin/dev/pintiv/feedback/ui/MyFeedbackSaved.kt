@file:OptIn(PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.SavedReport

/**
 * My feedback's saved reports: "Waiting to send · N", then a card per report saved offline, newest first, each
 * with its masked thumbnail (decoded off the main thread, kept in memory only), the "Waiting to send" chip and age,
 * the comment, "We'll send it when you're back online" and Discard (asked first). Reloads when the outbox's revision
 * changes while the sheet shows. Main thread, except decoding.
 */
internal class SavedReportsSection(
    private val context: Context,
    private val palette: ChooserPalette,
    /** Where the "Discard this feedback?" question shows (the sheet's root, over everything). */
    private val overlayHost: FrameLayout,
    /** The rows changed: the list is drawn again (when it shows). */
    private val onChanged: () -> Unit,
) {
    /** The current user's saved reports, newest first. */
    var rows: List<SavedReport> = emptyList()
        private set

    private var active = false
    private var session = 0
    private var generation = 0
    private var loadingNow = false
    private var loadedRevision = -1
    private val thumbs = HashMap<String, Bitmap>()
    private val thumbViews = HashMap<String, ImageView>()
    private val decoding = HashSet<String>()
    private val failedThumbs = HashSet<String>()
    private val listener: () -> Unit = { safely("saved reports revision") { refresh() } }

    // The views drawn last (the debug API reads them).
    private var headerView: TextView? = null
    private val cardViews = ArrayList<View>()
    private val discardViews = ArrayList<View>()

    // "Discard this feedback?" while it shows.
    private var confirm: View? = null
    private var confirmDiscard: View? = null
    private var confirmCancel: View? = null
    private var hiddenForConfirm: List<Pair<View, Int>> = emptyList()

    /** My feedback opened: listens to the outbox and loads. */
    fun start() {
        if (active) return
        active = true
        try {
            OfflineOutbox.revisionListeners.add(listener)
        } catch (_: Throwable) {
        }
        refresh()
    }

    /** My feedback closed: stops listening and forgets the rows and thumbnails. */
    fun stop() {
        active = false
        session++
        generation++
        loadingNow = false
        try {
            OfflineOutbox.revisionListeners.remove(listener)
        } catch (_: Throwable) {
        }
        closeConfirm()
        rows = emptyList()
        loadedRevision = -1
        for (v in thumbViews.values) v.setImageDrawable(null)
        thumbViews.clear()
        thumbs.clear()
        decoding.clear()
        failedThumbs.clear()
        clearViews()
    }

    /** Loads again when the outbox changed since the last load. */
    fun refresh() {
        if (!active) return
        if (OfflineOutbox.revision == loadedRevision) return
        reload()
    }

    private fun reload() {
        if (!active) return
        val a = access()
        if (a == null) {
            loadedRevision = OfflineOutbox.revision
            setRows(emptyList())
            return
        }
        val gen = ++generation
        val rev = OfflineOutbox.revision
        loadingNow = true
        try {
            a.savedReports { list ->
                safely("saved reports") {
                    if (!active || gen != generation) return@savedReports
                    loadingNow = false
                    loadedRevision = rev
                    // The outbox lists oldest first: newest first here.
                    setRows(list.reversed())
                }
            }
        } catch (_: Throwable) {
            if (gen == generation) loadingNow = false
        }
    }

    private fun access(): OutboxAccess? = try {
        OfflineOutbox.access()
    } catch (_: Throwable) {
        null
    }

    private fun setRows(list: List<SavedReport>) {
        val ids = list.mapTo(HashSet()) { it.id }
        // Thumbnails of reports no longer there are dropped.
        thumbs.keys.retainAll(ids)
        thumbViews.keys.retainAll(ids)
        failedThumbs.retainAll(ids)
        val changed = list.map { it.id } != rows.map { it.id } || list.zip(rows).any { (x, y) -> x.comment != y.comment || x.createdAtMillis != y.createdAtMillis }
        rows = list
        if (changed) onChanged()
    }

    // ---- Views ----

    /** Forgets the views drawn last (the list was cleared). */
    fun clearViews() {
        headerView = null
        cardViews.clear()
        discardViews.clear()
    }

    /** Adds "Waiting to send · N" and the cards to [body]; false (nothing added) when nothing waits. */
    fun addTo(body: LinearLayout): Boolean {
        clearViews()
        thumbViews.clear()
        if (rows.isEmpty()) return false
        val ctx = context
        val header = TextView(ctx).apply {
            text = ctx.getString(R.string.pintiv_waiting_header, rows.size)
            contentDescription = ctx.getString(R.string.pintiv_waiting_header_spoken, rows.size)
            style(Type.LABEL_LARGE, palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            setPadding(ctx.dp(4), 0, ctx.dp(4), 0)
        }
        headerView = header
        body.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = ctx.dp(4)
        })
        val now = System.currentTimeMillis()
        for ((i, r) in rows.withIndex()) {
            val c = card(r, now)
            cardViews.add(c)
            body.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (i == 0) ctx.dp(10) else ctx.dp(12)
            })
        }
        return true
    }

    /** "Sent", above the server's list when reports wait. */
    fun sentHeader(): View = TextView(context).apply {
        setText(R.string.pintiv_sent_header)
        style(Type.LABEL_LARGE, palette.onSurfaceVariant)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        setPadding(context.dp(4), context.dp(20), context.dp(4), context.dp(2))
    }

    private fun card(r: SavedReport, now: Long): View {
        val ctx = context
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            // The bottom row's 48 dp Discard makes the bottom space itself.
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), 0)
            background = rounded(palette.card, ctx.dpF(16f))
        }
        if (r.hasScreenshot) {
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(palette.row, ctx.dpF(8f), palette.rowBorder, 1)
                clipToOutline = true
                contentDescription = ctx.getString(R.string.pintiv_my_feedback_thumbnail)
            }
            card.addView(img, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(72)).apply {
                marginEnd = ctx.dp(12)
                bottomMargin = ctx.dp(12)
            })
            thumbViews[r.id] = img
            val cached = thumbs[r.id]
            if (cached != null) img.setImageBitmap(cached) else loadThumbnail(r.id)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // The chip and the age, read as one.
        val (ageShown, ageSpoken) = SavedAges.age(ctx, r.createdAtMillis, now)
        val chipText = ctx.getString(R.string.pintiv_waiting_chip)
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = "$chipText, $ageSpoken"
            if (Build.VERSION.SDK_INT >= 28) isScreenReaderFocusable = true else isFocusable = true
        }
        val chip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(ChipColors.blend(palette.onSurfaceVariant, 0.12, palette.card), ctx.dpF(6f))
            setPadding(ctx.dp(8), ctx.dp(2), ctx.dp(8), ctx.dp(2))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        chip.addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(ctx, Icon.CLOUD_OFF, 14f, palette.onSurfaceVariant))
            scaleType = ImageView.ScaleType.CENTER
        }, LinearLayout.LayoutParams(ctx.dp(14), ctx.dp(14)).apply { marginEnd = ctx.dp(4) })
        chip.addView(TextView(ctx).apply {
            text = chipText
            style(Type.LABEL_MEDIUM, palette.onSurfaceVariant)
        })
        top.addView(chip)
        top.addView(TextView(ctx).apply {
            text = ageShown
            style(Type.BODY_SMALL, palette.onSurfaceVariant)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        col.addView(top)

        col.addView(TextView(ctx).apply {
            text = r.comment
            style(Type.BODY_MEDIUM, palette.onSurface)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })

        val bottom = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bottom.addView(TextView(ctx).apply {
            // Online (a report saved while the server was busy): it sends in a little while.
            setText(if (Connectivity.isOffline) R.string.pintiv_sends_when_online else R.string.pintiv_sends_later)
            style(Type.BODY_SMALL, palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = ctx.dp(4) })
        val discard = TextView(ctx).apply {
            setText(R.string.pintiv_discard_saved)
            contentDescription = ctx.getString(R.string.pintiv_discard_saved_description)
            style(Type.LABEL_LARGE, palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            minimumHeight = ctx.dp(48)
            minWidth = ctx.dp(48)
            minimumWidth = ctx.dp(48)
            setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, ctx.dpF(24f)), palette.ripple)
            val id = r.id
            setOnClickListener { safely("saved report discard") { askDiscard(id) } }
        }
        discardViews.add(discard)
        // The text lines up with the card's padding; its touch area reaches into it.
        bottom.addView(discard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = -ctx.dp(12)
        })
        col.clipChildren = false
        card.clipChildren = false
        col.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = -ctx.dp(8)
        })
        card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    // ---- Thumbnails ----

    private fun loadThumbnail(id: String) {
        if (!active || id in decoding || id in failedThumbs || thumbs.size + decoding.size >= MAX_THUMBS) return
        val a = access() ?: return
        decoding.add(id)
        val s = session
        try {
            a.screenshot(id) { bytes ->
                safely("saved thumbnail") {
                    if (!active || s != session) return@screenshot
                    if (bytes == null) {
                        decoding.remove(id)
                        failedThumbs.add(id)
                        return@screenshot
                    }
                    val posted = FeedbackFlow.offMainPosted(Runnable {
                        val bmp = decode(bytes)
                        FeedbackFlow.onMain(Runnable { decoded(id, bmp, s) })
                    })
                    if (!posted) decoding.remove(id)
                }
            }
        } catch (_: Throwable) {
            decoding.remove(id)
        }
    }

    private fun decoded(id: String, bmp: Bitmap?, s: Int) {
        if (!active || s != session) return
        decoding.remove(id)
        if (bmp == null) {
            failedThumbs.add(id)
            return
        }
        if (rows.none { it.id == id }) return
        thumbs[id] = bmp
        thumbViews[id]?.setImageBitmap(bmp)
    }

    /** Small: the longer side under twice [THUMB_MAX_PX]. Worker thread. */
    private fun decode(bytes: ByteArray): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w > 8 * h || h > 8 * w) {
            null
        } else {
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= THUMB_MAX_PX) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    } catch (_: Throwable) {
        null
    }

    // ---- Discard ----

    /**
     * "Discard this feedback?" with "It hasn't been sent.", Cancel and Discard: a Material 3 dialog card over a scrim
     * inside the sheet's window (as the strip's own "Discard this feedback?" in feedback mode), light or dark as the
     * sheet.
     */
    private fun askDiscard(id: String) {
        if (!active || confirm != null) return
        val ctx = context
        val dark = Color.luminance(palette.surface) < 0.5f
        val scrim = FrameLayout(ctx).apply {
            setBackgroundColor(Color.argb(82, 0, 0, 0))
            isClickable = true
            setOnClickListener { safely("saved discard cancel") { closeConfirm() } }
            translationZ = ctx.dpF(32f)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(if (dark) palette.card else palette.surface, ctx.dpF(28f))
            setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(16))
            elevation = ctx.dpF(6f)
            isClickable = true
            if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = ctx.getString(R.string.pintiv_discard_saved_title)
        }
        box.addView(TextView(ctx).apply {
            setText(R.string.pintiv_discard_saved_title)
            style(Type.HEADLINE_SMALL, palette.onSurface)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ctx.dp(16) })
        box.addView(TextView(ctx).apply {
            setText(R.string.pintiv_discard_saved_message)
            style(Type.BODY_MEDIUM, palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ctx.dp(24) })
        val buttons = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancel = dialogButton(R.string.pintiv_discard_saved_cancel) { closeConfirm() }
        val discard = dialogButton(R.string.pintiv_discard_saved) {
            closeConfirm()
            discardNow(id)
        }
        buttons.addView(cancel)
        buttons.addView(discard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        box.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val hostW = overlayHost.width.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels
        scrim.addView(box, FrameLayout.LayoutParams(minOf(ctx.dp(312), hostW - ctx.dp(48)).coerceAtLeast(ctx.dp(240)), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        // Modal for TalkBack too: the sheet is hidden from it while the question shows.
        hiddenForConfirm = (0 until overlayHost.childCount).map { overlayHost.getChildAt(it) }
            .filter { it.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
            .map { it to it.importantForAccessibility }
        for ((v, _) in hiddenForConfirm) v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        confirm = scrim
        confirmCancel = cancel
        confirmDiscard = discard
        overlayHost.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        box.post { safely("saved discard a11y") { box.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED) } }
    }

    private fun dialogButton(textRes: Int, onClick: () -> Unit): View = TextView(context).apply {
        setText(textRes)
        style(Type.LABEL_LARGE, palette.accent)
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        minimumHeight = context.dp(48)
        minWidth = context.dp(64)
        minimumWidth = context.dp(64)
        setPadding(context.dp(12), 0, context.dp(12), 0)
        isClickable = true
        isFocusable = true
        background = ripple(null, rounded(Color.BLACK, context.dpF(20f)), palette.ripple)
        setOnClickListener { safely("saved discard answer") { onClick() } }
    }

    /** Closes "Discard this feedback?"; true when it was open (back closes it first). */
    fun closeConfirm(): Boolean {
        val c = confirm ?: return false
        confirm = null
        confirmCancel = null
        confirmDiscard = null
        for ((v, mode) in hiddenForConfirm) v.importantForAccessibility = mode
        hiddenForConfirm = emptyList()
        try {
            overlayHost.removeView(c)
        } catch (_: Throwable) {
        }
        return true
    }

    /** The card goes at once; the outbox deletes the files. When it couldn't (or a load was dropped), it reloads. */
    private fun discardNow(id: String) {
        if (!active) return
        val a = access() ?: return
        val dropped = loadingNow
        generation++
        loadingNow = false
        thumbs.remove(id)
        thumbViews.remove(id)
        rows = rows.filterNot { it.id == id }
        onChanged()
        val s = session
        try {
            a.discard(id) { ok ->
                safely("saved report discarded") {
                    if (active && s == session && (!ok || dropped)) reload()
                }
            }
        } catch (_: Throwable) {
            reload()
        }
    }

    // ---- Debug API ----

    /** The saved cards on screen now. */
    val cardsShown: Int get() = cardViews.count { it.parent != null && it.isShown }

    /** "Waiting to send · N" as shown, or null. */
    val headerText: String? get() = headerView?.takeIf { it.parent != null }?.text?.toString()

    /** Whether "Discard this feedback?" shows. */
    val isConfirmShowing: Boolean get() = confirm != null

    /** The [index]th card's Discard (newest first). */
    fun discardButton(index: Int): View? = discardViews.getOrNull(index)?.takeIf { it.parent != null }

    /** The question's buttons. */
    fun confirmButton(discard: Boolean): View? = if (discard) confirmDiscard else confirmCancel

    private companion object {
        const val MAX_THUMBS = 20

        /** The thumbnail's decoded longer side stays under twice this (a 72 dp tall image). */
        const val THUMB_MAX_PX = 216
    }
}
