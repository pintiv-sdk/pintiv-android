package dev.pintiv.feedback.ui

import android.content.Context
import dev.pintiv.feedback.PintivTheme

/**
 * The comment sheet's colors. In dark mode (the system's or the app's night mode) the sheet,
 * the field, the chips, the "Get updates" row and the Send button take dark colors, as iOS's do, with the chooser's
 * dark values (and iOS's for the roles the chooser has none of). The frozen screen keeps the app's theme: the pin, the
 * border and the tint stay pintiv blue. An app that set its own [PintivTheme] keeps it in both modes.
 */
internal object SheetTheme {
    /** The dark roles: the chooser's dark palette, and iOS's dark values where the chooser has none. */
    val DARK: PintivTheme = PintivTheme(
        primary = 0xFFC3C0FF.toInt(),
        onPrimary = 0xFF1B1C2B.toInt(),
        surface = 0xFF1B1C2B.toInt(),
        onSurface = 0xFFE4E3F4.toInt(),
        onSurfaceVariant = 0xFFC6C6DA.toInt(),
        screenshotDim = PintivTheme.DEFAULT.screenshotDim,
        scrimDim = 0.5f,
        primaryContainer = 0xFF2F2A6B.toInt(),
        onPrimaryContainer = 0xFFD9D2FF.toInt(),
        inverseSurface = 0xFFE4E3F4.toInt(),
        inverseOnSurface = 0xFF1B1C2B.toInt(),
        outline = 0xFF8A8FA8.toInt(),
        outlineVariant = 0xFF3A3C52.toInt(),
        surfaceContainer = 0xFF262838.toInt(),
        errorContainer = 0xFF5C1A19.toInt(),
        onErrorContainer = 0xFFF9DEDC.toInt(),
        pinPlacedDim = PintivTheme.DEFAULT.pinPlacedDim,
    )

    /**
     * The sheet's theme: [DARK] at night when the app kept pintiv's default colors (with the app's own dims, when it
     * changed them), else the app's [theme].
     */
    fun of(theme: PintivTheme, night: Boolean): PintivTheme = when {
        !night || !isDefault(theme) -> theme
        theme.scrimDim == PintivTheme.DEFAULT.scrimDim && theme.screenshotDim == PintivTheme.DEFAULT.screenshotDim &&
            theme.pinPlacedDim == PintivTheme.DEFAULT.pinPlacedDim -> DARK
        else -> PintivTheme(
            primary = DARK.primary, onPrimary = DARK.onPrimary, surface = DARK.surface, onSurface = DARK.onSurface,
            onSurfaceVariant = DARK.onSurfaceVariant, screenshotDim = theme.screenshotDim, scrimDim = theme.scrimDim,
            primaryContainer = DARK.primaryContainer, onPrimaryContainer = DARK.onPrimaryContainer,
            inverseSurface = DARK.inverseSurface, inverseOnSurface = DARK.inverseOnSurface, outline = DARK.outline,
            outlineVariant = DARK.outlineVariant, surfaceContainer = DARK.surfaceContainer,
            errorContainer = DARK.errorContainer, onErrorContainer = DARK.onErrorContainer, pinPlacedDim = theme.pinPlacedDim,
        )
    }

    /** Whether [theme] is the dark sheet's (its colors), whatever its dims. */
    fun isDark(theme: PintivTheme): Boolean = theme.primary == DARK.primary && theme.surface == DARK.surface

    /** The pin's color on the sheet's pages (the thumbnail, review): pintiv blue on the dark sheet, as on the screen. */
    fun pinColor(theme: PintivTheme): Int = if (isDark(theme)) PintivTheme.DEFAULT_PRIMARY else theme.primary

    fun of(theme: PintivTheme, context: Context): PintivTheme = of(theme, ChooserPalette.isNight(context))

    /** Whether [theme] has every one of pintiv's default colors (an app may build an equal one itself). */
    fun isDefault(theme: PintivTheme): Boolean {
        val d = PintivTheme.DEFAULT
        return theme === d || (
            theme.primary == d.primary && theme.onPrimary == d.onPrimary && theme.surface == d.surface &&
                theme.onSurface == d.onSurface && theme.onSurfaceVariant == d.onSurfaceVariant &&
                theme.primaryContainer == d.primaryContainer && theme.onPrimaryContainer == d.onPrimaryContainer &&
                theme.inverseSurface == d.inverseSurface && theme.inverseOnSurface == d.inverseOnSurface &&
                theme.outline == d.outline && theme.outlineVariant == d.outlineVariant &&
                theme.surfaceContainer == d.surfaceContainer && theme.errorContainer == d.errorContainer &&
                theme.onErrorContainer == d.onErrorContainer
            )
    }

    /** A destructive text button's color ("Remove anyway"): Material 3's error tone, light or dark. */
    fun errorText(theme: PintivTheme): Int = if (isDark(theme)) 0xFFF2B8B5.toInt() else 0xFFB3261E.toInt()

    /** The touch ripple on the sheet: on-surface at 12%, visible on the light and the dark sheet. */
    fun ripple(theme: PintivTheme): Int = withAlpha(theme.onSurface, 0.12f)
}
