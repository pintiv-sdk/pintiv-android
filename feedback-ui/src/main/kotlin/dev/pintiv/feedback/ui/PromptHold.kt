package dev.pintiv.feedback.ui

import android.app.Activity
import android.graphics.Rect
import android.os.Build

/**
 * When pintiv keeps what it shows on its own ("Is this fixed for you?", the button's where-to-find tip, the screenshot
 * feedback prompt, the "saved feedback sent" pill) off the screen: while the app holds them (`Pintiv.holdsPrompts`), and,
 * for the ask and the tip, while the app shows something over its screen or the person is typing. Main thread for the
 * screen checks; every check is light (no reflection, a Rect at most; before API 30 the keyboard check asks the window
 * manager for the visible frame) and never throws.
 */
internal object PromptHold {
    /** `Pintiv.holdsPrompts`: memory only, false at each launch. */
    @Volatile
    var held: Boolean = false

    /**
     * `Pintiv.holdsPrompts = value`, from any thread: written at once, and [onMain] always gets a look at the newest value
     * (never skipped as "unchanged": two threads setting it at once can't lose the release). Repeated looks are harmless.
     */
    fun set(value: Boolean, onMain: (Runnable) -> Unit, changed: (Boolean) -> Unit) {
        held = value
        onMain(Runnable { changed(held) })
    }

    /**
     * Whether the app shows something over [activity]'s screen, or the person is typing in it: a window of the app's
     * own on top with the focus (a dialog or a bottom sheet, from Views, Compose or React Native: each is a window of
     * its own), or the keyboard up. pintiv's own ambient windows (the floating button, the tip, the pills, the
     * screenshot prompt) never take the focus, so they don't count. False when it can't tell.
     */
    fun appCovers(activity: Activity): Boolean = try {
        !activity.hasWindowFocus() || keyboardShowing(activity)
    } catch (_: Throwable) {
        false
    }

    /** Whether the keyboard shows over [activity] (false when it can't tell). */
    fun keyboardShowing(activity: Activity?): Boolean = try {
        val decor = activity?.window?.peekDecorView()
        if (decor == null) {
            false
        } else if (Build.VERSION.SDK_INT >= 30) {
            decor.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
        } else {
            // Before API 30: the window's visible part is a good deal shorter than the window.
            val visible = Rect()
            decor.getWindowVisibleDisplayFrame(visible)
            val height = decor.rootView.height
            KeyboardRules.coveredBelow(height, visible.bottom)
        }
    } catch (_: Throwable) {
        false
    }

    /**
     * Whether [activity], though it runs in the app's process, belongs to Google Play's billing (the purchase flow's
     * own activity): then the ask waits until one of the app's own activities is back. Any other activity of the app
     * counts as an ordinary screen.
     */
    fun isForeign(activity: Activity): Boolean = isForeignClass(activity.javaClass.name)

    /** [isForeign] by class name (unit-tested). */
    fun isForeignClass(name: String): Boolean = FOREIGN_PREFIXES.any { name.startsWith(it) }

    /** Google Play Billing Library's activities (its `ProxyBillingActivity` and the like). */
    private val FOREIGN_PREFIXES = arrayOf("com.android.billingclient.")
}

/** The keyboard check before API 30, pure for the JVM tests. */
internal object KeyboardRules {
    /** The share of the window the keyboard must cover to count as up (a bar at the bottom never does). */
    const val SHARE: Float = 0.15f

    /** Whether more than [SHARE] of a window [height] px tall is hidden below its visible part's [visibleBottom]. */
    fun coveredBelow(height: Int, visibleBottom: Int): Boolean = height > 0 && height - visibleBottom > height * SHARE
}
