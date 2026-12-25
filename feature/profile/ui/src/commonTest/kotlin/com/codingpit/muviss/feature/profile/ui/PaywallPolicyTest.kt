package com.codingpit.muviss.feature.profile.ui

import com.codingpit.muviss.core.billing.Entitlement
import kotlin.test.Test
import kotlin.test.assertEquals

class PaywallPolicyTest {
    @Test
    fun store_paywall_needs_a_key_the_switch_and_a_signed_in_sdk() {
        assertEquals(PaywallKind.Store, paywallKind(canSell = true, switchOn = true, loggedIn = true))
    }

    @Test
    fun any_missing_condition_falls_back() {
        val combinations = listOf(true, false).flatMap { sell -> listOf(true, false).flatMap { on -> listOf(true, false).map { inn -> Triple(sell, on, inn) } } }
        for ((canSell, switchOn, loggedIn) in combinations.filterNot { (a, b, c) -> a && b && c }) {
            assertEquals(PaywallKind.Fallback, paywallKind(canSell, switchOn, loggedIn), "canSell=$canSell switchOn=$switchOn loggedIn=$loggedIn")
        }
    }

    @Test
    fun only_an_active_entitlement_unlocks() {
        assertEquals(PurchaseOutcome.Unlocked, outcomeOf(Entitlement.Active))
    }

    @Test
    fun an_unconfirmed_purchase_is_processing_never_a_failure() {
        assertEquals(PurchaseOutcome.Processing, outcomeOf(Entitlement.Unknown))
        assertEquals(PurchaseOutcome.Processing, outcomeOf(Entitlement.Inactive))
    }
}
