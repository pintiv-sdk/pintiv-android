package dev.pintiv.feedback.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.view.WindowManager
import dev.pintiv.feedback.core.pintivExcludedFromCapture

/**
 * The overlay's window: a full-screen dialog over the activity, drawn under the system bars and cutouts. A dialog,
 * not an activity, so the host's activity is never paused or stopped. Its root is excluded from capture.
 */
internal class OverlayDialog(
    activity: Activity,
    val root: OverlayRootView,
    private val onBack: () -> Unit,
) : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {
    private val hostAppearance = HostBars.read(activity)

    /** The app hid its status bar itself: the overlay's window asks for it hidden too, before it first shows. */
    private val hostHidesBar = HostBars.statusBarHidden(activity)

    init {
        setCancelable(false) // back is handled in onBackPressed: it cancels the flow, with its event
        setCanceledOnTouchOutside(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        safely("overlay dialog setup") {
            super.onCreate(savedInstanceState)
            setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            configureWindow()
        }
    }

    private fun configureWindow() {
        val w = window ?: return
        OverlayWindow.configure(w, hostAppearance, hostHidesBar)
    }

    @Deprecated("Dialog back handling")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        safely("back") { onBack() }
    }
}

/** The host's status and navigation bar icon colors, copied to the overlay so the icons don't change. */
internal object HostBars {
    /**
     * Whether the app hid its status bar itself (a full-screen player, a game): on API 30+ as its window's insets say,
     * below that by its full-screen flags. False when it can't be read.
     */
    @Suppress("DEPRECATION")
    fun statusBarHidden(activity: Activity): Boolean = try {
        val w = activity.window
        if (Build.VERSION.SDK_INT >= 30) {
            w?.peekDecorView()?.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.statusBars()) == false
        } else {
            w != null && hiddenByFlags(w.attributes?.flags ?: 0, w.peekDecorView()?.systemUiVisibility ?: 0)
        }
    } catch (_: Throwable) {
        false
    }

    /** Below API 30: the window's FLAG_FULLSCREEN or the decor's SYSTEM_UI_FLAG_FULLSCREEN hides the status bar. */
    @Suppress("DEPRECATION")
    fun hiddenByFlags(windowFlags: Int, systemUiVisibility: Int): Boolean =
        (windowFlags and WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0 || (systemUiVisibility and View.SYSTEM_UI_FLAG_FULLSCREEN) != 0

    @Suppress("DEPRECATION")
    fun read(activity: Activity): Int = try {
        val w = activity.window
        if (Build.VERSION.SDK_INT >= 30) {
            w?.insetsController?.systemBarsAppearance ?: 0
        } else {
            (w?.decorView?.systemUiVisibility ?: 0) and
                (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or (if (Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0))
        }
    } catch (_: Throwable) {
        0
    }

    @Suppress("DEPRECATION")
    fun apply(w: android.view.Window, appearance: Int) {
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            w.insetsController?.setSystemBarsAppearance(appearance and mask, mask)
        } else {
            val decor = w.decorView
            decor.systemUiVisibility = decor.systemUiVisibility or appearance
        }
    }
}

/** The overlay windows' setup (feedback mode's and the chooser's): full screen, under the bars, excluded from capture. */
internal object OverlayWindow {
    @Suppress("DEPRECATION")
    fun configure(w: android.view.Window, hostAppearance: Int, hostHidesStatusBar: Boolean = false) {
        try {
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            w.setWindowAnimations(0) // the frozen screen appears in place, with no window animation
            // The keyboard resizes the window's insets: the sheet rises above it and the comment stays in view.
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
            w.statusBarColor = Color.TRANSPARENT
            w.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= 29) {
                w.isStatusBarContrastEnforced = false
                w.isNavigationBarContrastEnforced = false
            }
            if (Build.VERSION.SDK_INT >= 28) {
                w.attributes = w.attributes.apply {
                    layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
            }
            val decor = w.decorView
            decor.pintivExcludedFromCapture = true
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false)
            } else {
                decor.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
            HostBars.apply(w, hostAppearance)
            // The app's own hidden status bar stays hidden from the first frame (never shown, then hidden again).
            if (hostHidesStatusBar) {
                if (Build.VERSION.SDK_INT >= 30) {
                    w.insetsController?.let { c ->
                        c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        c.hide(android.view.WindowInsets.Type.statusBars())
                    }
                } else {
                    w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                    decor.systemUiVisibility = decor.systemUiVisibility or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                }
            }
        } catch (t: Throwable) {
            UiLog.w("overlay window setup failed: ${t.javaClass.simpleName}")
        }
    }
}
