package dev.pintiv.feedback.net

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle

/**
 * Holds a browser sign-in: it opens the Custom Tab, and comes back to the top (clearing the tab) when
 * [PintivAuthRedirectActivity] gets the return URL, or when the user closes the tab (a cancel). Invisible
 * (translucent, no layout) and not exported. Its saved state holds one boolean, never the verifier or a code.
 */
@PintivInternalApi
public class PintivAuthActivity : Activity() {
    private var browserOpened = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browserOpened = savedInstanceState?.getBoolean(STATE_OPENED, false) ?: false
    }

    override fun onResume() {
        super.onResume()
        try {
            val i = intent
            when (AuthStep.next(browserOpened, i?.data != null, i?.getBooleanExtra(EXTRA_DISMISS, false) == true, i?.getStringExtra(EXTRA_URL) != null)) {
                AuthStep.OPEN_BROWSER -> {
                    browserOpened = true
                    val url = i?.getStringExtra(EXTRA_URL)
                    if (url != null && open(url)) return
                    PintivNetwork.cancelPendingSignIn()
                }
                AuthStep.HANDLE_REDIRECT -> {
                    val data = i?.data
                    PintivNetwork.handleRedirect(data?.queryParam("code"), data?.queryParam("error"))
                }
                // Only closing the browser (a redirect nobody waits for): nothing to hand on.
                AuthStep.DISMISS -> Unit
                // Back from the browser without a redirect: the user closed it.
                AuthStep.CANCEL -> PintivNetwork.cancelPendingSignIn()
            }
        } catch (t: Throwable) {
            NetLog.d("sign-in activity: ${t.javaClass.simpleName}")
            PintivNetwork.cancelPendingSignIn()
        }
        finish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_OPENED, browserOpened)
    }

    private fun open(url: String): Boolean = try {
        startActivity(customTabIntent(url))
        true
    } catch (_: ActivityNotFoundException) {
        NetLog.d("sign-in: no browser")
        false
    } catch (t: Throwable) {
        NetLog.d("sign-in: browser failed (${t.javaClass.simpleName})")
        false
    }

    internal companion object {
        private const val EXTRA_URL = "dev.pintiv.auth.url"
        private const val STATE_OPENED = "dev.pintiv.auth.opened"
        internal const val EXTRA_DISMISS = "dev.pintiv.auth.dismiss"

        /** Main thread. */
        fun launch(from: Activity, url: String): Boolean = try {
            from.startActivity(Intent(from, PintivAuthActivity::class.java).putExtra(EXTRA_URL, url))
            true
        } catch (t: Throwable) {
            NetLog.d("sign-in: couldn't start (${t.javaClass.simpleName})")
            false
        }
    }
}

/**
 * Receives the project's return URL after a browser sign-in and hands it to [PintivAuthActivity], which clears the
 * Custom Tab. The SDK declares it unexported and with no intent filter: the host app adds the filter for its return
 * URL (see the README). A redirect with no sign-in pending in this process is ignored.
 */
@PintivInternalApi
public class PintivAuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val data = intent?.data
            val target = Intent(this, PintivAuthActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (data != null && PintivNetwork.hasPendingSignIn()) {
                target.data = data
            } else {
                // Nothing waits for it (the process was restarted, or it's forged): don't pass it on, but still close
                // the browser so the user isn't left in it.
                NetLog.d("sign-in redirect ignored: no sign-in pending")
                target.putExtra(PintivAuthActivity.EXTRA_DISMISS, true)
            }
            startActivity(target)
        } catch (t: Throwable) {
            NetLog.d("sign-in redirect: ${t.javaClass.simpleName}")
        }
        finish()
    }
}

/** Which sign-in methods to offer. Pure, for the JVM tests. */
internal object SignInOffer {
    /** The return URL's host the redirect probe uses (`<scheme>://pintiv-auth`, as the README asks hosts to route). */
    const val REDIRECT_HOST: String = "pintiv-auth"

    /**
     * The config's methods, without Apple (never on Android), and with Google only when [callbackScheme] is set and
     * [redirectDeclared] says the host routes it to the SDK's redirect activity.
     */
    fun methods(
        configMethods: List<SignInMethod>,
        callbackScheme: String?,
        log: Boolean = true,
        redirectDeclared: (String) -> Boolean,
    ): List<SignInMethod> =
        configMethods.filter { m ->
            when (m) {
                SignInMethod.APPLE -> false
                SignInMethod.GOOGLE -> {
                    val ok = callbackScheme != null && redirectDeclared(callbackScheme)
                    if (!ok && log) {
                        NetLog.d(
                            if (callbackScheme == null) "Google sign-in not offered: the project has no return URL"
                            else "Google sign-in not offered: the app doesn't route its return URL to PintivAuthRedirectActivity",
                        )
                    }
                    ok
                }
                SignInMethod.EMAIL -> true
            }
        }.distinct()
}

/** What [PintivAuthActivity] does when it comes to the front. Pure, for the JVM tests. */
internal enum class AuthStep {
    OPEN_BROWSER, HANDLE_REDIRECT, DISMISS, CANCEL;

    companion object {
        /**
         * A redirect is handled whichever instance gets it (even a new one, in another task); the browser opens only
         * once, for an intent that asks for it.
         */
        fun next(browserOpened: Boolean, hasRedirect: Boolean, dismiss: Boolean, hasUrl: Boolean): AuthStep = when {
            hasRedirect -> HANDLE_REDIRECT
            dismiss -> DISMISS
            !browserOpened && hasUrl -> OPEN_BROWSER
            else -> CANCEL
        }
    }
}

private fun Uri.queryParam(name: String): String? = try {
    getQueryParameter(name)
} catch (_: Throwable) {
    null
}
