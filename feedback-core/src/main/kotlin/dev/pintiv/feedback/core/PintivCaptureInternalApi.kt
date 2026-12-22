package dev.pintiv.feedback.core

/**
 * Marks capture's internal API: what pintiv's own modules (the feedback UI, the Compose masks) call on the capture
 * module, such as the project's Screenshot privacy level. Apps don't use it, and it may change in any release.
 *
 * Using it needs `@OptIn(PintivCaptureInternalApi::class)`.
 */
@RequiresOptIn(message = "pintiv internal API, for pintiv's own modules. It may change in any release.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class PintivCaptureInternalApi
