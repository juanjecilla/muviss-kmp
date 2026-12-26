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

    @Test
    fun awaiting_stops_at_the_first_entitled_answer() = kotlinx.coroutines.test.runTest {
        val answers = ArrayDeque(listOf(Entitlement.Inactive, Entitlement.Unknown, Entitlement.Active, Entitlement.Inactive))
        var pauses = 0
        val outcome = awaitUnlock(attempts = 10, pause = { pauses++ }, refresh = { answers.removeFirst() })
        assertEquals(PurchaseOutcome.Unlocked, outcome)
        assertEquals(2, pauses)
        assertEquals(1, answers.size)
    }

    @Test
    fun awaiting_gives_up_as_processing_after_the_attempts_without_a_trailing_pause() = kotlinx.coroutines.test.runTest {
        var refreshes = 0
        var pauses = 0
        val outcome = awaitUnlock(attempts = 3, pause = { pauses++ }, refresh = {
            refreshes++
            Entitlement.Inactive
        })
        assertEquals(PurchaseOutcome.Processing, outcome)
        assertEquals(3, refreshes)
        assertEquals(2, pauses)
    }
}
