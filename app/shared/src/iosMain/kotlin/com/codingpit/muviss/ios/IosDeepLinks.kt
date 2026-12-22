package com.codingpit.muviss.ios

import com.codingpit.muviss.MuvissDeepLinks
import com.codingpit.muviss.core.sync.OAUTH_REDIRECT_URI
import com.codingpit.muviss.core.sync.SignInFailure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.Foundation.NSURL
import platform.Foundation.NSURLComponents
import platform.Foundation.NSURLQueryItem

/**
 * The single place a `muviss://` URL enters the app.
 *
 * Swift's `iOSApp.onOpenURL` hands the raw string to [IosAuthSession.openUrl],
 * which calls [handle], and nothing else — parsing lives on this side so the `Shared` framework's Swift-facing surface
 * stays the flat strings ADR 0016's `IosWidgetBridge` note describes, rather
 * than growing route types.
 *
 * Two hosts, both of which already have a consumer in common code:
 *
 * - `muviss://title/<mediaId>` — the widget's `.widgetURL`
 *   (`MuvissWidget/WatchNextView.swift`). Feeds [pendingDeepLinkMediaId],
 *   which [com.codingpit.muviss.MainViewController] passes to
 *   `MuvissApp(deepLinkMediaId)`. This is the same channel a notification tap
 *   uses — see [IosNotificationCenter], which writes here rather than keeping
 *   a second copy of the state.
 * - `muviss://auth-callback?code=…` — the OAuth redirect (ADR 0014). Feeds
 *   [pendingOAuthCode] and so `MuvissApp(oauthCode)`, whose
 *   `CompleteOAuthOnRedirect` redeems it. Handled at the app root, not on the
 *   profile screen, because the redirect can arrive on a cold start long after
 *   `ProfileViewModel` is gone.
 *
 * - `muviss://next-pick` — the widget's empty state (EPIC 51). Feeds
 *   [pendingOpenNextPick], which `MainViewController` passes to
 *   `MuvissApp(openNextPick)`, the same way Android's manifest filter reaches
 *   `MainActivity`.
 *
 * All three are cleared by their consumer once acted on, so backgrounding and
 * foregrounding the app does not re-navigate or re-redeem.
 */
object IosDeepLinks {

    private val pendingDeepLinkMediaIdState = MutableStateFlow<String?>(null)
    private val pendingOAuthCodeState = MutableStateFlow<String?>(null)
    private val pendingOpenNextPickState = MutableStateFlow(false)

    val pendingDeepLinkMediaId: StateFlow<String?> = pendingDeepLinkMediaIdState.asStateFlow()
    val pendingOAuthCode: StateFlow<String?> = pendingOAuthCodeState.asStateFlow()
    val pendingOpenNextPick: StateFlow<Boolean> = pendingOpenNextPickState.asStateFlow()

    fun clearPendingDeepLink() {
        pendingDeepLinkMediaIdState.value = null
    }

    fun clearPendingOAuthCode() {
        pendingOAuthCodeState.value = null
    }

    fun clearPendingOpenNextPick() {
        pendingOpenNextPickState.value = false
    }

    /** Used by [IosNotificationCenter] for a notification tap, which carries an id rather than a URL. */
    fun openTitle(mediaId: String) {
        pendingDeepLinkMediaIdState.value = mediaId
    }

    /**
     * Routes one incoming URL. Returns whether it was recognised; a sign-in redirect
     * without a code is not, and [IosAuthSession] reports why.
     *
     * Unknown schemes and hosts are ignored rather than throwing: iOS delivers
     * whatever the system was asked to open, and a malformed link should not
     * take the app down.
     */
    fun handle(url: String): Boolean {
        // Kotlin/Native types a failable initializer as non-null and throws NullPointerException
        // when it returns nil (`NSURL(string = "muviss://[::1")` does), so `?: return false` can
        // never run; catching is the only way to refuse a link Foundation cannot parse.
        val components = runCatching { NSURLComponents(uRL = NSURL(string = url), resolvingAgainstBaseURL = false) }
            .getOrNull() ?: return false
        if (components.scheme != SCHEME) return false
        return when (components.host) {
            HOST_TITLE -> {
                // "muviss://title/<id>" — the id is the path, minus its leading slash.
                val mediaId = components.path?.removePrefix("/")?.takeIf { it.isNotBlank() } ?: return false
                openTitle(mediaId)
                true
            }

            MuvissDeepLinks.HOST_NEXT_PICK -> {
                pendingOpenNextPickState.value = true
                true
            }

            HOST_AUTH_CALLBACK -> {
                val code = components.queryItems
                    ?.filterIsInstance<NSURLQueryItem>()
                    ?.firstOrNull { it.name == CODE_PARAM }
                    ?.value
                    ?.takeIf { it.isNotBlank() }
                    ?: return false
                pendingOAuthCodeState.value = code
                true
            }

            else -> false
        }
    }

    /** Whether [url] is the OAuth redirect, with or without a code. */
    internal fun isAuthCallback(url: String): Boolean {
        val components = runCatching { NSURLComponents(uRL = NSURL(string = url), resolvingAgainstBaseURL = false) }.getOrNull()
        return components?.scheme == SCHEME && components.host == HOST_AUTH_CALLBACK
    }

    /**
     * Why an OAuth redirect that [handle] refused carried no code: the provider's own reason when it sent
     * one, as desktop's loopback listener reports it.
     */
    internal fun authFailure(url: String): SignInFailure {
        val items = runCatching { NSURLComponents(uRL = NSURL(string = url), resolvingAgainstBaseURL = false) }
            .getOrNull()?.queryItems?.filterIsInstance<NSURLQueryItem>().orEmpty()
        val reason = listOf("error_description", "error").firstNotNullOfOrNull { name ->
            // GoTrue form-encodes the text, and Foundation leaves "+" as it is.
            items.firstOrNull { it.name == name }?.value?.replace('+', ' ')?.takeIf { it.isNotBlank() }
        }
        return if (reason != null) SignInFailure.Declined(reason) else SignInFailure.NoCode
    }

    /**
     * Derived from [OAUTH_REDIRECT_URI] rather than repeated, so this cannot
     * drift from `:core:sync`, the Android manifest's intent filter and
     * `supabase/config.toml`'s `additional_redirect_urls` — the three places
     * ADR 0014 says must stay byte-identical and cannot reference each other.
     * `CFBundleURLTypes` in `app/iosApp/iosApp/Info.plist` is a fourth, and is
     * likewise plain text there.
     */
    private val SCHEME = OAUTH_REDIRECT_URI.substringBefore("://")
    private val HOST_AUTH_CALLBACK = OAUTH_REDIRECT_URI.substringAfter("://")

    private const val HOST_TITLE = "title"
    private const val CODE_PARAM = "code"
}
