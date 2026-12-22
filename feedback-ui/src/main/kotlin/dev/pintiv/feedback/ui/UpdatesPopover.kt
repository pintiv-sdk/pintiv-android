package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.core.pintivExcludedFromCapture

/** How the dock's Updates chip shows. */
internal enum class UpdatesChip {
    /** No chip: the project offers no sign-in, and the app's identity doesn't cover the person. */
    HIDDEN,

    /** "Updates", off: a tap opens pintiv's own sign-in. */
    SIGN_IN,

    /** "Updates", on: signed in to pintiv (nothing to tap). */
    SIGNED_IN,

    /** "Updates ✓", on: the app's identity covers the person; a tap shows where they go (the popover). */
    APP_ON,

    /** "Updates", off for this feedback (turned off in the popover); a tap turns them back on. */
    APP_OFF,
}

/** What a tap on the Updates chip does. */
internal enum class UpdatesTap {
    /** pintiv's own sign-in, as before (not signed in, not covered by the app). */
    OPEN_SIGN_IN,

    /** Nothing (signed in to pintiv already). */
    NOTHING,

    /** Shows the popover (covered, on, popover hidden). */
    SHOW_POPOVER,

    /** Hides the popover (covered, on, popover showing). */
    HIDE_POPOVER,

    /** Turns updates back on for this feedback and shows the popover (covered, turned off). */
    TURN_ON,
}

/**
 * The Updates rules for a person the app identified (the config's `updates`, `via` `app`): updates start on, the chip's
 * tap shows where they go, a tap on the popover turns them off for this feedback and a tap on the chip turns them back
 * on; pintiv's own sign-in never shows for them. Without it, as before. Pure, for the tests.
 *
 * The person's choice is the draft's `updatesChoice`: null (none: the server decides, on by default for them), false
 * (turned off) or true (turned back on). It is made only while the app's identity covers them.
 */
internal object UpdatesRules {
    /** Whether update emails are on for a covered person's draft. */
    fun appOn(choice: Boolean?): Boolean = choice != false

    fun chip(showSignIn: Boolean, signedIn: Boolean, covered: Boolean, choice: Boolean?): UpdatesChip = when {
        covered -> if (appOn(choice)) UpdatesChip.APP_ON else UpdatesChip.APP_OFF
        !showSignIn -> UpdatesChip.HIDDEN
        signedIn -> UpdatesChip.SIGNED_IN
        else -> UpdatesChip.SIGN_IN
    }

    fun chipTapped(covered: Boolean, choice: Boolean?, popoverShown: Boolean, signedIn: Boolean): UpdatesTap = when {
        !covered -> if (signedIn) UpdatesTap.NOTHING else UpdatesTap.OPEN_SIGN_IN
        !appOn(choice) -> UpdatesTap.TURN_ON
        popoverShown -> UpdatesTap.HIDE_POPOVER
        else -> UpdatesTap.SHOW_POPOVER
    }

    /** Whether a tap on the popover turns updates off: only while it shows, for a covered person whose updates are on. */
    fun popoverTurnsOff(covered: Boolean, choice: Boolean?, popoverShown: Boolean): Boolean =
        covered && popoverShown && appOn(choice)

    /**
     * `meta.updates` for a submission: the covered person's choice when they made one (false: off for this feedback),
     * else true for someone who signed in to pintiv for updates, else absent (null: the server decides).
     */
    fun submissionUpdates(choice: Boolean?, wantsUpdates: Boolean): Boolean? = choice ?: if (wantsUpdates) true else null

    /** `commentSent`'s `updates`: on for a covered person unless turned off; else whether they signed in for updates. */
    fun commentSentUpdates(covered: Boolean, choice: Boolean?, wantsUpdates: Boolean): Boolean =
        if (covered) appOn(choice) else wantsUpdates

    /**
     * The person the app's identity covers changed while feedback is open ([before] to [now], each the email or null):
     * true when the choice made under the one before goes (signed out of the app, or someone else): the server decides
     * again.
     */
    fun dropsChoice(before: String?, now: String?): Boolean = before != now

    /** This process's random salt for [ownerKey]: never stored or sent. */
    private val ownerSalt: ByteArray by lazy { ByteArray(16).also { java.security.SecureRandom().nextBytes(it) } }

    /**
     * Whose choice a kept draft holds, without keeping the email in it: a SHA-256 of this process's random salt and
     * the email, the same for the same email in this process only. Null for null (no one covered), or if hashing fails.
     */
    fun ownerKey(email: String?): String? {
        if (email == null) return null
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(ownerSalt)
            md.digest(email.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } catch (_: Throwable) {
            null
        }
    }

    /** The app's name for "From your … account": trimmed, at most 60 characters; null when it has none. */
    fun appName(label: CharSequence?): String? {
        val t = label?.toString()?.trim()?.replace(Regex("\\s+"), " ") ?: return null
        if (t.isEmpty()) return null
        return if (t.codePointCount(0, t.length) <= MAX_APP_NAME) t else t.substring(0, t.offsetByCodePoints(0, MAX_APP_NAME))
    }

    const val MAX_APP_NAME: Int = 60

    /** `updatesToggled`'s `via`: the app's identity covers the person (the popover's way). */
    const val VIA_APP: String = "app"

    /** `updatesToggled`'s `via`: pintiv's own sign-in. */
    const val VIA_PINTIV: String = "pintiv"

    /** The popover's width in the design (dp); narrower screens take what they have less the margins. */
    const val POPOVER_WIDTH_DP: Int = 300
}

/**
 * The Updates popover, above the dock, pointing down at the Updates chip: "Updates go to <email>" / "From your <app>
 * account. Tap to turn off." for a person the app identified whose update emails its identity covers. A tap anywhere on
 * it turns updates off for this feedback. pintiv's dark tip bubble (dark mode's light one). The email is the person's
 * own, shown to them alone: never logged, never in a screenshot (excluded from capture).
 */
@SuppressLint("ViewConstructor")
internal class UpdatesPopoverView(
    context: Context,
    private val bubbleColor: Int,
    onBubbleColor: Int,
    private val onTap: () -> Unit,
) : LinearLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bubbleColor }
    private val path = Path()
    private val box = RectF()
    private val pointerH = TourBubbleSpec.POINTER_HEIGHT_DP * density
    val title = TextView(context)
    val detail = TextView(context)

    /** The pointer's center, from the view's left. */
    var pointerX: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        pintivExcludedFromCapture = true
        isClickable = true
        isFocusable = true
        setPadding(dp(12), dp(10), dp(12), dp(10) + Math.round(pointerH))
        title.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(onBubbleColor)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        detail.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(withAlpha(onBubbleColor, 0.78f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        setOnClickListener { safely("updates popover") { onTap() } }
    }

    fun bind(titleText: String, detailText: String) {
        if (title.text.toString() != titleText) title.text = titleText
        if (detail.text.toString() != detailText) detail.text = detailText
        contentDescription = "$titleText. $detailText"
    }

    /** The whole popover's height (its pointer included) for [width] pixels wide. */
    fun heightFor(width: Int): Int {
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return measuredHeight
    }

    /** Its height without the pointer (what [TourLayout.aboveSheet] adds the pointer to). */
    fun bubbleHeightFor(width: Int): Int = heightFor(width) - Math.round(pointerH)

    override fun onDraw(canvas: Canvas) {
        safely("updates popover paint") {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = TourBubbleSpec.CORNER_DP * density
            box.set(0f, 0f, w, h - pointerH)
            canvas.drawRoundRect(box, r, r, paint)
            val half = TourBubbleSpec.POINTER_HALF_WIDTH_DP * density
            val inset = r + half
            val x = if (w > 2 * inset) pointerX.coerceIn(inset, w - inset) else w / 2f
            path.reset()
            path.moveTo(x - half, h - pointerH - 0.5f)
            path.lineTo(x + half, h - pointerH - 0.5f)
            path.lineTo(x, h)
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        safely("updates popover TalkBack") {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Button"
            // TalkBack's "Double-tap to turn updates off for this feedback" (the action's label; no setHintText before API 26).
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.pintiv_updates_popover_hint)))
        }
    }

    /** Says what it shows ([prefix] first, e.g. "Updates on."), once. */
    fun announce(prefix: String = "") {
        try {
            @Suppress("DEPRECATION")
            announceForAccessibility(prefix + contentDescription)
        } catch (_: Throwable) {
        }
    }
}
