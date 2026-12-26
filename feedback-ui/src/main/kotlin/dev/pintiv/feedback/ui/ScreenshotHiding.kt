@file:OptIn(PintivInternalApi::class, PintivCaptureInternalApi::class)

package dev.pintiv.feedback.ui

import dev.pintiv.feedback.core.CaptureOptions
import dev.pintiv.feedback.core.PintivCaptureInternalApi
import dev.pintiv.feedback.core.ScreenshotHiding
import dev.pintiv.feedback.net.PintivInternalApi
import dev.pintiv.feedback.net.PintivNetwork
import dev.pintiv.feedback.net.ScreenshotHidingValue

/**
 * Screenshot privacy (its Hide sensitive fields control, App settings › Privacy in pintiv's dashboard): the level
 * pintiv's own captures use, from the config the SDK already fetches (`screenshotHiding`). `standard` before the first
 * config, and for a missing or unknown value. Main thread; cheap (a read of the config in memory).
 */
internal object ScreenshotHidingEnvironment {
    /** Debug only: the fake network's level, when it sets one (the samples' device tests). */
    @Volatile
    var override: (() -> String?)? = null

    /**
     * The level now: `standard`, `secure_fields_only` or `none`; until this launch's config is in memory, the last
     * config's (kept on the device), else `standard`.
     */
    fun level(): String = try {
        ScreenshotHidingValue.parse(override?.invoke() ?: PintivNetwork.config?.screenshotHiding ?: LastSettings.kept?.hiding)
    } catch (t: Throwable) {
        UiLog.d("screenshot hiding level unreadable: ${t.javaClass.simpleName}")
        ScreenshotHidingValue.STANDARD
    }

    /** Capture's options at [level] (the API's value; anything else is `standard`). */
    fun options(level: String): CaptureOptions = CaptureOptions().withScreenshotHiding(ScreenshotHiding.fromWire(level))
}
