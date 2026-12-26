package dev.pintiv.feedback.core

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.annotation.TargetApi

/** One visible window to capture. */
internal class CapturedWindow(
    val root: View,
    val params: WindowManager.LayoutParams,
    /** The window's own frame on screen: where its surface is, whatever its pan. */
    val screenX: Int,
    val screenY: Int,
    val width: Int,
    val height: Int,
    val isActivityWindow: Boolean,
    /**
     * How far Android moved this window's drawn content up inside its surface ([WindowPan]: the keyboard's pan), in
     * pixels; 0 when it isn't panned, null when it can't be known for certain (no screenshot then).
     */
    val pan: WindowPan.Pan? = WindowPan.NONE,
) {
    /** Read from the root's current layout params, so a FLAG_SECURE set after the window was found still counts. */
    val isSecure: Boolean
        get() {
            val current = root.layoutParams as? WindowManager.LayoutParams ?: params
            return ((current.flags or params.flags) and WindowManager.LayoutParams.FLAG_SECURE) != 0
        }

    /** The dim the window manager paints behind this window (FLAG_DIM_BEHIND), 0 when none. */
    val dimBehind: Float
        get() = if ((params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) {
            params.dimAmount.coerceIn(0f, 1f)
        } else {
            0f
        }
}

/**
 * Finds the app's visible windows on the activity's display, back to front.
 *
 * - API 29+: `WindowInspector.getGlobalWindowViews()`, the public API for an app's own windows.
 * - API 24–28: reflection on the hidden `WindowManagerGlobal.mViews` list (see the spike report for its risk).
 *   If that fails, only the activity's own window is captured, and dialogs and pop-ups are missed.
 */
internal object WindowFinder {
    class Found(val windows: List<CapturedWindow>, val viaReflection: Boolean, val reflectionFailed: Boolean)

    fun find(activity: Activity): Found {
        val decor = activity.window?.peekDecorView()
        var reflectionFailed = false
        val roots: List<View> = if (Build.VERSION.SDK_INT >= 29) {
            Api29.globalWindowViews()
        } else {
            legacyGlobalViews() ?: run {
                reflectionFailed = true
                listOfNotNull(decor)
            }
        }
        val displayId = decor?.display?.displayId
        val candidates = ArrayList<CapturedWindow>()
        val loc = IntArray(2)
        for (root in roots) {
            val lp = root.layoutParams as? WindowManager.LayoutParams ?: continue
            if (!root.isAttachedToWindow || root.windowVisibility != View.VISIBLE) continue
            if (root.visibility != View.VISIBLE || root.width <= 0 || root.height <= 0) continue
            if (root.pintivExcludedFromCapture) continue
            if (displayId != null && root.display?.displayId != displayId) continue
            root.getLocationOnScreen(loc)
            // getLocationOnScreen takes the pan away from the root too; the window's frame doesn't move.
            val pan = WindowPan.of(root)
            candidates.add(CapturedWindow(root, lp, loc[0], loc[1] + (pan?.low ?: 0), root.width, root.height, root === decor, pan))
        }
        val entries = candidates.mapIndexed { i, w ->
            WindowOrder.Entry(key = i, type = w.params.type, parentToken = w.params.token, ownToken = w.root.windowToken)
        }
        val ordered = WindowOrder.backToFront(entries).map { candidates[it.key] }
        return Found(ordered, viaReflection = Build.VERSION.SDK_INT < 29, reflectionFailed = reflectionFailed)
    }

    @TargetApi(29)
    private object Api29 {
        fun globalWindowViews(): List<View> = WindowInspector.getGlobalWindowViews()
    }

    /** API 24–28 only. Null when the hidden field can't be read. */
    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun legacyGlobalViews(): List<View>? = try {
        val cls = Class.forName("android.view.WindowManagerGlobal")
        val instance = cls.getMethod("getInstance").invoke(null)
        val field = cls.getDeclaredField("mViews").apply { isAccessible = true }
        (field.get(instance) as? List<*>)?.let { list -> ArrayList(list).filterIsInstance<View>() }
    } catch (_: Throwable) {
        null
    }
}
