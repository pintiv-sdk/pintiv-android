package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivTheme
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// My feedback: the person's own feedback, newest first, with its status or fix, the
// team's replies and a new-reply marker. Pure logic first (unit-tested), then the sheet.

/** App versions as numeric dot parts ("2.10.1"); anything else can't be compared (never called older). */
internal object AppVersion {
    private const val MAX_PARTS = 8
    private const val MAX_DIGITS = 9

    fun parts(v: String?): List<Int>? {
        // A pre-release or build suffix ("2.4.1-beta", "0.0.1-spike", "1.2+5") compares as its numeric part.
        val t = v?.trim()?.substringBefore('-')?.substringBefore('+') ?: return null
        if (t.isEmpty() || t.length > MAX_PARTS * (MAX_DIGITS + 1)) return null
        val pieces = t.split('.')
        if (pieces.size > MAX_PARTS) return null
        return pieces.map { p ->
            if (p.isEmpty() || p.length > MAX_DIGITS || !p.all { it in '0'..'9' }) return null
            p.toInt()
        }
    }

    /**
     * Whether [running] is older than [shipped] (missing parts are 0). With equal numbers, a pre-release ("2.1-beta")
     * comes before its release ("2.1"), as in SemVer; build metadata ("+5") is ignored. False when either can't be read.
     */
    fun isOlder(running: String?, shipped: String?): Boolean {
        val a = parts(running) ?: return false
        val b = parts(shipped) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x < y
        }
        return isPreRelease(running) && !isPreRelease(shipped)
    }

    private fun isPreRelease(v: String?): Boolean = v?.trim()?.substringBefore('+')?.contains('-') == true
}

/** What one card shows. */
internal data class MyFeedbackRow(
    val preview: String,
    /** "Fixed in X" for a shipped fix, else the status's name, else null. */
    val chip: Chip?,
    /** Beside the chip: the fix's day for a shipped fix with a date, else the item's age; null when unknown. */
    val date: String?,
    val summary: Summary?,
    val thumbnailUrl: String?,
    val hasNewReply: Boolean,
) {
    sealed class Chip {
        data class Status(val status: PinStatus) : Chip()
        data class Fixed(val version: String) : Chip()
    }

    sealed class Summary {
        /** "● N new reply from the team"; null count: "New reply from the team". */
        data class NewReplies(val count: Int?) : Summary()
        object UpdateTheApp : Summary()
        data class Upvotes(val count: Int) : Summary()
    }

    companion object {
        /** The summary line is the first that holds: new team replies, a fix in a later version than this one, upvotes. */
        fun of(item: MyFeedbackEntry, statuses: List<PinStatus>, runningVersion: String?, nowMillis: Long, words: Words): MyFeedbackRow {
            val shipped = item.shippedVersion?.trim()?.takeIf { it.isNotEmpty() }
            val chip: Chip?
            val date: String?
            var olderThanFix = false
            if (shipped != null) {
                chip = Chip.Fixed(shipped)
                olderThanFix = AppVersion.isOlder(runningVersion, shipped)
                date = item.fixedAtMillis?.let { MyFeedbackDates.day(it, nowMillis) } ?: item.createdAtMillis?.let { MyFeedbackDates.age(it, nowMillis, words) }
            } else {
                chip = statuses.firstOrNull { it.id == item.statusId }?.let { Chip.Status(it) }
                date = item.createdAtMillis?.let { MyFeedbackDates.age(it, nowMillis, words) }
            }
            val upvotes = item.upvoteCount ?: 0
            val summary = when {
                item.hasNewReply -> Summary.NewReplies(item.newReplyCount?.takeIf { it > 0 })
                olderThanFix -> Summary.UpdateTheApp
                upvotes > 0 -> Summary.Upvotes(upvotes)
                else -> null
            }
            return MyFeedbackRow(item.preview, chip, date, summary, item.thumbnailUrl, item.hasNewReply)
        }

        /** The chooser's pill: the new team replies in all items ("1 reply", "N replies"), or null when none. */
        fun newReplies(items: List<MyFeedbackEntry>): Int {
            var n = 0L
            for (i in items) if (i.hasNewReply) n += (i.newReplyCount?.takeIf { it > 0 } ?: 1)
            return n.coerceAtMost(999).toInt()
        }
    }
}

/** My feedback's words (from string resources in the app, plain in tests). */
internal interface Words {
    fun justNow(): String
    fun minutes(n: Int): String
    fun hours(n: Int): String
    fun days(n: Int): String
    fun weeks(n: Int): String
}

internal object MyFeedbackDates {
    /** "just now", "5 min ago", "3 hours ago", "2 days ago", "last week", "3 weeks ago"; older: the day. */
    fun age(millis: Long, now: Long, w: Words): String {
        val s = (now - millis) / 1000
        return when {
            s < 60 -> w.justNow()
            s < 3600 -> w.minutes((s / 60).toInt())
            s < 86_400 -> w.hours((s / 3600).toInt())
            s < 7 * 86_400 -> w.days((s / 86_400).toInt())
            s < 35 * 86_400 -> w.weeks((s / (7 * 86_400)).toInt())
            else -> day(millis, now)
        }
    }

    /** "Nov 28", with the year when it isn't this year's ("Nov 28, 2025"). */
    fun day(millis: Long, now: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = millis }
        val n = Calendar.getInstance().apply { timeInMillis = now }
        val pattern = if (c.get(Calendar.YEAR) == n.get(Calendar.YEAR)) "MMM d" else "MMM d, yyyy"
        return SimpleDateFormat(pattern, Locale.US).format(Date(millis))
    }
}

internal class ResourceWords(private val c: Context) : Words {
    override fun justNow() = c.getString(R.string.pintiv_my_feedback_just_now)
    override fun minutes(n: Int) = c.getString(R.string.pintiv_my_feedback_minutes, n)
    override fun hours(n: Int) = if (n == 1) c.getString(R.string.pintiv_my_feedback_hours_one) else c.getString(R.string.pintiv_my_feedback_hours, n)
    override fun days(n: Int) = if (n == 1) c.getString(R.string.pintiv_my_feedback_days_one) else c.getString(R.string.pintiv_my_feedback_days, n)
    override fun weeks(n: Int) = if (n == 1) c.getString(R.string.pintiv_my_feedback_weeks_one) else c.getString(R.string.pintiv_my_feedback_weeks, n)
}

/** The pill's text for [n] new replies, or null for none. */
internal fun replyPill(c: Context, n: Int): String? = when {
    n <= 0 -> null
    n == 1 -> c.getString(R.string.pintiv_my_feedback_pill_one)
    else -> c.getString(R.string.pintiv_my_feedback_pill, n)
}

/**
 * The My feedback sheet: a half-height sheet with × top right, a compact card per item, and "Powered by
 * pintiv" at the bottom. Tapping a card opens its thread (‹ back to the list) and marks it seen. In its own dialog
 * window, excluded from capture. Main thread; every network answer is checked against the sheet still being open.
 */
internal class MyFeedbackDialog(
    activity: Activity,
    private val theme: PintivTheme,
    private val palette: ChooserPalette,
    private val features: FeaturesSetup,
    private val runningVersion: () -> String?,
    private val emit: (PintivEvent) -> Unit,
    private val onClosed: () -> Unit,
    /** An event with its properties (`feedbackRestored`'s `from`). */
    private val emitWith: (PintivEvent, dev.pintiv.feedback.PintivEventProperties) -> Unit = { e, _ -> emit(e) },
) : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {
    private val hostAppearance = HostBars.read(activity)
    private var finished = false
    val root: ChooserRoot = ChooserRoot(activity, palette, ::closeByUser)
    private val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var items: List<MyFeedbackEntry> = emptyList()
    private val thumbs = LinkedHashMap<String, Bitmap>()
    private var openThread: String? = null
        set(value) {
            field = value
            // "Powered by pintiv" is never on a thread: only under the list.
            footer?.visibility = if (value == null) View.VISIBLE else View.GONE
        }

    /** The footer, when the config keeps it on. */
    private var footer: View? = null
    private var generation = 0

    /** The server's list: loading, failed, or loaded into [items]. */
    private enum class ServerState { LOADING, FAILED, LOADED }

    private var server = ServerState.LOADING

    /** The server's cards drawn last, in order (the debug API's "myFeedbackItem<N>"). */
    private val itemViews = ArrayList<View>()

    /** What you archived (`?archived=true`), newest archived first; empty until it loads. */
    private var archivedItems: List<MyFeedbackEntry> = emptyList()

    /** Whether the Archived page shows (its ← goes back to the list). */
    private var archivedOpen = false

    /** "Archived (n) ›" at the end of the list, and the Archived page's Restore buttons (debug API). */
    private var archivedRow: View? = null
    private val restoreViews = ArrayList<View>()

    /** Restores waiting for the server (each item's Restore goes once). */
    private val restoring = HashSet<String>()

    /** Items whose last Restore failed: "Couldn't restore. Try again." under them, until the next try. */
    private val restoreFailed = HashSet<String>()
    private var archivedGeneration = 0

    /** The reports saved offline, above the server's list. */
    private val saved = SavedReportsSection(activity, palette, root) {
        if (!finished && openThread == null) render()
    }

    init {
        setCancelable(false)
        setCanceledOnTouchOutside(false)
        root.content.setPadding(activity.dp(16), 0, activity.dp(16), activity.dp(8))
        root.content.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (features.poweredBy) {
            root.content.addView(PoweredByFooter(activity, palette.onSurfaceVariant, palette.onSurface, Color.luminance(palette.surface) < 0.5f, palette.ripple) {
                PoweredBy.open(root, emit)
            }.also { footer = it }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = activity.dp(4)
            })
        }
        // Half the screen at least, growing with the list up to the chooser's own cap.
        body.minimumHeight = (activity.resources.displayMetrics.heightPixels * 0.42f).toInt()
        showLoading()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        safely("my feedback dialog create") {
            setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val w = window ?: return@safely
            OverlayWindow.configure(w, hostAppearance)
            try {
                w.setTitle(context.getString(R.string.pintiv_my_feedback_title))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStart() {
        super.onStart()
        safely("my feedback dialog start") {
            root.animateIn()
            safely("saved reports start") { saved.start() }
            load()
        }
    }

    @Deprecated("Dialog back handling")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        safely("my feedback back") {
            when {
                saved.closeConfirm() -> Unit
                openThread != null -> showList()
                archivedOpen -> showList()
                else -> closeByUser()
            }
        }
    }

    fun closeByUser() {
        if (finished) return
        finished = true
        generation++
        root.animateOut { closeWindow() }
    }

    fun closeQuietly() {
        finished = true
        generation++
        closeWindow()
    }

    private fun closeWindow() {
        try {
            if (isShowing) dismiss()
        } catch (_: Throwable) {
        }
        for (b in thumbs.values) {
            try {
                b.recycle()
            } catch (_: Throwable) {
            }
        }
        thumbs.clear()
        safely("saved reports stop") { saved.stop() }
        safely("my feedback closed") { onClosed() }
    }

    private fun load() {
        val gen = ++generation
        loadArchived()
        showLoading()
        try {
            FeaturesEnvironment.client.myFeedback { answer ->
                if (finished || gen != generation) return@myFeedback
                when (answer) {
                    is PinsAnswer.Ok -> {
                        items = answer.value
                        showList()
                    }
                    is PinsAnswer.Failed -> showFailure()
                }
            }
        } catch (_: Throwable) {
            showFailure()
        }
    }

    /** Your archived list, for "Archived (n) ›" and its page. A failure shows no row (nothing archived, as far as it knows). */
    private fun loadArchived() {
        val gen = ++archivedGeneration
        try {
            FeaturesEnvironment.client.archivedFeedback { answer ->
                if (finished || gen != archivedGeneration) return@archivedFeedback
                archivedItems = (answer as? PinsAnswer.Ok)?.value.orEmpty()
                when {
                    archivedOpen -> showArchived()
                    openThread == null && server == ServerState.LOADED -> render()
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---- Pages ----

    private fun header(title: String, back: Boolean): View {
        val ctx = context
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (back) {
            row.addView(ImageView(ctx).apply {
                setImageDrawable(IconDrawable(ctx, Icon.CHEVRON, 7.4f, palette.onSurface).apply { isAutoMirrored = true })
                rotation = 180f
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = ctx.getString(R.string.pintiv_my_feedback_back)
                isClickable = true
                isFocusable = true
                background = ripple(null, rounded(Color.BLACK, ctx.dpF(24f)), palette.ripple)
                setOnClickListener { safely("my feedback header back") { showList() } }
            }, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        }
        row.addView(TextView(ctx).apply {
            text = title
            style(Type.TITLE_LARGE, palette.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            setPadding(if (back) 0 else ctx.dp(8), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(ctx, Icon.CLOSE, 12f, palette.onSurface))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = ctx.getString(R.string.pintiv_my_feedback_close)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, ctx.dpF(24f)), palette.ripple)
            setOnClickListener { safely("my feedback header close") { closeByUser() } }
        }, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        return row
    }

    private fun showLoading() {
        server = ServerState.LOADING
        render()
    }

    private fun showFailure() {
        server = ServerState.FAILED
        render()
    }

    /**
     * The list page: the reports saved offline first ("Waiting to send · N" and their cards), then the server's
     * state; with saved reports, the server's cards come under "Sent" and an empty server list shows nothing.
     */
    private fun render() {
        clearBody()
        body.addView(header(context.getString(R.string.pintiv_my_feedback_title), back = false))
        val withSaved = saved.addTo(body)
        when (server) {
            ServerState.LOADING -> addLoading(if (withSaved) 60 else 160)
            ServerState.FAILED -> addFailure()
            ServerState.LOADED -> addItems(withSaved)
        }
    }

    private fun clearBody() {
        body.removeAllViews()
        itemViews.clear()
        restoreViews.clear()
        archivedRow = null
        saved.clearViews()
    }

    private fun addLoading(heightDp: Int) {
        body.addView(FrameLayout(context).apply {
            addView(SpinnerView(context, palette.accent), FrameLayout.LayoutParams(context.dp(32), context.dp(32), Gravity.CENTER))
            contentDescription = context.getString(R.string.pintiv_my_feedback_loading)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(heightDp)))
    }

    private fun addFailure() {
        body.addView(message(R.string.pintiv_my_feedback_failed))
        body.addView(TextView(context).apply {
            setText(R.string.pintiv_my_feedback_try_again)
            style(Type.LABEL_LARGE, palette.accent)
            gravity = Gravity.CENTER
            minHeight = context.dp(48)
            setPadding(context.dp(16), 0, context.dp(16), 0)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, context.dpF(24f)), palette.ripple)
            setOnClickListener { safely("my feedback retry") { load() } }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
    }

    private fun message(res: Int): View = TextView(context).apply {
        setText(res)
        style(Type.BODY_MEDIUM, palette.onSurfaceVariant)
        gravity = Gravity.CENTER
        setPadding(context.dp(16), context.dp(32), context.dp(16), context.dp(16))
    }

    private fun showList() {
        openThread = null
        archivedOpen = false
        server = ServerState.LOADED
        render()
    }

    private fun addItems(withSaved: Boolean) {
        addItemCards(withSaved)
        addArchivedRow()
    }

    /** "Archived (n) ›" ends the list when anything is archived. */
    private fun addArchivedRow() {
        val n = archivedItems.size
        if (n == 0) return
        val ctx = context
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(48)
            setPadding(ctx.dp(16), 0, ctx.dp(12), 0)
            background = ripple(rounded(palette.card, ctx.dpF(16f)), rounded(Color.BLACK, ctx.dpF(16f)), palette.ripple)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("my feedback archived") { showArchived() } }
        }
        row.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.pintiv_my_feedback_archived_row, n)
            style(Type.LABEL_LARGE, palette.onSurface)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(ctx, Icon.CHEVRON, 6f, palette.onSurfaceVariant).apply { isAutoMirrored = true })
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(ctx.dp(24), ctx.dp(24)))
        archivedRow = row
        body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(12) })
    }

    /**
     * The Archived page (Material's up arrow): "← Archived", the note with the plan's period, and each
     * item with Archived and its date, "On your list until …" and Restore.
     */
    private fun showArchived() {
        if (finished) return
        openThread = null
        archivedOpen = true
        clearBody()
        val ctx = context
        body.addView(archivedHeader())
        OwnActions.keptDays(archivedItems)?.let { days ->
            body.addView(TextView(ctx).apply {
                text = ctx.getString(R.string.pintiv_my_feedback_archived_note, days)
                style(Type.BODY_SMALL, palette.onSurfaceVariant)
                setPadding(ctx.dp(8), 0, ctx.dp(8), ctx.dp(4))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        if (archivedItems.isEmpty()) {
            body.addView(message(R.string.pintiv_my_feedback_empty))
            return
        }
        val now = System.currentTimeMillis()
        for (item in archivedItems) {
            body.addView(archivedCard(item, now), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(8)
            })
        }
    }

    private fun archivedHeader(): View {
        val ctx = context
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(ctx, Icon.ARROW_BACK, 16f, palette.onSurface).apply { isAutoMirrored = true })
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = ctx.getString(R.string.pintiv_my_feedback_back)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, ctx.dpF(24f)), palette.ripple)
            setOnClickListener { safely("my feedback archived back") { showList() } }
        }, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        row.addView(TextView(ctx).apply {
            setText(R.string.pintiv_my_feedback_archived_title)
            style(Type.TITLE_LARGE, palette.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(ctx, Icon.CLOSE, 12f, palette.onSurface))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = ctx.getString(R.string.pintiv_my_feedback_close)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, ctx.dpF(24f)), palette.ripple)
            setOnClickListener { safely("my feedback archived close") { closeByUser() } }
        }, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        return row
    }

    /** One archived item: the thumbnail, Archived and its date, the comment, "On your list until …" and Restore. */
    private fun archivedCard(item: MyFeedbackEntry, now: Long): View {
        val ctx = context
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(4))
            background = rounded(palette.card, ctx.dpF(16f))
        }
        val url = item.thumbnailUrl
        val img = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(palette.rowBorder, ctx.dpF(8f))
            clipToOutline = true
            if (url != null) contentDescription = ctx.getString(R.string.pintiv_my_feedback_thumbnail) else importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        card.addView(img, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(84)).apply { marginEnd = ctx.dp(12) })
        if (url != null) {
            val cached = thumbs[url]
            if (cached != null) img.setImageBitmap(cached) else loadThumbnail(url, img)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(chipView(ctx.getString(R.string.pintiv_my_feedback_archived_chip), palette.onSurfaceVariant))
        item.archivedAtMillis?.let { at ->
            top.addView(TextView(ctx).apply {
                text = MyFeedbackDates.day(at, now)
                style(Type.BODY_SMALL, palette.onSurfaceVariant)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        }
        col.addView(top)
        col.addView(TextView(ctx).apply {
            text = item.preview
            style(Type.BODY_MEDIUM, palette.onSurface)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })
        val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        actions.addView(TextView(ctx).apply {
            text = item.listUntilMillis?.let { ctx.getString(R.string.pintiv_my_feedback_list_until, MyFeedbackDates.day(it, now)) } ?: ""
            style(Type.BODY_SMALL, palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val restore = TextView(ctx).apply {
            setText(R.string.pintiv_my_feedback_restore)
            style(Type.LABEL_LARGE, palette.accent)
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            minWidth = ctx.dp(48)
            setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
            isClickable = true
            isFocusable = true
            isEnabled = item.id !in restoring
            alpha = if (isEnabled) 1f else 0.5f
            contentDescription = ctx.getString(R.string.pintiv_my_feedback_restore_description)
            background = ripple(null, rounded(Color.BLACK, ctx.dpF(20f)), palette.ripple)
            setOnClickListener { safely("my feedback restore") { restore(item) } }
        }
        restoreViews.add(restore)
        actions.addView(restore)
        col.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (item.id in restoreFailed) {
            col.addView(TextView(ctx).apply {
                setText(R.string.pintiv_restore_failed)
                style(Type.BODY_SMALL, deleteRed(palette.card))
                // Announced once when it fails (announceRestoreFailed), not again on each redraw of the list.
                tag = "restoreFailed"
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ctx.dp(8) })
        }
        card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    /** Restore: back in My feedback (and on your pins). The item leaves the archived list once the server took it. */
    private fun restore(item: MyFeedbackEntry) {
        if (finished || !restoring.add(item.id)) return
        restoreFailed.remove(item.id)
        if (archivedOpen) showArchived()
        val gen = generation
        try {
            FeaturesEnvironment.upvoter().archive(item.id, false, OwnActions.FROM_MY_FEEDBACK) { answer ->
                restoring.remove(item.id)
                if (finished || gen != generation) return@archive
                if (answer is PinsAnswer.Ok) {
                    emitWith(PintivEvent.FEEDBACK_RESTORED, dev.pintiv.feedback.PintivEventProperties(from = OwnActions.FROM_MY_FEEDBACK))
                    archivedItems = OwnActions.afterRestore(archivedItems, item.id)
                    // My feedback is asked again in the background, so the item is back in the list there.
                    reloadQuietly()
                } else {
                    // Any failure, or no connection: the item stays, with the line under it.
                    restoreFailed.add(item.id)
                    announceRestoreFailed()
                }
                if (archivedOpen) showArchived()
            }
        } catch (_: Throwable) {
            restoring.remove(item.id)
            restoreFailed.add(item.id)
            announceRestoreFailed()
            if (archivedOpen) showArchived()
        }
    }

    private fun announceRestoreFailed() {
        safely("my feedback restore failed a11y") { body.announceForAccessibility(context.getString(R.string.pintiv_restore_failed)) }
    }

    /** The list again, without the spinner (after a Restore). */
    private fun reloadQuietly() {
        val gen = generation
        try {
            FeaturesEnvironment.client.myFeedback { answer ->
                if (finished || gen != generation) return@myFeedback
                if (answer is PinsAnswer.Ok) {
                    items = answer.value
                    if (!archivedOpen && openThread == null) render()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun addItemCards(withSaved: Boolean) {
        if (items.isEmpty() && withSaved) return
        if (items.isEmpty()) {
            body.addView(TextView(context).apply {
                setText(R.string.pintiv_my_feedback_empty_title)
                style(Type.BODY_LARGE, palette.onSurface)
                gravity = Gravity.CENTER
                setPadding(0, context.dp(32), 0, 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(message(R.string.pintiv_my_feedback_empty))
            return
        }
        val words = ResourceWords(context)
        val now = System.currentTimeMillis()
        if (withSaved) body.addView(saved.sentHeader(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        for ((i, item) in items.withIndex()) {
            val row = MyFeedbackRow.of(item, features.statuses, runningVersion(), now, words)
            body.addView(card(item, row).also { itemViews.add(it) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (i == 0) context.dp(8) else context.dp(8)
            })
        }
    }

    /** One compact card: the thumbnail (when the API gives one), the chip and date, the comment, the summary line. */
    private fun card(item: MyFeedbackEntry, row: MyFeedbackRow): View {
        val ctx = context
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
            // Filled, no border (as iOS): the sheet's container color.
            background = ripple(rounded(palette.card, ctx.dpF(16f)), rounded(Color.BLACK, ctx.dpF(16f)), palette.ripple)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("my feedback item") { openItem(item) } }
        }
        // The person's own screenshot on the left; an item without one keeps a same-size placeholder.
        val url = row.thumbnailUrl
        val img = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(palette.rowBorder, ctx.dpF(8f))
            clipToOutline = true
            if (url != null) {
                contentDescription = ctx.getString(R.string.pintiv_my_feedback_thumbnail)
            } else {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }
        card.addView(img, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(84)).apply { marginEnd = ctx.dp(12) })
        if (url != null) {
            val cached = thumbs[url]
            if (cached != null) img.setImageBitmap(cached) else loadThumbnail(url, img)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        when (val chip = row.chip) {
            is MyFeedbackRow.Chip.Fixed -> top.addView(chipView(ctx.getString(R.string.pintiv_my_feedback_fixed_in, chip.version), palette.accent))
            is MyFeedbackRow.Chip.Status -> top.addView(chipView(chip.status.name, chip.status.color ?: palette.onSurfaceVariant))
            null -> Unit
        }
        row.date?.let { d ->
            top.addView(TextView(ctx).apply {
                text = d
                style(Type.BODY_SMALL, palette.onSurfaceVariant)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = if (row.chip != null) ctx.dp(8) else 0 })
        }
        col.addView(top)
        col.addView(TextView(ctx).apply {
            text = row.preview
            style(Type.BODY_MEDIUM, palette.onSurface)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })
        summaryText(row.summary)?.let { s ->
            col.addView(TextView(ctx).apply {
                text = s
                style(Type.LABEL_MEDIUM, palette.accent)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })
        }
        card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    private fun summaryText(s: MyFeedbackRow.Summary?): String? = when (s) {
        is MyFeedbackRow.Summary.NewReplies -> "● " + when (val n = s.count) {
            null -> context.getString(R.string.pintiv_my_feedback_new_reply)
            1 -> context.getString(R.string.pintiv_my_feedback_new_replies_one)
            else -> context.getString(R.string.pintiv_my_feedback_new_replies, n)
        }
        MyFeedbackRow.Summary.UpdateTheApp -> context.getString(R.string.pintiv_my_feedback_update_app)
        is MyFeedbackRow.Summary.Upvotes -> "▲ " + if (s.count == 1) {
            context.getString(R.string.pintiv_my_feedback_upvotes_one)
        } else {
            context.getString(R.string.pintiv_my_feedback_upvotes, s.count)
        }
        null -> null
    }

    /** A chip: its color at 12% over the card, and text in its color made readable on that fill (4.5:1 at least). */
    private fun chipView(text: String, color: Int): View = TextView(context).apply {
        this.text = text
        val c = ChipColors.of(color, palette.card)
        style(Type.LABEL_MEDIUM, c.text)
        background = rounded(c.fill, context.dpF(8f))
        setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
    }

    /** A thumbnail from the API's own server (checked again by the network layer), decoded small, off the main thread. */
    private val loading = HashMap<String, ImageView>()

    /** Thumbnails that failed (download or decode): not asked again while the sheet is open. */
    private val failed = HashSet<String>()

    private fun loadThumbnail(url: String, into: ImageView) {
        // One fetch per URL at a time (a list redrawn after a thread rebinds the view), and none past the cap.
        if (loading.containsKey(url)) {
            loading[url] = into
            return
        }
        if (url in failed || thumbs.size + loading.size >= MAX_THUMBS) return
        loading[url] = into
        val gen = generation
        try {
            FeaturesEnvironment.client.thumbnail(url) { bytes ->
                if (bytes == null || finished || gen != generation) {
                    loading.remove(url)
                    if (bytes == null) failed.add(url)
                    return@thumbnail
                }
                FeedbackFlow.offMain(Runnable {
                    val bmp = try {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        val w = bounds.outWidth
                        val h = bounds.outHeight
                        // A thumbnail, not a poster: no empty or extreme images, and the longer side decides the scale.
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
                    FeedbackFlow.onMain(Runnable {
                        val target = loading.remove(url) ?: into
                        if (bmp == null) {
                            failed.add(url)
                            return@Runnable
                        }
                        if (finished || gen != generation || thumbs.size >= MAX_THUMBS) {
                            bmp.recycle()
                            return@Runnable
                        }
                        thumbs[url] = bmp
                        target.setImageBitmap(bmp)
                    })
                })
            }
        } catch (_: Throwable) {
            loading.remove(url)
        }
    }

    private fun openItem(item: MyFeedbackEntry) {
        if (finished) return
        emit(PintivEvent.MY_FEEDBACK_ITEM_OPENED)
        openThread = item.id
        // Opened items are marked seen (here at once; on the server too).
        if (item.hasNewReply) {
            items = items.map { if (it.id == item.id) it.copy(hasNewReply = false, newReplyCount = 0) else it }
            try {
                FeaturesEnvironment.client.seen(item.id) { }
            } catch (_: Throwable) {
            }
        }
        clearBody()
        body.addView(header(context.getString(R.string.pintiv_my_feedback_title), back = true))
        body.addView(FrameLayout(context).apply {
            addView(SpinnerView(context, palette.accent), FrameLayout.LayoutParams(context.dp(32), context.dp(32), Gravity.CENTER))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(120)))
        val gen = generation
        try {
            FeaturesEnvironment.upvoter().thread(item.id) { answer ->
                if (finished || gen != generation || openThread != item.id) return@thread
                showThread(item, (answer as? PinsAnswer.Ok)?.value)
            }
        } catch (_: Throwable) {
            showThread(item, null)
        }
    }

    /** The thread: the comment, then the replies, oldest first (read only). */
    private fun showThread(item: MyFeedbackEntry, thread: PinThread?) {
        clearBody()
        body.addView(header(context.getString(R.string.pintiv_my_feedback_title), back = true))
        fun bubble(author: String, text: String, team: Boolean) {
            val b = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                background = rounded(if (team) palette.iconContainer else palette.card, context.dpF(12f))
            }
            b.addView(TextView(context).apply { this.text = author; style(Type.LABEL_MEDIUM, palette.onSurfaceVariant) })
            b.addView(TextView(context).apply { this.text = text; style(Type.BODY_MEDIUM, palette.onSurface) })
            body.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(8) })
        }
        val you = context.getString(R.string.pintiv_my_feedback_you)
        if (thread == null) {
            bubble(you, item.preview, false)
            body.addView(message(R.string.pintiv_my_feedback_failed))
            return
        }
        bubble(you, thread.comment, false)
        for (r in thread.replies.take(MAX_REPLIES_SHOWN)) {
            val who = when (r.author) {
                ThreadAuthor.TEAM -> context.getString(R.string.pintiv_my_feedback_team)
                ThreadAuthor.YOU -> you
                ThreadAuthor.TESTER -> context.getString(R.string.pintiv_my_feedback_tester)
            }
            bubble(who, r.text, r.author == ThreadAuthor.TEAM)
        }
    }

    /** The app's version arrived (read off the main thread): the list shows "Update the app" where it applies. */
    fun onVersionKnown() {
        if (!finished && openThread == null && server == ServerState.LOADED && items.isNotEmpty()) showList()
    }

    // ---- Debug API ----

    /** Whether the Archived page shows, and its items (debug API). */
    val isArchivedOpen: Boolean get() = !finished && archivedOpen
    val archivedCount: Int get() = archivedItems.size

    /** "Couldn't restore. Try again." under the archived items now (debug API). */
    val restoreFailuresShown: Int get() = if (finished || !archivedOpen) 0 else restoreFailed.count { id -> archivedItems.any { it.id == id } }

    /** The list's items now (debug API). */
    val itemCount: Int get() = items.size

    /** The saved-report cards on screen now; 0 on a thread or once closed. */
    val savedCardsShown: Int get() = if (finished || openThread != null) 0 else saved.cardsShown

    /** "Waiting to send · N" as shown, or null when no saved report shows. */
    val savedHeaderText: String? get() = if (finished || openThread != null) null else saved.headerText

    /** Whether "Discard this feedback?" shows. */
    val isSavedDiscardAsking: Boolean get() = !finished && saved.isConfirmShowing

    /** The on-screen center of the first (newest) saved card's Discard, or null. */
    fun firstSavedDiscardCenterOnScreen(): IntArray? = controlCenterOnScreen("myFeedbackSavedDiscard0")

    /**
     * The debug API: "myFeedbackClose", "myFeedbackItem<N>", "myFeedbackBack", "myFeedbackSavedDiscard<N>" (the Nth
     * saved card's Discard, newest first), "myFeedbackDiscardConfirm" and "myFeedbackDiscardCancel" (the question's).
     */
    fun controlCenterOnScreen(name: String): IntArray? {
        if (finished) return null
        val v: View = when {
            name == "myFeedbackClose" -> (body.getChildAt(0) as? ViewGroup)?.let { it.getChildAt(it.childCount - 1) }
            name == "myFeedbackBack" -> (body.getChildAt(0) as? ViewGroup)?.getChildAt(0)?.takeIf { openThread != null }
            name == "myFeedbackDiscardConfirm" -> saved.confirmButton(discard = true)
            name == "myFeedbackDiscardCancel" -> saved.confirmButton(discard = false)
            name.startsWith("myFeedbackSavedDiscard") ->
                name.removePrefix("myFeedbackSavedDiscard").toIntOrNull()?.let { saved.discardButton(it) }?.takeIf { openThread == null }
            name.startsWith("myFeedbackItem") -> name.removePrefix("myFeedbackItem").toIntOrNull()?.let { itemViews.getOrNull(it) }
            name == "myFeedbackArchived" -> archivedRow
            name == "myFeedbackArchivedBack" -> (body.getChildAt(0) as? ViewGroup)?.getChildAt(0)?.takeIf { archivedOpen }
            name.startsWith("myFeedbackRestore") -> name.removePrefix("myFeedbackRestore").toIntOrNull()?.let { restoreViews.getOrNull(it) }
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    private companion object {
        const val MAX_THUMBS = 20

        /** The thumbnail's decoded longer side stays under twice this (a 84 dp tall card image). */
        const val THUMB_MAX_PX = 320
        const val MAX_REPLIES_SHOWN = 200
    }
}

/** A chip's fill and text over a background: the text keeps its hue, moved toward black or white until 4.5:1. Pure. */
internal object ChipColors {
    class Pair(val fill: Int, val text: Int)

    const val MIN_CONTRAST: Double = 4.5

    fun of(color: Int, background: Int): Pair {
        val fill = blend(color, 0.12, background)
        return Pair(fill, readable(color, fill))
    }

    /** [text] itself when it reads at 4.5:1 on [fill], else mixed toward white (on a dark fill) or black until it does. */
    fun readable(text: Int, fill: Int): Int {
        if (contrast(text, fill) >= MIN_CONTRAST) return text
        // Toward whichever end reads better on this fill (the crossover is near 0.18 luminance, not 0.5).
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val toward = if (contrast(white, fill) >= contrast(black, fill)) white else black
        var t = 0.1
        while (t <= 1.0) {
            val c = blend(toward, t, text)
            if (contrast(c, fill) >= MIN_CONTRAST) return c
            t += 0.1
        }
        return toward
    }

    /** [fg] at [alpha] over [bg], opaque. */
    fun blend(fg: Int, alpha: Double, bg: Int): Int {
        fun ch(c: Int, shift: Int) = (c shr shift) and 0xFF
        fun mix(shift: Int) = Math.round(ch(fg, shift) * alpha + ch(bg, shift) * (1 - alpha)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }

    /** WCAG relative luminance. */
    fun luminance(c: Int): Double {
        fun lin(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    }

    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }
}
