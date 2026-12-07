package dev.pintiv.feedback.core

/**
 * Marks pintiv's debug-only API: the controls and measurements the samples and pintiv's own tests use (capture paths,
 * capture statistics, the overlay's test hooks). Apps don't need it, and it may change in any release.
 *
 * Using it needs `@OptIn(PintivDebugApi::class)`.
 */
@RequiresOptIn(message = "pintiv debug-only API, for pintiv's samples and tests. It may change in any release.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class PintivDebugApi
