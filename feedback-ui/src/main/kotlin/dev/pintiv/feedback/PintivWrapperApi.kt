package dev.pintiv.feedback

/**
 * Marks the calls only pintiv's own wrapper SDKs make (React Native, Flutter, Capacitor, Kotlin Multiplatform): never
 * an app. They may change in any release.
 *
 * Using one needs `@OptIn(PintivWrapperApi::class)`.
 */
@RequiresOptIn(message = "For pintiv's own wrapper SDKs only. It may change in any release.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class PintivWrapperApi
