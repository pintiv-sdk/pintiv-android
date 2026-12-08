package dev.pintiv.feedback.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowInsets

/** Debug-only logging: reasons and counts, never content. Silent in a release (non-debuggable) host app. */
internal object UiLog {
    @Volatile
    private var debuggable: Boolean? = null

    /** Whether the app is a debuggable build (false before `configure`). */
    val isDebuggable: Boolean get() = debuggable == true

    fun init(context: Context?) {
        if (debuggable != null || context == null) return
        debuggable = try {
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        } catch (_: Throwable) {
            false
        }
    }

    fun d(message: String) {
        if (debuggable == true) {
            try {
                Log.d("pintiv", message)
            } catch (_: Throwable) {
            }
        }
    }

    fun w(message: String) {
        if (debuggable == true) {
            try {
                Log.w("pintiv", message)
            } catch (_: Throwable) {
            }
        }
    }
}

internal fun Context.dpF(v: Float): Float = v * resources.displayMetrics.density
internal fun Context.dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)
internal fun View.dpF(v: Float): Float = context.dpF(v)
internal fun View.dp(v: Int): Int = context.dp(v)

/** Whether animations run: false when the system's animator duration scale is 0 (animations off). */
internal fun animationsEnabled(context: Context): Boolean = try {
    if (Build.VERSION.SDK_INT >= 26) {
        ValueAnimator.areAnimatorsEnabled()
    } else {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    }
} catch (_: Throwable) {
    true
}

/**
 * Safe-area insets (system bars and display cutout), in pixels, and the keyboard's height ([ime]; before API 30 the
 * keyboard is part of [bottom] instead, as the window resizes for it).
 */
internal data class SafeInsets(val left: Int, val top: Int, val right: Int, val bottom: Int, val ime: Int = 0) {
    /** What the bottom sheet keeps clear of: the navigation bar, or the keyboard when it's up. */
    val sheetBottom: Int get() = maxOf(bottom, ime)

    companion object {
        val ZERO: SafeInsets = SafeInsets(0, 0, 0, 0)

        @Suppress("DEPRECATION")
        fun of(insets: WindowInsets?): SafeInsets {
            if (insets == null) return ZERO
            return try {
                if (Build.VERSION.SDK_INT >= 30) {
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    SafeInsets(i.left, i.top, i.right, i.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom)
                } else {
                    var l = insets.systemWindowInsetLeft
                    var t = insets.systemWindowInsetTop
                    var r = insets.systemWindowInsetRight
                    var b = insets.systemWindowInsetBottom
                    if (Build.VERSION.SDK_INT >= 28) {
                        insets.displayCutout?.let { c ->
                            l = maxOf(l, c.safeInsetLeft); t = maxOf(t, c.safeInsetTop)
                            r = maxOf(r, c.safeInsetRight); b = maxOf(b, c.safeInsetBottom)
                        }
                    }
                    SafeInsets(l, t, r, b)
                }
            } catch (_: Throwable) {
                ZERO
            }
        }
    }
}

/** Runs [block], dropping anything it throws (logged in debug builds): the SDK never throws into the host app. */
internal inline fun safely(what: String, block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        UiLog.w("$what failed: ${t.javaClass.simpleName}")
    }
}
