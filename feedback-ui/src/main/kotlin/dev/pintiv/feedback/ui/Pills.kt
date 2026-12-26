package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.pintivExcludedFromCapture

// The offline views: the note above Send and the Saved and sent pills, Material styled after the approved iOS design.

/** The green of "sent" (the design's #16A34A). */
internal const val SENT_GREEN: Int = 0xFF16A34A.toInt()

/**
 * The offline note: "You're offline. Send saves this and sends it when you're back online.", above Send while there's
 * no network.
 */
@SuppressLint("ViewConstructor")
internal class OfflineNoteView(context: Context, theme: PintivTheme) : LinearLayout(context) {
    val text = TextView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.TOP
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = rounded(theme.surfaceContainer, dpF(16f))
        val icon = ImageView(context).apply {
            setImageDrawable(IconDrawable(context, Icon.CLOUD_OFF, 20f, theme.onSurfaceVariant))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(icon, LayoutParams(dp(20), dp(20)).apply {
            marginEnd = dp(12)
            topMargin = dp(1)
        })
        text.apply {
            setText(R.string.pintiv_offline_note)
            style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
        }
        addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        // Read once as one element; a polite live region, so TalkBack says it when the network goes.
        isFocusable = true
        contentDescription = text.text
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = GONE
    }
}

/**
 * Where a pill goes while feedback mode is up: above the Sent toast (and its Undo), the Done bar and the dock at the
 * bottom of pintiv's overlay, never over them. Pure (the tests check the math).
 */
internal object PillPlacement {
    /** The gap kept between the pill and the control under it. */
    const val GAP_DP: Int = 8

    /** What the pill's window pads below the pill (see [PillWindow.view]). */
    const val PAD_BOTTOM_DP: Int = 24

    /**
     * The pill window's `y` (px up from its bottom edge, which is at or above the overlay's): with [overlayHeight] the
     * overlay's height and [tops] the tops of the controls showing at its bottom (overlay px), the pill ends [gapPx]
     * above the highest. 0 (its usual place) when none shows.
     */
    fun lift(overlayHeight: Int, tops: List<Int>, padBottomPx: Int, gapPx: Int): Int {
        val top = tops.filter { it in 0 until overlayHeight }.minOrNull() ?: return 0
        return (overlayHeight - top + gapPx - padBottomPx).coerceAtLeast(0)
    }
}

/** A pill's window over the resumed activity: not focusable, not touchable (touches go to the app). */
internal class PillWindow private constructor(
    private val wm: WindowManager,
    private val root: View,
    val pill: OfflineOutbox.Pill,
    val text: String,
    private val lp: WindowManager.LayoutParams,
) {
    /** Set before pintiv removes it, so a removal by its parent sheet closing can be told apart. */
    var removing = false

    /** Called when the window went without [remove] (its parent sheet closed). */
    var onLost: (() -> Unit)? = null

    init {
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (!removing) safely("pill lost") { onLost?.invoke() }
            }
        })
    }

    /** Moves it [y] px up from its usual place (above pintiv's bottom controls, [PillPlacement]). */
    fun lift(y: Int) {
        try {
            if (lp.y == y || !root.isAttachedToWindow) return
            lp.y = y
            wm.updateViewLayout(root, lp)
        } catch (_: Throwable) {
        }
    }

    fun remove() {
        removing = true
        try {
            if (root.isAttachedToWindow) wm.removeViewImmediate(root)
        } catch (_: Throwable) {
        }
    }

    fun announce() {
        try {
            @Suppress("DEPRECATION")
            if (root.isAttachedToWindow) root.announceForAccessibility(text)
        } catch (_: Throwable) {
        }
    }

    companion object {
        fun text(context: Context, pill: OfflineOutbox.Pill): String = when (pill) {
            OfflineOutbox.Pill.Saved -> context.getString(R.string.pintiv_saved_offline)
            OfflineOutbox.Pill.SavedLater -> context.getString(R.string.pintiv_saved_later)
            is OfflineOutbox.Pill.Sent -> context.resources.getQuantityString(R.plurals.pintiv_saved_reports_sent, pill.count, pill.count)
            OfflineOutbox.Pill.Kept -> context.getString(R.string.pintiv_toast_kept)
        }

        fun view(context: Context, base: PintivTheme, pill: OfflineOutbox.Pill): View {
            val theme = SheetTheme.of(base, ChooserPalette.isNight(context))
            val text = text(context, pill)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(16), context.dp(12), context.dp(20), context.dp(12))
                background = rounded(theme.inverseSurface, context.dpF(24f))
                elevation = context.dpF(6f)
                contentDescription = text
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            val icon = ImageView(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setImageDrawable(
                    when (pill) {
                        OfflineOutbox.Pill.Saved -> IconDrawable(context, Icon.CLOUD_OFF, 20f, theme.inverseOnSurface)
                        OfflineOutbox.Pill.SavedLater -> IconDrawable(context, Icon.CHECK, 20f, theme.inverseOnSurface)
                        OfflineOutbox.Pill.Kept -> IconDrawable(context, Icon.ERROR, 20f, theme.inverseOnSurface)
                        is OfflineOutbox.Pill.Sent -> {
                            // A white check on a green disc.
                            val disc = GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(0xFFFFFFFF.toInt())
                            }
                            LayerDrawable(arrayOf(disc, IconDrawable(context, Icon.CHECK_CIRCLE, 20f, SENT_GREEN))).apply {
                                val inset = context.dp(4)
                                setLayerInset(0, inset, inset, inset, inset)
                            }
                        }
                    },
                )
            }
            row.addView(icon, LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply { marginEnd = context.dp(12) })
            row.addView(TextView(context).apply {
                this.text = text
                style(Type.LABEL_LARGE, theme.inverseOnSurface)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            return FrameLayout(context).apply {
                // Never in a screenshot (feedback opened while it shows).
                pintivExcludedFromCapture = true
                setPadding(context.dp(24), context.dp(8), context.dp(24), context.dp(PillPlacement.PAD_BOTTOM_DP))
                addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            }
        }

        /** Over [parent] (pintiv's sheet on top, so the pill shows above it), else over [activity]'s window. */
        fun show(activity: Activity, theme: PintivTheme, pill: OfflineOutbox.Pill, parent: android.os.IBinder? = null, lift: Int = 0): PillWindow? = try {
            val wm = activity.windowManager
            val root = view(activity, theme, pill)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    (if (android.os.Build.VERSION.SDK_INT < 30) WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN else 0),
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM
                // Above the Sent toast, the Done bar and the dock while feedback mode is up.
                y = lift.coerceAtLeast(0)
                token = parent ?: activity.window?.decorView?.windowToken
                title = "pintiv pill"
                windowAnimations = android.R.style.Animation_Toast
            }
            if (lp.token == null) {
                null
            } else {
                // Android 11 and later keep the window above the navigation bar; before, it's laid out over the whole
                // screen (pintiv's sheets hide the bars), so the bar's height is added below the pill.
                if (android.os.Build.VERSION.SDK_INT < 30) {
                    root.setOnApplyWindowInsetsListener { v, insets ->
                        safelyOr("pill insets", insets) {
                            @Suppress("DEPRECATION")
                            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, v.context.dp(PillPlacement.PAD_BOTTOM_DP) + insets.systemWindowInsetBottom)
                            insets
                        }
                    }
                }
                wm.addView(root, lp)
                PillWindow(wm, root, pill, text(activity, pill), lp)
            }
        } catch (t: Throwable) {
            UiLog.d("pill: couldn't show (${t.javaClass.simpleName})")
            null
        }
    }
}
