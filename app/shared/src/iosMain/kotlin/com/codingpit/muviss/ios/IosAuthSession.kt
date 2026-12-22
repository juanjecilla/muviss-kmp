package com.codingpit.muviss.ios

import androidx.compose.ui.platform.UriHandler
import com.codingpit.muviss.core.sync.OAUTH_REDIRECT_URI
import com.codingpit.muviss.core.sync.SignInFailure
import com.codingpit.muviss.core.sync.SignInFeedback
import com.codingpit.muviss.core.sync.isOAuthAuthorizeUrl
import org.koin.mp.KoinPlatformTools
import platform.UIKit.UIWindow

/** Shows the system's in-app sign-in sheet. Implemented in Swift by `AuthSessionLauncher.swift`. */
interface IosAuthSessionLauncher {
    /**
     * Opens [url] over [anchor] and calls [onFinished] on the main thread, once, with the redirect the
     * sheet caught or null, and whether the person closed the sheet. Returns false when the sheet could
     * not be shown; [onFinished] is then never called.
     */
    fun start(url: String, callbackScheme: String, anchor: UIWindow, onFinished: (callbackUrl: String?, cancelled: Boolean) -> Unit): Boolean
}

/** Holds the Swift launcher and turns what the sheet returns into a pending code or a reported failure. */
object IosAuthSession {
    private var launcher: IosAuthSessionLauncher? = null

    /** Called once from `AppDelegate`. Without it, sign-in keeps opening the browser. */
    fun install(launcher: IosAuthSessionLauncher) {
        this.launcher = launcher
    }

    /**
     * Every URL the system opens the app with, from Swift's `onOpenURL`: the widget's links, and the sign-in
     * redirect when the page opened in the browser. A redirect with no code is reported as the sheet's is (#1771).
     * Koin is already started: `AppDelegate` does it before any URL is delivered.
     */
    fun openUrl(url: String) = opened(url, appFeedback())

    internal fun opened(url: String, feedback: SignInFeedback) {
        if (!IosDeepLinks.handle(url) && IosDeepLinks.isAuthCallback(url)) feedback.redirectedWithoutCode(IosDeepLinks.hasAuthError(url))
    }

    private fun appFeedback() = KoinPlatformTools.defaultContext().get().get<SignInFeedback>()

    internal fun start(url: String, anchor: UIWindow?): Boolean {
        val launcher = launcher ?: return false
        if (anchor == null) return false
        return launcher.start(url, OAUTH_REDIRECT_URI.substringBefore("://"), anchor) { callbackUrl, cancelled ->
            finished(callbackUrl, cancelled, appFeedback())
        }
    }

    /**
     * The redirect goes through [IosDeepLinks.handle], as one from `onOpenURL` does, so the code is
     * redeemed in one place. Anything else is reported: a sign-in that failed must not look like one
     * that was never tried (see [SignInFeedback]).
     */
    internal fun finished(callbackUrl: String?, cancelled: Boolean, feedback: SignInFeedback) {
        when {
            callbackUrl != null -> if (!IosDeepLinks.handle(callbackUrl)) feedback.redirectedWithoutCode(IosDeepLinks.hasAuthError(callbackUrl))
            cancelled -> feedback.report(SignInFailure.Cancelled)
            else -> feedback.report(SignInFailure.Generic)
        }
    }
}

/**
 * Sends the OAuth authorize page to [startAuthSession] and every other link to [default] (#33).
 *
 * An override of Compose's handler rather than a seam in the profile screen, so feature code stays the
 * same on every platform. When the sheet cannot be shown, the page opens in the browser as before and
 * the redirect comes back through `onOpenURL`.
 */
internal class AuthSessionUriHandler(
    private val default: UriHandler,
    private val isAuthorizeUrl: (String) -> Boolean = ::isOAuthAuthorizeUrl,
    private val startAuthSession: (String) -> Boolean,
) : UriHandler {
    override fun openUri(uri: String) {
        if (isAuthorizeUrl(uri) && startAuthSession(uri)) return
        default.openUri(uri)
    }
}
