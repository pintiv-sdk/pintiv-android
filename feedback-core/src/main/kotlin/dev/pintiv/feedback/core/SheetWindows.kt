@file:OptIn(PintivCaptureInternalApi::class, PintivWrapperApi::class)

package dev.pintiv.feedback.core

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager

/**
 * The app's dialog or bottom sheet on top of the activity's own window (a `Dialog`, a `BottomSheetDialog`, a Compose
 * `Dialog` or `ModalBottomSheet`, a React Native `Modal`): each such window is a screen of its own for pins, so pin
 * mode over it shows only the pins left on it. pintiv's own windows, pop-up menus and drop-downs aren't sheets.
 * Main thread; bounded; never throws. pintiv's own, not for apps.
 */
@PintivDebugApi
public object SheetWindows {
    /** The most views looked at for a sheet's content key. */
    public const val MAX_KEY_VIEWS: Int = 256

    /** The most characters of a sheet's content key. */
    public const val MAX_KEY_LENGTH: Int = 64

    private const val TYPE_APPLICATION = WindowManager.LayoutParams.TYPE_APPLICATION
    private const val TYPE_APPLICATION_PANEL = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
    private const val TYPE_APPLICATION_ATTACHED_DIALOG = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG

    /**
     * Resource IDs that the dialog and bottom sheet libraries put around an app's content (Material's bottom sheet,
     * AppCompat's and Material's alert dialogs): the same in every such sheet, so never a sheet's content key.
     */
    internal val libraryIds: Set<String> = setOf(
        "container", "coordinator", "touch_outside", "design_bottom_sheet",
        "parentPanel", "topPanel", "title_template", "icon", "alertTitle", "titleDividerNoCustom", "titleDivider",
        "contentPanel", "scrollIndicatorUp", "scrollIndicatorDown", "scrollView", "textSpacerNoTitle", "message",
        "textSpacerNoButtons", "customPanel", "custom", "buttonPanel", "button1", "button2", "button3", "spacer",
        "action_bar_root", "action_mode_bar_stub", "select_dialog_listview", "content",
    )

    /**
     * Whether a window of [type] (WindowManager.LayoutParams.type) whose root view's class is [rootClass] is a sheet:
     * a dialog window, or a pop-up panel that is a bottom sheet (older Compose Material 3 shows its modal bottom sheet
     * in one, as big as the activity's window: [coversWindow]; its class name too, where a minified app kept it).
     * Other pop-up panels (menus, drop-downs, a spinner's list: smaller) aren't. Pure, for the tests.
     */
    public fun isSheetWindow(type: Int, rootClass: String, coversWindow: Boolean = false): Boolean = when (type) {
        TYPE_APPLICATION, TYPE_APPLICATION_ATTACHED_DIALOG -> true
        TYPE_APPLICATION_PANEL -> coversWindow || rootClass.contains("ModalBottomSheet")
        else -> false
    }

    /** Whether a window of [w] by [h] pixels is (nearly) as big as the activity's, [baseW] by [baseH]. */
    internal fun covers(w: Int, h: Int, baseW: Int, baseH: Int): Boolean =
        baseW > 0 && baseH > 0 && w * 10 >= baseW * 9 && h * 10 >= baseH * 9

    /**
     * The root view of the sheet on top of [activity]'s own window, or null when none is up: the topmost of the
     * activity's visible windows above its own that [isSheetWindow] says is one (a pop-up menu over it is left out).
     */
    public fun top(activity: Activity): View? = try {
        val decor = activity.window?.peekDecorView()
        if (decor == null) {
            null
        } else {
            val appToken = (decor.layoutParams as? WindowManager.LayoutParams)?.token
            val ownToken = decor.windowToken
            val windows = WindowFinder.find(activity).windows
            val base = windows.indexOfFirst { it.isActivityWindow }
            var found: View? = null
            if (base >= 0) {
                for (i in windows.size - 1 downTo base + 1) {
                    val w = windows[i]
                    val token = w.params.token
                    // The activity's own dialogs carry its token; its pop-up panels, its window's.
                    val ours = token == null || appToken == null || token === appToken || token === ownToken
                    val big = covers(w.width, w.height, windows[base].width, windows[base].height)
                    if (ours && isSheetWindow(w.params.type, w.root.javaClass.name, big)) {
                        found = w.root
                        break
                    }
                }
            }
            found
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * A key for the sheet whose window root is [sheet], from its content: the first identifier in it, breadth first
     * (its outermost resource entry name that isn't a library's, Compose test tag, or wrapper's identifier such as React
     * Native's `testID`; hidden views count too, so a part shown or hidden while it loads never changes the key), at
     * most [MAX_KEY_LENGTH] characters. The same on every launch and build of the same code
     * (identifiers, never class names, addresses or text). Null: nothing to tell it by within [MAX_KEY_VIEWS] views.
     */
    public fun contentKey(sheet: View): String? = try {
        val start = sheet.findViewById<View>(android.R.id.content) ?: sheet
        val cache = HashMap<Int, String?>()
        val ids = WrapperAnchors.identifier
        val queue = ArrayDeque<View>()
        queue.addLast(start)
        var seen = 0
        var key: String? = null
        while (queue.isNotEmpty() && seen < MAX_KEY_VIEWS && key == null) {
            val v = queue.removeFirst()
            seen++
            val name = AnchorCapture.entryName(v, cache)?.takeIf { it !in libraryIds }
                ?: ids?.let { AnchorCapture.wrapperName(v, it) }
            if (name != null && v !== start) {
                key = name
                break
            }
            val source = if (v.visibility == View.VISIBLE) AnchorSources.forView(v) else null
            if (source != null) {
                val tagged = try {
                    source.tagged(v, MAX_KEY_VIEWS)
                } catch (_: Throwable) {
                    emptyList()
                }
                // The outermost tag (the least deep; the first of those).
                val outer = tagged.filter { AnchorPaths.segment(it.tag) != null }.minByOrNull { it.depth }
                if (outer != null) {
                    key = outer.tag
                    break
                }
                continue
            }
            val g = v as? ViewGroup ?: continue
            for (i in 0 until g.childCount) {
                if (queue.size + seen >= MAX_KEY_VIEWS) break
                g.getChildAt(i)?.let { queue.addLast(it) }
            }
        }
        key?.let { AnchorPaths.segment(it) }?.take(MAX_KEY_LENGTH)
    } catch (_: Throwable) {
        null
    }
}
