package dev.pintiv.feedback.ui

/**
 * What `Pintiv.configure` keeps between calls: the project key and API host, and the `haptics` and `usageAnalytics`
 * options. One lock for the whole read-compare-write, so two `configure` calls at once (from two threads) agree on
 * whether the project changed: only one of them sees the switch. An option a call leaves out (null) keeps what an
 * earlier call set, so a second `configure` without `usageAnalytics` or `haptics` never undoes an opt-out.
 * Cheap: no I/O, safe on any thread.
 */
internal class ConfigureSettings {
    /** One call's result: whether it switched from another key or host, and the options in use after it. */
    class Applied(val switching: Boolean, val haptics: Boolean, val usageAnalytics: Boolean)

    private val lock = Any()
    private var key: String? = null
    private var host: Any? = null
    private var haptics: Boolean = true
    private var usageAnalytics: Boolean = true

    /**
     * Records [projectKey] and [apiHost], and the options given (null: as before, on by default). [then] runs under the
     * same lock with the result (the network's own configure, so the order of the stored key and the network's key is
     * the same for every caller); it must do no I/O.
     */
    fun apply(projectKey: String, apiHost: Any, haptics: Boolean?, usageAnalytics: Boolean?, then: (Applied) -> Unit = {}): Applied =
        synchronized(lock) {
            val switching = key != null && (key != projectKey || host != apiHost)
            key = projectKey
            host = apiHost
            haptics?.let { this.haptics = it }
            usageAnalytics?.let { this.usageAnalytics = it }
            Applied(switching, this.haptics, this.usageAnalytics).also(then)
        }

    /** `configure`'s `usageAnalytics` as in use now (on until a call turns it off). */
    val usageAnalyticsOn: Boolean get() = synchronized(lock) { usageAnalytics }

    companion object {
        /**
         * Whether a `configure` that kept the key and host ([switching] false) stops App Review's recording: only when
         * the caller stopped or started being a tester ([wasTester], null at the first call, then [isTester]), as
         * `PintivBuild` may change it. Another `PintivBuild` that keeps the kind (a debuggable app, or the staging
         * host) leaves it running.
         */
        fun stopsAppReview(switching: Boolean, wasTester: Boolean?, isTester: Boolean): Boolean =
            !switching && wasTester != null && wasTester != isTester
    }
}
