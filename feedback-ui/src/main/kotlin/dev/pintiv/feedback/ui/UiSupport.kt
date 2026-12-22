package dev.pintiv.feedback.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowInsets
import dev.pintiv.feedback.core.PintivDebugApi
import dev.pintiv.feedback.core.PintivFailSafe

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

/**
 * Runs [block], keeping anything it throws inside pintiv: the SDK never throws into the host app. An error there is
 * pintiv's own: it is reported (unless the app passed `diagnostics = false`) and feedback turns off until the app
 * restarts (see [dev.pintiv.feedback.core.PintivFailSafe]). The host app's own throwable (from a call into its code,
 * inside `PintivFailSafe.host`) passes through. [what] names the place, in pintiv's words (never content).
 */
@OptIn(PintivDebugApi::class)
internal inline fun safely(what: String, block: () -> Unit) {
    try {
        PintivFailSafe.checkFault(what)
        block()
    } catch (t: Throwable) {
        failed(what, t)
    }
}

/** [safely] for a call with a result: [fallback] when it fails. */
@OptIn(PintivDebugApi::class)
internal inline fun <T> safelyOr(what: String, fallback: T, block: () -> T): T {
    return try {
        PintivFailSafe.checkFault(what)
        block()
    } catch (t: Throwable) {
        failed(what, t)
        fallback
    }
}

/** A guarded call failed: the host app's own throwable is rethrown; pintiv's own is handed to the fail-safe. */
@OptIn(PintivDebugApi::class)
internal fun failed(what: String, t: Throwable) {
    if (PintivFailSafe.isHost(t)) throw t
    UiLog.w("$what failed: ${t.javaClass.simpleName}")
    PintivFailSafe.caught(FailSafeParts.of(what), t, what)
}

/** A runnable for pintiv to post (a handler, a view's post, an executor), run inside [safely]. */
internal fun safeRunnable(what: String, block: () -> Unit): Runnable = Runnable { safely(what) { block() } }

/** A click listener for pintiv's own views, run inside [safely]. */
internal fun safeClick(what: String, block: (View) -> Unit): View.OnClickListener = View.OnClickListener { v -> safely(what) { block(v) } }
