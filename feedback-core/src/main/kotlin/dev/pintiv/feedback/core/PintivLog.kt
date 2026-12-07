package dev.pintiv.feedback.core

import android.content.pm.ApplicationInfo
import android.util.Log

/** Debug-only logging: reasons and counts, never content. Silent in a release (non-debuggable) host app. */
internal object PintivLog {
    @Volatile
    private var debuggable: Boolean? = null

    fun init(appInfo: ApplicationInfo?) {
        if (debuggable == null && appInfo != null) {
            debuggable = (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        }
    }

    fun d(message: String) {
        if (debuggable == true) {
            try {
                Log.d("pintiv", message)
            } catch (_: Throwable) {
                // Logging must never fail a capture.
            }
        }
    }
}
