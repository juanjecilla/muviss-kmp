package com.codingpit.muviss.feature.profile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.billing.EntitlementProvider
import com.codingpit.muviss.core.billing.PaywallSwitch
import com.codingpit.muviss.core.billing.PurchaseGateway
import com.codingpit.muviss.core.billing.WebCheckoutGateway
import com.codingpit.muviss.feature.profile.ui.generated.resources.Res
import com.codingpit.muviss.feature.profile.ui.generated.resources.action_close
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_body
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_processing
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_unlocked
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_web_check_now
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_web_continue
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_web_waiting
import com.codingpit.muviss.feature.profile.ui.generated.resources.sync_title
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.compose.resources.stringResource
import org.koin.mp.KoinPlatform

private const val POLL_ATTEMPTS = 24
private const val POLL_PAUSE_MS = 5_000L

/**
 * What desktop and web show: the browser checkout when the build has a link, the switch is on and somebody is
 * signed in ([paywallKind]), the plain "not available yet" dialog otherwise. Dark by default, like the phones'.
 */
@Composable
internal fun rememberWebCheckoutPresenter(): PaywallPresenter {
    // Screens are also rendered with no Koin graph (every profile UI test, previews); the answer there is the fallback.
    val koin = remember { KoinPlatform.getKoinOrNull() } ?: return remember { HandRolledPaywall() }
    val gateway = remember(koin) { koin.get<PurchaseGateway>() }
    val switch = remember(koin) { koin.get<PaywallSwitch>() }
    val entitlement = remember(koin) { koin.get<EntitlementProvider>() }
    val switchOn by switch.enabled.collectAsState(initial = false)
    val loggedIn by gateway.loggedIn.collectAsState()
    val link by ((gateway as? WebCheckoutGateway)?.checkoutUrl ?: remember { MutableStateFlow<String?>(null) }).collectAsState()
    return remember(gateway.isAvailable, switchOn, loggedIn, link, entitlement) {
        val url = link
        if (url != null && paywallKind(gateway.isAvailable, switchOn, loggedIn) == PaywallKind.Store) {
            WebCheckoutPaywall(url, entitlement)
        } else {
            HandRolledPaywall()
        }
    }
}

internal class WebCheckoutPaywall(private val url: String, private val entitlement: EntitlementProvider) : PaywallPresenter {
    @Composable
    override fun Paywall(visible: Boolean, onDismiss: () -> Unit) {
        if (!visible) return
        val uriHandler = LocalUriHandler.current
        // Bumped by "Continue" and "Check now": each restarts the wait, so the person can come back later.
        var attempt by remember { mutableIntStateOf(0) }
        var outcome by remember { mutableStateOf<PurchaseOutcome?>(null) }
        LaunchedEffect(attempt) {
            if (attempt > 0) {
                outcome = awaitUnlock(POLL_ATTEMPTS, pause = { delay(POLL_PAUSE_MS) }, refresh = { entitlement.refreshAfterPurchase() })
            }
        }
        val waiting = attempt > 0 && outcome == null
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(Res.string.sync_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(
                            when (outcome) {
                                PurchaseOutcome.Unlocked -> Res.string.paywall_unlocked
                                PurchaseOutcome.Processing -> Res.string.paywall_processing
                                null -> if (waiting) Res.string.paywall_web_waiting else Res.string.paywall_body
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (waiting) {
                        Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator() }
                    }
                }
            },
            confirmButton = {
                when {
                    outcome == PurchaseOutcome.Unlocked -> TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_close)) }

                    attempt == 0 -> TextButton(onClick = {
                        uriHandler.openUri(url)
                        attempt = 1
                    }) { Text(stringResource(Res.string.paywall_web_continue)) }

                    else -> TextButton(onClick = {
                        outcome = null
                        attempt += 1
                    }) { Text(stringResource(Res.string.paywall_web_check_now)) }
                }
            },
            dismissButton = if (outcome == PurchaseOutcome.Unlocked) {
                null
            } else {
                { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_close)) } }
            },
        )
    }
}
