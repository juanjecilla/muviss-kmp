@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.billing

import app.cash.turbine.test
import com.codingpit.muviss.core.common.AppClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SupabaseEntitlementProviderTest {

    private class FixedClock(var millis: Long = NOW) : AppClock {
        override fun nowEpochMs(): Long = millis
    }

    /** What the sync backend would answer, scripted. [log] records the order of the calls that cost something. */
    private class FakeSource : EntitlementSource {
        override val credentials = MutableStateFlow<String?>("user-1:token-1")
        override val account = credentials.map { it?.substringBefore(':') }
        var onRefresh: () -> Unit = {}
        var grantUntil: Long? = null
        var grantAfterRefresh: Long? = null
        val records = ArrayDeque<Result<EntitlementRecord?>>()
        var lastRecord: Result<EntitlementRecord?> = Result.success(null)
        var refreshFailure: Throwable? = null
        var signOutOnRefreshFailure = false
        var fetchGate: CompletableDeferred<Unit>? = null

        /** How long each read takes to answer, in virtual time: a slow or stalled server, not a row that is not there yet. */
        var fetchDelayMs = 0L
        var onFetch: () -> Unit = {}
        val log = mutableListOf<String>()

        override suspend fun credentialsGrantUntil(): Long? = grantUntil

        override suspend fun fetchRecord(): Result<EntitlementRecord?> {
            log += "fetch"
            onFetch()
            if (fetchDelayMs > 0) delay(fetchDelayMs)
            fetchGate?.await()
            return records.removeFirstOrNull()?.also { lastRecord = it } ?: lastRecord
        }

        override suspend fun refreshCredentials(): Result<Unit> {
            log += "refresh"
            refreshFailure?.let {
                // A rejected refresh token clears the session, as SupabaseSyncBackend.renewSession does.
                if (signOutOnRefreshFailure) credentials.value = null
                return Result.failure(it)
            }
            grantAfterRefresh?.let { grantUntil = it }
            credentials.value = "user-1:token-${log.size}"
            onRefresh()
            return Result.success(Unit)
        }
    }

    private val source = FakeSource()
    private val clock = FixedClock()
    private val provider = SupabaseEntitlementProvider(source, clock)

    private suspend fun current(): Entitlement = provider.entitlement.first()

    @Test
    fun signed_out_is_inactive() = runTest {
        source.credentials.value = null

        assertEquals(Entitlement.Inactive, current())
        assertTrue(source.log.isEmpty())
    }

    @Test
    fun a_live_claim_is_active_without_a_request() = runTest {
        source.grantUntil = NOW + 1

        assertEquals(Entitlement.Active, current())
        assertTrue(source.log.isEmpty(), "the fast path costs nothing")
    }

    @Test
    fun a_claim_in_the_past_falls_back_to_the_row() = runTest {
        source.grantUntil = NOW
        source.lastRecord = Result.success(EntitlementRecord(active = false, expiresAtEpochMs = null))

        assertEquals(Entitlement.Inactive, current())
        assertEquals(listOf("fetch"), source.log)
    }

    @Test
    fun an_active_row_with_no_end_is_active_even_before_the_token_carries_it() = runTest {
        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))

        assertEquals(Entitlement.Active, current())
    }

    @Test
    fun an_active_row_that_ends_later_is_active_and_one_that_has_ended_is_not() = runTest {
        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = NOW + 1))
        assertEquals(Entitlement.Active, current())

        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = NOW))
        assertEquals(Entitlement.Inactive, current())
    }

    @Test
    fun no_row_is_inactive() = runTest {
        assertEquals(Entitlement.Inactive, current())
    }

    @Test
    fun a_read_that_fails_is_unknown_which_is_not_a_grant() = runTest {
        source.lastRecord = Result.failure(IllegalStateException("offline"))

        val entitlement = current()

        assertEquals(Entitlement.Unknown, entitlement)
        assertEquals(false, entitlement.isEntitled)
    }

    @Test
    fun new_credentials_are_read_again() = runTest {
        provider.entitlement.test {
            assertEquals(Entitlement.Inactive, awaitItem())
            source.grantUntil = NOW + 1
            source.credentials.value = "user-1:token-2"
            assertEquals(Entitlement.Active, awaitItem())
            source.credentials.value = null
            assertEquals(Entitlement.Inactive, awaitItem())
        }
    }

    @Test
    fun a_read_in_flight_at_sign_out_never_reports_the_old_account_active() = runTest {
        val gate = CompletableDeferred<Unit>()
        source.fetchGate = gate
        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        val seen = mutableListOf<Entitlement>()
        val collector = launch { provider.entitlement.toList(seen) }
        runCurrent()

        source.credentials.value = null
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        collector.cancel()

        assertEquals(listOf<Entitlement>(Entitlement.Inactive), seen, "the signed-out account's row arrived late and was dropped")
    }

    @Test
    fun a_refresh_reads_the_row_even_when_the_token_still_carries_a_grant_so_a_revocation_elsewhere_shows() = runTest {
        // The token's claim is live, so the fast path says Active; a revocation made on another device
        // changes only the row. A refresh must read the row, or it would show the old grant until the token expires (#1238).
        source.grantUntil = NOW + 1_000_000
        provider.entitlement.test {
            assertEquals(Entitlement.Active, awaitItem())
            source.lastRecord = Result.success(EntitlementRecord(active = false, expiresAtEpochMs = null))
            provider.refresh()
            assertEquals(Entitlement.Inactive, awaitItem())
        }
    }

    @Test
    fun refresh_reads_again_for_a_live_collector() = runTest {
        provider.entitlement.test {
            assertEquals(Entitlement.Inactive, awaitItem())
            source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
            provider.refresh()
            assertEquals(Entitlement.Active, awaitItem())
        }
    }

    /** A clock that moves with the test's virtual time, so a grant can end while a collector is waiting. */
    private fun TestScope.virtualClock() = object : AppClock {
        override fun nowEpochMs(): Long = NOW + testScheduler.currentTime
    }

    @Test
    fun an_active_row_that_ends_reads_inactive_once_the_clock_passes_it_with_no_other_trigger() = runTest {
        val timed = SupabaseEntitlementProvider(source, virtualClock())
        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = NOW + 5_000))

        timed.entitlement.test {
            assertEquals(Entitlement.Active, awaitItem())
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(Entitlement.Inactive, awaitItem())
        }
    }

    @Test
    fun a_live_claim_that_ends_is_read_again_against_the_row_when_it_passes() = runTest {
        val timed = SupabaseEntitlementProvider(source, virtualClock())
        source.grantUntil = NOW + 3_000
        source.lastRecord = Result.success(EntitlementRecord(active = false, expiresAtEpochMs = null))

        timed.entitlement.test {
            assertEquals(Entitlement.Active, awaitItem())
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(Entitlement.Inactive, awaitItem())
        }
        assertEquals(listOf("fetch"), source.log, "the fast path cost nothing; the expiry asked the row once")
    }

    // --- After a purchase ----------------------------------------------------

    @Test
    fun after_a_purchase_the_row_is_polled_until_active_and_only_then_the_credentials_are_renewed() = runTest {
        source.records += Result.success(null)
        source.records += Result.failure(IllegalStateException("blip"))
        source.records += Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        source.grantAfterRefresh = Long.MAX_VALUE

        val result = provider.refreshAfterPurchase()

        assertEquals(Entitlement.Active, result)
        assertEquals(listOf("fetch", "fetch", "fetch", "refresh"), source.log, "renewing before the webhook lands mints a token with no claim")
        assertEquals(1_000L + 2_000L, currentTime, "backs off between reads")
        assertEquals(Entitlement.Active, current())
    }

    @Test
    fun a_webhook_that_never_lands_gives_up_within_the_budget_without_renewing() = runTest {
        val result = provider.refreshAfterPurchase()

        assertEquals(Entitlement.Unknown, result, "the purchase is real; it has not arrived yet")
        assertEquals(PurchasePolling().maxAttempts, source.log.count { it == "fetch" })
        assertTrue("refresh" !in source.log)
        assertEquals(1_000L + 2_000L + 4_000L + 8_000L * 4, currentTime, "bounded: about forty seconds")
    }

    @Test
    fun slow_requests_cannot_stretch_the_wait_past_one_deadline() = runTest {
        // #1360: the attempts and the backoff were bounded, the requests were not. Each read here takes
        // 30 s, so eight of them would run for minutes. One deadline covers the requests and the backoff.
        source.fetchDelayMs = 30_000L
        source.lastRecord = Result.success(null)

        assertEquals(Entitlement.Unknown, provider.refreshAfterPurchase(), "the row did not turn active in time")
        assertTrue(currentTime <= PurchasePolling().deadlineMs, "gave up at the deadline, at $currentTime ms")
        assertTrue(source.log.count { it == "fetch" } < PurchasePolling().maxAttempts)
    }

    @Test
    fun a_purchase_confirmed_before_the_deadline_still_renews_and_reads_as_active() = runTest {
        source.fetchDelayMs = 5_000L
        source.records += Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        source.grantAfterRefresh = NOW + 1

        assertEquals(Entitlement.Active, provider.refreshAfterPurchase())
        assertTrue(currentTime < PurchasePolling().deadlineMs)
    }

    @Test
    fun a_sign_out_while_polling_is_inactive_not_unknown() = runTest {
        source.records += Result.success(null)
        source.onFetch = { if (source.log.size == 1) source.credentials.value = null }

        assertEquals(Entitlement.Inactive, provider.refreshAfterPurchase(), "no account is left to wait for")
        assertEquals(1, source.log.count { it == "fetch" }, "no more reads once signed out")
    }

    @Test
    fun another_account_signing_in_while_polling_is_never_renewed_or_reported_for_the_purchase() = runTest {
        source.records += Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        source.grantAfterRefresh = Long.MAX_VALUE
        source.onFetch = { source.credentials.value = "user-2:token-9" }

        assertEquals(Entitlement.Unknown, provider.refreshAfterPurchase(), "the purchase was not made by this account")
        assertTrue("refresh" !in source.log, "the other account's credentials were not renewed on its behalf")
    }

    @Test
    fun another_account_signing_in_during_the_renewal_never_confirms_the_purchase() = runTest {
        source.records += Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        source.grantUntil = Long.MAX_VALUE
        // The renewal hands back whatever session is stored: here, another account's, which holds a grant of its own.
        source.onRefresh = { source.credentials.value = "user-2:token-9" }

        assertEquals(Entitlement.Unknown, provider.refreshAfterPurchase(), "the other account's grant is not this purchase")
    }

    @Test
    fun the_buyer_renewing_its_own_token_still_confirms_the_purchase() = runTest {
        source.records += Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        source.grantAfterRefresh = Long.MAX_VALUE

        assertEquals(Entitlement.Active, provider.refreshAfterPurchase(), "a new token for the same account is still the buyer")
    }

    @Test
    fun a_purchase_while_signed_out_is_inactive_at_once_without_polling() = runTest {
        source.credentials.value = null

        val result = provider.refreshAfterPurchase()

        assertEquals(Entitlement.Inactive, result, "there is no account to wait for")
        assertTrue(source.log.isEmpty())
        assertEquals(0L, currentTime)
    }

    @Test
    fun a_renewal_without_a_claim_is_unknown_not_active() = runTest {
        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        // The hook is off, or lagging: the row says yes and the new token says nothing.

        assertEquals(Entitlement.Unknown, provider.refreshAfterPurchase())
    }

    @Test
    fun a_renewal_that_fails_is_unknown() = runTest {
        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        source.refreshFailure = IllegalStateException("offline")

        assertEquals(Entitlement.Unknown, provider.refreshAfterPurchase())
    }

    @Test
    fun a_renewal_that_signs_the_account_out_is_inactive() = runTest {
        source.lastRecord = Result.success(EntitlementRecord(active = true, expiresAtEpochMs = null))
        source.refreshFailure = IllegalStateException("refresh token rejected")
        source.signOutOnRefreshFailure = true

        assertEquals(Entitlement.Inactive, provider.refreshAfterPurchase(), "no account is left to wait for")
    }

    @Test
    fun the_no_store_providers_answer_a_purchase_with_what_they_always_say() = runTest {
        assertEquals(Entitlement.Inactive, NoEntitlementProvider().refreshAfterPurchase())
        assertEquals(Entitlement.Active, AlwaysEntitledProvider().refreshAfterPurchase())
    }

    private companion object {
        const val NOW = 1_000_000L
    }
}
