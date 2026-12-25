@file:OptIn(PintivCaptureInternalApi::class, PintivDebugApi::class)

package dev.pintiv.feedback.core

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import java.lang.ref.WeakReference

// The content hook: how a wrapper SDK (Capacitor, Flutter, Kotlin Multiplatform) tells the capture what is inside a
// view the view walk can't see into: a web view, or a view a framework draws every pixel of itself. Wrappers only:
// it's behind the PintivWrapperApi opt-in (the iOS SDK's `@_spi(PintivWrapper)`), never public API. It matches the
// iOS SDK's `PintivContentHook`, answer for answer.
//
// A wrapper registers a provider for its view. At capture time the SDK asks each registered view on screen for its
// layout, asynchronously, and waits a short, bounded time ([PintivContentHook.TIMEOUT_MILLIS]): the main thread stays
// free while the wrapper answers (a JavaScript or Flutter answer may need the main thread itself). The answer gives, in
// the view's logical pixels (CSS pixels, dp) from its top-left corner, the masks (`APP`: what the app marked private;
// `CARD`: card fields; `SECURE`: password and one-time-code fields) and the anchors a pin can point at (a key or
// identifier and its route, never text).
//
// It fails closed: the whole view is covered, as the SDK does for any web view, when no answer comes in time, the
// provider answers null or throws, the answer isn't complete or settled, its protocol version is newer than this SDK
// knows, it is too old by the time the wait ends, its size or pixel ratio isn't the view's, a box in it isn't a
// finite number, or it holds more masks than the cap.

/** A box in a view, in that view's logical pixels (CSS pixels for a web view, dp) from its top-left corner. */
@PintivWrapperApi
public class PintivContentBox(
    public val left: Double,
    public val top: Double,
    public val width: Double,
    public val height: Double,
) {
    /** Every number finite and no side negative. */
    public val isValid: Boolean
        get() = left.isFinite() && top.isFinite() && width.isFinite() && height.isFinite() && width >= 0 && height >= 0

    public fun contains(x: Double, y: Double): Boolean = x >= left && x < left + width && y >= top && y < top + height

    override fun toString(): String = "PintivContentBox"
}

/**
 * What a mask covers: [APP], what the app marked private (dropped at the "Hide passwords and card details only" and
 * "Hide nothing" levels); [CARD], a card field (dropped at "Hide nothing" only); [SECURE], a password or one-time-code
 * field, or a field the wrapper can't tell apart from one (kept at every level). A wrapper that doesn't tell cards
 * apart sends them as [SECURE].
 */
@PintivWrapperApi
public enum class PintivContentMaskKind { APP, CARD, SECURE }

@PintivWrapperApi
public class PintivContentMask(public val box: PintivContentBox, public val kind: PintivContentMaskKind) {
    override fun toString(): String = "PintivContentMask($kind)"
}

/**
 * Something a pin can point at inside the view: its key or identifier (an AnchorPath, never text), the route it is in,
 * its box (not clipped, so a pin stays on it as it scrolls) and whether any of it is on screen. [source] is where the
 * id comes from as the wrapper names it (Flutter: `key` or `semantics`; null for one kind): a kind other than null or
 * `key` goes into the pin's target. [scrollOffset] and [scrollAxis] (`vertical` or `horizontal`): its nearest
 * scrolling ancestor's offset, in logical pixels, when it scrolls.
 */
@PintivWrapperApi
public class PintivContentAnchor @JvmOverloads constructor(
    public val id: String,
    public val route: String?,
    public val box: PintivContentBox,
    public val visible: Boolean,
    public val source: String? = null,
    public val scrollOffset: Double? = null,
    public val scrollAxis: String? = null,
) {
    /** Never the id: it may only be logged as present. */
    override fun toString(): String = "PintivContentAnchor"
}

/** A provider's answer: the shape of the Flutter SDK's `PintivLayoutAnswer` and the Capacitor bridge's `LayoutAnswer`. */
@PintivWrapperApi
public class PintivContentAnswer @JvmOverloads constructor(
    /** 1 for this shape. A newer version covers the view whole. */
    public val protocolVersion: Int,
    /** False when the provider couldn't collect every mask (a limit or an error). */
    public val complete: Boolean,
    /** False while something scrolls or a route is in transition: not trusted for a screenshot. */
    public val settled: Boolean,
    /** The view's size in logical pixels and its pixel ratio, as the provider measured them. */
    public val viewWidth: Double,
    public val viewHeight: Double,
    public val devicePixelRatio: Double,
    public val masks: List<PintivContentMask>,
    public val anchors: List<PintivContentAnchor>,
    /** The screen name the wrapper last set, when it has one. */
    public val screen: String? = null,
) {
    /** The same answer with [anchors] in place of its own. */
    internal fun withAnchors(anchors: List<PintivContentAnchor>): PintivContentAnswer =
        PintivContentAnswer(protocolVersion, complete, settled, viewWidth, viewHeight, devicePixelRatio, masks, anchors, screen)

    override fun toString(): String = "PintivContentAnswer(masks ${masks.size}, anchors ${anchors.size})"
}

/** Why the SDK asks. */
@PintivWrapperApi
public enum class PintivContentReason(public val wire: String) {
    SCREENSHOT("screenshot"),
    PIN("pin"),
    PINS("pins"),
    TOUR("tour"),
}

/** Takes a provider's answer: from any thread, at most once (later calls are ignored), null for none. */
@PintivWrapperApi
public fun interface PintivContentReply {
    public fun reply(answer: PintivContentAnswer?)
}

/**
 * Answers the SDK's question about one view. Called on the main thread; [PintivContentReply.reply] may be called from
 * any thread, before or after the method returns, at most once. Never block the main thread waiting for the answer: a
 * wrapper whose UI runs on the main thread (a web view's bridge, Flutter) answers in a later turn. Anything the provider
 * throws counts as no answer.
 */
@PintivWrapperApi
public fun interface PintivContentProvider {
    public fun pintivContent(view: View, reason: PintivContentReason, reply: PintivContentReply)
}

/**
 * The registry of views with a content provider. Safe from any thread and never throws. Views and providers are held
 * weakly: a view that goes away leaves the registry (the wrapper keeps its provider).
 */
@PintivWrapperApi
public object PintivContentHook {
    /** How long the providers have to answer, together. */
    public const val TIMEOUT_MILLIS: Long = 150

    /** The newest answer shape this SDK knows. */
    public const val PROTOCOL_VERSION: Int = 1

    /** At most this many views are registered: the oldest one goes first. */
    internal const val MAX_VIEWS = 20

    /** At most this many anchors are kept from one answer (they aren't a privacy matter). */
    internal const val MAX_ANCHORS = 200

    /** At most this many masks in one answer: more covers the view whole. */
    internal const val MAX_MASKS = 500

    /** An answer older than this when the wait ends is stale: the view may have changed since. */
    internal const val MAX_ANSWER_AGE_MILLIS = 50L

    /** Logical pixels added around each mask, so a field that moved a little since the answer stays covered. */
    internal const val PADDING = 2.0

    private class Entry(view: View, provider: PintivContentProvider) {
        val view = WeakReference(view)
        val provider = WeakReference(provider)
    }

    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** Registers [provider] for [view], replacing any earlier one for that view. Any thread; safe to call again. */
    @JvmStatic
    public fun register(provider: PintivContentProvider, view: View) {
        try {
            synchronized(lock) {
                entries.removeAll { it.view.get() == null || it.provider.get() == null || it.view.get() === view }
                entries.add(Entry(view, provider))
                while (entries.size > MAX_VIEWS) entries.removeAt(0)
            }
        } catch (_: Throwable) {
        }
    }

    /** Removes [view]'s provider: the view is captured by the SDK's own rules again. Any thread. */
    @JvmStatic
    public fun unregister(view: View) {
        try {
            synchronized(lock) { entries.removeAll { it.view.get() == null || it.view.get() === view } }
        } catch (_: Throwable) {
        }
    }

    /** Removes every registration of [provider]. Any thread. */
    @JvmStatic
    public fun unregister(provider: PintivContentProvider) {
        try {
            synchronized(lock) { entries.removeAll { it.provider.get() == null || it.provider.get() === provider } }
        } catch (_: Throwable) {
        }
    }

    /** Every view with a provider now, attached or not (at most [MAX_VIEWS]). Any thread. */
    internal fun registeredNow(): List<View> = try {
        synchronized(lock) { entries.mapNotNull { e -> e.view.get()?.takeIf { e.provider.get() != null } } }
    } catch (_: Throwable) {
        emptyList()
    }

    /** Whether [view] has a provider. */
    internal fun isRegistered(view: View): Boolean = synchronized(lock) {
        entries.any { it.view.get() === view && it.provider.get() != null }
    }

    private fun provider(view: View): PintivContentProvider? = synchronized(lock) {
        entries.firstOrNull { it.view.get() === view }?.provider?.get()
    }

    /** The registered views attached to one of [roots] (their windows' root views), in registration order. Main thread. */
    internal fun registeredViews(roots: Collection<View>): List<View> {
        val views = synchronized(lock) { entries.mapNotNull { e -> e.view.get()?.takeIf { e.provider.get() != null } } }
        return views.filter { v -> v.isAttachedToWindow && roots.any { it === v.rootView } }
    }

    /**
     * Asks each of [views] for its layout, all at once, and calls [done] on the main thread with what each answered in
     * time ([timeoutMillis] for all of them), each answer older than [MAX_ANSWER_AGE_MILLIS] by then dropped. Main
     * thread; the main thread is free while they answer. [done] is called exactly once.
     */
    internal fun ask(
        views: List<View>,
        reason: PintivContentReason,
        timeoutMillis: Long = TIMEOUT_MILLIS,
        done: (ContentAnswers) -> Unit,
    ) {
        val state = AskState(views, done)
        for ((index, view) in views.withIndex()) {
            val provider = provider(view)
            if (provider == null) {
                state.finish(index, null, Long.MIN_VALUE)
                continue
            }
            val reply = PintivContentReply { answer ->
                val at = SystemClock.uptimeMillis()
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    state.finish(index, answer, at)
                } else {
                    try {
                        main.post { state.finish(index, answer, at) }
                    } catch (_: Throwable) {
                    }
                }
            }
            try {
                provider.pintivContent(view, reason, reply)
            } catch (_: Throwable) {
                PintivLog.d("content provider failed; its view is covered whole")
                state.finish(index, null, Long.MIN_VALUE)
            }
        }
        if (state.isDone) return
        state.timer = Runnable { state.expire() }.also { main.postDelayed(it, timeoutMillis.coerceAtLeast(0)) }
    }

    /** One ask's in-flight state: an answer slot per view, and [done], called once. Main thread only. */
    private class AskState(views: List<View>, private val done: (ContentAnswers) -> Unit) {
        private val views = views.map { WeakReference(it) }
        private val finished = BooleanArray(views.size)
        private val results = arrayOfNulls<PintivContentAnswer>(views.size)
        private val answeredAt = LongArray(views.size) { Long.MIN_VALUE }
        private var called = false
        var timer: Runnable? = null

        val isDone: Boolean get() = called

        fun finish(index: Int, answer: PintivContentAnswer?, at: Long) {
            if (called || index !in finished.indices || finished[index]) return
            finished[index] = true
            results[index] = answer
            answeredAt[index] = at
            if (finished.all { it }) complete()
        }

        fun expire() {
            if (!called) complete()
        }

        private fun complete() {
            if (called) return
            called = true
            timer?.let {
                try {
                    main.removeCallbacks(it)
                } catch (_: Throwable) {
                }
            }
            val now = SystemClock.uptimeMillis()
            val answers = ContentAnswers()
            for ((i, ref) in views.withIndex()) {
                val view = ref.get() ?: continue
                val fresh = finished[i] && answeredAt[i] != Long.MIN_VALUE && now - answeredAt[i] <= MAX_ANSWER_AGE_MILLIS
                answers.set(view, if (fresh) results[i] else null)
                // Debug builds only: why a view will be covered whole (numbers only).
                if (!fresh || results[i] == null) {
                    PintivLog.d(
                        "content: view $i has no answer (" + when {
                            !finished[i] -> "none in time"
                            results[i] == null -> "none"
                            else -> "stale, ${now - answeredAt[i]} ms old"
                        } + ")",
                    )
                }
            }
            try {
                done(answers)
            } catch (_: Throwable) {
                PintivLog.d("content answers' callback failed")
            }
        }
    }

    /**
     * The last usable answer of each view (the screenshot's), kept for pins dropped after the screenshot (the pin's
     * anchor) and pins placed again: one per view, at most [MAX_VIEWS], weakly held. Main thread.
     */
    internal var lastAnswers: ContentAnswers = ContentAnswers()
        private set

    /** JVM tests only: [view]'s last answer as given, without the checks that need a laid-out view. */
    internal fun setLastAnswerForTest(view: View, answer: PintivContentAnswer?) {
        lastAnswers = lastAnswers.copy().also { it.set(view, answer) }
    }

    /**
     * Remembers a capture's answers for pin anchoring: each asked view's usable answer (unsettled allowed) replaces its
     * earlier one, and an asked view with none forgets its earlier one, so a pin never anchors to an older page. Main
     * thread.
     */
    internal fun remember(answers: ContentAnswers) {
        val kept = lastAnswers.copy()
        for ((view, answer) in answers.all()) {
            kept.set(view, answer?.let { ContentAnswerCheck.validated(it, view, requireSettled = false) })
        }
        lastAnswers = kept
    }

    /** The last usable answer of [view] (see [lastAnswers]), or null. Main thread. */
    internal fun lastAnswer(view: View): PintivContentAnswer? = lastAnswers.answer(view)
}

/** The answers of one ask, by view (weakly held). Main thread. */
@OptIn(PintivWrapperApi::class)
internal class ContentAnswers {
    private class Entry(view: View, val answer: PintivContentAnswer?) {
        val view = WeakReference(view)
    }

    private val entries = ArrayList<Entry>()

    fun set(view: View, answer: PintivContentAnswer?) {
        entries.removeAll { it.view.get() == null || it.view.get() === view }
        entries.add(Entry(view, answer))
        while (entries.size > PintivContentHook.MAX_VIEWS) entries.removeAt(0)
    }

    fun copy(): ContentAnswers = ContentAnswers().also { c ->
        for (e in entries) e.view.get()?.let { c.set(it, e.answer) }
    }

    fun all(): List<Pair<View, PintivContentAnswer?>> = entries.mapNotNull { e -> e.view.get()?.let { it to e.answer } }

    /** Whether [view] was asked. */
    fun wasAsked(view: View): Boolean = entries.any { it.view.get() === view }

    /** [view]'s answer as given, or null. */
    fun answer(view: View): PintivContentAnswer? = entries.firstOrNull { it.view.get() === view }?.answer

    /**
     * The answer for [view] when the capture may use it now ([ContentAnswerCheck.validated]), or null: the view is
     * covered whole.
     */
    fun usable(view: View, requireSettled: Boolean = true): PintivContentAnswer? =
        answer(view)?.let { ContentAnswerCheck.validated(it, view, requireSettled) }

    val isEmpty: Boolean get() = entries.isEmpty()

    /** The asked views still around. */
    fun views(): List<View> = entries.mapNotNull { it.view.get() }

    /** The same answers with [views]' taken away: each of them is covered whole. */
    fun withoutAnswers(views: Collection<View>): ContentAnswers = ContentAnswers().also { c ->
        for (e in entries) e.view.get()?.let { v -> c.set(v, if (views.any { it === v }) null else e.answer) }
    }
}

/** The checks an answer passes before the capture uses it, and its masks in pixels. Pure but for the view's size. */
@OptIn(PintivWrapperApi::class)
internal object ContentAnswerCheck {
    /** The physical size may differ by at most this many pixels, or one logical pixel when that is more. */
    const val PIXEL_TOLERANCE: Double = 1.0

    /** The pixel ratio may differ from the display's density by at most this much. */
    const val RATIO_TOLERANCE: Double = 0.001

    fun validated(answer: PintivContentAnswer, view: View, requireSettled: Boolean): PintivContentAnswer? {
        val density = try {
            view.resources.displayMetrics.density.toDouble()
        } catch (_: Throwable) {
            return null
        }
        val valid = validated(answer, view.width.toDouble(), view.height.toDouble(), density, requireSettled)
        if (valid == null) {
            // Debug builds only: which check refused it (numbers only, never the answer's content).
            PintivLog.d(
                "content: answer refused (version ${answer.protocolVersion}, complete ${answer.complete}, settled " +
                    "${answer.settled}, ${answer.viewWidth}x${answer.viewHeight} at ${answer.devicePixelRatio} for " +
                    "${view.width}x${view.height} px at $density, masks ${answer.masks.size})",
            )
        }
        return valid
    }

    /**
     * [answer] when the capture may use it: complete, settled (when [requireSettled]), a version this SDK knows, the
     * view's size ([widthPx] × [heightPx]) and pixel ratio ([density]), every mask's box finite, at most
     * [PintivContentHook.MAX_MASKS] masks; its anchors cut to the valid ones, at most [PintivContentHook.MAX_ANCHORS].
     * Null otherwise: the view is covered whole.
     */
    fun validated(
        answer: PintivContentAnswer,
        widthPx: Double,
        heightPx: Double,
        density: Double,
        requireSettled: Boolean,
    ): PintivContentAnswer? {
        if (answer.protocolVersion < 1 || answer.protocolVersion > PintivContentHook.PROTOCOL_VERSION) return null
        if (!answer.complete || (requireSettled && !answer.settled)) return null
        if (!matches(answer, widthPx, heightPx, density)) return null
        if (answer.masks.size > PintivContentHook.MAX_MASKS || answer.masks.any { !it.box.isValid }) return null
        val anchors = answer.anchors.asSequence().filter { it.box.isValid }.take(PintivContentHook.MAX_ANCHORS).toList()
        return if (anchors.size == answer.anchors.size) answer else answer.withAnchors(anchors)
    }

    /**
     * The answer's physical size within a pixel of the view's (or within one logical pixel: a web page's
     * `innerWidth` is a whole number of CSS pixels, and Android's densities, such as 2.625, aren't whole), and its
     * ratio within [RATIO_TOLERANCE] of the display's density.
     */
    fun matches(answer: PintivContentAnswer, widthPx: Double, heightPx: Double, density: Double): Boolean {
        val values = doubleArrayOf(answer.viewWidth, answer.viewHeight, answer.devicePixelRatio, widthPx, heightPx, density)
        if (values.any { !it.isFinite() } || answer.devicePixelRatio <= 0 || density <= 0 || widthPx <= 0 || heightPx <= 0) return false
        val tolerance = maxOf(PIXEL_TOLERANCE, answer.devicePixelRatio)
        return Math.abs(answer.viewWidth * answer.devicePixelRatio - widthPx) <= tolerance &&
            Math.abs(answer.viewHeight * answer.devicePixelRatio - heightPx) <= tolerance &&
            Math.abs(answer.devicePixelRatio - density) <= RATIO_TOLERANCE
    }

    /** The most two answers' boxes may differ and still be the same box: float rounding, in logical pixels. */
    const val SAME_BOX_TOLERANCE: Double = 0.01

    /**
     * Whether two answers of one view hold the same masks (the same boxes, of the same kinds, in the same order, to
     * float rounding): the page didn't move between them. Both unusable (the view covered whole either way) is the
     * same too; one usable and one not isn't.
     */
    fun sameMasks(first: PintivContentAnswer?, second: PintivContentAnswer?): Boolean {
        if (first == null || second == null) return first == null && second == null
        if (first.masks.size != second.masks.size) return false
        for (i in first.masks.indices) {
            val a = first.masks[i]
            val b = second.masks[i]
            if (a.kind != b.kind) return false
            if (Math.abs(a.box.left - b.box.left) > SAME_BOX_TOLERANCE || Math.abs(a.box.top - b.box.top) > SAME_BOX_TOLERANCE ||
                Math.abs(a.box.width - b.box.width) > SAME_BOX_TOLERANCE || Math.abs(a.box.height - b.box.height) > SAME_BOX_TOLERANCE
            ) {
                return false
            }
        }
        return true
    }

    /** Whether a mask of [kind] is painted at [hiding]: `SECURE` at every level, `CARD` at all but none, `APP` at standard. */
    fun isPainted(kind: PintivContentMaskKind, hiding: ScreenshotHiding): Boolean = when (kind) {
        PintivContentMaskKind.SECURE -> true
        PintivContentMaskKind.CARD -> hiding != ScreenshotHiding.NONE
        PintivContentMaskKind.APP -> hiding == ScreenshotHiding.STANDARD
    }

    /**
     * The masks to paint at [hiding], as rects in the view's own pixels (from its top-left corner, before its scroll),
     * each padded by [PintivContentHook.PADDING] logical pixels.
     */
    fun maskRects(answer: PintivContentAnswer, hiding: ScreenshotHiding): List<PxRect> {
        val ratio = answer.devicePixelRatio
        val pad = PintivContentHook.PADDING
        return answer.masks.mapNotNull { m ->
            val b = m.box
            if (!isPainted(m.kind, hiding) || !b.isValid) return@mapNotNull null
            PxRect(
                ((b.left - pad) * ratio).toFloat(),
                ((b.top - pad) * ratio).toFloat(),
                ((b.left + b.width + pad) * ratio).toFloat(),
                ((b.top + b.height + pad) * ratio).toFloat(),
            )
        }
    }
}

/**
 * Pins on what a wrapper SDK answered for: an element of a Capacitor app's page, a widget of a Flutter view. The
 * anchor's target is `content:<route>/<id>`: the route the element is in (its `/` written as `.`; `_` for none) and
 * the wrapper's key or identifier (an AnchorPath: a web element's ids, test ids, stable classes and tags), never text.
 * The iOS SDK's `ContentAnchoring` names targets the same way, so a pin dropped on one platform lands on the other.
 * Pure, for the JVM tests.
 */
@OptIn(PintivWrapperApi::class)
internal object ContentTargets {
    const val PREFIX = "content:"

    /** The longest segment (the spec's AnchorPath segment: 64 characters). */
    const val MAX_SEGMENT = 64

    /** The most id levels kept (the route takes one, a source other than `key` another: 24 in all). */
    const val MAX_ID_LEVELS = 22

    /** The source a content scroll container is named with: never one a wrapper sends, so never an anchor's target. */
    const val SCROLL_SOURCE = "scroll"

    /** The spec's largest scroll offset and content side. */
    const val MAX_SCROLL_VALUE = 10_000_000.0

    /**
     * `content:<route>/<id>` (`content:<route>/<source>:/<id>` for a source other than null or `key`), the id made an
     * AnchorPath: each level's other characters as `_`, a level that starts with a digit or `-` behind `_`, at most 64
     * characters a level, its deepest 22 levels; the route's 7th digit in a row as `_`. Null for an id that reads as
     * text or data (white space, `@`, 7 digits in a row), an empty one, or when the result still isn't an AnchorPath.
     */
    fun target(route: String?, id: String, source: String? = null): String? {
        if (id.codePoints().anyMatch { it == '@'.code || isWhiteSpace(it) } || breakingDigitRuns(id) != id) return null
        val levels = id.split('/').filter { it.isNotEmpty() }.takeLast(MAX_ID_LEVELS).map { level(it) }
        if (levels.isEmpty()) return null
        val parts = ArrayList<String>()
        parts.add(breakingDigitRuns(PREFIX + routeSegment(route)))
        if (!source.isNullOrEmpty() && source != "key") parts.add(level(source) + ":")
        parts.addAll(levels)
        val target = parts.joinToString("/")
        return target.takeIf { AnchorPaths.isValid(it) }
    }

    private fun isNameChar(c: Int): Boolean =
        c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code || c == '_'.code || c == '.'.code ||
            c == ':'.code || c == '-'.code

    /** White space and line breaks as the iOS SDK's `CharacterSet.whitespacesAndNewlines` has them (Unicode's Zs, tab, line breaks). */
    private fun isWhiteSpace(c: Int): Boolean = c == 0x09 || c in 0x0A..0x0D || c == 0x85 || c == 0x2028 || c == 0x2029 ||
        Character.getType(c) == Character.SPACE_SEPARATOR.toInt()

    /**
     * [text]'s characters as Unicode scalars (code points), each one a name character or `_`: the iOS SDK counts and
     * replaces by scalar too, so a character outside the BMP (an emoji) is one `_` on both platforms.
     */
    private fun nameChars(text: String, skipLeadingSlash: Boolean, slashAs: Char?): StringBuilder {
        val out = StringBuilder()
        text.codePoints().forEach { c ->
            if (skipLeadingSlash && out.isEmpty() && c == '/'.code) return@forEach
            when {
                slashAs != null && c == '/'.code -> out.append(slashAs)
                isNameChar(c) -> out.appendCodePoint(c)
                else -> out.append('_')
            }
        }
        return out
    }

    /** One id level as an AnchorPath segment (its `[n]` index kept when it is one). */
    fun level(raw: String): String {
        var body = raw
        var index = ""
        if (raw.endsWith("]")) {
            val open = raw.lastIndexOf('[')
            if (open >= 0) {
                val digits = raw.substring(open + 1, raw.length - 1)
                if (digits.length in 1..4 && digits.all { it in '0'..'9' }) {
                    index = raw.substring(open)
                    body = raw.substring(0, open)
                }
            }
        }
        val out = nameChars(body, skipLeadingSlash = false, slashAs = null)
        if (out.isNotEmpty() && !(out[0] in 'a'..'z' || out[0] in 'A'..'Z' || out[0] == '_')) out.insert(0, '_')
        if (out.isEmpty()) out.append('_')
        val clipped = if (out.length > MAX_SEGMENT) out.substring(0, MAX_SEGMENT) else out.toString()
        return clipped + index
    }

    /** The same text with every 7th digit in a row written as `_` (the spec refuses 7 digits in a row). */
    fun breakingDigitRuns(text: String): String {
        val out = StringBuilder(text.length)
        var run = 0
        for (c in text) {
            if (c in '0'..'9') {
                run++
                if (run == 7) {
                    out.append('_')
                    run = 0
                    continue
                }
            } else {
                run = 0
            }
            out.append(c)
        }
        return out.toString()
    }

    /**
     * The route as one AnchorPath segment's tail: `/` as `.`, any character a segment can't hold as `_`, the leading
     * `/` dropped, at most what fits after `content:`; `_` for none.
     */
    fun routeSegment(route: String?): String {
        if (route == null) return "_"
        val out = nameChars(route, skipLeadingSlash = true, slashAs = '.')
        if (out.endsWith(".")) out.setLength(out.length - 1)
        val room = MAX_SEGMENT - PREFIX.length
        if (out.length > room) out.setLength(room)
        return if (out.isEmpty()) "_" else out.toString()
    }

    /** The scroll container of the anchors in [route] that scroll along [axis]: `content:<route>/scroll:/<axis>`. */
    fun scrollContainer(route: String?, axis: String?): String? {
        if (axis != "vertical" && axis != "horizontal") return null
        return target(route, axis, SCROLL_SOURCE)
    }

    /**
     * A target's last level without its `[n]` index and trailing digits (`row-20` and `li.row[20]` are `row-` and
     * `li.row`): a list's rows share it, whether the page names them by number or by position.
     */
    fun stem(target: String): String =
        target.substringAfterLast('/').replace(INDEX, "").trimEnd { it in '0'..'9' }

    private val INDEX = Regex("\\[[0-9]{1,4}]$")

    /** The anchor's scroll for a pin: its container, offset (dp) and the view's size in dp as the content's. */
    fun scroll(anchor: PintivContentAnchor, viewWidthDp: Double, viewHeightDp: Double): ScrollAnchor? {
        val container = scrollContainer(anchor.route, anchor.scrollAxis) ?: return null
        val offset = anchor.scrollOffset?.takeIf { it.isFinite() } ?: return null
        if (!viewWidthDp.isFinite() || !viewHeightDp.isFinite() || viewWidthDp <= 0 || viewHeightDp <= 0) return null
        val value = offset.coerceIn(0.0, MAX_SCROLL_VALUE)
        val vertical = anchor.scrollAxis == "vertical"
        return ScrollAnchor(
            container,
            if (vertical) 0.0 else value,
            if (vertical) value else 0.0,
            viewWidthDp.coerceAtMost(MAX_SCROLL_VALUE),
            viewHeightDp.coerceAtMost(MAX_SCROLL_VALUE),
        )
    }
}
