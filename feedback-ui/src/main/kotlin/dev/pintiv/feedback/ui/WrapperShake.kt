package dev.pintiv.feedback.ui

/**
 * Whether a wrapper's development build owns the shake gesture (React Native's dev menu: `Pintiv.setWrapperOwnsShake`).
 * While it does, pintiv's shake to report stays off ([Triggers.refreshShake]) and the tour's tips never
 * mention it, whatever the project's setting. A native app never sets it. Plain state, no Android classes: written on
 * the main thread, readable from any.
 */
internal object WrapperShake {
    @Volatile
    var ownedByHost: Boolean = false
}
