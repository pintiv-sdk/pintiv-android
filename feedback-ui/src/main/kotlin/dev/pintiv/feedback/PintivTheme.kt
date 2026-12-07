package dev.pintiv.feedback

/**
 * The colors of pintiv's feedback UI. The defaults come from the approved design's "pintiv SDK theme" variables
 * (Material 3 roles); the UI never reads the host app's theme.
 *
 * Colors are ARGB integers (`0xFF2504FD.toInt()`).
 */
public class PintivTheme @JvmOverloads constructor(
    /** Buttons, the pin, links and the floating button. */
    public val primary: Int = DEFAULT_PRIMARY,
    /** Text and icons on [primary]. */
    public val onPrimary: Int = 0xFFFFFFFF.toInt(),
    /** The sheets, the review screen and the Cancel button. */
    public val surface: Int = 0xFFFFFFFF.toInt(),
    /** Text and icons on [surface]. */
    public val onSurface: Int = 0xFF040838.toInt(),
    /** Secondary text on [surface] and the sheet's drag handle. */
    public val onSurfaceVariant: Int = 0xFF5A6079.toInt(),
    /** How much the frozen screenshot is dimmed before a pin is placed, and behind the composer, 0 to 1. */
    public val screenshotDim: Float = 0.32f,
    /** The scrim behind the text-only sheet, 0 to 1. */
    public val scrimDim: Float = 0.32f,
    /** Tonal buttons ("No screenshot", "Hide an area"), a selected chip, the sending button and the success badge. */
    public val primaryContainer: Int = 0xFFEEEBFF.toInt(),
    /** Text and icons on [primaryContainer]. */
    public val onPrimaryContainer: Int = 0xFF1C00D6.toInt(),
    /** The hint pill. */
    public val inverseSurface: Int = 0xFF070A2B.toInt(),
    /** Text on [inverseSurface]. */
    public val inverseOnSurface: Int = 0xFFF6F7FB.toInt(),
    /** Text field borders. */
    public val outline: Int = 0xFF8A8FA8.toInt(),
    /** Chip and outlined button borders, dividers. */
    public val outlineVariant: Int = 0xFFE6E8F0.toInt(),
    /** The "Get updates on this" row. */
    public val surfaceContainer: Int = 0xFFF6F7FB.toInt(),
    /** The error banner. */
    public val errorContainer: Int = 0xFFF9DEDC.toInt(),
    /** Text and the icon on [errorContainer]. */
    public val onErrorContainer: Int = 0xFF852221.toInt(),
    /** How much the frozen screenshot is dimmed while a pin is placed and the comment sheet is low, 0 to 1. */
    public val pinPlacedDim: Float = 0.16f,
) {
    public companion object {
        /** pintiv's primary color, #2504FD. */
        public const val DEFAULT_PRIMARY: Int = 0xFF2504FD.toInt()

        /** The default theme. */
        @JvmField
        public val DEFAULT: PintivTheme = PintivTheme()
    }
}
