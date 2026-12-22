@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.net.EmojiPickerStore

// The full emoji picker: what a reaction's + opens, as iOS's and the web's picker. A bottom
// sheet (Material 3, Android's equal of iOS's sheet): the drag handle, the search field, Frequently used, then every
// emoji by category; a search's results replace the categories. The skin tone's round swatch at the bottom left. A tap
// on an emoji picks it (the sheet closes); a swipe down on the handle, a tap on the scrim or Back closes it. What's typed
// in the search stays on the device: never sent, kept or logged (only a settled search's count of results is counted).
// The catalog is decoded off the main thread the first time it opens (EmojiPickerData); searches run off it too.

/** The picker's rows, pure (the JVM tests): the sections as headers and rows of [columns] emoji. */
internal object EmojiPickerRows {
    sealed class Row {
        data class Header(val title: String) : Row()

        /** One row of emoji: each with where a pick of it comes from (`frequent`, `picker` or `search`). */
        data class Emojis(val cells: List<Cell>) : Row()
        data class Message(val text: String) : Row()
    }

    data class Cell(val emoji: String, val name: String, val from: String)

    /** [cells] cut into rows of [columns] (at least 1). */
    fun chunk(cells: List<Cell>, columns: Int): List<Row> = cells.chunked(columns.coerceAtLeast(1)).map { Row.Emojis(it) }

    /**
     * What the sheet shows: with a query, its results (or [noneText]) under [resultsTitle]; else Frequently used (when
     * any) and each category. [catalog] null: Frequently used alone (the catalog couldn't be decoded, or is decoding).
     */
    fun rows(
        catalog: EmojiCatalog?,
        frequent: List<String>,
        tone: Int,
        query: String,
        results: List<Int>?,
        columns: Int,
        titles: Titles,
    ): List<Row> {
        val out = ArrayList<Row>()
        if (query.isNotBlank() && catalog != null) {
            if (results == null) return out
            out.add(Row.Header(titles.results))
            if (results.isEmpty()) {
                out.add(Row.Message(titles.none))
            } else {
                out.addAll(chunk(results.map { Cell(catalog.toned(it, tone), catalog.entries[it].name, MessageReactions.FROM_SEARCH) }, columns))
            }
            return out
        }
        if (frequent.isNotEmpty()) {
            out.add(Row.Header(titles.frequent))
            out.addAll(chunk(frequent.map { Cell(it, catalog?.name(it) ?: it, MessageReactions.FROM_FREQUENT) }, columns))
        }
        if (catalog != null) {
            for (c in catalog.categories) {
                if (c.end <= c.start) continue
                out.add(Row.Header(c.name))
                out.addAll(chunk((c.start until c.end).map { Cell(catalog.toned(it, tone), catalog.entries[it].name, MessageReactions.FROM_PICKER) }, columns))
            }
        }
        return out
    }

    /** Frequently used: the picks kept (most recent first), else the web's defaults; only emoji the catalog has. */
    fun frequent(stored: List<String>, catalog: EmojiCatalog?): List<String> {
        val knows: (String) -> Boolean = { e -> catalog == null || catalog.lookup(e) != null }
        val kept = stored.filter(knows).distinct().take(EmojiPickerStore.FREQUENT_MAX)
        return kept.ifEmpty { EmojiPickerStore.FREQUENT_DEFAULT.filter(knows) }
    }

    /** Whether a search's results ([gen], for [asked]) are the ones to show: the newest search, for the query now. */
    fun isCurrent(gen: Int, newest: Int, asked: String, query: String): Boolean = gen == newest && asked == query.trim() && asked.isNotEmpty()

    /** How many 48 dp cells fit across [widthPx] (Android's touch target; iOS's design has 9 of 36 points). */
    fun columns(widthPx: Int, cellPx: Int): Int = if (cellPx <= 0) 1 else (widthPx / cellPx).coerceIn(1, 12)

    class Titles(val frequent: String, val results: String, val none: String)
}

/** The picker's colors: the design's on the light sheet, and its dark values. */
internal class EmojiPickerColors(theme: PintivTheme, val night: Boolean) {
    val sheet: Int = if (night) 0xFF1C1C1E.toInt() else theme.surface
    val field: Int = if (night) 0xFF2C2C2E.toInt() else 0xFFF4F5F9.toInt()
    val muted: Int = if (night) 0xFFA4A8BE.toInt() else 0xFF6B7090.toInt()
    val placeholder: Int = if (night) 0xFF8A8FA8.toInt() else 0xFF9A9FB5.toInt()
    val divider: Int = if (night) 0xFF3A3E52.toInt() else 0xFFE3E5EE.toInt()
    val text: Int = if (night) 0xFFE4E3F4.toInt() else theme.onSurface
    val accent: Int = theme.primary
    val reacted: Int = withAlpha(theme.primary, if (night) 0.28f else 0.12f)
}

/**
 * The sheet over the whole overlay (its scrim takes the rest): [onPick] gets the emoji and where it was picked; the
 * caller closes it (and on [onDismiss]). [isMine]: whether the message has the emoji from the person (tinted).
 */
@SuppressLint("ViewConstructor")
internal class EmojiPickerSheet(
    context: Context,
    private val theme: PintivTheme,
    private val isMine: (String) -> Boolean,
    private val listener: Listener,
) : FrameLayout(context) {
    interface Listener {
        fun onPick(emoji: String, from: String)
        fun onDismiss()

        /** A search settled: its count of results (never the text). */
        fun onSearched(count: Int)
    }

    private val palette = EmojiPickerColors(theme, SheetTheme.isDark(theme))
    private var insets = SafeInsets.ZERO
    private val sheet = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            try {
                // About two thirds of the screen, never under the status bar's strip.
                val avail = MeasureSpec.getSize(heightMeasureSpec)
                val h = if (avail > 0) minOf((avail * 0.66f).toInt() + insets.sheetBottom, avail - insets.top - dp(56)).coerceAtLeast(minOf(avail, dp(240))) else dp(480)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            } catch (t: Throwable) {
                setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
                failed("reaction emoji sheet measure", t)
            }
        }
    }
    private val handle = FrameLayout(context)
    private val field = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    private val list = ListView(context)
    private val adapter = RowsAdapter()
    private val toneButton = FrameLayout(context)
    private val toneRow = LinearLayout(context)
    private val titles = EmojiPickerRows.Titles(
        context.getString(R.string.pintiv_emoji_frequent),
        context.getString(R.string.pintiv_emoji_results),
        context.getString(R.string.pintiv_emoji_none),
    )

    private var catalog: EmojiCatalog? = null
    private var loading = true
    private var stored: List<String> = emptyList()
    private var tone = 0
    private var query = ""
    private var results: List<Int>? = null
    private var searchGeneration = 0
    private var columns = 7
    private var closed = false

    /** What the list shows now (declared before init, which renders the first rows). */
    private var rows: List<EmojiPickerRows.Row> = emptyList()

    /** The search whose count waits to be reported (half a second without a change, or the sheet closing). */
    private var pendingCount: Int? = null
    private val reportSearch = Runnable { safely("reaction emoji search count") { flushSearch() } }

    init {
        setBackgroundColor(Color.argb(82, 0, 0, 0))
        isClickable = true
        setOnClickListener { safely("reaction emoji scrim") { listener.onDismiss() } }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        sheet.apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            val r = dpF(28f)
            background = GradientDrawable().apply {
                setColor(palette.sheet)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            elevation = dpF(1f)
            if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_emoji_picker)
        }
        // The drag handle (swipe down to close; TalkBack: a button that closes).
        handle.apply {
            addView(View(context).apply {
                background = rounded(withAlpha(palette.muted, 0.5f), dpF(2f))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(32), dp(4), Gravity.CENTER))
            contentDescription = context.getString(R.string.pintiv_emoji_close)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("reaction emoji handle") { listener.onDismiss() } }
            tag = "pintiv.emoji.handle"
        }
        sheet.addView(handle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36)))
        sheet.addView(buildSearch(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), 0, dp(16), dp(4))
        })
        list.apply {
            adapter = this@EmojiPickerSheet.adapter
            divider = null
            dividerHeight = 0
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(12), 0, dp(12), dp(8))
            overScrollMode = View.OVER_SCROLL_NEVER
            itemsCanFocus = true
        }
        sheet.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        sheet.addView(View(context).apply { setBackgroundColor(palette.divider) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            setMargins(dp(12), 0, dp(12), 0)
        })
        sheet.addView(buildTones(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        dragToClose()
        render()
    }

    /** Where the overlay's insets are read again (the keyboard came or went): set by the host. */
    var insetsSource: (() -> SafeInsets)? = null
    private val insetsWatch = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        safely("reaction emoji insets") { insetsSource?.invoke()?.let { if (it != insets) setInsets(it) } }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        safely("reaction emoji insets watch") { viewTreeObserver.addOnGlobalLayoutListener(insetsWatch) }
    }

    override fun onDetachedFromWindow() {
        safely("reaction emoji insets unwatch") { viewTreeObserver.removeOnGlobalLayoutListener(insetsWatch) }
        super.onDetachedFromWindow()
    }

    /** Keeps clear of the bars and, while it's up, the keyboard ([SafeInsets.sheetBottom]). */
    fun setInsets(safe: SafeInsets) {
        insets = safe
        sheet.setPadding(safe.left, 0, safe.right, safe.sheetBottom)
        requestLayout()
    }

    /** Reads the catalog (decoded off the main thread, once) and what the picker keeps; shows them as they come. */
    fun start() {
        EmojiPickerStore.load { frequent, savedTone ->
            safely("reaction emoji store") {
                if (closed) return@safely
                stored = frequent
                tone = savedTone.coerceIn(0, EmojiCatalog.TONE_COUNT - 1)
                renderTone()
                render()
            }
        }
        EmojiPickerData.load { c ->
            safely("reaction emoji catalog") {
                if (closed) return@safely
                catalog = c
                loading = false
                if (query.isNotBlank()) search(query) else render()
            }
        }
    }

    /** The sheet goes: a search waiting to be counted is counted now. */
    fun close() {
        if (closed) return
        flushSearch()
        closed = true
        removeCallbacks(reportSearch)
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun buildSearch(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            minimumHeight = dp(48)
        }
        fun frame(focused: Boolean) {
            box.background = rounded(palette.field, dpF(10f), if (focused) palette.accent else palette.field, dp(if (focused) 2 else 1))
        }
        frame(false)
        box.addView(ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.SEARCH, 16f, palette.placeholder))
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        field.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(palette.text)
            setHint(R.string.pintiv_emoji_search)
            setHintTextColor(palette.placeholder)
            background = null
            setPadding(0, dp(10), 0, dp(10))
            maxLines = 1
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            filters = arrayOf(android.text.InputFilter.LengthFilter(MAX_QUERY))
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            tag = "pintiv.emoji.search"
            setOnFocusChangeListener { _, has -> safely("reaction emoji search focus") { frame(has) } }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = safely("reaction emoji search") { search(s?.toString().orEmpty()) }
            })
            // The keyboard's search key picks the first result, as the web's Enter does.
            setOnEditorActionListener { _, action, _ ->
                var handled = false
                safely("reaction emoji search action") {
                    if (action == EditorInfo.IME_ACTION_SEARCH) {
                        handled = true
                        val c = catalog
                        val first = results?.firstOrNull()
                        if (c != null && first != null && query.isNotBlank()) pick(c.toned(first, tone), MessageReactions.FROM_SEARCH)
                    }
                }
                handled
            }
        }
        box.addView(field, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return box
    }

    private fun buildTones(): View {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        toneButton.apply {
            isClickable = true
            isFocusable = true
            background = ripple(null, GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }, SheetTheme.ripple(theme))
            setOnClickListener { safely("reaction emoji tone") { toneRow.visibility = if (toneRow.visibility == VISIBLE) GONE else VISIBLE; renderTone() } }
            tag = "pintiv.emoji.tone"
        }
        bar.addView(toneButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        toneRow.apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = GONE
        }
        for (t in 0 until EmojiCatalog.TONE_COUNT) {
            toneRow.addView(FrameLayout(context).apply {
                addView(View(context).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TONE_SWATCHES[t]) }
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams(dp(22), dp(22), Gravity.CENTER))
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(TONE_NAMES[t])
                tag = "pintiv.emoji.tone.$t"
                setOnClickListener {
                    safely("reaction emoji tone pick") {
                        tone = t
                        EmojiPickerStore.setTone(t)
                        toneRow.visibility = GONE
                        renderTone()
                        if (query.isNotBlank()) search(query, force = true) else render()
                    }
                }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        bar.addView(toneRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        renderTone()
        return bar
    }

    private fun renderTone() {
        toneButton.removeAllViews()
        toneButton.addView(View(context).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TONE_SWATCHES[tone.coerceIn(0, TONE_SWATCHES.size - 1)]) }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(22), dp(22), Gravity.CENTER))
        toneButton.contentDescription = context.getString(R.string.pintiv_emoji_tone, context.getString(TONE_NAMES[tone.coerceIn(0, TONE_NAMES.size - 1)]))
        for (i in 0 until toneRow.childCount) toneRow.getChildAt(i).isSelected = i == tone
    }

    /** A swipe down on the handle moves the sheet with the finger; let go past a quarter of it (or fast), it closes. */
    @SuppressLint("ClickableViewAccessibility")
    private fun dragToClose() {
        var startY = 0f
        var startT = 0L
        var dragging = false
        handle.setOnTouchListener { _, e ->
            var used = false
            safely("reaction emoji drag") {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startY = e.rawY
                        startT = e.eventTime
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (e.rawY - startY).coerceAtLeast(0f)
                        if (dy > dp(8)) dragging = true
                        if (dragging) {
                            sheet.translationY = dy
                            used = true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            used = true
                            val dy = sheet.translationY
                            val fast = dy > dp(48) && (e.eventTime - startT) < 250
                            if (e.actionMasked == MotionEvent.ACTION_UP && (dy > sheet.height / 4f || fast)) {
                                listener.onDismiss()
                            } else {
                                sheet.animate().translationY(0f).setDuration(150).start()
                            }
                        }
                        dragging = false
                    }
                }
            }
            used
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        safely("reaction emoji columns") {
            val inner = w - insets.left - insets.right - dp(24)
            val c = EmojiPickerRows.columns(inner, dp(CELL_DP))
            if (c != columns) {
                columns = c
                post { safely("reaction emoji render") { render() } }
            }
        }
    }

    /** A search for [text], off the main thread; the newest query's results show when they're in. */
    private fun search(text: String, force: Boolean = false) {
        val q = text.trim()
        if (q == query.trim() && !force && results != null) return
        query = text
        removeCallbacks(reportSearch)
        // Any search still running is for an older query: its results never show (nor count).
        val gen = ++searchGeneration
        val c = catalog
        if (q.isEmpty()) {
            results = null
            pendingCount = null
            render()
            return
        }
        if (c == null) {
            results = null
            render()
            return
        }
        FeedbackFlow.offMain(Runnable {
            val found = safelyOr("reaction emoji search run", emptyList()) { c.search(q) }
            FeedbackFlow.onMain(Runnable {
                safely("reaction emoji results") {
                    if (!EmojiPickerRows.isCurrent(gen, searchGeneration, q, query) || closed) return@safely
                    results = found
                    pendingCount = found.size
                    removeCallbacks(reportSearch)
                    postDelayed(reportSearch, SEARCH_SETTLE_MILLIS)
                    render()
                    list.setSelection(0)
                    announce(found.size)
                }
            })
        })
    }

    private fun announce(count: Int) {
        val talkBack = try {
            (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager)?.isTouchExplorationEnabled == true
        } catch (_: Throwable) {
            false
        }
        if (!talkBack) return
        announceForAccessibility(
            if (count == 0) titles.none else context.resources.getQuantityString(R.plurals.pintiv_emoji_found, count, count),
        )
    }

    private fun flushSearch() {
        val n = pendingCount ?: return
        pendingCount = null
        listener.onSearched(n)
    }

    private fun pick(emoji: String, from: String) {
        if (closed || emoji.isEmpty()) return
        EmojiPickerStore.record(emoji)
        listener.onPick(emoji, from)
    }

    private fun render() {
        val c = catalog
        rows = if (loading && query.isBlank()) {
            EmojiPickerRows.rows(null, EmojiPickerRows.frequent(stored, null), tone, "", null, columns, titles) +
                EmojiPickerRows.Row.Message(context.getString(R.string.pintiv_emoji_loading))
        } else {
            EmojiPickerRows.rows(c, EmojiPickerRows.frequent(stored, c), tone, query, results, columns, titles)
        }
        adapter.notifyDataSetChanged()
    }

    private inner class RowsAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 3
        override fun areAllItemsEnabled(): Boolean = false
        override fun isEnabled(position: Int): Boolean = false
        override fun getItemViewType(position: Int): Int = when (rows.getOrNull(position)) {
            is EmojiPickerRows.Row.Emojis -> 1
            is EmojiPickerRows.Row.Message -> 2
            else -> 0
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = rows.getOrNull(position)
            return safelyOr<View?>("reaction emoji row", null) {
                when (row) {
                    is EmojiPickerRows.Row.Emojis -> emojiRow(convertView as? LinearLayout, row)
                    is EmojiPickerRows.Row.Message -> (convertView as? TextView ?: TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTextColor(palette.muted)
                        setPadding(dp(4), dp(12), dp(4), dp(12))
                    }).apply { text = row.text }
                    is EmojiPickerRows.Row.Header -> (convertView as? TextView ?: TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                        setTextColor(palette.muted)
                        setPadding(dp(4), dp(10), dp(4), dp(4))
                        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
                    }).apply { text = row.title }
                    null -> convertView ?: View(context)
                }
            } ?: convertView ?: View(context)
        }
    }

    private fun emojiRow(reuse: LinearLayout?, row: EmojiPickerRows.Row.Emojis): View {
        val v = reuse ?: LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        while (v.childCount < columns) {
            v.addView(TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
            }, LinearLayout.LayoutParams(0, dp(CELL_DP), 1f))
        }
        while (v.childCount > columns) v.removeViewAt(v.childCount - 1)
        for (i in 0 until v.childCount) {
            val cell = v.getChildAt(i) as TextView
            val c = row.cells.getOrNull(i)
            if (c == null) {
                cell.text = ""
                cell.contentDescription = null
                cell.background = null
                cell.isClickable = false
                cell.isFocusable = false
                cell.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                cell.setOnClickListener(null)
                cell.tag = null
                continue
            }
            cell.text = c.emoji
            cell.contentDescription = c.name
            cell.isClickable = true
            cell.isFocusable = true
            cell.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            cell.tag = "pintiv.emoji.cell.${c.from}.${c.emoji}"
            val mine = isMine(c.emoji)
            cell.isSelected = mine
            val shape = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(if (mine) palette.reacted else Color.TRANSPARENT)
            }
            cell.background = ripple(android.graphics.drawable.InsetDrawable(shape, dp(2)), android.graphics.drawable.InsetDrawable(rounded(Color.BLACK, dpF(10f)), dp(2)), SheetTheme.ripple(theme))
            cell.setOnClickListener { safely("reaction emoji pick") { pick(c.emoji, c.from) } }
        }
        return v
    }

    /** Debug API and device tests: the cell showing [emoji] (in [from]'s section), or null when it isn't on screen. */
    fun cell(emoji: String, from: String? = null): View? {
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i) as? LinearLayout ?: continue
            for (j in 0 until row.childCount) {
                val t = row.getChildAt(j).tag as? String ?: continue
                if (t.endsWith(".$emoji") && (from == null || t.startsWith("pintiv.emoji.cell.$from."))) return row.getChildAt(j)
            }
        }
        return null
    }

    /** Debug API: types [text] into the search. */
    fun typeSearch(text: String) {
        field.setText(text)
    }

    /** Debug API: the section titles and emoji shown now, as text ("Frequently used", "👍", …). */
    val shownRows: List<String> get() = rows.map {
        when (it) {
            is EmojiPickerRows.Row.Header -> "# ${it.title}"
            is EmojiPickerRows.Row.Message -> "! ${it.text}"
            is EmojiPickerRows.Row.Emojis -> it.cells.joinToString(" ") { c -> c.emoji }
        }
    }

    companion object {
        const val CELL_DP: Int = 48
        const val MAX_QUERY: Int = 64
        const val SEARCH_SETTLE_MILLIS: Long = 500

        /** The skin tones' round swatches (0, the default, is the emoji's yellow): the web's. */
        val TONE_SWATCHES: IntArray = intArrayOf(
            0xFFFFC83D.toInt(), 0xFFF7DECE.toInt(), 0xFFF3D2A2.toInt(), 0xFFD5AB88.toInt(), 0xFFAF7E57.toInt(), 0xFF7C533E.toInt(),
        )
        val TONE_NAMES: IntArray = intArrayOf(
            R.string.pintiv_emoji_tone_default, R.string.pintiv_emoji_tone_light, R.string.pintiv_emoji_tone_medium_light,
            R.string.pintiv_emoji_tone_medium, R.string.pintiv_emoji_tone_medium_dark, R.string.pintiv_emoji_tone_dark,
        )
    }
}
