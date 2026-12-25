package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

/**
 * The filters sheet: Show (All | Mine), App version (a pulldown with checkboxes: "All
 * versions" first, then each version seen, newest first; it starts on the running version), When, Status (the
 * config's shown statuses) and Type, with Reset and "Show N pins". A bottom sheet over a scrim, in the comment sheet's
 * light or dark theme; it follows the font size and scrolls when tall. Main thread.
 */
@SuppressLint("ViewConstructor")
internal class PinFiltersSheet(
    context: Context,
    private val theme: PintivTheme,
    start: PinFilters,
    private var versionsSeen: List<String>,
    private val statuses: List<PinStatus>,
    private val listener: Listener,
) : FrameLayout(context) {
    interface Listener {
        /** The choices changed: [done] gets the count of pins they show (null while unknown). */
        fun onChanged(draft: PinFilters, done: (Int?) -> Unit)
        fun onApply(draft: PinFilters)
        fun onDismiss()
    }

    var draft: PinFilters = start
        private set
    private var insets = SafeInsets.ZERO
    /** The sheet stops below the status bar's strip (56 dp under the safe top) and scrolls inside. */
    private val sheet = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            try {
                val avail = MeasureSpec.getSize(heightMeasureSpec)
                val max = if (avail > 0) (avail - insets.top - dp(56)).coerceAtLeast(minOf(avail, dp(240))) else Int.MAX_VALUE
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
            } catch (t: Throwable) {
                setMeasuredDimension(View.getDefaultSize(0, widthMeasureSpec), View.getDefaultSize(0, heightMeasureSpec))
                failed("pins filters sheet measure", t)
            }
        }
    }
    private val scroll = ScrollView(context)
    private val content = LinearLayout(context)
    private val reset = TextView(context)
    private val applyButton = PintivButton(context, theme, ButtonKind.FILLED, R.string.pintiv_show_pins, 56, Type.LABEL_BUTTON)
    private val scopeAll = ChipView(context, theme, R.string.pintiv_scope_all)
    private val scopeMine = ChipView(context, theme, R.string.pintiv_scope_mine)
    private val versionField = LinearLayout(context)
    private val versionSummary = TextView(context)
    private val versionChevron = ImageView(context)
    private val versionList = LinearLayout(context)
    private val sinceChips = PinsSince.entries.associateWith { ChipView(context, theme, sinceLabel(it)) }
    private val statusChips = statuses.associate { it.id to ChipView(context, theme, it.name) }
    private val typeChips = mapOf(
        FeedbackType.IDEA to ChipView(context, theme, R.string.pintiv_type_idea_short),
        FeedbackType.PROBLEM to ChipView(context, theme, R.string.pintiv_type_something_wrong),
    )
    private var expanded = false
    private var count: Int? = null

    init {
        // The scrim: a tap outside the sheet closes it without applying.
        setBackgroundColor(Color.argb(82, 0, 0, 0))
        isClickable = true
        setOnClickListener { safely("filters scrim") { listener.onDismiss() } }
        sheet.apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            val r = dpF(28f)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(theme.surface)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            elevation = dpF(1f)
            if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = context.getString(R.string.pintiv_filters_title)
        }
        sheet.addView(View(context).apply {
            background = rounded(withAlpha(theme.onSurfaceVariant, 0.4f), dpF(2f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(32), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(16)
            bottomMargin = dp(16)
        })
        // Title and Reset stay above the scrolling rows.
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(12), dp(8))
        }
        titleRow.addView(TextView(context).apply {
            setText(R.string.pintiv_filters_title)
            style(Type.TITLE_LARGE, theme.onSurface)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        reset.apply {
            setText(R.string.pintiv_reset)
            style(Type.LABEL_LARGE, BrandingEnvironment.accentText(theme))
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, dpF(20f)), SheetTheme.ripple(theme))
            setOnClickListener { safely("filters reset") { change(draft.reset()) } }
        }
        titleRow.addView(reset, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        sheet.addView(titleRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), dp(8))
        }
        section(R.string.pintiv_show)
        row(listOf(scopeAll, scopeMine))
        scopeAll.setOnClickListener { safely("filters") { change(draft.copy(scope = PinsScope.ALL)) } }
        scopeMine.setOnClickListener { safely("filters") { change(draft.copy(scope = PinsScope.MINE)) } }
        section(R.string.pintiv_app_version)
        buildVersionField()
        section(R.string.pintiv_when)
        row(PinsSince.entries.mapNotNull { sinceChips[it] })
        for ((since, chip) in sinceChips) chip.setOnClickListener { safely("filters") { change(draft.copy(since = since)) } }
        if (statuses.isNotEmpty()) {
            section(R.string.pintiv_status)
            row(statuses.mapNotNull { statusChips[it.id] })
            for ((id, chip) in statusChips) chip.setOnClickListener { safely("filters") { change(draft.toggleStatus(id)) } }
        }
        section(R.string.pintiv_type)
        row(typeChips.values.toList())
        for ((t, chip) in typeChips) chip.setOnClickListener { safely("filters") { change(draft.toggleType(t)) } }
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(content)
        sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        applyButton.setOnClickListener { safely("filters apply") { listener.onApply(draft) } }
        sheet.addView(applyButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(24), dp(8), dp(24), dp(16))
        })
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        render()
    }

    /** Asks for the first count. */
    fun start() = change(draft, force = true)

    /**
     * The server's versions for the choices now (the version list follows a Show change before the filters are
     * applied). Ticked versions stay (versionRows adds them back).
     */
    fun setVersions(versions: List<String>) {
        if (versions == versionsSeen) return
        versionsSeen = versions
        render()
    }

    fun setInsets(safe: SafeInsets) {
        insets = safe
        sheet.setPadding(safe.left, 0, safe.right, safe.sheetBottom)
        requestLayout()
    }

    private fun section(textRes: Int) {
        content.addView(TextView(context).apply {
            setText(textRes)
            style(Type.LABEL_LARGE, theme.onSurfaceVariant)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
    }

    private fun row(chips: List<View>) {
        val wrap = WrapRow(context)
        wrap.gapX = dp(8)
        for (c in chips) wrap.addView(c, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(wrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun buildVersionField() {
        versionField.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { safely("versions") { expanded = !expanded; render() } }
        }
        versionSummary.style(Type.BODY_LARGE, theme.onSurface)
        versionField.addView(versionSummary, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        versionChevron.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        versionField.addView(versionChevron, LinearLayout.LayoutParams(dp(24), dp(24)))
        content.addView(versionField, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        versionList.apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(theme.surface, dpF(8f), theme.outlineVariant, dp(1))
            elevation = dpF(2f)
        }
        content.addView(versionList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
    }

    private fun versionRow(label: String, checked: Boolean, tag: String?, onClick: () -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(16), 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            background = ripple(null, rounded(Color.BLACK, 0f), SheetTheme.ripple(theme))
            setOnClickListener { safely("version") { onClick() } }
            contentDescription = listOfNotNull(label, tag).joinToString(", ")
        }
        row.addView(CheckBoxView(context, theme, checked), LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(16) })
        row.addView(TextView(context).apply { style(Type.BODY_LARGE, theme.onSurface); text = label; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (tag != null) row.addView(TextView(context).apply { style(Type.BODY_SMALL, theme.onSurfaceVariant); text = tag; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO })
        row.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) = safely("pins filters version a11y") {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.isCheckable = true
                info.isChecked = checked
                info.className = android.widget.CheckBox::class.java.name
            }
        }
        return row
    }

    private fun change(next: PinFilters, force: Boolean = false) {
        if (next == draft && !force) return
        draft = next
        count = null
        render()
        listener.onChanged(next) { n ->
            if (draft === next) {
                count = n
                renderApply()
            }
        }
    }

    private fun render() {
        scopeAll.isChecked = draft.scope == PinsScope.ALL
        scopeMine.isChecked = draft.scope == PinsScope.MINE
        for ((since, chip) in sinceChips) chip.isChecked = draft.since == since
        for ((id, chip) in statusChips) chip.isChecked = id in draft.statusIds
        for ((t, chip) in typeChips) chip.isChecked = t in draft.types
        // The version field and its pulldown.
        val chosen = draft.sortedVersions
        versionSummary.text = when (chosen.size) {
            0 -> context.getString(R.string.pintiv_all_versions)
            1, 2 -> chosen.joinToString(", ")
            else -> context.getString(R.string.pintiv_versions_count, chosen.size)
        }
        versionField.background = rounded(theme.surface, dpF(4f), if (expanded) theme.primary else theme.outline, dp(if (expanded) 2 else 1))
        versionChevron.setImageDrawable(IconDrawable(context, Icon.CHEVRON, 7.4f, theme.onSurfaceVariant))
        versionChevron.rotation = if (expanded) -90f else 90f
        versionField.contentDescription = context.getString(R.string.pintiv_app_version) + ", " + versionSummary.text
        versionList.removeAllViews()
        versionList.visibility = if (expanded) VISIBLE else GONE
        if (expanded) {
            versionList.addView(versionRow(context.getString(R.string.pintiv_all_versions), draft.isAllVersions, null) { change(draft.allVersions()) })
            for (v in PinFilters.versionRows(versionsSeen, draft)) {
                val tag = if (v == draft.runningVersion) context.getString(R.string.pintiv_this_version) else null
                versionList.addView(versionRow(v, v in draft.versions, tag) { change(draft.toggleVersion(v)) })
            }
        }
        renderApply()
    }

    private fun renderApply() {
        val n = count
        applyButton.text = when (n) {
            null -> context.getString(R.string.pintiv_show_pins)
            1 -> context.getString(R.string.pintiv_show_one_pin)
            else -> context.getString(R.string.pintiv_show_n_pins, n)
        }
    }

    fun hideKeyboard() = Unit

    /** The room kept under the sheet's content (px): the navigation bar's (debug API and tests). */
    val bottomRoom: Int get() = sheet.paddingBottom

    /** The debug API's names: "All", "Mine", "Version", "AllVersions", "Version:<v>", "Since7", "Since30", "SinceAll", "Status:<id>", "Idea", "Problem", "Reset", "Apply". */
    fun control(name: String): View? = when {
        name == "All" -> scopeAll
        name == "Mine" -> scopeMine
        name == "Version" -> versionField
        name == "Reset" -> reset
        name == "Apply" -> applyButton
        name == "Since7" -> sinceChips[PinsSince.LAST_7_DAYS]
        name == "Since30" -> sinceChips[PinsSince.LAST_30_DAYS]
        name == "SinceAll" -> sinceChips[PinsSince.ALL_TIME]
        name == "Idea" -> typeChips[FeedbackType.IDEA]
        name == "Problem" -> typeChips[FeedbackType.PROBLEM]
        name == "AllVersions" -> versionList.getChildAt(0)
        name.startsWith("Version:") -> {
            val v = name.removePrefix("Version:")
            val rows = PinFilters.versionRows(versionsSeen, draft)
            rows.indexOf(v).takeIf { it >= 0 }?.let { versionList.getChildAt(it + 1) }
        }
        name.startsWith("Status:") -> statusChips[name.removePrefix("Status:")]
        else -> null
    }

    val applyText: String get() = applyButton.text?.toString() ?: ""

    private companion object {
        fun sinceLabel(s: PinsSince): Int = when (s) {
            PinsSince.LAST_7_DAYS -> R.string.pintiv_last_7_days
            PinsSince.LAST_30_DAYS -> R.string.pintiv_last_30_days
            PinsSince.ALL_TIME -> R.string.pintiv_all_time
        }
    }
}

/** A Material checkbox's look (18 dp: a 2 dp outline, or filled with a check), drawn; the row carries the state. */
@SuppressLint("ViewConstructor")
internal class CheckBoxView(context: Context, theme: PintivTheme, checked: Boolean) : ImageView(context) {
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ScaleType.CENTER
        if (checked) {
            background = rounded(theme.primary, dpF(2f))
            setImageDrawable(IconDrawable(context, Icon.CHECK, 12f, theme.onPrimary))
        } else {
            background = InsetDrawable(rounded(0, dpF(2f), theme.onSurfaceVariant, dp(2)), 0)
        }
    }
}
