@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.pintiv.feedback.PintivEvent
import dev.pintiv.feedback.PintivEventProperties
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.CaptureOptions
import dev.pintiv.feedback.core.CaptureResult
import dev.pintiv.feedback.core.PintivCapture
import dev.pintiv.feedback.net.FixAnswer
import dev.pintiv.feedback.net.FixAnswerResult
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.SdkFixAsk

// "Is this fixed for you?" (the ask, the reply and the thanks): when a fix reaches someone who reported the
// problem, the config serves a due ask (`fixAsk`), and the app asks once. Pure rules first (unit-tested), then the
// coordinator. The card itself is FixAskViews.kt.

/** Why the ask can't show now ([FixAskRules.decide]). */
internal enum class FixAskWait {
    /** It can show now. */
    NONE,

    /** pintiv is off (`isEnabled`, the remote switch) or not configured. */
    NOT_ALLOWED,

    /** The app isn't in the foreground, or no activity is resumed. */
    NO_SCREEN,

    /** The session's first `minSessionSeconds` seconds (or no session known yet). */
    SESSION_TOO_NEW,

    /** Pin mode (feedback mode, or pintiv's pin following them to a screen). */
    PIN_MODE,

    /** Another pintiv screen is up: the chooser, My feedback, a tip, the screenshot feedback prompt, a sign-in. */
    PINTIV_UI,

    /** A screen the app excludes from screenshots. */
    EXCLUDED_SCREEN,

    /** The app holds pintiv's own prompts (`Pintiv.holdsPrompts`). */
    HELD,

    /** An activity of Google Play's billing is on top (its purchase flow): the app's own activity isn't back yet. */
    FOREIGN_ACTIVITY,

    /** The app shows something over its screen (a dialog, a bottom sheet) or the person is typing (the keyboard up). */
    APP_UI,
}

/** What the eligibility rules read, at one moment. */
internal class FixAskFacts(
    val allowed: Boolean,
    val inForeground: Boolean,
    val hasActivity: Boolean,
    /** When this session started ([SystemClock.elapsedRealtime] milliseconds), or null when unknown. */
    val sessionStartedAt: Long?,
    val now: Long,
    val minSessionSeconds: Int,
    val pinMode: Boolean,
    val pintivUiShowing: Boolean,
    val excludedScreen: Boolean,
    /** `Pintiv.holdsPrompts`. */
    val held: Boolean = false,
    /** The resumed activity is Google Play's billing's, not the app's own. */
    val foreignActivity: Boolean = false,
    /** The app shows a dialog or a sheet over its screen, or the keyboard is up. */
    val appUiOver: Boolean = false,
)

/** When "Is this fixed for you?" may show. Pure, for the JVM tests. */
internal object FixAskRules {
    /** The spec's `rules.minSessionSeconds`: never less. */
    const val MIN_SESSION_SECONDS: Int = 5

    /** How often a held ask looks again while something else is in the way (only while one is held, in the foreground). */
    const val RECHECK_MILLIS: Long = 2_000

    /**
     * Once nothing of the app's holds it any more (its dialog, its keyboard, `holdsPrompts`, another activity), the ask
     * waits this long and looks again, so it never opens in the gap between two screens. Also how often it looks while
     * the app's own dialog, keyboard or Google Play's billing is in the way (never while `holdsPrompts` holds it: setting
     * it back to false starts the look).
     */
    const val SETTLE_MILLIS: Long = 1_000

    /** The thanks toast's time on screen (the design: gone after 3 seconds). */
    const val THANKS_MILLIS: Long = 3_000

    /** When the session's own config request goes: about 5 seconds in, as the ask's own rule. */
    const val FETCH_DELAY_MILLIS: Long = 5_000

    /** At most this many asks remembered as handled in a process (bounded). */
    const val MAX_HANDLED: Int = 32

    fun decide(f: FixAskFacts): FixAskWait = when {
        !f.allowed -> FixAskWait.NOT_ALLOWED
        !f.inForeground || !f.hasActivity -> FixAskWait.NO_SCREEN
        // Before the session's first seconds: a hold is never polled, its release starts the look.
        f.held -> FixAskWait.HELD
        f.foreignActivity -> FixAskWait.FOREIGN_ACTIVITY
        sessionWaitMillis(f.sessionStartedAt, f.now, f.minSessionSeconds) > 0 -> FixAskWait.SESSION_TOO_NEW
        f.pinMode -> FixAskWait.PIN_MODE
        f.pintivUiShowing -> FixAskWait.PINTIV_UI
        f.excludedScreen -> FixAskWait.EXCLUDED_SCREEN
        // After pintiv's own screens: theirs take the focus too, and the reason should say so.
        f.appUiOver -> FixAskWait.APP_UI
        else -> FixAskWait.NONE
    }

    /**
     * Whether a wait is the app's (its hold, its dialog or keyboard, another activity on top, or no screen of its own
     * while it's in the foreground): once it ends, the ask waits [SETTLE_MILLIS] more before it shows.
     */
    fun settlesAfter(wait: FixAskWait, inForeground: Boolean): Boolean = when (wait) {
        FixAskWait.HELD, FixAskWait.FOREIGN_ACTIVITY, FixAskWait.APP_UI -> true
        FixAskWait.NO_SCREEN -> inForeground
        else -> false
    }

    /**
     * How long until the session is [minSessionSeconds] old (never less than [MIN_SESSION_SECONDS]): 0 when it is;
     * the whole wait when the session's start isn't known, or is ahead of [now].
     */
    fun sessionWaitMillis(sessionStartedAt: Long?, now: Long, minSessionSeconds: Int): Long {
        val min = minSessionSeconds.coerceAtLeast(MIN_SESSION_SECONDS) * 1000L
        val start = sessionStartedAt ?: return min
        if (start > now) return min
        return (start + min - now).coerceAtLeast(0)
    }

    /** "The team fixed this in 3.2.2." needs a version to show; a blank one reads "The team fixed this." */
    fun version(shippedInVersion: String?): String? = shippedInVersion?.trim()?.takeIf { it.isNotEmpty() }

    /** The comment as quoted: with "…" when the server cut it (it sends at most 140 characters). */
    fun quoted(comment: String): String =
        if (comment.codePointCount(0, comment.length) >= MAX_QUOTED) comment.trimEnd() + "…" else comment

    /** The server's cut of the comment (`fixAsk.comment`: at most 140 characters). */
    const val MAX_QUOTED: Int = 140

    /**
     * The report line under the comment (word for word): "You sent this Dec 14", then the version and the screen
     * when there are ones, " · " between ("You sent this Dec 14 · 3.2.1 · Checkout"). [sentOn] is the first part, made
     * from the date (null: no date); null when there's nothing to show.
     */
    fun reportLine(sentOn: String?, version: String?, screen: String?): String? =
        listOfNotNull(sentOn, version?.takeIf { it.isNotBlank() }, screen?.takeIf { it.isNotBlank() })
            .joinToString(" · ").takeIf { it.isNotEmpty() }

    /**
     * When the report was sent: the ask's own `reportedAt` when it sent one (null: nothing to show, never looked up
     * elsewhere); My feedback's date ([fromMyFeedback]) only when the ask left it out (an older server).
     */
    fun reportedAt(ask: SdkFixAsk, fromMyFeedback: Long?): Long? =
        if (ask.reportedAt.sent) ask.reportedAt.value else fromMyFeedback

    /**
     * Whether the card asks My feedback for the report: only for what the ask leaves out (an older server), the date and
     * the thumbnail being the only two it has. Never when the ask carries both (null counts as carried).
     */
    fun needsMyFeedback(ask: SdkFixAsk): Boolean = !ask.reportedAt.sent || !ask.thumbnail.sent

    /** Whether My feedback's thumbnail may be shown: only when the ask left its own out (absent, not null). */
    fun usesMyFeedbackThumbnail(ask: SdkFixAsk): Boolean = !ask.thumbnail.sent

    /**
     * Whether the thumbnail's link has expired by this device's clock ([now], epoch milliseconds): then it's never
     * loaded (the card shows without it), and a picture already loaded isn't kept past it.
     */
    fun expired(expiresAtMillis: Long, now: Long): Boolean = now >= expiresAtMillis

    /** The thumbnail's slot, as the ask's design draws it: 48 × 64 dp. */
    const val SHOT_WIDTH_DP: Int = 48
    const val SHOT_HEIGHT_DP: Int = 64

    /**
     * The ask's thumbnail in its slot, in dp: at the size given ([width] × [height]), scaled down to fit the slot (its
     * aspect ratio kept, never enlarged), each side at least 1.
     */
    fun shotSize(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return SHOT_WIDTH_DP to SHOT_HEIGHT_DP
        val k = minOf(SHOT_WIDTH_DP.toDouble() / width, SHOT_HEIGHT_DP.toDouble() / height, 1.0)
        return Math.round(width * k).toInt().coerceAtLeast(1) to Math.round(height * k).toInt().coerceAtLeast(1)
    }

    /** The text sent with Still happening: trimmed, at most 1,000 characters; null when empty. */
    fun replyText(typed: String?): String? = typed?.trim()?.take(MAX_REPLY_CHARS)?.takeIf { it.isNotEmpty() }

    /** The reply's limit (the API's `text`: 1 to 1,000 characters). */
    const val MAX_REPLY_CHARS: Int = 1000

    /**
     * Whether the screen is captured for Still happening: only with "Attach this screen" on, and never on a screen the
     * app excludes from screenshots (the answer goes as text only then).
     */
    fun captures(attach: Boolean, excludedScreen: Boolean): Boolean = attach && !excludedScreen

    /** The usage event a way of closing the card counts. */
    fun event(answer: FixAnswer): PintivEvent = when (answer) {
        FixAnswer.FIXED, FixAnswer.STILL_HAPPENING -> PintivEvent.REPORTER_ASK_ANSWERED
        FixAnswer.NOT_NOW -> PintivEvent.REPORTER_ASK_DISMISSED
    }

    /** The event's properties: the answer for an answer (never the text), none for Not now. */
    fun properties(answer: FixAnswer): PintivEventProperties = when (answer) {
        FixAnswer.FIXED, FixAnswer.STILL_HAPPENING -> PintivEventProperties(answer = answer.wire)
        FixAnswer.NOT_NOW -> PintivEventProperties.NONE
    }
}

/**
 * The report the ask is about, as My feedback lists it (an older server's ask only: the fields it left out): when it
 * was sent, and its screenshot's thumbnail.
 */
internal class FixAskReport(val createdAtMillis: Long?, val thumbnail: Bitmap?)

/** The ask's routes: the network's, or the debug fake's (`PintivFakeNetwork`). Answers come on the main thread. */
internal interface FixAskClient {
    /** `POST /v1/sdk/fix-asks/{id}/shown`, once (a failure is dropped). */
    fun shown(askId: String)

    /** The answer: sent at once, or saved on the device to send later (offline). */
    fun answer(askId: String, answer: FixAnswer, text: String?, jpeg: ByteArray?, done: (FixAnswerResult) -> Unit)

    /** Sends the answers waiting on the device. */
    fun flush()

    /** Deletes the answers waiting on the device (`reset()`). */
    fun clear()

    /** Whether an answer to [askId] already waits on the device for this person ([done] on the main thread). */
    fun waiting(askId: String, done: (Boolean) -> Unit) = done(false)

    /**
     * Whether the SDK may ask for the config by itself this session ([done] on the main thread): the app identified
     * someone, or this install has sent feedback before.
     */
    fun mayFetchConfig(done: (Boolean) -> Unit) = done(false)

    /** Asks for the config (within the config requests' bounds); its answer reaches [FixAsks.onConfig]. */
    fun fetchConfig() = Unit

    /**
     * The ask's thumbnail ([SdkFixAsk.thumbnail]'s signed link), once, with no credentials: its bytes on the main thread,
     * or null (a `404`, a `503`, a failed load). Never retried, cached or logged.
     */
    fun thumbnail(askId: String, url: String, done: (ByteArray?) -> Unit) = done(null)
}

/** The ask's routes on the SDK's network layer. */
internal object NetworkFixAskClient : FixAskClient {
    override fun shown(askId: String) = PintivNetwork.fixAskShown(askId)

    override fun answer(askId: String, answer: FixAnswer, text: String?, jpeg: ByteArray?, done: (FixAnswerResult) -> Unit) =
        PintivNetwork.answerFixAsk(askId, answer, text, jpeg) { r -> safely("fix answer") { done(r) } }

    override fun flush() = PintivNetwork.flushFixAnswers()

    override fun clear() = PintivNetwork.clearFixAnswers()

    override fun waiting(askId: String, done: (Boolean) -> Unit) =
        PintivNetwork.isFixAnswerWaiting(askId) { w -> safely("fix answer waiting") { done(w) } }

    override fun mayFetchConfig(done: (Boolean) -> Unit) =
        PintivNetwork.fixAskMayFetchConfig { may -> safely("fix ask config check") { done(may) } }

    override fun fetchConfig() {
        PintivNetwork.requestConfig(joinRunning = true, callback = null)
    }

    override fun thumbnail(askId: String, url: String, done: (ByteArray?) -> Unit) =
        PintivNetwork.fetchFixAskThumbnail(askId, url) { b -> safely("fix ask thumbnail") { done(b) } }
}

/**
 * The ask's coordinator: holds a due ask for this session, shows the card at the next eligible moment (never in pin
 * mode, in the session's first 5 seconds, or on top of another pintiv screen), and sends the answer. Main thread only;
 * nothing here runs until a config brings an ask (no work at launch), and every failure is dropped.
 */
internal object FixAsks {
    /** What the coordinator reads from the SDK. */
    interface Host {
        val theme: PintivTheme
        fun allowed(): Boolean
        fun inForeground(): Boolean
        fun resumedActivity(): Activity?
        fun pinMode(): Boolean
        fun pintivUiShowing(): Boolean
        fun excluded(activity: Activity): Boolean
        fun emit(event: PintivEvent, properties: PintivEventProperties)

        /** `Pintiv.holdsPrompts`. */
        fun held(): Boolean = false

        /** Whether [activity] is Google Play's billing's rather than the app's own. */
        fun foreign(activity: Activity): Boolean = false

        /** Whether the app shows a dialog or a sheet over [activity], or the keyboard is up. */
        fun appUiOver(activity: Activity): Boolean = false
    }

    @Volatile
    var host: Host? = null

    /** The routes: the network's, or the debug fake's. */
    @Volatile
    var client: FixAskClient = NetworkFixAskClient

    /** The device's clock (epoch milliseconds), for the thumbnail link's `expiresAt` (tests set it). */
    var wallNow: () -> Long = { System.currentTimeMillis() }

    /** Monotonic milliseconds (tests move it by hand). */
    var now: () -> Long = { SystemClock.elapsedRealtime() }

    /** The app's version name, for "Attach this screen (3.2.2)"; read off the main thread once. */
    @Volatile
    private var appVersion: String? = null
    private var appVersionRead = false

    /** The main thread's timer (tests: a fake). */
    var scheduler: Scheduler = MainScheduler

    /** When this session (the app's time in the foreground) started, or null when unknown. */
    private var sessionStartedAt: Long? = null

    /** The ask held for this session, until it can show. */
    private var pending: SdkFixAsk? = null

    /** Something of the app's held the ask at the last look: it waits [FixAskRules.SETTLE_MILLIS] more once that ends. */
    private var settling = false

    /** The asks shown (or answered) in this process, by ID and ask number: never shown twice. Bounded. */
    private val handled = LinkedHashSet<String>()

    /** The last ask a config brought (the very object), and the one a reset or another person made stale. */
    private var lastAsk: SdkFixAsk? = null
    private var staleAsk: SdkFixAsk? = null

    private fun key(ask: SdkFixAsk): String = ask.id + "#" + ask.askNumber

    /** The report behind the held ask (its date and thumbnail), once loaded; [reportFor] is its ask. */
    private var report: FixAskReport? = null
    private var reportFor: String? = null
    private var reportLoading: String? = null

    /** The card on screen, and what it holds (kept through an activity's recreation). */
    private var dialog: FixAskDialog? = null
    private var state: FixAskCardState? = null

    /** The card's state while its activity is recreated (a rotation): shown again on the next resumed activity. */
    private var carried: FixAskCardState? = null

    private var toast: FixAskToast? = null
    private val recheck = Runnable { safely("fix ask") { tryShow() } }
    private var connectivityListener: (() -> Unit)? = null

    val isShowing: Boolean get() = dialog?.isShowing == true || carried != null

    /** The card on screen (debug and tests). */
    internal val currentDialog: FixAskDialog? get() = dialog

    internal val isToastShowing: Boolean get() = toast?.isShowing == true

    /** The ask held now (tests). */
    internal val held: SdkFixAsk? get() = pending

    // --- The session ---

    /** The app came to the foreground: a session starts (asks wait its first seconds). */
    fun sessionStarted() {
        sessionStartedAt = now()
        fetchedThisSession = false
        // About 5 seconds in: one config request of its own, for someone an ask may be waiting for.
        scheduler.cancel(fetchForAsk)
        scheduler.postDelayed(fetchForAsk, FixAskRules.FETCH_DELAY_MILLIS)
        schedule(0)
    }

    /** `configure()` ran with the app already in the foreground: its session counts from now. */
    fun sessionStartedIfUnknown() {
        if (sessionStartedAt == null) sessionStarted()
    }

    /** Whether this session's own config request was made (at most one a session). */
    private var fetchedThisSession = false

    /** Bumped by reset() and the session's end: a check begun before them is void. */
    private var fetchGeneration = 0
    private val fetchForAsk = Runnable { safely("fix ask config") { fetchConfigForAsk() } }

    /**
     * The session's one config request of its own, so an ask can arrive with no feedback opened ("on the first open of
     * the fixed version or later"): only while pintiv is on and the app is in front, only when the app identified
     * someone or this install has sent feedback before (everyone else: nothing runs until feedback opens), and once a
     * session.
     */
    private fun fetchConfigForAsk() {
        if (fetchedThisSession || sessionStartedAt == null) return
        val h = host ?: return
        if (!h.allowed() || !h.inForeground()) return
        // A reset or the session's end while the check runs off the main thread voids its answer.
        val gen = fetchGeneration
        client.mayFetchConfig { may ->
            if (may && gen == fetchGeneration && !fetchedThisSession && sessionStartedAt != null && h.allowed() && h.inForeground()) {
                fetchedThisSession = true
                safely("fix ask config") { client.fetchConfig() }
            }
        }
    }

    /** Whether this session's own config request was made (tests). */
    internal val fetchedConfigThisSession: Boolean get() = fetchedThisSession

    /** The app went to the background: the session ends, and an ask still held is dropped (the config offers it again). */
    fun sessionEnded() {
        sessionStartedAt = null
        fetchGeneration++
        scheduler.cancel(fetchForAsk)
        dropPending()
        // Saved answers go with the next foreground look: no network watch in the background.
        stopWatchingNetwork()
    }

    /**
     * Another person (`identify()` with another token, or none): the ask held or shown goes, and the copy in the config
     * in memory (fetched for the one before) is never shown; only a config fetched since brings an ask. Their saved
     * answers stay, kept under them.
     */
    fun identityChanged() {
        reset(clearSaved = false)
    }

    /** An activity resumed: a card carried over a recreation comes back; a held ask looks again. */
    fun onActivityResumed(activity: Activity) {
        val c = carried
        if (c != null && dialog == null) {
            carried = null
            // Never kept past the link's expiry: the card comes back without it.
            val t = c.ask.thumbnail.value
            if (t != null && c.thumbnail != null && FixAskRules.expired(t.expiresAtMillis, wallNow())) {
                c.thumbnail = null
                c.thumbnailFailed = true
            }
            present(activity, c, newlyShown = false)
            return
        }
        schedule(0)
    }

    /** The card's activity went: recreated (a rotation), the card comes back on the next; else it's gone (unanswered). */
    fun onActivityDestroyed(activity: Activity) {
        // The thanks is the activity's window: it goes with it.
        toast?.takeIf { it.isOf(activity) }?.let {
            it.remove()
            toast = null
        }
        val d = dialog ?: return
        val owner = d.activityRef.get()
        if (owner != null && owner !== activity) return
        val s = state
        dialog = null
        d.closeQuietly()
        carried = if (activity.isChangingConfigurations && s != null) s else null
        if (carried == null) state = null
    }

    // --- The ask ---

    /** A config arrived (main thread): [ask] is its `fixAsk`, or null when none is due. */
    fun onConfig(ask: SdkFixAsk?) {
        lastAsk = ask
        // The copy kept from before a reset or another person (a refresh that failed hands it back): never shown.
        if (ask == null || ask === staleAsk) {
            // None due now (answered elsewhere, or not this person's any more): a held one goes.
            dropPending()
            return
        }
        if (key(ask) in handled || state?.ask?.id == ask.id || carried?.ask?.id == ask.id) return
        if (pending?.id == ask.id && pending?.askNumber == ask.askNumber) {
            // The same ask again: keep the newer copy (its thumbnail link is a fresh one, the older may expire).
            pending = ask
            return schedule(0)
        }
        // An answer to it already waits on the device (answered offline, the app restarted): never asked again.
        safely("fix answer waiting") {
            client.waiting(ask.id) { waiting ->
                if (waiting) {
                    remember(key(ask))
                } else if (lastAsk === ask && key(ask) !in handled && state == null && carried == null) {
                    if (pending?.id != ask.id) releaseReport()
                    pending = ask
                    // My feedback only for what the ask leaves out (an older server).
                    if (FixAskRules.needsMyFeedback(ask)) loadReport(ask)
                    readAppVersion()
                    schedule(0)
                }
            }
        }
    }

    /** `reset()` or pintiv turned off: nothing held, nothing on screen, nothing waiting on the device. */
    fun reset(clearSaved: Boolean) {
        fetchGeneration++
        dropPending()
        handled.clear()
        staleAsk = lastAsk
        carried = null
        state = null
        dialog?.closeQuietly()
        dialog = null
        toast?.remove()
        toast = null
        stopWatchingNetwork()
        if (clearSaved) safely("fix answers") { client.clear() }
    }

    /**
     * pintiv hit an error of its own (the fail-safe's shutdown): the card and the thanks close with no event, the held
     * ask and the session's own config request go, and the network watch stops. The answers saved stay on the device.
     * Main thread.
     */
    fun closeForFailSafe() {
        fetchGeneration++
        scheduler.cancel(fetchForAsk)
        dropPending()
        carried = null
        state = null
        val d = dialog
        dialog = null
        d?.closeQuietly()
        toast?.remove()
        toast = null
        stopWatchingNetwork()
    }

    /** The answers saved offline go now (the app was in the foreground a few seconds, or the network came back). */
    fun flushSaved() {
        // Never while pintiv is off (consent withdrawn): they wait until it's on again.
        if (host?.allowed() != true) return
        safely("fix answers") { client.flush() }
    }

    private fun dropPending() {
        pending = null
        settling = false
        scheduler.cancel(recheck)
        releaseReport()
    }

    private fun releaseReport() {
        report?.thumbnail?.let { b -> if (state?.report?.thumbnail !== b && carried?.report?.thumbnail !== b) b.recycle() }
        report = null
        reportFor = null
    }

    private fun schedule(delayMillis: Long) {
        scheduler.cancel(recheck)
        if (pending == null) return
        if (delayMillis <= 0) scheduler.post(recheck) else scheduler.postDelayed(recheck, delayMillis)
    }

    private fun facts(h: Host, ask: SdkFixAsk, activity: Activity?, test: TestScreen?): FixAskFacts = FixAskFacts(
        allowed = h.allowed(),
        inForeground = h.inForeground(),
        hasActivity = activity != null || test != null,
        sessionStartedAt = sessionStartedAt,
        now = now(),
        minSessionSeconds = ask.minSessionSeconds,
        pinMode = h.pinMode(),
        pintivUiShowing = h.pintivUiShowing() || dialog != null || carried != null || test?.cardOpen == true,
        excludedScreen = if (test != null) test.excluded else activity != null && h.excluded(activity),
        held = h.held(),
        foreignActivity = if (test != null) test.foreign else activity != null && h.foreign(activity),
        appUiOver = if (test != null) test.appUiOver else activity != null && h.appUiOver(activity),
    )

    /** Tests: a screen in place of the resumed activity (there's none on the plain JVM), and the card opened on it. */
    internal interface TestScreen {
        val excluded: Boolean get() = false
        val foreign: Boolean get() = false
        val appUiOver: Boolean get() = false

        /** The card opened on it and still open (pintiv's own UI then). */
        val cardOpen: Boolean get() = false

        /** Opens the card; false when it couldn't (a window already gone). */
        fun open(s: FixAskCardState): Boolean
    }

    /** Tests only: null in the app. */
    internal var testScreen: TestScreen? = null

    /**
     * `Pintiv.holdsPrompts` changed (main thread). Held: nothing closes (a card open stays open) and nothing is
     * polled. Let go: a held ask looks again, and shows [FixAskRules.SETTLE_MILLIS] later if nothing else is in the way.
     */
    fun holdChanged(held: Boolean) {
        if (held || pending == null) return
        settling = true
        schedule(0)
    }

    /** Shows the held ask now when the rules allow it; else looks again when it may. */
    private fun tryShow() {
        val ask = pending ?: return
        val h = host ?: return
        val test = testScreen
        val activity = if (test != null) null else h.resumedActivity()?.takeIf { !it.isFinishing && !it.isDestroyed }
        val f = facts(h, ask, activity, test)
        val wait = FixAskRules.decide(f)
        if (FixAskRules.settlesAfter(wait, f.inForeground)) settling = true
        when (wait) {
            FixAskWait.NONE -> if (settling) {
                // Free now: one more look a second later, so it doesn't open between two screens.
                settling = false
                schedule(FixAskRules.SETTLE_MILLIS)
            } else if (test != null) {
                show(ask) { s -> presented(test.open(s), s, newlyShown = true) }
            } else {
                val a = activity ?: return
                show(ask) { s -> present(a, s, newlyShown = true) }
            }
            // The session ends in the background (the ask goes then); the next resumed activity looks again.
            FixAskWait.NO_SCREEN, FixAskWait.NOT_ALLOWED -> Unit
            // Never polled: setting `holdsPrompts` back to false starts the look (holdChanged).
            FixAskWait.HELD -> Unit
            FixAskWait.APP_UI, FixAskWait.FOREIGN_ACTIVITY -> schedule(FixAskRules.SETTLE_MILLIS)
            FixAskWait.SESSION_TOO_NEW -> {
                val left = FixAskRules.sessionWaitMillis(f.sessionStartedAt, f.now, f.minSessionSeconds)
                // A wait this long settles the screen already (the session's start between two activities).
                if (left >= FixAskRules.SETTLE_MILLIS) settling = false
                schedule(left.coerceAtLeast(50))
            }
            FixAskWait.PIN_MODE, FixAskWait.PINTIV_UI, FixAskWait.EXCLUDED_SCREEN -> schedule(FixAskRules.RECHECK_MILLIS)
        }
    }

    private fun show(ask: SdkFixAsk, open: (FixAskCardState) -> Boolean) {
        scheduler.cancel(recheck)
        val r = if (reportFor == ask.id) report else null
        // Only a card on screen uses the ask up: one that couldn't show stays held (not remembered, never reported).
        if (!open(FixAskCardState(ask, r))) return
        pending = null
        settling = false
        remember(key(ask))
        report = null
        reportFor = null
    }

    private fun remember(id: String) {
        handled.add(id)
        while (handled.size > FixAskRules.MAX_HANDLED) handled.remove(handled.first())
    }

    /** Shows the card; false when it couldn't (nothing then counts or is sent). */
    private fun present(activity: Activity, s: FixAskCardState, newlyShown: Boolean): Boolean {
        val h = host ?: return false
        val d = safelyOr<FixAskDialog?>("fix ask sheet build", null) { FixAskDialog(activity, h.theme, s, appVersion, listener) } ?: return false
        // The activity's window may be gone already (a bad token): no card this time (a held ask stays held).
        try {
            d.show()
        } catch (t: Throwable) {
            UiLog.d("fix ask: couldn't show (${t.javaClass.simpleName})")
            return false
        }
        dialog = d
        return presented(true, s, newlyShown)
    }

    /** The card opened ([opened]): it holds [s] now, and a first showing counts. False when it didn't open. */
    private fun presented(opened: Boolean, s: FixAskCardState, newlyShown: Boolean): Boolean {
        if (!opened) return false
        val h = host ?: return false
        state = s
        if (newlyShown) {
            // Only a showing counts on the server (one a day, two per ask at most).
            safely("fix ask shown") { client.shown(s.ask.id) }
            h.emit(PintivEvent.REPORTER_ASK_SHOWN, PintivEventProperties.NONE)
            loadThumbnail(s)
        }
        return true
    }

    /**
     * The ask's own thumbnail, once per ask shown (never again for this showing, a recreation included): loaded with no
     * credentials, decoded small off the main thread, and kept only with this card (never past it, so never past
     * `expiresAt` for another showing). A `404`, a `503` or any failure: the card without a thumbnail.
     */
    private fun loadThumbnail(s: FixAskCardState) {
        val t = s.ask.thumbnail.value ?: return
        if (s.thumbnailRequested) return
        s.thumbnailRequested = true
        // Expired already (held past it): never requested; the card without it.
        if (FixAskRules.expired(t.expiresAtMillis, wallNow())) {
            s.thumbnailFailed = true
            if (state === s) dialog?.setThumbnail(s)
            return
        }
        safely("fix ask thumbnail") {
            client.thumbnail(s.ask.id, t.url) { bytes ->
                safely("fix ask thumbnail") {
                    if (bytes == null) {
                        thumbnailLoaded(s, null)
                    } else {
                        FeedbackFlow.offMain(Runnable {
                            val bmp = decodeThumbnail(bytes)
                            FeedbackFlow.onMain(Runnable { safely("fix ask thumbnail") { thumbnailLoaded(s, bmp) } })
                        })
                    }
                }
            }
        }
    }

    private fun thumbnailLoaded(s: FixAskCardState, bmp: Bitmap?) {
        // The card went before it came (answered, closed, reset): let it go.
        if (state !== s && carried !== s) {
            bmp?.recycle()
            return
        }
        s.thumbnail = bmp
        s.thumbnailFailed = bmp == null
        if (state === s) dialog?.setThumbnail(s)
    }

    private val listener = object : FixAskDialog.Listener {
        override fun onFixed() = finish(FixAnswer.FIXED, null, null)

        override fun onNotNow() = finish(FixAnswer.NOT_NOW, null, null)

        override fun onSend(text: String?, attach: Boolean) {
            val d = dialog ?: return
            val activity = d.activityRef.get()
            val h = host
            val excluded = activity == null || h == null || h.excluded(activity)
            if (!FixAskRules.captures(attach, excluded) || activity == null) return finish(FixAnswer.STILL_HAPPENING, text, null)
            d.setSending(true)
            // The screen behind the card, with the app's Screenshot privacy (the card's own window is never in it).
            captureMasked(activity) { jpeg -> safely("fix ask send") { finish(FixAnswer.STILL_HAPPENING, text, jpeg) } }
        }
    }

    /** The card's answer: it closes, the answer goes (or waits offline), the event counts, and Yes thanks them. */
    private fun finish(answer: FixAnswer, text: String?, jpeg: ByteArray?) {
        val d = dialog
        val s = state ?: return
        val activity = d?.activityRef?.get()
        dialog = null
        state = null
        carried = null
        d?.close()
        s.report?.thumbnail?.recycle()
        s.thumbnail?.recycle()
        s.thumbnail = null
        val reply = if (answer == FixAnswer.STILL_HAPPENING) FixAskRules.replyText(text) else null
        safely("fix answer") {
            client.answer(s.ask.id, answer, reply, jpeg) { r -> safely("fix answer result") { answered(r) } }
        }
        host?.emit(FixAskRules.event(answer), FixAskRules.properties(answer))
        if (answer == FixAnswer.FIXED && activity != null) showThanks(activity)
    }

    /** Saved offline: the answers waiting go when the network comes back. */
    private fun answered(r: FixAnswerResult) {
        if (r != FixAnswerResult.SAVED) return
        if (connectivityListener != null) return
        // Only a network coming back sends them (a save while online, a 5xx, waits for the next foreground look); the
        // watch ends then, or when the session does.
        var wasOffline = false
        val l: () -> Unit = {
            if (Connectivity.isOffline) {
                wasOffline = true
            } else if (wasOffline) {
                stopWatchingNetwork()
                flushSaved()
            }
        }
        connectivityListener = l
        Connectivity.listeners.add(l)
        Connectivity.start(NETWORK_USER)
    }

    private fun stopWatchingNetwork() {
        connectivityListener?.let { Connectivity.listeners.remove(it) }
        connectivityListener = null
        safely("connectivity") { Connectivity.stop(NETWORK_USER) }
    }

    private const val NETWORK_USER = "fix-answers"

    private fun showThanks(activity: Activity) {
        val h = host ?: return
        toast?.remove()
        val t = FixAskToast.show(activity, h.theme) ?: return
        toast = t
        scheduler.postDelayed(Runnable {
            safely("fix ask toast") {
                if (toast === t) toast = null
                t.remove()
            }
        }, thanksMillis(activity))
    }

    /** 3 seconds, or longer when the person asked for more time to read (Accessibility › Time to take action). */
    private fun thanksMillis(activity: Activity): Long = try {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val am = activity.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
            am?.getRecommendedTimeoutMillis(
                FixAskRules.THANKS_MILLIS.toInt(),
                android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT or android.view.accessibility.AccessibilityManager.FLAG_CONTENT_ICONS,
            )?.toLong()?.coerceIn(FixAskRules.THANKS_MILLIS, 60_000L) ?: FixAskRules.THANKS_MILLIS
        } else {
            FixAskRules.THANKS_MILLIS
        }
    } catch (_: Throwable) {
        FixAskRules.THANKS_MILLIS
    }

    /** The masked capture of [activity]'s screen (its windows, the app's Screenshot privacy), or null. */
    private fun captureMasked(activity: Activity, done: (ByteArray?) -> Unit) {
        try {
            val options: CaptureOptions = ScreenshotHidingEnvironment.options(ScreenshotHidingEnvironment.level())
            PintivCapture.capture(activity, options) { result ->
                safely("fix ask capture") { done((result as? CaptureResult.Success)?.jpeg) }
            }
        } catch (t: Throwable) {
            // pintiv's own error: reported (feedback turns off), and the answer still goes, as text only.
            failed("fix ask capture start", t)
            done(null)
        }
    }

    /** My feedback's item for the report (its date and thumbnail URL), then the thumbnail, decoded small off the main thread. */
    private fun loadReport(ask: SdkFixAsk) {
        if (reportFor == ask.id || reportLoading == ask.id) return
        reportLoading = ask.id
        safely("fix ask report") {
            val features = FeaturesEnvironment.client
            features.myFeedback { answer ->
                safely("fix ask report") {
                    val entry = (answer as? PinsAnswer.Ok)?.value?.firstOrNull { it.id.equals(ask.reportId, ignoreCase = true) }
                    // Its thumbnail only when the ask left its own out (null: nothing to show).
                    val url = entry?.thumbnailUrl?.takeIf { FixAskRules.usesMyFeedbackThumbnail(ask) }
                    if (url == null) {
                        loaded(ask, FixAskReport(entry?.createdAtMillis, null))
                        return@safely
                    }
                    features.thumbnail(url) { bytes ->
                        if (bytes == null) {
                            loaded(ask, FixAskReport(entry.createdAtMillis, null))
                            return@thumbnail
                        }
                        FeedbackFlow.offMain(Runnable {
                            val bmp = decodeThumbnail(bytes)
                            FeedbackFlow.onMain(Runnable { loaded(ask, FixAskReport(entry.createdAtMillis, bmp)) })
                        })
                    }
                }
            }
        }
    }

    private fun loaded(ask: SdkFixAsk, r: FixAskReport) {
        if (reportLoading == ask.id) reportLoading = null
        val s = state
        when {
            pending?.id == ask.id -> {
                releaseReport()
                report = r
                reportFor = ask.id
            }
            // Shown before it loaded: the card takes it now.
            s != null && s.ask.id == ask.id && s.report == null -> {
                s.report = r
                dialog?.setReport(r)
            }
            else -> r.thumbnail?.recycle()
        }
    }

    /** The thumbnail at most [THUMB_MAX_PX] on its longer side; null when it isn't an image that fits. */
    private fun decodeThumbnail(bytes: ByteArray): Bitmap? = try {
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

    private const val THUMB_MAX_PX = 240

    /** The app's version name, read once off the main thread (for "Attach this screen (3.2.2)"). */
    private fun readAppVersion() {
        if (appVersionRead) return
        appVersionRead = true
        val ctx = Connectivity.appContext ?: return
        FeedbackFlow.offMain(Runnable {
            val v = try {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(ctx.packageName, 0)?.versionName?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 }
            } catch (_: Throwable) {
                null
            }
            FeedbackFlow.onMain(Runnable { appVersion = v })
        })
    }

    /** Tests: back to the start. */
    internal fun resetForTests(host: Host?, client: FixAskClient, now: () -> Long, scheduler: Scheduler) {
        this.scheduler = scheduler
        reset(clearSaved = false)
        sessionStartedAt = null
        this.host = host
        this.client = client
        this.now = now
        appVersion = null
        appVersionRead = true
        reportLoading = null
        lastAsk = null
        staleAsk = null
        fetchedThisSession = false
        testScreen = null
    }

    /** Tests: the held ask's next look, as the main thread's timer would run it. */
    internal fun recheckNowForTests() = tryShow()
}

/** What the card holds: the ask, its report, and the reply being written (kept through a recreation). */
internal class FixAskCardState(val ask: SdkFixAsk, var report: FixAskReport?) {
    /** The ask's own thumbnail, once loaded (this card's only), and whether its one load failed. */
    var thumbnail: Bitmap? = null
    var thumbnailRequested: Boolean = false
    var thumbnailFailed: Boolean = false
    var replying: Boolean = false
    var text: String = ""
    // "Attach this screen" starts off: the person never sees the image before it goes, so they tick it themselves.
    var attach: Boolean = false
}

/** The main thread's Handler, made on first use; never throws. */
internal object MainScheduler : Scheduler {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun post(r: Runnable) {
        try {
            handler.post(r)
        } catch (_: Throwable) {
        }
    }

    override fun postDelayed(r: Runnable, delayMillis: Long) {
        try {
            handler.postDelayed(r, delayMillis)
        } catch (_: Throwable) {
        }
    }

    override fun cancel(r: Runnable) {
        try {
            handler.removeCallbacks(r)
        } catch (_: Throwable) {
        }
    }
}
