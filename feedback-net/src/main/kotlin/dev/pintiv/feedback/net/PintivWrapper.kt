package dev.pintiv.feedback.net

/**
 * The SDK that wraps this one, when an app reaches pintiv through one (React Native, Flutter, Capacitor, Kotlin
 * Multiplatform; the API's "Wrappers"), as the iOS SDK's `PintivWrapper` has it. Set once by the wrapper
 * (`Pintiv.identifyWrapper`, a wrapper-only API); null in a native app, whose requests stay exactly as they were.
 *
 * With a wrapper, every request names it first in the `User-Agent`, then this SDK (`pintiv-kmp/0.1.0
 * pintiv-android/0.5.0`), and the install report's requests (the config, the events and the stuck-signal batches) say the same in
 * headers: `X-Pintiv-Platform` the wrapper's key, `X-Pintiv-Sdk-Version` its version, `X-Pintiv-Native-Sdk-Version`
 * this SDK's and `X-Pintiv-Os` `android`. A submission's `meta.platform` stays `android` (the OS it ran on) and its
 * `meta.sdkVersion` is the wrapper's version, as the spec's `SubmissionMeta` says.
 */
@PintivInternalApi
public class PintivWrapper private constructor(
    /** The spec's key (`react_native`, `flutter`, `capacitor` or `kmp`). */
    public val platform: String,
    /** The wrapper's own version (`0.1.0`). */
    public val version: String,
) {
    /** `pintiv-kmp/0.1.0 pintiv-android/0.5.0`. */
    public fun userAgent(nativeVersion: String = ApiClient.SDK_VERSION): String =
        "${PRODUCTS[platform] ?: "pintiv"}/$version $NATIVE_PRODUCT/$nativeVersion"

    override fun equals(other: Any?): Boolean = other is PintivWrapper && other.platform == platform && other.version == version

    override fun hashCode(): Int = platform.hashCode() * 31 + version.hashCode()

    override fun toString(): String = "PintivWrapper($platform, $version)"

    public companion object {
        /** The spec's wrapper keys and their `User-Agent` products. */
        public val PRODUCTS: Map<String, String> = mapOf(
            "react_native" to "pintiv-react-native",
            "flutter" to "pintiv-flutter",
            "capacitor" to "pintiv-capacitor",
            "kmp" to "pintiv-kmp",
        )

        /** The longest version taken (semantic versions are far shorter). */
        public const val MAX_VERSION_LENGTH: Int = 32

        /** This SDK's `User-Agent` product. */
        public const val NATIVE_PRODUCT: String = "pintiv-android"

        /** The OS this SDK runs on, as `X-Pintiv-Os` names it. */
        public const val OS: String = "android"

        /**
         * Null unless [platform] is one of the spec's keys and [version] is a version the events route takes (the spec's
         * `SdkEventsVersion`: up to four dotted numbers of 1 to 4 digits, then an optional `-` or `+` suffix of
         * `A-Z a-z 0-9 . -`), 32 characters at most. So a header never carries a space, a control character or
         * non-ASCII text, and no events batch is refused for its version.
         */
        @JvmStatic
        public fun of(platform: String?, version: String?): PintivWrapper? {
            if (platform == null || version == null || PRODUCTS[platform] == null || !isValidVersion(version)) return null
            return PintivWrapper(platform, version)
        }

        @JvmStatic
        public fun isValidVersion(value: String): Boolean =
            value.isNotEmpty() && value.length <= MAX_VERSION_LENGTH && VERSION.matches(value)

        /** The spec's `SdkEventsVersion` pattern. */
        private val VERSION = Regex("""^[0-9]{1,4}(\.[0-9]{1,4}){0,3}([-+][A-Za-z0-9.-]{1,32})?$""")

        /** The wrapper this app runs under, or null (a native app). Read for each request; safe from any thread. */
        @Volatile
        @JvmStatic
        public var current: PintivWrapper? = null
    }
}
