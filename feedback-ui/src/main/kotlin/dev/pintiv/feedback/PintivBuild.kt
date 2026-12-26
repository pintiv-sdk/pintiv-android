package dev.pintiv.feedback

/**
 * What kind of build of your app this is, given to [Pintiv.configure]. [AUTOMATIC] by default.
 *
 * pintiv tells a tester's build from one people installed from Google Play by itself only when the app is debuggable
 * (a debug build): Google Play doesn't tell an app which track it was installed from, and the API host doesn't count,
 * so a release left on [PintivApiHost.STAGING] by mistake is still treated as a Google Play build. Set [TESTING] in
 * the release builds you hand to testers (a Play internal or closed testing track, for example a `beta` flavor or build
 * type), on either host, to have their feedback show as "Play testing" in the Inbox, counted under tester builds.
 *
 * Never set [TESTING] in the build you publish to everyone: everyone using it would be treated as a tester and get the
 * tester-only features (App Review's screen capture, features set to testers in pintiv's web app). See "Testing builds
 * on production" in the README.
 */
public enum class PintivBuild {
    /**
     * The default: a debuggable app is a debug build, and any other a Google Play build, on either host (a release on
     * [PintivApiHost.STAGING] included).
     */
    AUTOMATIC,

    /** A testing build on either host (a debuggable app is still a debug build). */
    TESTING,
    ;

    /** Whether the network module marks the build as a testing one. */
    internal val testing: Boolean get() = this == TESTING
}
