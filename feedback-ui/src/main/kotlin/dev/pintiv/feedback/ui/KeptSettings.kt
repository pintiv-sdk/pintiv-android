package dev.pintiv.feedback.ui

import android.content.Context
import java.security.MessageDigest

/**
 * The project's settings from its last config, as this install last saw them: its remote off switch ([enabled]), the
 * screens excluded in the dashboard ([excluded]), the screenshot privacy level ([hiding]) and whether shake to report
 * and the screenshot prompt are on. Used from launch until this launch's config is in memory, so a project turned off,
 * a screen excluded or a stricter privacy level holds from the first moment, and the accelerometer and Android's
 * screenshot detection stay off unless the last config said on. Project settings only, never personal data. Pure.
 */
internal data class KeptSettings(
    val enabled: Boolean,
    val excluded: Set<String>,
    /** False when the excluded screens didn't all fit in what's kept: then every screen counts as excluded. */
    val excludedComplete: Boolean,
    val hiding: String,
    val shake: Boolean,
    val screenshotPrompt: Boolean,
) {
    /** One line for the settings file: `v1`, the switches, the level, then the excluded screens (at most [MAX_CHARS]). */
    fun encode(): String {
        val head = listOf(
            VERSION,
            flag(enabled),
            flag(excludedComplete),
            flag(shake),
            flag(screenshotPrompt),
            hiding.filter { it != SEP },
        ).joinToString(SEP.toString())
        return head + SEP + excluded.sorted().joinToString(SEP.toString())
    }

    companion object {
        private const val VERSION = "v1"
        private const val SEP = '\u001F'

        /** The most characters kept (the settings file's limit for one value). */
        const val MAX_CHARS: Int = 4096

        private fun flag(b: Boolean) = if (b) "1" else "0"

        /**
         * The settings to keep; the excluded screens that fit in [MAX_CHARS] (sorted, so the same set gives the same
         * line). When they don't all fit, none are kept and [excludedComplete] is false: every screen is excluded until
         * the next config, never a sensitive one left out.
         */
        fun of(enabled: Boolean, excluded: Set<String>, hiding: String, shake: Boolean, screenshotPrompt: Boolean): KeptSettings {
            val clean = excluded.filter { it.isNotEmpty() && SEP !in it }.toSet()
            val full = KeptSettings(enabled, clean, clean.size == excluded.size, hiding, shake, screenshotPrompt)
            return if (full.excludedComplete && full.encode().length <= MAX_CHARS) full else full.copy(excluded = emptySet(), excludedComplete = false)
        }

        /** What [encode] wrote, or null (nothing, another version, or unreadable). */
        fun decode(line: String?): KeptSettings? = try {
            val parts = line?.split(SEP)
            if (parts == null || parts.size < 7 || parts[0] != VERSION) {
                null
            } else {
                KeptSettings(
                    enabled = parts[1] == "1",
                    excludedComplete = parts[2] == "1",
                    shake = parts[3] == "1",
                    screenshotPrompt = parts[4] == "1",
                    hiding = parts[5],
                    excluded = parts.drop(6).filter { it.isNotEmpty() }.toSet(),
                )
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * The [KeptSettings] of the project and server in use: read once per scope off the main thread (the settings thread,
 * at configure: no other work at launch), written off it when a config changes them. Main thread for the rest.
 */
internal object LastSettings {
    /** The kept settings of [scope]; null before they're read, or when none were ever kept. */
    @Volatile
    var kept: KeptSettings? = null

    /**
     * The kept settings of the scope in use are being read (a few milliseconds at configure): until they're in, a screen
     * counts as excluded when no config is in memory either, so nothing is captured on a guess.
     */
    @Volatile
    var isReading: Boolean = false

    /** The scope whose settings are (being) read. */
    @Volatile
    private var scope: String? = null

    /** The line last read or written for [scope]: an unchanged config writes nothing. */
    @Volatile
    private var lastLine: String? = null

    /** Told on the main thread when kept settings arrive from the device (pintiv's triggers and button look again). */
    @Volatile
    var onLoaded: (() -> Unit)? = null

    /** The settings file's key for [scope] (a hash, never the key itself). */
    fun keyOf(scope: String?): String {
        val d = MessageDigest.getInstance("SHA-256").digest((scope ?: "").toByteArray(Charsets.UTF_8))
        return "last_settings_" + d.take(8).joinToString("") { "%02x".format(it) }
    }

    /** `configure` with [newScope]: its kept settings are read (once per scope), off the main thread. */
    fun load(context: Context, newScope: String?) {
        if (newScope == scope) return
        scope = newScope
        kept = null
        lastLine = null
        val ctx = context.applicationContext ?: context
        val key = keyOf(newScope)
        isReading = true
        val read = Runnable {
            @OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
            val line = dev.pintiv.feedback.net.PintivUiSettings.read(ctx, key)
            val settings = KeptSettings.decode(line)
            FeedbackFlow.onMain(Runnable {
                // Another scope since (its own read follows): nothing to take.
                if (scope != newScope) return@Runnable
                isReading = false
                // A config already kept newer settings: those stay.
                if (lastLine == null) {
                    kept = settings
                    lastLine = line
                }
                onLoaded?.invoke()
            })
        }
        // The settings thread's queue full: a short thread of its own, never the main one.
        if (!SettingsThread.execute("last settings read") { read.run() }) {
            try {
                Thread({ safely("last settings read") { read.run() } }, "pintiv-settings").apply { isDaemon = true }.start()
            } catch (_: Throwable) {
                isReading = false
            }
        }
    }

    /** A config arrived for [forScope]: its settings are kept (in memory now, on the device when they changed). */
    fun remember(context: Context, forScope: String?, settings: KeptSettings) {
        if (forScope != scope) return
        kept = settings
        val line = settings.encode()
        if (line == lastLine) return
        lastLine = line
        val ctx = context.applicationContext ?: context
        val key = keyOf(forScope)
        SettingsThread.execute("last settings write") {
            @OptIn(dev.pintiv.feedback.net.PintivInternalApi::class)
            dev.pintiv.feedback.net.PintivUiSettings.write(ctx, key, line, KeptSettings.MAX_CHARS)
        }
    }

    /** Until this launch's config: whether the last one said the project is off. */
    fun remoteOff(): Boolean = kept?.enabled == false

    /**
     * Whether the project excludes [screen]: [configExcluded] is the config in memory's list (null without a config);
     * until this launch's config, the last one's kept list, and every screen while it's still being read. For every
     * place that reads the dashboard's list (capture, the last check before a send, Where users may get stuck).
     */
    fun projectExcludes(screen: String, configExcluded: Set<String>?): Boolean =
        if (configExcluded != null) screen in configExcluded else excludes(screen) || isReading

    /** Until this launch's config: whether the last one excluded [screen] (or didn't fit, which excludes all). */
    fun excludes(screen: String): Boolean {
        val k = kept ?: return false
        return !k.excludedComplete || screen in k.excluded
    }
}
