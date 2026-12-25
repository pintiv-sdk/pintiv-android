package dev.pintiv.feedback.ui

import dev.pintiv.feedback.PintivTheme

/**
 * The comment sheet's look (the approved design: light, dark, empty, and after ×): the
 * rounded sheet the comment is typed in, its field on top and its round buttons under it. Sizes in dp (the frames' pt).
 * Pure, for the JVM tests.
 */
internal object CommentSheetLook {
    /** The sheet's top corners (the bottom ones are square: it runs to the screen's bottom edge, behind the keyboard). */
    const val CORNER = 24f

    /** The soft shadow above the sheet: (0, -2), blur 24. */
    const val SHADOW_DY = -2f
    const val SHADOW_BLUR = 24f
    const val SHADOW_ALPHA_LIGHT = 0.10f
    const val SHADOW_ALPHA_DARK = 0.45f

    /** The grabber: 36 × 5, 8 below the sheet's top. */
    const val GRABBER_W = 36
    const val GRABBER_H = 5
    const val GRABBER_TOP = 8

    /** The content's side padding, and the space between the grabber, the field and the button row. */
    const val SIDE = 16
    const val GAP = 12

    /** Between the button row (or what's under it) and the keyboard, or the navigation bar when the keyboard is down. */
    const val BOTTOM = 16

    /** The field: at least 52 tall (it grows with the text), corner 16, padding 14 (top and bottom) and 16, text 16. */
    const val FIELD_MIN_H = 52
    const val FIELD_CORNER = 16f
    const val FIELD_PAD_V = 14
    const val FIELD_PAD_H = 16
    const val FIELD_TEXT_SP = 16f

    /** The round buttons: 40 drawn, 8 apart, in a 44 touch target (2 of it around each circle). */
    const val BUTTON = 40
    const val TARGET = 44
    const val BUTTON_GAP = 8

    /** The ring around ×. */
    const val RING = 1.5f

    /** Images' count: a 16 tall badge (13 wide for one digit), its top right corner 5 above the circle's, ringed in the sheet's color. */
    const val BADGE_H = 16f
    const val BADGE_PAD_H = 4f
    const val BADGE_TEXT_SP = 10f
    const val BADGE_RING = 1.5f
    const val BADGE_RISE = 5f

    /** Send while the field is empty: 40% opacity (and disabled). */
    const val SEND_DISABLED_ALPHA = 0.4f

    /** The touch target's space around each circle. */
    val INSET: Int get() = (TARGET - BUTTON) / 2

    /** The gap between two targets that puts their circles [BUTTON_GAP] apart. */
    val TARGET_GAP: Int get() = BUTTON_GAP - 2 * INSET

    /** The pill while the pin waits to drop again: 92% of #1C1C1E, corner 20, padding 10 / 16, text 14 in white. */
    const val PILL_FILL: Int = 0xEB1C1C1E.toInt()
    const val PILL_CORNER = 20f
    const val PILL_PAD_V = 10
    const val PILL_PAD_H = 16
    const val PILL_TEXT_SP = 14f

    /** The pill's bottom edge, above the navigation bar. */
    const val PILL_BOTTOM = 24

    const val LIGHT_GRABBER: Int = 0xFFD0D3DC.toInt()
    const val LIGHT_OFF_FILL: Int = 0xFFF1F2F6.toInt()

    const val DARK_SHEET: Int = 0xFF1C1C1E.toInt()
    const val DARK_GRABBER: Int = 0xFF48484A.toInt()
    const val DARK_FIELD: Int = 0xFF2C2C2E.toInt()
    const val DARK_TEXT: Int = 0xFFF2F2F7.toInt()
    const val DARK_PLACEHOLDER: Int = 0xFF8E8E93.toInt()
    const val DARK_ON_FILL: Int = 0xFF2A2456.toInt()
    const val DARK_ON_ICON: Int = 0xFFBDB4FF.toInt()
    const val DARK_OFF_FILL: Int = 0xFF2C2C2E.toInt()
    const val DARK_OFF_ICON: Int = 0xFFC7C7CC.toInt()

    /**
     * The colors for [theme]: light with pintiv's default theme is the design's exactly (#FFFFFF, #F6F7FB, #040838, #8A8FA8, #EEEBFF,
     * #2504FD, #5A6079); an app's own light theme keeps its roles. [dark] (the sheet's dark theme) is the design's dark one, Send and the
     * badge in [darkAccent] (pintiv blue, or Branding's dark accent).
     */
    fun colors(theme: PintivTheme, dark: Boolean, darkAccent: Int = PintivTheme.DEFAULT_PRIMARY): CommentSheetColors = if (dark) {
        CommentSheetColors(
            sheet = DARK_SHEET, shadowAlpha = SHADOW_ALPHA_DARK, grabber = DARK_GRABBER, field = DARK_FIELD, text = DARK_TEXT,
            placeholder = DARK_PLACEHOLDER, onFill = DARK_ON_FILL, onIcon = DARK_ON_ICON, offFill = DARK_OFF_FILL,
            offIcon = DARK_OFF_ICON, ring = DARK_GRABBER, closeIcon = DARK_TEXT, send = darkAccent,
            // White on the accent, as the design's; dark ink on a light one, so the arrow and the count always show.
            sendIcon = BrandColors.onAccent(darkAccent), badge = darkAccent, badgeText = BrandColors.onAccent(darkAccent),
        )
    } else {
        CommentSheetColors(
            sheet = theme.surface, shadowAlpha = SHADOW_ALPHA_LIGHT, grabber = LIGHT_GRABBER, field = theme.surfaceContainer,
            text = theme.onSurface, placeholder = theme.outline, onFill = theme.primaryContainer, onIcon = theme.primary,
            offFill = LIGHT_OFF_FILL, offIcon = theme.onSurfaceVariant, ring = LIGHT_GRABBER, closeIcon = theme.onSurface,
            send = theme.primary, sendIcon = theme.onPrimary, badge = theme.primary, badgeText = theme.onPrimary,
        )
    }

    /** The bottom padding under the content: [BOTTOM] above the keyboard when it's up, else above the navigation bar. */
    fun bottomPaddingPx(navBar: Int, ime: Int, density: Float): Int = maxOf(navBar, ime) + Math.round(BOTTOM * density)

    /** Images' badge width (px) for its text [textPx] wide: the text and [BADGE_PAD_H] on each side, at least its corners' width. */
    fun badgeWidth(textPx: Float, density: Float): Float = maxOf(BADGE_H / 2f * density, textPx + 2 * BADGE_PAD_H * density)

    /** Whether the sheet's top ([sheetTop], px) runs above the strip's bottom ([stripBottom]; null before layout). */
    fun coversStrip(sheetShown: Boolean, sheetTop: Int, stripBottom: Int?): Boolean =
        sheetShown && stripBottom != null && sheetTop < stripBottom

    /** Images' badge text: the count while there's any, else none. */
    fun badge(count: Int): String? = if (count > 0) count.toString() else null

    /**
     * How far the grabber must be dragged down to close the sheet (the pin lifts): a quarter of the sheet's height, at
     * least 48 dp and at most 120 dp.
     */
    fun dragThresholdPx(sheetHeight: Int, density: Float): Float = (sheetHeight / 4f).coerceIn(48f * density, 120f * density)

    /**
     * The most the sheet leaves out for room (see `DockView.fit`), in this order: 1 the thumbnails, 2 the similar
     * line, 3 "Powered by", 4 the field's extra lines. The field and the buttons always stay.
     */
    const val MAX_COMPACT = 4

    /** Images: 56 thumbnails, corner 12, a 1 border, 10 apart, with 6 above them for the remove badges. */
    const val THUMB = 56
    const val THUMB_CORNER = 12f
    const val THUMB_BORDER = 1f
    const val THUMB_GAP = 10
    const val THUMB_BADGE_ROOM = 6

    /** A thumbnail's remove ×: a 22 dark circle with a white × and a 2 white ring, on its top right corner; 44 target. */
    const val REMOVE_BADGE = 22f
    const val REMOVE_RING = 2f
    const val REMOVE_FILL: Int = 0xFF1C1C1E.toInt()

    /**
     * Where the remove badge's 44 target sits in its thumbnail ([THUMB] square): its left and top (dp), so that the 22
     * badge centred in it reaches [THUMB_BADGE_ROOM] above and right of the thumbnail's corner.
     */
    fun removeTargetOffset(): Pair<Int, Int> {
        val badgeCenter = THUMB - (REMOVE_BADGE / 2f - THUMB_BADGE_ROOM)
        val top = -THUMB_BADGE_ROOM + REMOVE_BADGE / 2f - TARGET / 2f
        return Math.round(badgeCenter - TARGET / 2f) to Math.round(top)
    }

    /**
     * A thumbnail's cell (dp): the picture with its whole 44 remove target inside the cell's bounds, so every point of
     * the target takes touches (a view gets touches only inside its parent). Width and height, and the picture's top.
     */
    fun thumbnailCell(): Triple<Int, Int, Int> {
        val (left, top) = removeTargetOffset()
        val overRight = maxOf(0, left + TARGET - THUMB)
        val overTop = maxOf(0, -top)
        return Triple(THUMB + overRight, THUMB + overTop, overTop)
    }

    /** The field's lines at the last level (it scrolls past them). */
    const val COMPACT_FIELD_LINES = 2

    /**
     * Whether a sheet measured [measured] tall with [padding] under its content fits [room] once that padding is
     * [settledPadding] (the keyboard settled).
     */
    fun fits(measured: Int, padding: Int, settledPadding: Int, room: Int): Boolean = measured - padding + settledPadding <= room
}

/** The sheet's colors: the design's (light and dark), with the theme's own roles where an app set them. */
internal data class CommentSheetColors(
    val sheet: Int,
    val shadowAlpha: Float,
    val grabber: Int,
    val field: Int,
    val text: Int,
    val placeholder: Int,
    val onFill: Int,
    val onIcon: Int,
    val offFill: Int,
    val offIcon: Int,
    val ring: Int,
    val closeIcon: Int,
    val send: Int,
    val sendIcon: Int,
    val badge: Int,
    val badgeText: Int,
)

/** The frames' icons, as stroked paths in their own [box] (dp), [stroke] wide. */
internal enum class SheetGlyph(val box: Float, val stroke: Float, val d: String) {
    /** Screenshot (an image). */
    IMAGE(
        18.2f, 2.6f,
        "M 3.84 2.3 H 14.62 C 15.47 2.3 16.16 2.98 16.16 3.84 V 14.62 C 16.16 15.47 15.47 16.16 14.62 16.16 H 3.84 C 2.99 16.16 " +
            "2.3 15.47 2.3 14.62 V 3.84 C 2.3 2.98 2.99 2.3 3.84 2.3 Z M 8.62 7.01 C 8.62 7.9 7.9 8.62 7.01 8.62 C 6.12 8.62 5.39 " +
            "7.9 5.39 7.01 C 5.39 6.12 6.12 5.39 7.01 5.39 C 7.9 5.39 8.62 6.12 8.62 7.01 Z M 15.95 11.38 L 13.59 9.03 C 13.31 " +
            "8.75 12.92 8.59 12.53 8.59 C 12.13 8.59 11.75 8.75 11.46 9.03 L 4.55 15.94",
    ),

    /** Images (a paperclip). */
    CLIP(
        18.2f, 2.6f,
        "M 16.35 8.48 L 9.32 15.52 C 8.46 16.38 7.29 16.86 6.07 16.86 C 4.85 16.86 3.68 16.38 2.82 15.52 C 1.96 14.65 1.48 " +
            "13.49 1.48 12.27 C 1.48 11.05 1.96 9.88 2.82 9.02 L 9.4 2.44 C 9.97 1.87 10.76 1.54 11.58 1.54 C 12.39 1.54 13.18 " +
            "1.87 13.75 2.44 C 14.33 3.02 14.66 3.81 14.66 4.62 C 14.66 5.44 14.33 6.22 13.75 6.8 L 7.18 13.38 C 6.88 13.6 6.52 " +
            "13.7 6.15 13.68 C 5.79 13.65 5.44 13.49 5.18 13.23 C 4.92 12.97 4.76 12.63 4.74 12.26 C 4.71 11.89 4.82 11.53 5.04 " +
            "11.24 L 11.54 4.74",
    ),

    /** Draw (a pen over a line). */
    PEN(
        18.2f, 2.6f,
        "M 9.1 15.18 H 15.98 M 12.44 2.73 C 12.74 2.43 13.15 2.26 13.58 2.26 C 14 2.26 14.41 2.43 14.71 2.73 C 15.02 3.03 " +
            "15.19 3.44 15.19 3.87 C 15.19 4.29 15.02 4.7 14.71 5 L 5.31 14.41 L 2.28 15.17 L 3.04 12.13 L 12.44 2.73 Z",
    ),

    /** Updates (a bell). */
    BELL(
        18.2f, 2.6f,
        "M 4.56 6.08 C 4.56 4.87 5.04 3.71 5.89 2.85 C 6.75 2 7.91 1.52 9.12 1.52 C 10.33 1.52 11.49 2 12.34 2.85 C 13.2 3.71 " +
            "13.68 4.87 13.68 6.08 C 13.68 11.4 15.96 12.91 15.96 12.91 H 2.28 C 2.28 12.91 4.56 11.4 4.56 6.08 Z M 7.85 15.96 " +
            "C 7.97 16.21 8.16 16.42 8.4 16.56 C 8.63 16.71 8.9 16.79 9.18 16.79 C 9.45 16.79 9.72 16.71 9.96 16.56 C 10.19 " +
            "16.42 10.38 16.21 10.5 15.96",
    ),

    /** × (close the comment). */
    CLOSE(16.1f, 2.3f, "M 2.32 2.32 L 13.97 13.97 M 13.97 2.32 L 2.32 13.97"),

    /** Send (an arrow up). */
    ARROW_UP(17.85f, 2.625f, "M 3.75 9.07 L 9.07 3.75 L 14.38 9.07 M 8.97 14.55 V 3.77"),
}
