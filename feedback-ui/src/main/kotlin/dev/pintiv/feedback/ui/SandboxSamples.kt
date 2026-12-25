@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.PintivTheme

// Sample feedback in pin mode (as the iOS SDK has it): the first time a team opens pin mode
// with a sandbox key (`pk_test_`) and the app has no test feedback yet (`GET /v1/sdk/config`'s `sandboxSamples`), pin
// mode shows the outreach preview's three sample pins, each tagged Sample, and "Samples · sandbox key only" above the
// app's tab bar, only on a screen where pin mode has nothing else (no pins, once this screen's pins are known, and none
// of the person's own sent pins). A sample's thread is the preview's. The person's own pin and comment are real test
// feedback, sent as always; after Send a 🔥 lands on it (~1 s) and a sample reply from "{App name} team" follows (~1 s
// later), with "Your users get this when you reply."
//
// The samples are only on screen: views in pintiv's overlay (never captured), never a PinItem, never the pins client,
// the sender, the outbox, the draft or any request. Tapping a sample's 🔥 or upvote changes the screen only. The only
// thing that leaves the device is the three usage counts (`sandboxSamplesShown`, `sandboxSampleOpened` with `sample` 1
// to 3, `sandboxSampleReplyShown`), through the SDK's usual usage analytics. Main thread only; every failure is caught
// and dropped.

/** What a sample shows under its comment. */
internal enum class SampleExtra { FIRE, UPVOTE, TEAM_REPLY }

/** One of the three samples. [count]: the 🔥's or the upvote's (0 for the team's reply). */
internal class SandboxSample(
    val number: Int,
    val name: Int,
    val whenText: Int,
    val text: Int,
    /** The avatar's background and letter. */
    val avatarBg: Int,
    val avatarFg: Int,
    val extra: SampleExtra,
    val count: Int,
)

/** The samples' setup for one open: on, with the app's name for the replies (null: "The team"). */
internal class SandboxSamplesSetup(val appName: String?)

/** The pure rules: when the samples show, what they say and where they sit. */
internal object SandboxSamples {
    /** pintiv's sandbox keys. A key without it (a live key, anything else) never shows the samples. */
    const val SANDBOX_PREFIX: String = "pk_test_"

    /** The three samples, exactly as the preview page has them (no Growth chip). */
    val ALL: List<SandboxSample> = listOf(
        SandboxSample(1, R.string.pintiv_sample1_name, R.string.pintiv_sample1_when, R.string.pintiv_sample1_text, 0xFFFDE7D8.toInt(), 0xFF9A4A12.toInt(), SampleExtra.FIRE, 3),
        SandboxSample(2, R.string.pintiv_sample2_name, R.string.pintiv_sample2_when, R.string.pintiv_sample2_text, 0xFFE0F2FE.toInt(), 0xFF075985.toInt(), SampleExtra.UPVOTE, 12),
        SandboxSample(3, R.string.pintiv_sample3_name, R.string.pintiv_sample3_when, R.string.pintiv_sample3_text, 0xFFFCE7F3.toInt(), 0xFF9D174D.toInt(), SampleExtra.TEAM_REPLY, 0),
    )

    /** Where the sample pins sit, as fractions of the screenshot's width and height (the preview's, as on iOS). */
    val POSITIONS: List<Pair<Float, Float>> = listOf(0.4835f to 0.3153f, 0.1657f to 0.4706f, 0.559f to 0.7637f)

    /** After Send: the 🔥 lands this long after Send, and the sample reply this long after the 🔥. */
    const val FIRE_DELAY_MILLIS: Long = 1_000
    const val REPLY_DELAY_MILLIS: Long = 1_000

    /** The longest comment the "Your feedback" card shows (its own text, on screen only). */
    const val MAX_COMMENT_CHARS: Int = 500

    /** The longest app name kept (the API's limit). */
    const val MAX_APP_NAME: Int = 200

    /**
     * The project key a test report went with in this launch: the server's `sandboxSamples` turns false with it, but
     * the config may be cached for a while, so the samples don't come back for that key meanwhile. Memory only.
     */
    @Volatile
    var reportSentWithKey: String? = null

    /** Whether a key is a sandbox key. */
    fun isSandboxKey(projectKey: String?): Boolean = projectKey != null && projectKey.startsWith(SANDBOX_PREFIX)

    /**
     * Whether pin mode may show the samples: the config says so ([configSays], with feedback [enabled]), the key is a
     * sandbox key, and no test report went with that key in this launch. Never with a key that isn't a sandbox key,
     * whatever the config says.
     */
    fun isOn(configSays: Boolean, enabled: Boolean, projectKey: String?): Boolean =
        configSays && enabled && isSandboxKey(projectKey) && reportSentWithKey != projectKey

    /** A report went with [projectKey]: a sandbox key's samples stop for this launch. */
    fun noteReportSent(projectKey: String?) {
        if (isSandboxKey(projectKey)) reportSentWithKey = projectKey
    }

    /** The app's name for the samples: the config's `appName`, else the app's label; null when neither has one. */
    fun appName(config: String?, label: String?): String? =
        config?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_APP_NAME)
            ?: label?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_APP_NAME)

    /** The avatar's letter: the name's first character, uppercased ("T" without one). */
    fun initial(name: String): String {
        val t = name.trim()
        if (t.isEmpty()) return "T"
        val end = t.offsetByCodePoints(0, 1)
        return t.substring(0, end).uppercase()
    }

    /** The comment as the card shows it: trimmed, at most [MAX_COMMENT_CHARS] characters (whole code points). */
    fun shownComment(text: String): String {
        val t = text.trim()
        if (t.codePointCount(0, t.length) <= MAX_COMMENT_CHARS) return t
        return t.substring(0, t.offsetByCodePoints(0, MAX_COMMENT_CHARS))
    }

    /**
     * Whether the samples show now, on this screen: pin mode in feedback mode ([screenshotMode]) with the samples
     * [on]; the screen's pins known ([pinsLoading] false) and none ([pinsShown] 0); none of the person's own pins
     * sent in this pin mode ([ownSent] 0). [alreadyShown]: once showing, the person's own sent pin doesn't hide them
     * (the "Your feedback" card goes on it).
     */
    fun shows(on: Boolean, screenshotMode: Boolean, pinsLoading: Boolean, pinsShown: Int, ownSent: Int, alreadyShown: Boolean): Boolean {
        if (!on || !screenshotMode || pinsShown > 0) return false
        if (alreadyShown) return true
        return !pinsLoading && ownSent == 0
    }

    /** Pure layout math: the label's bottom edge, [gapPx] above the tab bar's top ([navBarTop]) or the safe area's bottom. */
    fun overlaps(a: Box, b: Box): Boolean = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    /**
     * Where the person's own pin is drawn around its tip ([tipX], [tipY]), with room to spare, in view pixels: a sample
     * pin there steps aside while the comment is written, so the person's pin is never under one. Pure math.
     */
    fun ownPinBox(tipX: Float, tipY: Float, density: Float): Box =
        Box(tipX - 26f * density, tipY - 56f * density, tipX + 26f * density, tipY + 10f * density)

    fun labelBottom(height: Float, safeBottom: Float, navBarTop: Float?, gapPx: Float): Float {
        val bar = navBarTop?.takeIf { it.isFinite() && it > height / 2f && it <= height }
        return (bar ?: (height - safeBottom)) - gapPx
    }
}

/** Where the samples' setup comes from: the config and the key (or the debug override). */
internal object SandboxSamplesEnvironment {
    /** Debug only: the fake network's samples switch (the samples' device tests and screenshots). */
    @Volatile
    var override: ((Context?) -> SandboxSamplesSetup?)? = null

    /** Decided once per open (main thread): null unless the samples may show. Never throws. */
    fun setup(context: Context?): SandboxSamplesSetup? = safelyOr("sample pins setup", null) {
        val o = override
        if (o != null) {
            o(context)
        } else {
            val config = dev.pintiv.feedback.net.PintivNetwork.config
            if (config == null || !SandboxSamples.isOn(config.sandboxSamples, config.enabled, dev.pintiv.feedback.Pintiv.currentProjectKey)) {
                null
            } else {
                SandboxSamplesSetup(SandboxSamples.appName(config.appName, if (config.appName.isNullOrBlank()) appLabel(context) else null))
            }
        }
    }

    /** The app's label (its launcher name), or null. */
    fun appLabel(context: Context?): String? = try {
        context?.applicationInfo?.loadLabel(context.packageManager)?.toString()
    } catch (_: Throwable) {
        null
    }
}

/** The samples' three usage counts (on top of what [emit] sends: counts only, never text). */
internal object SandboxSamplesEvents {
    fun shown(emit: (PintivEvent, PintivEventProperties) -> Unit) = emit(PintivEvent.SANDBOX_SAMPLES_SHOWN, PintivEventProperties.NONE)

    fun opened(emit: (PintivEvent, PintivEventProperties) -> Unit, number: Int) {
        if (number !in 1..3) return
        emit(PintivEvent.SANDBOX_SAMPLE_OPENED, PintivEventProperties(sample = number))
    }

    fun replyShown(emit: (PintivEvent, PintivEventProperties) -> Unit) = emit(PintivEvent.SANDBOX_SAMPLE_REPLY_SHOWN, PintivEventProperties.NONE)
}

/**
 * A sample's thread, or the person's own feedback after Send. Everything here is on screen only: toggling the 🔥 or the
 * upvote changes these counts and nothing else.
 */
internal class SampleThreadModel(val sample: SandboxSample?) {
    val isOwn: Boolean get() = sample == null
    var fireCount: Int = if (sample?.extra == SampleExtra.FIRE) sample.count else if (sample == null) 1 else 0
        private set
    var fireReacted: Boolean = false
        private set
    var upvotes: Int = if (sample?.extra == SampleExtra.UPVOTE) sample.count else 0
        private set
    var upvoted: Boolean = false
        private set

    /** The person's own feedback: the 🔥 landed, and the sample reply showed. */
    var showsFire: Boolean = false
        private set
    var showsReply: Boolean = false
        private set

    /** Something on the card changed. */
    var onChange: (() -> Unit)? = null

    fun toggleFire() {
        fireReacted = !fireReacted
        fireCount = (fireCount + if (fireReacted) 1 else -1).coerceAtLeast(0)
        onChange?.invoke()
    }

    fun toggleUpvote() {
        upvoted = !upvoted
        upvotes = (upvotes + if (upvoted) 1 else -1).coerceAtLeast(0)
        onChange?.invoke()
    }

    fun landFire() {
        if (!isOwn || showsFire) return
        showsFire = true
        onChange?.invoke()
    }

    fun showReply() {
        if (!isOwn || showsReply) return
        showsReply = true
        onChange?.invoke()
    }
}

/**
 * After Send: the 🔥 lands [SandboxSamples.FIRE_DELAY_MILLIS] after [start], the sample reply
 * [SandboxSamples.REPLY_DELAY_MILLIS] later. [cancel] stops what hasn't happened. On the [scheduler] (the main thread).
 */
internal class OwnReplyTimeline(
    private val scheduler: Scheduler,
    private val onFire: () -> Unit,
    private val onReply: () -> Unit,
) {
    private var fire: Runnable? = null
    private var reply: Runnable? = null
    val isRunning: Boolean get() = fire != null || reply != null

    fun start() {
        cancel()
        val f = Runnable {
            fire = null
            safely("sample fire") { onFire() }
            val r = Runnable {
                reply = null
                safely("sample reply") { onReply() }
            }
            reply = r
            scheduler.postDelayed(r, SandboxSamples.REPLY_DELAY_MILLIS)
        }
        fire = f
        scheduler.postDelayed(f, SandboxSamples.FIRE_DELAY_MILLIS)
    }

    fun cancel() {
        fire?.let { scheduler.cancel(it) }
        reply?.let { scheduler.cancel(it) }
        fire = null
        reply = null
    }
}

// ---- Views ----

private const val SHADOW_INK: Int = 0xFF050838.toInt()

/**
 * The approved design's colors where they differ from pintiv's theme: in the light theme the card's and the
 * chips' border, the dividers and the times are the design's; the dark theme keeps pintiv's own. The team's avatar is
 * the design's green in either.
 */
internal object SampleLook {
    const val CARD_STROKE: Int = 0xFFE4E7EF.toInt()
    const val LINE: Int = 0xFFECEEF4.toInt()
    const val AGE: Int = 0xFF8A90A6.toInt()
    const val TEAM_AVATAR: Int = 0xFF2F6B5A.toInt()

    fun stroke(theme: PintivTheme): Int = if (SheetTheme.isDark(theme)) theme.outlineVariant else CARD_STROKE
    fun line(theme: PintivTheme): Int = if (SheetTheme.isDark(theme)) theme.outlineVariant else LINE
    fun age(theme: PintivTheme): Int = if (SheetTheme.isDark(theme)) theme.onSurfaceVariant else AGE
}

/** The design's smiley: a 14 dp outlined face (a circle, two eyes and a smile), in [color]. Display only. */
internal class SmileyDrawable(context: Context, color: Int) : android.graphics.drawable.Drawable() {
    private val size = context.dp(14)

    /** Its outline's width, in pixels (debug API). */
    val strokePx: Float get() = line.strokeWidth
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val arc = android.graphics.RectF()

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun draw(canvas: Canvas) = safely("sample pin smiley paint") {
        val b = bounds
        val d = minOf(b.width(), b.height()).toFloat()
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val r = d / 2f - line.strokeWidth / 2f
        canvas.drawCircle(cx, cy, r, line)
        canvas.drawCircle(cx - d * 0.17f, cy - d * 0.12f, line.strokeWidth * 0.5f, dot)
        canvas.drawCircle(cx + d * 0.17f, cy - d * 0.12f, line.strokeWidth * 0.5f, dot)
        arc.set(cx - d * 0.2f, cy - d * 0.1f, cx + d * 0.2f, cy + d * 0.26f)
        canvas.drawArc(arc, 25f, 130f, false, line)
    }

    override fun setAlpha(alpha: Int) {
        line.alpha = alpha
        dot.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        line.colorFilter = colorFilter
        dot.colorFilter = colorFilter
    }

    @Deprecated("Drawable API")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/**
 * A sample pin: the design's numbered pin (a 26 dp white disc with an accent ring and number; filled with the accent
 * while its thread is open) and, beside it, a "Sample" tag. Its touch area is at least 48 dp tall and covers the tag.
 */
@SuppressLint("ViewConstructor")
internal class SamplePinView(context: Context, private val theme: PintivTheme, val sample: SandboxSample) : View(context) {
    private val discR = dpF(13f)
    private val tagH = dpF(20f)
    private val tagGap = dpF(4f)
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    // The pin visibility rule's colors, worked out once (the theme doesn't change while the view lives).
    private val look = PinMarkerLook(theme.primary)
    private val plainText = if (look.dark) theme.primary else BrandingEnvironment.onWhite(theme.primary)
    /** Room at the start for the disc's soft shadow (the view starts this far before the disc). */
    private val padL = dpF(8f)

    // The design's soft shadows: the disc's 0/4/14 at 16%, the tag's 0/2/6 at 10% (blurred, in a software layer).
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(41, 5, 8, 56)
        maskFilter = android.graphics.BlurMaskFilter(dpF(6f), android.graphics.BlurMaskFilter.Blur.NORMAL)
    }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = dpF(11f)
    }
    private val tagFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val tagShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(26, 5, 8, 56)
        maskFilter = android.graphics.BlurMaskFilter(dpF(3f), android.graphics.BlurMaskFilter.Blur.NORMAL)
    }
    private val tagStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SampleLook.CARD_STROKE
        style = Paint.Style.STROKE
        strokeWidth = dpF(1f)
    }
    private val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF5A6079.toInt()
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = dpF(10.5f)
    }
    private val tagLabel = context.getString(R.string.pintiv_sample_tag)

    /** Whether the disc's and the tag's shadows are soft (blurred), as designed (debug API). */
    val hasSoftShadows: Boolean get() = shadow.maskFilter != null && tagShadow.maskFilter != null
    private val tagW = Math.ceil(tagText.measureText(tagLabel).toDouble()).toFloat() + dpF(14f)

    /** Its thread is open. */
    var isOpen: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** The whole control's size: the disc, the gap and the tag, 48 dp tall. */
    val widthPx: Int = Math.ceil((padL + discR * 2 + tagGap + tagW + dpF(6f)).toDouble()).toInt()
    val heightPx: Int = dp(48)

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.pintiv_sample_pin_description, sample.number, context.getString(sample.text))
        tag = "pintiv.samplePin.${sample.number}"
        // BlurMaskFilter draws only in software: a small view, drawn rarely (no animation).
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    /** Places the view so the disc's center is on ([cx], [cy]) (view pixels of the parent). */
    fun placeAt(cx: Float, cy: Float) {
        translationX = Math.round(cx - discR - padL).toFloat()
        translationY = Math.round(cy - heightPx / 2f).toFloat()
    }

    /** The disc's center in the parent. */
    val pinCenterX: Float get() = translationX + padL + discR

    /** The disc's center from the view's start (debug API: where to tap it). */
    val discCenterOffset: Float get() = padL + discR
    val pinCenterY: Float get() = translationY + heightPx / 2f

    /** The disc and the tag, in the parent (what a card keeps clear of). */
    fun visibleBox(): Box = Box(translationX + padL, pinCenterY - discR, translationX + widthPx, pinCenterY + discR)

    override fun onDraw(canvas: Canvas) {
        safely("sample pin") {
            val cy = height / 2f
            val cx = padL + discR
            canvas.drawCircle(cx, cy + dpF(4f), discR, shadow)
            // The pin visibility rule, as the pins in pin mode: white on the pin is its edge color (dark ink on a light
            // pin color); a closed one's white disc is the ink then, with the color itself as its ring and number.
            disc.color = if (isOpen) theme.primary else look.plainFill
            canvas.drawCircle(cx, cy, discR, disc)
            ring.color = if (isOpen) look.edge else theme.primary
            ring.strokeWidth = if (isOpen) dpF(1.8f) else dpF(1.4f)
            canvas.drawCircle(cx, cy, discR - ring.strokeWidth / 2f, ring)
            number.color = if (isOpen) look.edge else plainText
            val fm = number.fontMetrics
            canvas.drawText(sample.number.toString(), cx, cy - (fm.ascent + fm.descent) / 2f, number)
            val left = padL + discR * 2 + tagGap
            val top = cy - tagH / 2f
            canvas.drawRoundRect(left, top + dpF(2f), left + tagW, top + tagH + dpF(2f), tagH / 2f, tagH / 2f, tagShadow)
            canvas.drawRoundRect(left, top, left + tagW, top + tagH, tagH / 2f, tagH / 2f, tagFill)
            val h = tagStroke.strokeWidth / 2f
            canvas.drawRoundRect(left + h, top + h, left + tagW - h, top + tagH - h, tagH / 2f - h, tagH / 2f - h, tagStroke)
            val tf = tagText.fontMetrics
            canvas.drawText(tagLabel, left + dpF(7f), cy - (tf.ascent + tf.descent) / 2f, tagText)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("sample pin accessibility") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Button::class.java.name
        info.isSelected = isOpen
    }
}

/** "Samples · sandbox key only": a light amber capsule with an amber border and dark amber text (either theme). */
internal fun samplesLabel(context: Context): TextView = TextView(context).apply {
    setText(R.string.pintiv_samples_label)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    setTextColor(0xFF6B4500.toInt())
    gravity = Gravity.CENTER
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
    includeFontPadding = false
    setPadding(dp(10), 0, dp(10), 0)
    minHeight = dp(26)
    background = rounded(0xFFFFF7E6.toInt(), dpF(13f), 0xFFF2D28B.toInt(), dp(1))
    isClickable = false
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    tag = "pintiv.samplesLabel"
}

/** "Your users get this when you reply.": a lilac pill of its own, beside the person's "Your feedback" card. */
internal fun samplesCallout(context: Context, theme: PintivTheme): TextView = TextView(context).apply {
    setText(R.string.pintiv_sample_callout)
    style(Type.LABEL_LARGE, theme.onPrimaryContainer)
    gravity = Gravity.CENTER
    setPadding(dp(14), dp(10), dp(14), dp(10))
    background = rounded(theme.primaryContainer, dpF(12f))
    elevation = dpF(3f)
    isClickable = false
    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    tag = "pintiv.sampleCallout"
}

/**
 * The card's content: "Sample" (or "Your feedback") and ×, then the comment with its byline, and the 🔥, the upvote box or
 * the team's reply. Display only, apart from × and the two on-screen toggles.
 */
@SuppressLint("ViewConstructor")
internal class SampleCardView(
    context: Context,
    private val theme: PintivTheme,
    val model: SampleThreadModel,
    /** The app's name for the replies (null: "The team"). */
    private val appName: String?,
    /** The person's comment, for their own card only (shown here, kept nowhere else). */
    ownComment: String?,
    private val onClose: () -> Unit,
) : LinearLayout(context) {
    private val scroll = ScrollView(context)
    private val content = LinearLayout(context)
    private var fireChip: TextView? = null
    private var smiley: SmileyDrawable? = null
    private var fireRow: View? = null
    private var upvoteBox: LinearLayout? = null
    private var upvoteCount: TextView? = null
    private var upvoteArrow: ImageView? = null
    private val replyViews = ArrayList<View>()
    val closeButton = ImageView(context)

    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    init {
        orientation = VERTICAL
        isClickable = true // the card takes its own taps: none drop a pin under it
        background = rounded(theme.surface, dpF(16f), SampleLook.stroke(theme), dp(1))
        // 8 dp in all (with its translationZ): the design's soft 0/10/30 shadow, over the pins and the hint.
        elevation = dpF(4f)
        clipToOutline = true
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            accessibilityPaneTitle = context.getString(if (model.isOwn) R.string.pintiv_sample_your_feedback else R.string.pintiv_sample_tag)
        }
        content.orientation = VERTICAL
        content.addView(head(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.addView(divider(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
        val sample = model.sample
        if (sample != null) {
            content.addView(sampleMessage(sample), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            if (sample.extra == SampleExtra.TEAM_REPLY) {
                content.addView(divider(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
                val name = appName ?: context.getString(R.string.pintiv_author_team)
                content.addView(
                    teamRow(name, sampleReply = false, whenText = context.getString(R.string.pintiv_sample3_reply_when), text = context.getString(R.string.pintiv_sample3_reply)),
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
                )
            }
        } else {
            content.addView(ownMessage(ownComment.orEmpty()), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            val name = appName?.let { context.getString(R.string.pintiv_sample_reply_team, it) } ?: context.getString(R.string.pintiv_author_team)
            val line = divider()
            val reply = teamRow(name, sampleReply = true, whenText = null, text = context.getString(R.string.pintiv_sample_reply))
            replyViews.add(line)
            replyViews.add(reply)
            content.addView(line, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
            content.addView(reply, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            replyViews.forEach { it.visibility = GONE }
        }
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(content)
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        tag = if (model.isOwn) "pintiv.ownSampleThread" else "pintiv.sampleThread"
        refresh(animate = false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST))
        } catch (t: Throwable) {
            setMeasuredDimension(0, 0)
            failed("sample pin card measure", t)
        }
    }

    /** Debug API: the head's height, the comment's line height and the smiley's outline, in pixels. */
    fun metrics(): Map<String, Float> {
        val m = HashMap<String, Float>()
        (content.getChildAt(0))?.let { m["headHeight"] = it.height.toFloat() }
        findViewWithTag<TextView>("pintiv.sampleThread.text")?.let { m["textLineHeight"] = it.lineHeight.toFloat() }
        smiley?.let { m["smileyStroke"] = it.strokePx }
        return m
    }

    // ---- 48 dp touch targets ----
    // The design draws × at 36 dp and the 🔥 chip 24 dp tall; each still takes touches across 48 dp around its center
    // (a touch near it, but not on it or on another control, goes to it).

    private var expandedTarget: View? = null
    private val hitLoc = IntArray(2)
    private val ownLoc = IntArray(2)

    private fun expandedTargetAt(x: Float, y: Float): View? {
        getLocationOnScreen(ownLoc)
        val sx = ownLoc[0] + x
        val sy = ownLoc[1] + y
        val half = dpF(24f)
        for (v in listOfNotNull(closeButton, fireChip, upvoteBox)) {
            if (!v.isShown || !v.isClickable || v.width == 0) continue
            v.getLocationOnScreen(hitLoc)
            val cx = hitLoc[0] + v.width / 2f
            val cy = hitLoc[1] + v.height / 2f
            val hx = maxOf(half, v.width / 2f)
            val hy = maxOf(half, v.height / 2f)
            val onIt = sx >= hitLoc[0] && sx <= hitLoc[0] + v.width && sy >= hitLoc[1] && sy <= hitLoc[1] + v.height
            if (!onIt && sx >= cx - hx && sx <= cx + hx && sy >= cy - hy && sy <= cy + hy) return v
        }
        return null
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        try {
            if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) expandedTarget = expandedTargetAt(ev.x, ev.y)
            val target = expandedTarget
            if (target != null) {
                // Handed to the control as a touch on its center.
                val copy = android.view.MotionEvent.obtain(ev)
                copy.setLocation(target.width / 2f, target.height / 2f)
                val handled = target.dispatchTouchEvent(copy)
                copy.recycle()
                val a = ev.actionMasked
                if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) expandedTarget = null
                return handled
            }
        } catch (t: Throwable) {
            expandedTarget = null
            failed("sample pin card touch", t)
        }
        // The card is pintiv's own: a touch on it never reaches the frozen screen below, whatever happened.
        return safelyOr("sample pin card touch dispatch", true) { super.dispatchTouchEvent(ev) }
    }

    /** Shows the model's counts and whether the 🔥 and the reply are in. */
    fun refresh(animate: Boolean) {
        fireChip?.let { chip ->
            chip.text = context.getString(R.string.pintiv_sample_fire_chip, model.fireCount)
            chip.contentDescription = context.getString(R.string.pintiv_sample_fire_description, model.fireCount)
            chip.isSelected = model.fireReacted
        }
        upvoteBox?.let { box ->
            val on = model.upvoted
            val color = if (on) theme.primary else theme.onSurface
            upvoteCount?.text = model.upvotes.toString()
            upvoteCount?.setTextColor(color)
            upvoteArrow?.setImageDrawable(IconDrawable(context, Icon.CHEVRON, 6f, color))
            box.background = rounded(if (on) theme.primaryContainer else Color.TRANSPARENT, dpF(10f), if (on) theme.primary else SampleLook.stroke(theme), Math.round(dpF(1.5f)))
            box.contentDescription = context.getString(R.string.pintiv_sample_upvote_description, model.upvotes)
            box.isSelected = on
        }
        if (!model.isOwn) return
        val motion = animate && animationsEnabled(context)
        fireRow?.let { row ->
            val shows = model.showsFire
            if ((row.visibility == VISIBLE) != shows) {
                row.visibility = if (shows) VISIBLE else GONE
                if (shows && motion) {
                    row.scaleX = 0.4f
                    row.scaleY = 0.4f
                    row.alpha = 0f
                    row.pivotX = 0f
                    row.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(420)
                        .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
                }
            }
        }
        val shows = model.showsReply
        for (v in replyViews) {
            if ((v.visibility == VISIBLE) == shows) continue
            v.visibility = if (shows) VISIBLE else GONE
            if (shows && motion) {
                v.alpha = 0f
                v.animate().alpha(1f).setDuration(250).start()
            }
        }
    }

    // ---- Pieces ----

    private fun divider(): View = View(context).apply {
        setBackgroundColor(SampleLook.line(theme))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** The design's 14/20 type: a 20 dp line (scaled with the font size). */
    private fun TextView.lineHeight20() {
        val px = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20f, resources.displayMetrics))
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            lineHeight = px
        } else {
            val natural = paint.getFontMetricsInt(null)
            if (natural > 0 && px > natural) setLineSpacing((px - natural).toFloat(), 1f)
        }
    }

    private fun text(s: String, sp: Float, medium: Boolean, color: Int, lines: Int = 1): TextView = TextView(context).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        setTextColor(color)
        maxLines = lines
        if (lines != Int.MAX_VALUE) ellipsize = TextUtils.TruncateAt.END
    }

    /** A chip: the Sample and Sample reply tags (a capsule), or Team (10 dp corners, the accent's container). */
    private fun chip(s: String, team: Boolean): TextView = text(s, 11.5f, true, if (team) theme.onPrimaryContainer else theme.onSurfaceVariant).apply {
        setPadding(dp(8), dp(2), dp(8), dp(2))
        includeFontPadding = false
        minHeight = dp(22)
        gravity = Gravity.CENTER_VERTICAL
        background = if (team) rounded(theme.primaryContainer, dpF(10f)) else rounded(theme.surfaceContainer, dpF(11f), SampleLook.stroke(theme), dp(1))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** "Sample" (a sample) or "Your feedback", and ×. */
    private fun head(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, 0, 0)
            // The design's head: 36 or 40 dp inside the card's 1 dp border.
            minimumHeight = dp(if (model.isOwn) 37 else 41)
        }
        val lead = if (model.isOwn) {
            text(context.getString(R.string.pintiv_sample_your_feedback), 13f, true, theme.onSurface)
        } else {
            chip(context.getString(R.string.pintiv_sample_tag), team = false).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) lead.isAccessibilityHeading = true
        row.addView(lead, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        row.addView(View(context), LayoutParams(0, 1, 1f))
        closeButton.apply {
            setImageDrawable(IconDrawable(context, Icon.CLOSE, 10f, theme.onSurfaceVariant))
            scaleType = ImageView.ScaleType.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.pintiv_thread_close)
            background = ripple(null, android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.BLACK)
            }, SheetTheme.ripple(theme))
            setOnClickListener { safely("sample close") { onClose() } }
        }
        row.addView(closeButton, LayoutParams(dp(36), dp(36)))
        return row
    }

    private fun avatar(letter: String, bg: Int, fg: Int): View = TextView(context).apply {
        text = letter
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(fg)
        gravity = Gravity.CENTER
        includeFontPadding = false
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(bg)
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * A message: the byline (the avatar, the name, a Team or Sample reply chip, when), the text and [below], in a
     * column. [chip]: null none, false Team, true Sample reply.
     */
    private fun column(avatar: View, name: String, chip: Boolean?, whenText: String?, body: String, lines: Int, below: View?): LinearLayout {
        val byline = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        byline.addView(avatar, LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(7) })
        byline.addView(text(name, 13f, true, theme.onSurface).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { weight = 0f })
        if (chip != null) {
            val c = if (chip) chip(context.getString(R.string.pintiv_sample_reply_tag), team = false) else chip(context.getString(R.string.pintiv_team_badge), team = true)
            byline.addView(c, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) })
        }
        if (whenText != null) {
            byline.addView(text(whenText, 12f, false, SampleLook.age(theme)).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) })
        }
        byline.isFocusable = true
        byline.contentDescription = if (whenText != null) "$name, $whenText" else name
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(byline, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(text(body, 14f, false, theme.onSurface, lines).apply { lineHeight20() }.apply { tag = "pintiv.sampleThread.text" }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        if (below != null) col.addView(below, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        return col
    }

    private fun padded(v: View, bottomDp: Int = 14): View = FrameLayout(context).apply {
        setPadding(dp(14), dp(12), dp(14), dp(bottomDp))
        addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun sampleMessage(sample: SandboxSample): View {
        val name = context.getString(sample.name)
        val below = if (sample.extra == SampleExtra.FIRE) reactions() else null
        val col = column(
            avatar(SandboxSamples.initial(name), sample.avatarBg, sample.avatarFg), name, null,
            context.getString(sample.whenText), context.getString(sample.text), Int.MAX_VALUE, below,
        )
        if (sample.extra != SampleExtra.UPVOTE) return padded(col)
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
        }
        row.addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(upvoteBoxView(), LayoutParams(dp(44), dp(48)).apply { marginStart = dp(10) })
        return padded(row)
    }

    private fun ownMessage(comment: String): View {
        val row = reactions()
        row.visibility = GONE
        fireRow = row
        val av = ImageView(context).apply {
            setImageDrawable(MarkAvatarDrawable.you(context, theme, 24f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        return padded(column(av, context.getString(R.string.pintiv_sample_you), null, context.getString(R.string.pintiv_sample_just_now), comment, 4, row), bottomDp = 10)
    }

    private fun teamRow(name: String, sampleReply: Boolean, whenText: String?, text: String): View {
        val col = column(avatar(SandboxSamples.initial(name), SampleLook.TEAM_AVATAR, Color.WHITE), name, sampleReply, whenText, text, Int.MAX_VALUE, null)
        val box = padded(col)
        box.isFocusable = true
        val chip = context.getString(if (sampleReply) R.string.pintiv_sample_reply_tag else R.string.pintiv_team_badge)
        box.contentDescription = listOfNotNull(name, chip, whenText, text).joinToString(", ")
        // Read as one block: its parts aren't read again.
        col.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        box.tag = if (sampleReply) "pintiv.sampleThread.sampleReply" else "pintiv.sampleThread.teamReply"
        return box
    }

    /** 🔥 and its count (the accent's chip), then the smiley. */
    private fun reactions(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chip = text("", 12f, true, BrandingEnvironment.accentText(theme)).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(8), dp(3), dp(8), dp(3))
            minHeight = dp(24)
            background = ripple(rounded(theme.primaryContainer, dpF(10f), theme.primary, dp(1)), rounded(Color.BLACK, dpF(10f)), SheetTheme.ripple(theme))
            isClickable = true
            isFocusable = true
            tag = "pintiv.sampleThread.fire"
            setOnClickListener { safely("sample fire") { model.toggleFire() } }
        }
        fireChip = chip
        row.addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        val face = SmileyDrawable(context, theme.onSurfaceVariant)
        if (smiley == null) smiley = face
        val smiley = ImageView(context).apply {
            setImageDrawable(face)
            scaleType = ImageView.ScaleType.CENTER
            background = rounded(theme.surfaceContainer, dpF(10f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(smiley, LayoutParams(dp(26), dp(20)).apply { marginStart = dp(6) })
        return row
    }

    /** The upvote box: ▲ over the count. */
    private fun upvoteBoxView(): View {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            tag = "pintiv.sampleThread.upvote"
            setOnClickListener { safely("sample upvote") { model.toggleUpvote() } }
        }
        val arrow = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            rotation = -90f
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        box.addView(arrow, LayoutParams(dp(14), dp(14)))
        val count = text("", 13f, true, theme.onSurface).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        box.addView(count, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1) })
        upvoteBox = box
        upvoteCount = count
        upvoteArrow = arrow
        return box
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) = safely("sample pin card accessibility") {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.app.Dialog::class.java.name
    }
}

// ---- The controller ----

/**
 * Pin mode's Sample feedback, owned by the overlay while it shows: the sample pins, the label, the open card (a sample's
 * thread or the person's own feedback after Send) and the timed 🔥 and reply. Main thread only; nothing here touches the
 * network, the disk or the pins client: its only output is [emit]'s three counts.
 */
internal class SandboxSamplesLayer(
    private val root: OverlayRootView,
    private val shot: ScreenshotView,
    /** The app's theme: the pins and the label over the frozen screen. */
    private val screenTheme: PintivTheme,
    /** The comment sheet's theme: the cards. */
    private val sheetTheme: PintivTheme,
    private val setup: SandboxSamplesSetup,
    scheduler: Scheduler,
    private val emit: (PintivEvent, PintivEventProperties) -> Unit,
    /** The app's tab bar's top, in this overlay's pixels (null: none), read once when pin mode opened. */
    private val navBarTop: Float?,
    /** `sandboxSamplesShown` is counted (once per pin mode: false when they come back after pins had the screen). */
    countsShown: Boolean,
) {
    private val context: Context = root.context
    val pins: List<SamplePinView> = SandboxSamples.ALL.map { SamplePinView(context, screenTheme, it) }
    val label: TextView = samplesLabel(context)
    private val callout: TextView = samplesCallout(context, sheetTheme)
    private var card: SampleCardView? = null

    /** A sample's card is open: a fresh config waits for it to close. */
    val isBusy: Boolean get() = card != null

    /** The open card's sample (1 to 3), or 0 for the person's own feedback; -1 with none open. */
    var openCard: Int = -1
        private set
    private var ownPin: NormalizedPoint? = null
    private var ownModel: SampleThreadModel? = null

    /** The person's comment as its "Your feedback" box shows it (on screen only), to open the box again. */
    private var ownComment: String? = null

    /** The sample reply showed in this pin mode (it shows once). */
    var replyShown: Boolean = false
        private set
    private var torn = false
    private var hidden = false
    private var composing = false
    private val timeline = OwnReplyTimeline(scheduler, onFire = { ownModel?.landFire() }, onReply = { replyArrived() })

    val isCardOpen: Boolean get() = card != null

    init {
        // Over the screenshot and the person's sent pins, under the strip, the hint, the sheet and the dock: the label
        // first, so the pins draw above it.
        var at = root.samplesInsertIndex()
        root.addView(label, at++, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        for (p in pins) {
            p.setOnClickListener { safely("sample pin") { pinTapped(p.sample.number) } }
            root.addView(p, at++, FrameLayout.LayoutParams(p.widthPx, p.heightPx, Gravity.TOP or Gravity.LEFT))
        }
        callout.visibility = View.GONE
        // Above the card (and clear of its shadow), as drawn.
        callout.translationZ = callout.dpF(8f)
        root.addView(callout, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        if (countsShown) SandboxSamplesEvents.shown(emit)
        reposition()
    }

    // ---- Layout ----

    /** The pins follow the screenshot (zoom, pan, the sheet's shift, a size change); the label and an open card too. */
    fun reposition() {
        if (torn) return
        val ownTip = if (composing) shot.pinTip() else null
        for ((i, p) in pins.withIndex()) {
            val pos = SandboxSamples.POSITIONS.getOrNull(i) ?: continue
            val at = shot.normalizedToView(pos.first.toDouble(), pos.second.toDouble())
            if (at == null) {
                p.visibility = View.INVISIBLE
                continue
            }
            p.placeAt(at.first, at.second)
            // Writing a comment: a sample pin over the person's own pin steps aside (it never covers it).
            val covers = composing && ownTip?.let { SandboxSamples.overlaps(p.visibleBox(), SandboxSamples.ownPinBox(it.first, it.second, root.resources.displayMetrics.density)) } == true
            if (!hidden) p.visibility = if (covers) View.INVISIBLE else View.VISIBLE
        }
        placeLabel()
        placeCard()
    }

    private fun bottomLimit(): Float {
        val h = root.height.toFloat()
        var bottom = h - root.currentSafe.bottom - root.dpF(8f)
        for (top in root.bottomControlTops()) bottom = minOf(bottom, top - root.dpF(8f))
        return bottom
    }

    private fun topLimit(): Float = maxOf(root.stripBottom(), root.currentSafe.top.toFloat()) + root.dpF(8f)

    private fun placeLabel() {
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val safe = root.currentSafe
        label.measure(
            View.MeasureSpec.makeMeasureSpec((w - safe.left - safe.right - root.dp(32)).coerceAtLeast(0), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val lw = label.measuredWidth
        val lh = label.measuredHeight
        var bottom = minOf(SandboxSamples.labelBottom(h.toFloat(), safe.bottom.toFloat(), navBarTop, root.dpF(21f)), bottomLimit())
        bottom = maxOf(bottom, topLimit() + lh)
        label.translationX = Math.round((w - lw) / 2f).toFloat()
        label.translationY = Math.round(bottom - lh).toFloat()
    }

    /** What the card points at, in the overlay: the sample's disc, or the person's own pin (its bubble above the tip). */
    private fun cardTarget(): Box? {
        val r = root.dpF(14f)
        return when {
            openCard in 1..3 -> pins.getOrNull(openCard - 1)?.let { Box(it.pinCenterX - r, it.pinCenterY - r, it.pinCenterX + r, it.pinCenterY + r) }
            openCard == 0 -> ownPin?.let { p ->
                val at = shot.normalizedToView(p.x, p.y) ?: return null
                val cy = at.second - r
                Box(at.first - r, cy - r, at.first + r, cy + r)
            }
            else -> null
        }
    }

    private fun placeCard() {
        val c = card
        if (c == null) {
            callout.visibility = View.GONE
            return
        }
        val target = cardTarget() ?: return
        val w = root.width.takeIf { it > 0 } ?: return
        val safe = root.currentSafe
        val side = root.dp(16)
        // The design's card: the screen's width less 16 dp each side (at most 480 dp, on a tablet).
        val cw = minOf(root.dp(480), (w - safe.left - safe.right - 2 * side).coerceAtLeast(root.dp(200)))
        val lp = c.layoutParams
        if (lp != null && lp.width != cw) {
            lp.width = cw
            c.layoutParams = lp
        }
        c.maxHeightPx = Int.MAX_VALUE
        c.measure(View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val natural = c.measuredHeight.toFloat()
        val gap = root.dpF(8f)
        val showsCallout = openCard == 0 && ownModel?.showsReply == true
        var calloutH = 0f
        if (showsCallout) {
            callout.measure(View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            calloutH = callout.measuredHeight + root.dpF(12f)
        }
        val top = topLimit()
        val bottom = minOf(bottomLimit(), label.translationY - gap)
        val below = bottom - (target.bottom + gap)
        val above = (target.top - gap) - top
        val wanted = maxOf(root.dpF(60f), natural)
        val down = wanted + calloutH <= below || below >= above
        val height = minOf(wanted, maxOf(root.dpF(60f), (if (down) below else above) - calloutH))
        val y = if (down) target.bottom + gap else target.top - gap - height
        val left = ((target.left + target.right) / 2f - cw / 2f)
            .coerceIn((safe.left + side).toFloat(), (w - safe.right - side - cw).toFloat().coerceAtLeast((safe.left + side).toFloat()))
        c.maxHeightPx = Math.round(height)
        c.translationX = Math.round(left).toFloat()
        c.translationY = Math.round(y).toFloat()
        callout.visibility = if (showsCallout) View.VISIBLE else View.GONE
        if (showsCallout) {
            val cwOut = callout.measuredWidth
            val ch = callout.measuredHeight
            callout.translationX = Math.round(left + cw / 2f - cwOut / 2f).toFloat()
            callout.translationY = Math.round(if (down) y + height + root.dpF(12f) else y - root.dpF(12f) - ch).toFloat()
        }
    }

    // ---- Visibility ----

    /**
     * Hidden while anything else has pin mode: the person's own pin and the comment, the drawing tools, another stage.
     * An open card closes (the person's own card's timed reply waits for nobody).
     */
    fun setHidden(hide: Boolean) {
        if (torn || hide == hidden) return
        hidden = hide
        if (hide) closeCard()
        val v = if (hide) View.GONE else View.VISIBLE
        label.visibility = if (composing) View.GONE else v
        pins.forEach { it.visibility = v }
        if (!hide) {
            // A fade while they were hidden (a finger down to drop the person's pin) never reached the label: it shows
            // again at full strength, unless the controls are faded right now.
            label.animate().cancel()
            label.alpha = if (root.controlsFaded) 0f else 1f
            reposition()
        }
    }

    val isHidden: Boolean get() = hidden

    /**
     * The person's own pin is down and its comment is being written: the sample pins stay where they are, as the
     * design draws them, but take no taps (a tap moves the person's pin); the label steps aside behind the dock, and
     * an open card closes.
     */
    fun setComposing(on: Boolean) {
        if (torn || on == composing) return
        composing = on
        if (on) closeCard()
        for (p in pins) {
            p.isClickable = !on
            p.isFocusable = !on
            p.importantForAccessibility = if (on) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        label.visibility = if (on || hidden) View.GONE else View.VISIBLE
        // A fade from a finger down while writing never stays on the pins, nor one from before on the label.
        for (p in pins) {
            p.animate().cancel()
            p.alpha = 1f
        }
        if (!on && !hidden) {
            label.animate().cancel()
            label.alpha = if (root.controlsFaded) 0f else 1f
        }
        reposition()
    }

    val isComposing: Boolean get() = composing

    /** The views that fade with the strip while a finger is down (the label; the pins stay, as the others' pins do). */
    /**
     * The views that fade while a finger is down: the label; while a comment is written, the sample pins too (the person
     * is dragging their own pin, and its magnifier shows).
     */
    fun fadeViews(): List<View> = when {
        hidden -> emptyList()
        composing -> pins
        else -> listOf(label)
    }

    // ---- Taps ----

    private fun pinTapped(number: Int) {
        if (torn || hidden || composing) return
        if (openCard == number) closeCard() else openSample(number)
    }

    /** Opens sample [number]'s thread (1 to 3). */
    fun openSample(number: Int) {
        if (torn) return
        val sample = SandboxSamples.ALL.firstOrNull { it.number == number } ?: return
        closeCard()
        showCard(SampleThreadModel(sample), number, null)
        pins.forEach { it.isOpen = it.sample.number == number }
        SandboxSamplesEvents.opened(emit, number)
    }

    /** A tap on the screenshot: an open card closes (and the tap drops nothing). */
    fun handleCanvasTap(): Boolean {
        if (torn || card == null) return false
        closeCard()
        return true
    }

    private fun showCard(model: SampleThreadModel, which: Int, ownComment: String?) {
        val c = SampleCardView(context, sheetTheme, model, setup.appName, ownComment) { closeCard() }
        model.onChange = {
            safely("sample card") {
                if (card === c) {
                    c.refresh(animate = true)
                    placeCard()
                }
            }
        }
        c.translationZ = c.dpF(4f)
        card = c
        openCard = which
        root.addView(c, root.indexOfChild(callout), FrameLayout.LayoutParams(root.dp(320), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        c.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            safely("sample pin card layout") { if (b - t != ob - ot) c.post { safely("sample card") { if (card === c) placeCard() } } }
        }
        placeCard()
        root.sampleCardToggled(true)
        c.post { safely("sample card a11y") { c.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) } }
    }

    /**
     * Closes the card. The person's own card closing before its reply showed drops the reply. [notify]: the overlay
     * hears of it (not while everything goes).
     */
    fun closeCard(notify: Boolean = true) {
        val c = card ?: return
        if (openCard == 0 && !replyShown) timeline.cancel()
        c.model.onChange = null
        card = null
        openCard = -1
        root.removeView(c)
        callout.visibility = View.GONE
        pins.forEach { it.isOpen = false }
        if (notify) root.sampleCardToggled(false)
    }

    // ---- After Send ----

    /**
     * The person's comment went (its pin at [pin]): "Your feedback" opens on it, the 🔥 lands after a second and the
     * sample reply a second later. On screen only; once per pin mode (until the reply has shown). [comment] is shown
     * on this card and kept nowhere else.
     */
    fun commentSent(pin: NormalizedPoint?, comment: String) {
        if (torn || hidden || replyShown || timeline.isRunning || pin == null) return
        closeCard()
        ownPin = pin
        val model = SampleThreadModel(null)
        ownModel = model
        ownComment = SandboxSamples.shownComment(comment)
        showCard(model, 0, ownComment)
        timeline.start()
    }

    private fun replyArrived() {
        val model = ownModel ?: return
        if (torn || card?.model !== model) return
        model.showReply()
        replyShown = true
        SandboxSamplesEvents.replyShown(emit)
        val name = setup.appName?.let { context.getString(R.string.pintiv_sample_reply_team, it) } ?: context.getString(R.string.pintiv_author_team)
        root.announceForAccessibility(context.getString(R.string.pintiv_sample_reply_spoken, name))
        placeCard()
    }

    /** Undo, or the comment came back after a failure: its card and the timed 🔥 and reply go (they start again on the next Send). */
    fun commentUndone() {
        if (openCard == 0) closeCard()
        timeline.cancel()
        replyShown = false
        ownPin = null
        ownModel = null
        ownComment = null
    }

    /** Whether [pin] is the person's own pin whose "Your feedback" box this layer has (until it lands). */
    fun isOwnPin(pin: NormalizedPoint?): Boolean = !torn && pin != null && ownModel != null && ownPin == pin

    /**
     * A tap on the person's own pin while its "Your feedback" box is this layer's (it hasn't landed): the box opens
     * again, or closes when it's open. False when the pin isn't that one (its thread opens instead).
     */
    fun openOwn(pin: NormalizedPoint?): Boolean {
        if (!isOwnPin(pin) || hidden || composing) return false
        if (openCard == 0) {
            closeCard()
            return true
        }
        val model = ownModel ?: return false
        closeCard()
        showCard(model, 0, ownComment)
        return true
    }

    /**
     * The person's own pin landed: its "Your feedback" box was the pin's only until now; it closes,
     * and from here a tap on the pin opens its real thread. The 🔥 and the reply stay once per pin mode.
     */
    fun ownLanded(pin: NormalizedPoint?) {
        if (!isOwnPin(pin)) return
        if (openCard == 0) closeCard()
        timeline.cancel()
        ownModel = null
        ownComment = null
    }

    /** Pin mode ended, or something else took the screen: everything goes, at once. */
    fun release() {
        if (torn) return
        timeline.cancel()
        closeCard(notify = false)
        torn = true
        root.removeView(label)
        root.removeView(callout)
        pins.forEach { root.removeView(it) }
    }

    /** Debug API: a control's center on the screen ("pin1" to "pin3", "label", "close", "fire", "upvote"). */
    fun controlCenterOnScreen(name: String): IntArray? {
        val v: View = when (name) {
            "pin1", "pin2", "pin3" -> pins.getOrNull(name.removePrefix("pin").toInt() - 1)
            "label" -> label
            "callout" -> callout
            "card" -> card
            "close" -> card?.closeButton
            "fire" -> card?.findViewWithTag("pintiv.sampleThread.fire")
            "upvote" -> card?.findViewWithTag("pintiv.sampleThread.upvote")
            else -> null
        } ?: return null
        if (!v.isShown || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        // A pin's disc, not the middle of the disc and its tag.
        if (v is SamplePinView) return intArrayOf(loc[0] + Math.round(v.discCenterOffset), loc[1] + v.height / 2)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    /**
     * Debug API: the open card's and the callout's Z, the card's head and line heights and the smiley's outline (dp),
     * whether the sample pins' shadows are soft (1 or 0), and whether each sample pin shows (1 or 0).
     */
    fun metrics(): Map<String, Float> {
        val d = root.resources.displayMetrics.density
        val m = HashMap<String, Float>()
        card?.let { c ->
            m["cardZ"] = (c.elevation + c.translationZ) / d
            for ((k, v) in c.metrics()) m[k] = v / d
        }
        m["calloutZ"] = (callout.elevation + callout.translationZ) / d
        m["softShadows"] = if (pins.all { it.hasSoftShadows }) 1f else 0f
        for (p in pins) m["pin${p.sample.number}Shown"] = if (p.visibility == View.VISIBLE && p.isShown) 1f else 0f
        return m
    }

    /** Debug API: the open card's texts, in order (never sent anywhere). */
    fun cardTexts(): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView && v.text.isNotEmpty()) out.add(v.text.toString())
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        card?.let { walk(it) }
        if (callout.visibility == View.VISIBLE) out.add(callout.text.toString())
        return out
    }
}
