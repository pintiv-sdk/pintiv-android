@file:OptIn(PintivInternalApi::class)

package dev.pintiv.feedback

import dev.pintiv.feedback.net.NetHost
import dev.pintiv.feedback.net.PintivInternalApi

/**
 * The pintiv server an app sends feedback to, given to [Pintiv.configure]. [PRODUCTION] by default.
 *
 * Pick it per build: [STAGING] for internal builds (testers, internal tracks) and [PRODUCTION] for the builds people
 * install from the store, for example from the build type or flavor (see the README). It's an enum, so no other server
 * can be set, in any build. Each host keeps its own sign-in session and installation ID, so switching never mixes them.
 */
public enum class PintivApiHost {
    /** `https://api.pintiv.com`: the default. */
    PRODUCTION,

    /** `https://staging.api.pintiv.com`: for internal builds. */
    STAGING,
    ;

    /**
     * The host's base URL, for reference (logs, a debug screen). A debug build's own server, set with pintiv's
     * debug-only setting, takes its place while set.
     */
    public val baseUrl: String get() = netHost.baseUrl

    /** The networking module's own value for this host. */
    internal val netHost: NetHost
        get() = when (this) {
            PRODUCTION -> NetHost.PRODUCTION
            STAGING -> NetHost.STAGING
        }
}
