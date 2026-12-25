package com.codingpit.muviss.feature.profile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.codingpit.muviss.core.billing.EntitlementProvider
import com.codingpit.muviss.core.billing.PaywallSwitch
import com.codingpit.muviss.core.billing.PurchaseGateway
import com.codingpit.muviss.feature.profile.ui.generated.resources.Res
import com.codingpit.muviss.feature.profile.ui.generated.resources.action_close
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_confirming
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_processing
import com.codingpit.muviss.feature.profile.ui.generated.resources.paywall_unlocked
import com.codingpit.muviss.feature.profile.ui.generated.resources.sync_title
import com.revenuecat.purchases.kmp.models.CustomerInfo
import com.revenuecat.purchases.kmp.models.StoreTransaction
import com.revenuecat.purchases.kmp.ui.revenuecatui.Paywall
import com.revenuecat.purchases.kmp.ui.revenuecatui.PaywallListener
import com.revenuecat.purchases.kmp.ui.revenuecatui.PaywallOptions
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/**
 * Paired with `PaywallSheet.android.kt`, which this repeats: `purchases-kmp-ui` has no wasm artifact, so the code cannot
 * sit in `commonMain`, and the two targets share no source set. Change them together.
 *
 * The store SDK's server-driven paywall when the build can sell, the switch is on and the SDK holds the
 * signed-in user ([paywallKind]); the plain "not available yet" dialog otherwise. Dark by default: with
 * no key compiled in or `paywallEnabled` off this is [HandRolledPaywall], exactly as before.
 */
@Composable
actual fun rememberPaywallPresenter(): PaywallPresenter {
    val gateway = koinInject<PurchaseGateway>()
    val switch = koinInject<PaywallSwitch>()
    val entitlement = koinInject<EntitlementProvider>()
    val switchOn by switch.enabled.collectAsState(initial = false)
    val loggedIn by gateway.loggedIn.collectAsState()
    return remember(gateway.isAvailable, switchOn, loggedIn, entitlement) {
        when (paywallKind(gateway.isAvailable, switchOn, loggedIn)) {
            PaywallKind.Store -> StorePaywall(entitlement)
            PaywallKind.Fallback -> HandRolledPaywall()
        }
    }
}

private class StorePaywall(private val entitlement: EntitlementProvider) : PaywallPresenter {
    @Composable
    override fun Paywall(visible: Boolean, onDismiss: () -> Unit) {
        if (!visible) return
        // Set when the store reports a purchase or a restore; the server's answer decides what the person is told.
        var confirming by remember { mutableStateOf(false) }
        var outcome by remember { mutableStateOf<PurchaseOutcome?>(null) }
        LaunchedEffect(confirming) {
            if (confirming) outcome = outcomeOf(entitlement.refreshAfterPurchase())
        }
        when {
            outcome != null -> Confirmation(outcome!!, onDismiss)
            confirming -> Confirming()
            else -> StoreSheet(onDismiss, onCompleted = { confirming = true })
        }
    }
}

@Composable
private fun StoreSheet(onDismiss: () -> Unit, onCompleted: () -> Unit) {
    val listener = remember(onCompleted) {
        object : PaywallListener {
            override fun onPurchaseCompleted(customerInfo: CustomerInfo, storeTransaction: StoreTransaction) = onCompleted()

            override fun onRestoreCompleted(customerInfo: CustomerInfo) = onCompleted()
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Paywall(
                PaywallOptions(dismissRequest = onDismiss) {
                    this.listener = listener
                    shouldDisplayDismissButton = true
                },
            )
        }
    }
}

@Composable
private fun Confirming() {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(Res.string.sync_title)) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator()
                Text(stringResource(Res.string.paywall_confirming), style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {},
    )
}

@Composable
private fun Confirmation(outcome: PurchaseOutcome, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.sync_title)) },
        text = {
            Column {
                Text(
                    stringResource(if (outcome == PurchaseOutcome.Unlocked) Res.string.paywall_unlocked else Res.string.paywall_processing),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_close)) } },
    )
}
