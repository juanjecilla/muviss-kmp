@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.feature.profile.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.billing.Entitlement
import com.codingpit.muviss.core.billing.EntitlementProvider
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

class WebCheckoutPaywallTest {
    private class ScriptedEntitlement(private val answers: MutableList<Entitlement>) : EntitlementProvider {
        var refreshes = 0
        override val entitlement: Flow<Entitlement> = MutableStateFlow(Entitlement.Inactive)

        override suspend fun refresh() = Unit

        override suspend fun refreshAfterPurchase(): Entitlement {
            refreshes++
            return if (answers.size > 1) answers.removeFirst() else answers.first()
        }
    }

    private class RecordingUriHandler : UriHandler {
        val opened = mutableListOf<String>()

        override fun openUri(uri: String) {
            opened += uri
        }
    }

    @Test
    fun continue_opens_the_link_then_unlocks_when_the_server_confirms() = runComposeUiTest {
        val uris = RecordingUriHandler()
        val provider = ScriptedEntitlement(mutableListOf(Entitlement.Inactive, Entitlement.Active))
        val presenter = WebCheckoutPaywall("https://pay.example.test/x/u1", provider)
        setContent {
            MuvissTheme(darkTheme = false) {
                CompositionLocalProvider(LocalUriHandler provides uris) { presenter.Paywall(visible = true, onDismiss = {}) }
            }
        }
        onNodeWithText("Continue in browser").performClick()
        waitUntil(timeoutMillis = 30_000) { provider.refreshes >= 2 }
        onNodeWithText("Sync is unlocked. Thank you!").assertExists()
        assertEquals(listOf("https://pay.example.test/x/u1"), uris.opened)
    }

    @Test
    fun nothing_opens_before_the_person_chooses_to() = runComposeUiTest {
        val uris = RecordingUriHandler()
        val presenter = WebCheckoutPaywall("https://pay.example.test/x/u1", ScriptedEntitlement(mutableListOf(Entitlement.Inactive)))
        setContent {
            MuvissTheme(darkTheme = false) {
                CompositionLocalProvider(LocalUriHandler provides uris) { presenter.Paywall(visible = true, onDismiss = {}) }
            }
        }
        onNodeWithText("Continue in browser").assertExists()
        assertEquals(emptyList(), uris.opened)
    }

    @Test
    fun a_screen_with_no_koin_graph_gets_the_fallback() = runComposeUiTest {
        var presenter: PaywallPresenter? = null
        setContent { presenter = rememberWebCheckoutPresenter() }
        waitForIdle()
        assertEquals(HandRolledPaywall::class, presenter!!::class)
    }
}
