package dev.pintiv.feedback.ui

import android.app.Activity

/** A sign-in method the config's `signIn.methods` may offer. Apple is never offered on Android. */
internal enum class SignInMethod(val apiValue: String) {
    EMAIL("email"),
    GOOGLE("google"),
    APPLE("apple");

    companion object {
        /** The methods to show on Android, in the config's order: unknown names and Apple are dropped. */
        fun forAndroid(configMethods: List<String>): List<SignInMethod> =
            configMethods.mapNotNull { name -> entries.firstOrNull { it.apiValue == name } }
                .filter { it != APPLE }
                .distinct()
    }
}

/** The end of one sign-in step. */
internal sealed class SignInOutcome {
    object Success : SignInOutcome()

    /** The person cancelled (closed the browser). */
    object Cancelled : SignInOutcome()

    /** It failed: [kind] picks the message (never the server's text, which could hold the email). */
    data class Failed(val kind: Kind) : SignInOutcome()

    enum class Kind { NETWORK, INVALID_EMAIL, WRONG_CODE, OTHER }
}

/**
 * End-user sign-in for update emails (the API's sign-in routes), as a small internal interface: [NetworkSignIn] in the SDK.
 * Every call works off the main thread and calls back once, on any thread. Never throws.
 */
internal interface SignInClient {
    /** The config's `signIn.methods`, as the server named them. Empty: no "Get updates on this" row. */
    fun methods(): List<String>

    /** Starts Google sign-in (a browser tab) from [activity]. */
    fun startGoogle(activity: Activity, done: (SignInOutcome) -> Unit)

    /** Emails a one-time code to [email]. */
    fun requestEmailCode(email: String, done: (SignInOutcome) -> Unit)

    /** Checks the [code] sent to [email]; success signs the person in for this installation. */
    fun verifyEmailCode(email: String, code: String, done: (SignInOutcome) -> Unit)

    /** Whether someone is already signed in on this installation (as known in memory). */
    fun isSignedIn(): Boolean = false

    /**
     * Where update emails go for the person the app identified, when the config said the app's identity covers them
     * (`updates`, `via` `app`) and it is still theirs; null otherwise (pintiv's own sign-in, as before). In memory;
     * cheap on the main thread; never logged.
     */
    fun appUpdatesEmail(): String? = null

    /** Reads the stored session (off the main thread) and calls back with whether someone is signed in. */
    fun loadSignedIn(done: (Boolean) -> Unit) = done(isSignedIn())

    /** Cancels a browser sign-in that is under way. */
    fun cancel() = Unit

    /** Whether it reports "signInCompleted" itself (the real network does); else the flow does. */
    val countsItsOwnEvents: Boolean get() = false
}

/** Light checks before a request: the server has the last word. Pure, for JVM tests. */
internal object SignInInput {
    private val EMAIL = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")

    fun isPlausibleEmail(s: String): Boolean = s.length in 3..320 && EMAIL.matches(s.trim())

    fun normalizeCode(s: String): String = s.filter { it.isDigit() }.take(CODE_LENGTH)

    const val CODE_LENGTH: Int = 6
}
