package com.codingpit.muviss.ios

import androidx.compose.ui.platform.UriHandler
import com.codingpit.muviss.core.sync.SignInFailure
import platform.UIKit.UIWindow
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class IosAuthSessionTest {
    private val reported = mutableListOf<SignInFailure>()
    private val inBrowser = mutableListOf<String>()
    private val inSheet = mutableListOf<String>()

    @BeforeTest
    fun clear_pending_state() {
        IosDeepLinks.clearPendingOAuthCode()
    }

    private fun finished(callbackUrl: String?, cancelled: Boolean = false) = IosAuthSession.finished(callbackUrl, cancelled) { reported += it }

    private fun open(url: String, sheetStarts: Boolean = true) = AuthSessionUriHandler(
        default = object : UriHandler {
            override fun openUri(uri: String) {
                inBrowser += uri
            }
        },
        isAuthorizeUrl = { it == AUTHORIZE_URL },
        startAuthSession = {
            inSheet += it
            sheetStarts
        },
    ).openUri(url)

    @Test
    fun the_authorize_page_opens_in_the_sheet_only() {
        open(AUTHORIZE_URL)

        assertEquals(listOf(AUTHORIZE_URL), inSheet)
        assertEquals(emptyList(), inBrowser)
    }

    @Test
    fun any_other_link_opens_in_the_browser_only() {
        open("https://www.imdb.com/title/tt0111161/")

        assertEquals(emptyList(), inSheet)
        assertEquals(listOf("https://www.imdb.com/title/tt0111161/"), inBrowser)
    }

    @Test
    fun the_authorize_page_falls_back_to_the_browser_when_the_sheet_cannot_start() {
        open(AUTHORIZE_URL, sheetStarts = false)

        assertEquals(listOf(AUTHORIZE_URL), inBrowser)
    }

    @Test
    fun a_session_without_a_window_does_not_start() {
        IosAuthSession.install(
            object : IosAuthSessionLauncher {
                override fun start(
                    url: String,
                    callbackScheme: String,
                    anchor: UIWindow,
                    onFinished: (callbackUrl: String?, cancelled: Boolean) -> Unit,
                ): Boolean {
                    inSheet += url
                    return true
                }
            },
        )

        assertFalse(IosAuthSession.start(AUTHORIZE_URL, anchor = null))
        assertEquals(emptyList(), inSheet)
    }

    @Test
    fun a_redirect_with_a_code_publishes_it_and_reports_nothing() {
        finished("muviss://auth-callback?code=abc123")

        assertEquals("abc123", IosDeepLinks.pendingOAuthCode.value)
        assertEquals(emptyList(), reported)
    }

    @Test
    fun closing_the_sheet_reports_a_cancelled_sign_in() {
        finished(callbackUrl = null, cancelled = true)

        assertNull(IosDeepLinks.pendingOAuthCode.value)
        assertEquals(listOf<SignInFailure>(SignInFailure.Cancelled), reported)
    }

    @Test
    fun any_other_failure_reports_a_generic_one() {
        finished(callbackUrl = null)

        assertEquals(listOf<SignInFailure>(SignInFailure.Generic), reported)
    }

    @Test
    fun a_redirect_with_an_error_reports_the_providers_reason() {
        finished("muviss://auth-callback?error=access_denied&error_description=The+user+has%20denied+access")

        assertEquals(listOf<SignInFailure>(SignInFailure.Declined("The user has denied access")), reported)
    }

    @Test
    fun a_redirect_with_only_an_error_code_reports_that() {
        finished("muviss://auth-callback?error=access_denied")

        assertEquals(listOf<SignInFailure>(SignInFailure.Declined("access_denied")), reported)
    }

    @Test
    fun a_redirect_with_nothing_in_it_reports_a_missing_code() {
        finished("muviss://auth-callback")

        assertEquals(listOf<SignInFailure>(SignInFailure.NoCode), reported)
    }

    private fun openedByTheSystem(url: String) = IosAuthSession.opened(url) { reported += it }

    @Test
    fun a_declined_redirect_opened_by_the_system_reports_the_providers_reason() {
        openedByTheSystem("muviss://auth-callback?error=access_denied&error_description=The+user+has%20denied+access")

        assertEquals(listOf<SignInFailure>(SignInFailure.Declined("The user has denied access")), reported)
    }

    @Test
    fun a_redirect_without_a_code_opened_by_the_system_reports_a_missing_code() {
        openedByTheSystem("muviss://auth-callback")

        assertEquals(listOf<SignInFailure>(SignInFailure.NoCode), reported)
    }

    @Test
    fun a_redirect_with_a_code_opened_by_the_system_publishes_it_and_reports_nothing() {
        openedByTheSystem("muviss://auth-callback?code=abc123")

        assertEquals("abc123", IosDeepLinks.pendingOAuthCode.value)
        assertEquals(emptyList(), reported)
    }

    @Test
    fun a_link_that_is_not_the_sign_in_redirect_never_reports_a_failure() {
        listOf(
            "muviss://title/",
            "muviss://title/7",
            "muviss://settings?error=access_denied",
            "https://auth-callback?error=access_denied",
            "muviss://[::1",
        ).forEach(::openedByTheSystem)
        IosDeepLinks.clearPendingDeepLink()

        assertEquals(emptyList(), reported)
    }

    private companion object {
        const val AUTHORIZE_URL = "https://project.example.co/auth/v1/authorize?provider=github"
    }
}
