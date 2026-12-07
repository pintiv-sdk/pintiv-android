package dev.pintiv.feedback.net

/**
 * Marks pintiv's internal API: what pintiv's own modules (the feedback UI) call on the networking module. Apps don't
 * use it, and it may change in any release.
 *
 * Using it needs `@OptIn(PintivInternalApi::class)`.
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
public annotation class PintivInternalApi
