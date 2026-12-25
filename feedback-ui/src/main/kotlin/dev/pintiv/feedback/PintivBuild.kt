package dev.pintiv.feedback

/**
 * What kind of build of your app this is, given to [Pintiv.configure]. [AUTOMATIC] by default.
 *
 * pintiv tells a tester's build from one people installed from Google Play by itself only when the app is debuggable
 * (a debug build) or sends to [PintivApiHost.STAGING]: Google Play doesn't tell an app which track it was installed
 * from. Set [TESTING] in the builds you hand to testers (a Play internal or closed testing track, for example a `beta`
 * flavor or build type) to send them to [PintivApiHost.PRODUCTION] and still have their feedback show as "Play
 * testing" in the Inbox, counted under tester builds.
 *
 * Never set [TESTING] in the build you publish to everyone: everyone using it would be treated as a tester and get the
 * tester-only features (App Review's screen capture, features set to testers in pintiv's web app). See "Testing builds
 * on production" in the README.
 */
public enum class PintivBuild {
    /**
     * The default: a debuggable app is a debug build, an app on [PintivApiHost.STAGING] a testing build, and any other
     * a Google Play build.
     */
    AUTOMATIC,

    /** A testing build on either host (a debuggable app is still a debug build). */
    TESTING,
    ;

    /** Whether the network module marks the build as a testing one. */
    internal val testing: Boolean get() = this == TESTING
}
