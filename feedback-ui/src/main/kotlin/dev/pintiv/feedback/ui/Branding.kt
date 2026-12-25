@file:OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)

package dev.pintiv.feedback.ui

import android.content.Context
import android.content.res.Configuration
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.net.BrandingThemeValue
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.SdkConfig

// pintiv's UI follows the project's Appearance and branding settings (the config's `branding`, set in the dashboard's
// App settings › Appearance and branding), read when feedback opens, so a change applies on the next open.
// `branding.theme` `light` or `dark` forces pintiv's own UI (its windows, sheets, bubbles and tips) into that mode,
// whatever the app or the phone uses; `auto`, or no value, follows the app as before. It never touches the app's own
// UI. Each theme's accent color replaces pintiv's blue in that mode: pins and the pintiv pin, primary buttons, links
// and switches, selection, the drawing tools' selected tool, the comment dock, its Send button, the toasts and the
// thread. Text on the accent is white or near-black, whichever has more contrast (WCAG 2), white on a tie; where the
// accent is text on pintiv's surfaces, it's moved toward black or white as little as needed to stay readable (4.5:1). A
// null color keeps pintiv's blue (or the app's own `Pintiv.setTheme` colors). Pure math, unit-tested; done once an open
// on the main thread, in microseconds, with no allocation beyond a few small objects.

/** `branding.theme`: the mode pintiv's own UI takes. */
internal enum class BrandTheme {
    /** pintiv's UI is light, whatever the app or the phone uses. */
    LIGHT,

    /** pintiv's UI is dark, whatever the app or the phone uses. */
    DARK,

    /** pintiv's UI follows the app (as before Branding); also an absent or unknown value. */
    AUTO;

    companion object {
        fun parse(value: Any?): BrandTheme = when (BrandingThemeValue.parse(value)) {
            BrandingThemeValue.LIGHT -> LIGHT
            BrandingThemeValue.DARK -> DARK
            else -> AUTO
        }
    }
}

/** The config's Branding: the theme, and each theme's accent (opaque ARGB), or null for pintiv's own. */
internal class Branding(
    val theme: BrandTheme = BrandTheme.AUTO,
    /** `branding.accentColor`: the light theme's accent. */
    val light: Int? = null,
    /** `branding.accentColorDark`: the dark theme's accent (never [light]'s fallback: the spec gives each its own). */
    val dark: Int? = null,
) {
    /** Whether pintiv's UI is dark, given whether the app is in its night mode ([systemNight]). */
    fun night(systemNight: Boolean): Boolean = when (theme) {
        BrandTheme.LIGHT -> false
        BrandTheme.DARK -> true
        BrandTheme.AUTO -> systemNight
    }

    /** The accent of the mode ([night] or not), or null for pintiv's own. */
    fun accent(night: Boolean): Int? = if (night) dark else light

    val isNone: Boolean get() = theme == BrandTheme.AUTO && light == null && dark == null

    override fun equals(other: Any?): Boolean =
        other is Branding && other.theme == theme && other.light == light && other.dark == dark

    override fun hashCode(): Int = (theme.hashCode() * 31 + (light ?: 0)) * 31 + (dark ?: 0)

    override fun toString(): String = "Branding($theme, light=${light?.let(BrandColors::hex)}, dark=${dark?.let(BrandColors::hex)})"

    companion object {
        /** No Branding: follow the app, in pintiv's blue. */
        val NONE = Branding()

        /** From the config's fields (as `feedback-net` read them): each falls back on its own. */
        fun of(theme: Any?, accentColor: Any?, accentColorDark: Any?): Branding =
            Branding(BrandTheme.parse(theme), BrandColors.parse(accentColor), BrandColors.parse(accentColorDark))

        fun of(config: SdkConfig?): Branding =
            if (config == null) NONE else of(config.theme, config.accentColor, config.accentColorDark)
    }
}

/** WCAG 2 color math on opaque ARGB colors. Pure. */
internal object BrandColors {
    const val WHITE: Int = 0xFFFFFFFF.toInt()
    const val BLACK: Int = 0xFF000000.toInt()

    /**
     * The dark text on a light accent (the dashboard's Appearance and branding preview and the spec's
     * `ButtonColors.icon` use it).
     */
    const val NEAR_BLACK: Int = 0xFF0A1A1A.toInt()

    /** An opaque color from `#RRGGBB`; null for anything else (another type, length or digit). */
    fun parse(value: Any?): Int? {
        val s = BrandingThemeValue.color(value) ?: return null
        return try {
            (0xFF000000L or s.substring(1).toLong(16)).toInt()
        } catch (_: Throwable) {
            null
        }
    }

    /** `#RRGGBB` (uppercase), for logs and tests. */
    fun hex(color: Int): String = "#%06X".format(color and 0xFFFFFF)

    private fun channel(c: Int): Double {
        val v = (c and 0xFF) / 255.0
        return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }

    /** WCAG 2's relative luminance, 0 to 1 (alpha ignored). */
    fun luminance(color: Int): Double =
        0.2126 * channel(color shr 16) + 0.7152 * channel(color shr 8) + 0.0722 * channel(color)

    /** WCAG 2's contrast ratio, 1 to 21. */
    fun contrast(a: Int, b: Int): Double {
        val x = luminance(a)
        val y = luminance(b)
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    /**
     * The dark ink that replaces white on a light pin (pintiv's navy, the pins' shadow color): see [pinEdge].
     */
    const val INK: Int = 0xFF040838.toInt()

    /**
     * The pin visibility rule (WCAG 2.2, 1.4.11 non-text contrast): true when [fill] has under 3:1 contrast with white
     * (WCAG relative luminance, compared unrounded; exactly 3:1 is enough), so white drawn on a pin in it would vanish
     * on a white screen. Alpha is ignored.
     */
    fun needsDarkEdge(fill: Int): Boolean = contrast(WHITE, fill or (0xFF shl 24)) < 3.0

    /**
     * The edge color of a pin, or any pin-colored mark over the app's screen, in [fill]: [INK] when [needsDarkEdge],
     * else white. Everything otherwise drawn in white on the mark takes it: its border or ring, the hole in the dropped
     * pin, and the text and icons on it. The pin's color and its edge are then always opposites, so one of them stands
     * out on any screen. The soft shadow under a pin is unchanged.
     */
    fun pinEdge(fill: Int): Int = if (needsDarkEdge(fill)) INK else WHITE

    /** Text and icons on [accent]: white or near-black, whichever has more contrast (white on a tie). */
    fun onAccent(accent: Int): Int = if (contrast(WHITE, accent) >= contrast(NEAR_BLACK, accent)) WHITE else NEAR_BLACK

    /**
     * Text and icons that must read on [fill] at 4.5:1 (a count, a small chevron): white when it does, else the
     * near-black when it does, else black (on any fill one of white and black reaches 4.5:1).
     */
    fun inkOn(fill: Int): Int {
        val f = fill or (0xFF shl 24)
        return when {
            contrast(WHITE, f) >= 4.5 -> WHITE
            contrast(NEAR_BLACK, f) >= 4.5 -> NEAR_BLACK
            else -> BLACK
        }
    }

    /** The width of [fillEdge]'s line, in dp. */
    const val FILL_EDGE_DP: Float = 1.5f

    /**
     * The edge of a button filled with [fill] over [behind] (the card or the field it sits on): null when the fill has
     * 3:1 contrast with it (the button's shape shows); else a [FILL_EDGE_DP] line in [INK] on a light [behind] (a white
     * or very light accent on the white card), or white on a dark one (a very dark accent on the dark card). The pins'
     * visibility rule, for buttons. Alpha is ignored.
     */
    fun fillEdge(fill: Int, behind: Int): Int? {
        val f = fill or (0xFF shl 24)
        val b = behind or (0xFF shl 24)
        if (contrast(f, b) >= 3.0) return null
        return if (luminance(b) < 0.18) WHITE else INK
    }

    /** [a] moved toward [b] by [t] (0: [a], 1: [b]), per sRGB channel; opaque. */
    fun mix(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        fun ch(shift: Int): Int {
            val x = (a shr shift) and 0xFF
            val y = (b shr shift) and 0xFF
            return (x + (y - x) * k + 0.5f).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /**
     * [color] moved toward black (on light backgrounds) or white (on dark ones), as little as needed, until it has
     * [min] contrast on every one of [backgrounds]: the accent used as text or a line. At worst black or white (20
     * steps of 5%).
     */
    fun readable(color: Int, backgrounds: List<Int>, min: Double): Int {
        val dark = luminance(backgrounds.firstOrNull() ?: WHITE) < 0.18
        val to = if (dark) WHITE else BLACK
        for (i in 0..20) {
            val c = mix(color, to, i / 20f)
            if (backgrounds.all { contrast(c, it) >= min }) return c
        }
        return to
    }
}

/**
 * The colors that go with an accent on one mode's surface. [textOnContainer] (the surface's secondary text, drawn on the
 * container in places: a highlighted option's description) keeps 4.5:1 on the container: the accent's share in it is
 * lowered as needed.
 */
internal class BrandTones(accent: Int, surface: Int, night: Boolean, textOnContainer: Int? = null) {
    /** Filled buttons, pins, switches on, the selected drawing tool, the Send button. */
    val primary: Int = accent or (0xFF shl 24)

    /** Text and icons on [primary]: white or near-black (WCAG). */
    val onPrimary: Int = BrandColors.onAccent(primary)

    /** Tonal fills (a selected chip, the sending button): the accent over the surface. */
    val container: Int = container(surface, primary, if (night) CONTAINER_DARK else CONTAINER_LIGHT, textOnContainer)

    /** Text and icons on [container]: the accent, readable on it. */
    val onContainer: Int = BrandColors.readable(primary, listOf(container), 4.5)

    /** The accent as text on the surface and the container (links, a selected tab's label). */
    val text: Int = BrandColors.readable(primary, listOf(surface, container), 4.5)

    companion object {
        /** The accent over [surface] at [share], lowered in steps of 2% until [text] (when given) reads on it at 4.5:1. */
        fun container(surface: Int, accent: Int, share: Float, text: Int?): Int {
            var t = share
            while (true) {
                val c = BrandColors.mix(surface, accent, t)
                if (text == null || t <= 0f || BrandColors.contrast(text or (0xFF shl 24), c) >= 4.5) return c
                t = (t - 0.02f).coerceAtLeast(0f)
            }
        }

        /** How strongly the accent tints the container over the surface, light and dark (iOS uses the same). */
        const val CONTAINER_LIGHT = 0.12f
        const val CONTAINER_DARK = 0.32f
    }
}

/**
 * The Branding of the open in progress. [refresh] takes it from the config each time feedback opens (main thread), so
 * every screen of one open uses the same colors and a change in the dashboard applies on the next open. Reads memory
 * only; never throws.
 */
internal object BrandingEnvironment {
    /** Debug only: the fake network's Branding, when it sets one (the samples' device tests and screenshots). */
    @Volatile
    var override: (() -> Branding?)? = null

    /** The last open's Branding; null before the first open of this project (and after a reset or a project switch). */
    @Volatile
    private var snapshot: Branding? = null

    /**
     * The Branding pintiv's UI uses: the one the last open took, so a change applies on the next open; before any open
     * (a tip or a pill shown first), the newest config's.
     */
    val current: Branding get() = snapshot ?: latest()

    /** Takes the Branding from the config in memory (or the debug override). Call when feedback opens. */
    fun refresh(): Branding {
        val b = latest()
        snapshot = b
        return b
    }

    /** Forgets the last open's Branding: `Pintiv.reset()` and a switch to another project. */
    fun clear() {
        snapshot = null
    }

    /** Tests: set it directly (null: none taken yet). */
    fun setForTest(b: Branding?) {
        snapshot = b
    }

    /** Whether the app's context is in night mode (its own `uiMode`, which follows the system and the app's setting). */
    fun systemNight(context: Context): Boolean = try {
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    } catch (_: Throwable) {
        false
    }

    /** Whether pintiv's UI is dark now: the Branding's forced theme, else the app's night mode. */
    fun isNight(context: Context): Boolean = current.night(systemNight(context))

    /** The accent for the mode, or null for pintiv's own. */
    fun accent(night: Boolean): Int? = current.accent(night)

    /** [theme] (the mode's resolved theme, its surface included) with the mode's accent, when the Branding has one. */
    fun apply(theme: PintivTheme, night: Boolean): PintivTheme = apply(theme, current.accent(night), night)

    /** [theme] with [accent] and the colors that go with it; [theme] itself when [accent] is null. Pure. */
    fun apply(theme: PintivTheme, accent: Int?, night: Boolean): PintivTheme {
        if (accent == null) return theme
        val t = BrandTones(accent, theme.surface, night, theme.onSurfaceVariant)
        return PintivTheme(
            primary = t.primary, onPrimary = t.onPrimary, surface = theme.surface, onSurface = theme.onSurface,
            onSurfaceVariant = theme.onSurfaceVariant, screenshotDim = theme.screenshotDim, scrimDim = theme.scrimDim,
            primaryContainer = t.container, onPrimaryContainer = t.onContainer,
            inverseSurface = theme.inverseSurface, inverseOnSurface = theme.inverseOnSurface, outline = theme.outline,
            outlineVariant = theme.outlineVariant, surfaceContainer = theme.surfaceContainer,
            errorContainer = theme.errorContainer, onErrorContainer = theme.onErrorContainer,
            pinPlacedDim = theme.pinPlacedDim,
        )
    }

    /**
     * The pins' and the pintiv pin's fill on the (frozen) screen: the mode's accent; without one, [fallback] (pintiv's
     * blue, or the app's primary), as before Branding.
     */
    fun pinFill(night: Boolean, fallback: Int): Int = current.accent(night) ?: fallback

    /**
     * pintiv's overlay context: [frameworkTheme] over [activity], and, when Branding forces a mode the app isn't in, its
     * own night-mode setting ([night]) so whatever in pintiv's views reads resources follows it. The app's own context,
     * windows and configuration are never changed. Falls back on the plain wrapper on any failure.
     */
    fun themed(activity: Context, frameworkTheme: Int, night: Boolean): android.view.ContextThemeWrapper {
        val wrapper = android.view.ContextThemeWrapper(activity, frameworkTheme)
        if (current.theme == BrandTheme.AUTO || night == systemNight(activity)) return wrapper
        try {
            val config = Configuration(activity.resources.configuration)
            config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            wrapper.applyOverrideConfiguration(config)
        } catch (t: Throwable) {
            UiLog.d("branding night mode not applied: ${t.javaClass.simpleName}")
            return android.view.ContextThemeWrapper(activity, frameworkTheme)
        }
        return wrapper
    }

    /**
     * A text field's selection, cursor and handles in [theme]'s primary when it's a Branding accent (the accent made
     * readable on the field's surface for the cursor); the framework theme's own otherwise, as before. Never throws.
     */
    fun tintField(field: android.widget.EditText, theme: PintivTheme) {
        if (!isAccent(theme.primary)) return
        try {
            val line = BrandColors.readable(theme.primary, listOf(theme.surface or (0xFF shl 24)), 3.0)
            field.highlightColor = withAlpha(theme.primary, 0.35f)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                field.textCursorDrawable = android.graphics.drawable.GradientDrawable().apply {
                    setColor(line)
                    setSize(Math.round(2 * field.resources.displayMetrics.density), 1)
                }
                // Mutated copies: the framework's handle drawables are shared with the app's own fields.
                field.textSelectHandle?.mutate()?.let { it.setTint(line); field.setTextSelectHandle(it) }
                field.textSelectHandleLeft?.mutate()?.let { it.setTint(line); field.setTextSelectHandleLeft(it) }
                field.textSelectHandleRight?.mutate()?.let { it.setTint(line); field.setTextSelectHandleRight(it) }
            }
        } catch (t: Throwable) {
            UiLog.d("branding field tint not applied: ${t.javaClass.simpleName}")
        }
    }

    /**
     * [theme]'s primary as text or a link on its surface: a Branding accent moved toward black or white as little as
     * needed to read (4.5:1); pintiv's blue, or the app's own primary, as it is (as before Branding).
     */
    fun accentText(theme: PintivTheme): Int =
        if (isAccent(theme.primary)) BrandColors.readable(theme.primary, listOf(theme.surface or (0xFF shl 24)), 4.5) else theme.primary

    /** Whether [color] is one of the Branding's accents (light or dark). */
    fun isAccent(color: Int): Boolean = color == current.light || color == current.dark

    /**
     * The text-and-icon color on a fill: [BrandColors.onAccent] when the fill is a Branding accent, else [fallback]
     * (white on pintiv's blue).
     */
    fun onFill(fill: Int, fallback: Int): Int = if (isAccent(fill)) BrandColors.onAccent(fill) else fallback

    /**
     * [color] as text or a line on white (an unselected pin's number): a Branding accent moved toward black as little
     * as needed to read (4.5:1); any other color as it is.
     */
    fun onWhite(color: Int): Int = if (isAccent(color)) BrandColors.readable(color, listOf(BrandColors.WHITE), 4.5) else color

    /**
     * The Branding of the newest config (or the debug override), for what shows outside an open (the floating button,
     * the screenshot feedback prompt); before this launch's first config, the one kept from the last (once read, off
     * the main thread). Reads memory only; never throws.
     */
    fun latest(): Branding = try {
        override?.invoke() ?: PintivNetwork.config?.let { Branding.of(it) } ?: PintivNetwork.keptBranding?.let { k ->
            Branding.of(k.theme, k.accentColor, k.accentColorDark)
        } ?: Branding.NONE
    } catch (_: Throwable) {
        Branding.NONE
    }
}

/**
 * A numbered pin's colors over the app's screen, by the pin visibility rule ([BrandColors.pinEdge]) for a pin in [fill].
 * Pure.
 */
internal class PinMarkerLook(fill: Int) {
    /** Whether [fill] is light (under 3:1 with white): what's white on the pin becomes dark ink. */
    val dark: Boolean = BrandColors.needsDarkEdge(fill)

    /** The ring and the number on a filled pin (the open one, yours, a cluster, an edge marker): white or the ink. */
    val edge: Int = if (dark) BrandColors.INK else BrandColors.WHITE

    /**
     * The fill of a pin drawn white with a ring in [fill] (the others' pins, not open): the rule turned around, the ink
     * on a light [fill], so its ring and its number (then [fill] itself) stand out on it.
     */
    val plainFill: Int = edge
}
