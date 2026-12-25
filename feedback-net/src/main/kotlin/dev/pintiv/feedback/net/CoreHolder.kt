package dev.pintiv.feedback.net

/**
 * Holds the network core for the project key and API host given to `configure`, free of Android classes so the JVM
 * tests switch hosts with it. Another key or host retires the old core first (its session in memory, pending sign-in,
 * draft and config go with it) and builds a new one on that host's own storage slot, so nothing of one host reaches
 * another.
 */
internal class CoreHolder {
    @Volatile
    var core: NetCore? = null
        private set

    /** The core, when [scope] is null or is its scope (`key|baseUrl`); null after a switch to another key or server. */
    fun coreFor(scope: String?): NetCore? = core?.takeIf { scope == null || it.scope == scope }

    /**
     * Keeps or replaces the core. [build] makes a core for a key, a base URL (or [BaseUrls.OFF]) and a storage slot;
     * it must do no I/O (configure stores settings only). Never throws.
     */
    @Synchronized
    fun configure(
        projectKey: String,
        host: NetHost,
        override: String?,
        debuggable: Boolean,
        build: (key: String, base: String, slot: StoreSlot) -> NetCore,
        /** Runs before the core in use goes (another key or server, or none): what waits for it is dropped first. */
        beforeSwitch: () -> Unit = {},
        /**
         * `configure`'s `PintivBuild.TESTING`: the app says this is a testing build, on any server ([SdkBuild.of]).
         * Another value with the same key and server keeps the core and changes its build from then on.
         */
        testing: Boolean = false,
    ): NetCore? {
        try {
            if (!NetCore.isHeaderToken(projectKey)) {
                if (core != null) beforeSwitch()
                core?.retire()
                core = null
                NetLog.d("network off: the project key isn't a valid header value")
                return null
            }
            val base = BaseUrls.resolve(override, debuggable, host)
            if (base == null) NetLog.d("network off: a debug base URL was set in a release build, or isn't allowed")
            val baseKey = base ?: BaseUrls.OFF
            val kind = SdkBuild.of(debuggable, baseKey, testing)
            val existing = core
            if (existing != null && existing.matches(projectKey, baseKey)) return existing.also { it.build = kind }
            // Another project or server: nothing of the old one (session, sign-in, draft, config, the usage events
            // waiting) carries over.
            if (existing != null) beforeSwitch()
            existing?.retire()
            core = null
            return build(projectKey, baseKey, BaseUrls.slot(baseKey)).also {
                // Before any request: building a core does no I/O.
                it.build = kind
                core = it
            }
        } catch (t: Throwable) {
            NetLog.d("network configure failed: ${t.javaClass.simpleName}")
            return core
        }
    }
}
