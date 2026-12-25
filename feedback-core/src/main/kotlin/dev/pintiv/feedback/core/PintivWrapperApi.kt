package dev.pintiv.feedback.core

/**
 * Marks the content hook ([PintivContentHook] and its types), which pintiv's own wrapper SDKs call (the Capacitor
 * plugin's native half, and later Flutter's and Kotlin Multiplatform's). Kotlin has no package-private API across
 * artifacts, so this opt-in stands where the iOS SDK uses an SPI (`@_spi(PintivWrapper)`). Apps don't use it: it isn't
 * part of pintiv's public API and may change in any release. `Pintiv.identifyWrapper` has its own opt-in,
 * `dev.pintiv.feedback.PintivWrapperApi` (feedback-ui); a wrapper opts in to both.
 *
 * Using it needs `@OptIn(dev.pintiv.feedback.core.PintivWrapperApi::class)`.
 */
@RequiresOptIn(message = "pintiv's wrapper API, for pintiv's own wrapper SDKs. It may change in any release.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class PintivWrapperApi
