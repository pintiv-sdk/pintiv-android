@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.SdkConfig

// A change made in the dashboard shows in the app at once: whatever config the SDK holds, everything of pintiv's on
// screen shows it. Each config the network fetches (an open's, the launch's, the foreground's, the tour's, one the API
// announced on its change signal) comes here; when it changes anything visible, what shows is restyled now: the
// floating button, the tour's tip, "Go to the screen"'s pin, and an open feedback overlay (pin mode, its pins and
// thread, the comment sheet). Colors crossfade in 0.2 s (none when the phone's animations are off). Main thread; a
// comparison of a few values per fetched config.

/** What on screen follows the config: when none of it changed, a fetched config restyles nothing. Pure. */
internal data class LiveLook(
    val enabled: Boolean,
    val theme: String,
    val accentColor: String?,
    val accentColorDark: String?,
    val poweredBy: Boolean,
    val displayTint: Float?,
    val displayBorder: Boolean,
    /** Each status's id, name, color, group and version ask. */
    val statuses: List<List<Any?>>,
    /** Each feature's level, in a fixed order. */
    val features: List<String>,
    val tourTips: Boolean,
    val tourWhereToFind: Boolean,
    val tourWhereToFindText: String?,
) {
    /** Whether the colors changed (the theme or an accent). */
    fun brandingDiffers(other: LiveLook?): Boolean =
        other == null || other.theme != theme || other.accentColor != accentColor || other.accentColorDark != accentColorDark

    /** Whether something an open overlay shows changed. */
    fun overlayDiffers(other: LiveLook?): Boolean = other == null || other != this

    /** Whether the tour's switches or words changed (or what decides whether it may show). */
    fun tourDiffers(other: LiveLook?): Boolean =
        other == null || other.tourTips != tourTips || other.tourWhereToFind != tourWhereToFind ||
            other.tourWhereToFindText != tourWhereToFindText || other.enabled != enabled || other.features != features

    companion object {
        fun of(c: SdkConfig): LiveLook = LiveLook(
            enabled = c.enabled,
            theme = c.theme,
            accentColor = c.accentColor,
            accentColorDark = c.accentColorDark,
            poweredBy = c.poweredBy,
            displayTint = c.display.tint,
            displayBorder = c.display.border,
            statuses = c.statuses.map { listOf(it.id, it.name, it.color, it.group.wireName, it.asksVersion) },
            features = c.features.let { f ->
                listOf(f.drawing, f.similar, f.pins, f.myFeedback, f.screenshotPrompt, f.shake).map { it.toString() }
            },
            tourTips = c.tour.tips,
            tourWhereToFind = c.tour.whereToFind,
            tourWhereToFindText = c.tour.whereToFindText,
        )
    }
}

internal object LiveConfig {
    /** How long a color change crossfades (none with the phone's animations off). */
    const val CROSSFADE_MILLIS: Long = 200

    /** The look last applied, and the project and host it was for. */
    private var applied: Pair<String?, LiveLook>? = null

    /** The launch's request was made (once a process): the floating button showed. */
    var launchRefreshed: Boolean = false
        private set

    /** How many fetched configs restyled what shows. For tests. */
    var restylesForTests: Int = 0
        private set

    /** What a changed look restyles ([before]: the look applied before, null for the first in this scope). Tests replace it. */
    var restyle: (look: LiveLook, before: LiveLook?) -> Unit = { look, before -> liveRestyle(look, before) }

    /** Asks for the config now, within the network's bounds. Tests replace it. */
    var fetchNow: () -> Unit = { PintivNetwork.refreshConfigNow() }

    /**
     * A config fetch ended ([config]: the one in use now, null without any) for [scope] (the project and host). When it
     * changes what shows, [restyle] runs. Main thread.
     */
    fun fetched(config: SdkConfig?, scope: String?) {
        if (config == null) return
        fetchedLook(LiveLook.of(config), scope)
    }

    /** [fetched] with the config's look read. */
    fun fetchedLook(look: LiveLook, scope: String?) {
        val before = applied?.takeIf { it.first == scope }?.second
        if (before == look) return
        applied = scope to look
        restylesForTests++
        restyle(look, before)
    }

    /**
     * The floating button shows: the first time in a process the config is asked for (the launch's moment), after the
     * button showed the theme kept from the last launch. Main thread; the request runs on the SDK's executor.
     */
    fun floatingButtonShown() {
        if (launchRefreshed) return
        launchRefreshed = true
        safely("live config launch") { fetchNow() }
    }

    /** Everything on screen takes the config in memory now (re-read: the newest, whichever answer called). */
    private fun liveRestyle(look: LiveLook, before: LiveLook?) {
        // The Branding the UI holds is always the newest config's: taken here with no flow open, else by the open
        // overlay as it restyles (or as soon as it can: once nobody is typing, at its next show, or when it ends).
        safely("live config overlay") { FeedbackFlow.freshConfig() }
        safely("live config tour") { Tour.freshConfig(tourChanged = look.tourDiffers(before)) }
        // "Go to the screen"'s pin restyles in place (EntryFlow.refresh, with the floating button, on every config);
        // the chooser and My feedback take the new colors when they next open.
    }

    /** Whether a change is crossfaded (never with the phone's animations off). */
    fun animates(context: Context): Boolean = animationsEnabled(context)

    /**
     * Crossfades [from] to [to] over [CROSSFADE_MILLIS] through [apply] (each frame's color), or applies [to] at once
     * when the phone's animations are off. Returns the animator, to cancel when the view goes.
     */
    fun crossfadeColor(context: Context, from: Int, to: Int, apply: (Int) -> Unit): ValueAnimator? {
        if (from == to || !animates(context)) {
            apply(to)
            return null
        }
        return try {
            ValueAnimator.ofObject(ArgbEvaluator(), from, to).apply {
                duration = CROSSFADE_MILLIS
                addUpdateListener { a -> safely("live config crossfade") { apply(a.animatedValue as Int) } }
                start()
            }
        } catch (_: Throwable) {
            apply(to)
            null
        }
    }

    /**
     * A reset or another project or host: the next config restyles from scratch, and the floating button's next show
     * asks for the config again (the new project's, or the next person's).
     */
    fun clear() {
        applied = null
        launchRefreshed = false
    }

    fun resetForTests() {
        applied = null
        launchRefreshed = false
        restylesForTests = 0
        restyle = { look, before -> liveRestyle(look, before) }
        fetchNow = { PintivNetwork.refreshConfigNow() }
    }
}
