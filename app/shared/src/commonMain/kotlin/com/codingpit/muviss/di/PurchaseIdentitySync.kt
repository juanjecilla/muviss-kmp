package com.codingpit.muviss.di

import com.codingpit.muviss.core.billing.PaywallSwitch
import com.codingpit.muviss.core.billing.PurchaseGateway
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.common.crash.reportFailure
import com.codingpit.muviss.core.sync.SyncSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Tells the store SDK who the buyer is: the signed-in sync user, and nobody otherwise (ADR 0019).
 *
 * The webhook books a purchase to the RevenueCat app user id, and the server mirrors it under that id,
 * so the id must be the Supabase user id from the first moment the SDK exists. That is why the SDK is
 * started here, on a session, and never anonymously at launch: an anonymous purchase would have no row
 * the server could attach to an account. It is also why this lives in `:app:shared`, the one place that
 * knows both `:core:billing` and `:core:sync` (see [billingSyncBridgeModule]).
 *
 * Identity follows the session only while selling is switched on ([PaywallSwitch]) and the build can
 * sell at all ([PurchaseGateway.isAvailable]); with either missing nothing here ever touches the SDK,
 * which is what keeps a release build free of it. Turning the switch off after it was on logs out, so a
 * paywall that is withdrawn does not leave a buyer identified.
 *
 * A change is applied in full before the next is looked at (`collectLatest` cancels a stale call), so a
 * sign-out cannot be overtaken by the sign-in before it, and an account switch is a logIn of the new id.
 * A failed call is reported and the next session change still runs.
 */
internal class PurchaseIdentitySync(
    private val sessions: Flow<SyncSession?>,
    private val switch: PaywallSwitch,
    private val gateway: PurchaseGateway,
) {
    fun start(scope: CoroutineScope): Job? {
        if (!gateway.isAvailable) return null
        return scope.launchReporting {
            combine(sessions.map { it?.userId }, switch.enabled) { userId, on -> userId.takeIf { on } }
                .distinctUntilChanged()
                .collectLatest { userId ->
                    if (userId == null) gateway.logOut().reportFailure() else gateway.logIn(userId).reportFailure()
                }
        }
    }
}
