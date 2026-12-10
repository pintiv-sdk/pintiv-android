package dev.pintiv.feedback.ui

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/**
 * A text field's hint for screen readers, on every Android version the SDK supports (API 24 and later).
 *
 * `AccessibilityNodeInfo.setHintText` exists from API 26 only: on Android 7.0 and 7.1 the call throws
 * `NoSuchMethodError` in the host app's main thread as soon as a screen reader (or anything else querying
 * accessibility) reads the field. From API 26 the hint goes there. Below it, screen readers read the node's text,
 * which the platform fills with the field's own hint while the field is empty: the hint replaces that text then, so
 * the field means the same thing. Once the field holds text, that text stays what is read (a content description
 * there would hide what the person typed).
 */
internal object AccessibilityHint {
    /** The first API level with `AccessibilityNodeInfo.setHintText`. */
    const val HINT_TEXT_API: Int = 26

    /** Sets [hint] on [info], the node of a field whose current text is [fieldText]. Never throws. */
    fun apply(info: AccessibilityNodeInfo, fieldText: CharSequence?, hint: CharSequence?) {
        // On a failure the platform's own node stays as it was: a screen reader still reads the field.
        safely("accessibility hint") {
            if (Build.VERSION.SDK_INT >= HINT_TEXT_API) {
                info.hintText = hint
            } else {
                fallbackText(fieldText, hint)?.let { info.text = it }
            }
        }
    }

    /**
     * Below API 26: the node text that carries [hint], or null to keep the platform's (the field holds text, or there
     * is no hint).
     */
    fun fallbackText(fieldText: CharSequence?, hint: CharSequence?): CharSequence? =
        if (fieldText.isNullOrEmpty() && !hint.isNullOrEmpty()) hint else null
}
