package com.codingpit.muviss

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.window.ComposeUIViewController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.share.topViewController
import com.codingpit.muviss.ios.AuthSessionUriHandler
import com.codingpit.muviss.ios.IosAuthSession
import com.codingpit.muviss.ios.IosDeepLinks

/**
 * iOS entry point. Startup itself (Koin, `CrashReporter`, `BGTaskScheduler`
 * registration, notification permission) happens earlier, in
 * `IosAppStartup.start()` called from Swift's `AppDelegate` — see its doc
 * comment for why that can't wait for this composable to run.
 *
 * [IosDeepLinks] is this platform's equivalent of Android's
 * `MainActivity.deepLinkMediaId`/`oauthCode`: a notification tap, a widget
 * tap or an OAuth redirect sets one of its two pending values, they are fed
 * into `MuvissApp`, and the `on…Consumed` callbacks mirror Android's so
 * backgrounding/foregrounding neither re-navigates nor re-redeems.
 */
// Named in PascalCase to read as a UIViewController factory from Swift.
@Suppress("FunctionNaming")
fun MainViewController() = ComposeUIViewController {
    val deepLinkMediaId by IosDeepLinks.pendingDeepLinkMediaId.collectAsStateWithLifecycle()
    val openNextPick by IosDeepLinks.pendingOpenNextPick.collectAsStateWithLifecycle()
    val oauthCode by IosDeepLinks.pendingOAuthCode.collectAsStateWithLifecycle()
    val browser = LocalUriHandler.current
    val host = LocalUIViewController.current
    // Sign-in opens in the system's in-app sheet instead of switching to Safari (#33).
    val uriHandler = remember(browser, host) {
        AuthSessionUriHandler(browser) { url -> IosAuthSession.start(url, anchor = topViewController(host)?.view?.window) }
    }
    CompositionLocalProvider(LocalUriHandler provides uriHandler) {
        MuvissApp(
            deepLinkMediaId = deepLinkMediaId,
            onDeepLinkConsumed = { IosDeepLinks.clearPendingDeepLink() },
            openNextPick = openNextPick,
            onOpenNextPickConsumed = { IosDeepLinks.clearPendingOpenNextPick() },
            oauthCode = oauthCode,
            onOAuthCodeConsumed = { IosDeepLinks.clearPendingOAuthCode() },
        )
    }
}
