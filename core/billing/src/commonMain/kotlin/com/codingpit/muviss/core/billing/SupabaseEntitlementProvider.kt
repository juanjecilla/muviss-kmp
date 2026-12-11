@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.billing

import com.codingpit.muviss.core.common.AppClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * The entitlement as the Supabase project knows it (ADR 0019): the mirror of
 * the store's answer that the RevenueCat webhook writes into
 * `public.entitlement`, and the `sync_until` claim the token hook stamps from
 * it. This is what lets a device that never sells — desktop — know that its
 * user paid on a phone, and it is the same answer the server's own policies
 * enforce, so the client gate and the server gate cannot disagree for long.
 *
 * Reached through an [EntitlementSource] the app shell builds over the sync
 * backend, never over a client of its own; see that interface for why.
 *
 * **Reading it.** The token's claim first, because it costs nothing: live
 * credentials that carry a live claim are [Entitlement.Active] without a
 * request. Otherwise the server's row decides — active, and no end or an end
 * in the future. A row that says yes while the credentials say no is a grant
 * the credentials predate (a purchase, or a renewal on another device); that
 * still reads [Entitlement.Active], and the sync engine renews the credentials
 * before a cycle touches anything. A read that fails is [Entitlement.Unknown]: not a grant
 * (fail closed), and not a "no" either.
 *
 * Signed out is [Entitlement.Inactive]: there is no account to hold a grant.
 */
class SupabaseEntitlementProvider(
    private val source: EntitlementSource,
    private val clock: AppClock,
    private val purchasePolling: PurchasePolling = PurchasePolling(),
) : EntitlementProvider {

    private val rechecks = MutableStateFlow(0)

    /** The last [rechecks] value a collection has answered. A newer one is a [refresh], which must read the row, not the token. */
    private var answeredRechecks = 0

    /**
     * Latest, not map: a sign-out (or any new credentials) cancels a read still in flight for the old ones,
     * which could otherwise land afterwards and report the signed-out account as Active.
     *
     * An Active reading that knows when it ends waits for that moment and reads again, so a grant that
     * lapses while a collector is open (the Profile screen) reads Locked without a credentials change, a
     * refresh or a foreground (#1324). The wait is cancelled the same way a read is.
     */
    override val entitlement: Flow<Entitlement> = combine(source.credentials.distinctUntilChanged(), rechecks) { credentials, recheck -> credentials to recheck }
        .transformLatest { (credentials, recheck) ->
            if (credentials == null) {
                emit(Entitlement.Inactive)
                return@transformLatest
            }
            // A refresh asks the row, because the token's claim can outlive a revocation made on another device (#1238).
            var readRow = recheck != answeredRechecks
            answeredRechecks = recheck
            while (true) {
                val reading = evaluate(readRow)
                readRow = false
                emit(reading.entitlement)
                val endsAt = reading.endsAtEpochMs ?: return@transformLatest
                delay(endsAt - clock.nowEpochMs())
            }
        }
        .distinctUntilChanged()

    /** Re-reads, for every collector, on demand (the paywall opening). */
    override suspend fun refresh() {
        rechecks.update { it + 1 }
    }

    /**
     * After a store purchase: polls the server's row, backing off, until it
     * turns active — and **only then** renews the credentials, so the new token
     * carries `sync_until`. Renewing first would mint a token before the
     * webhook has landed, which carries no claim and stays that way for an
     * hour (ADR 0019).
     *
     * [Entitlement.Active] once the renewed credentials carry a live claim;
     * [Entitlement.Unknown] if the row never turned active within
     * [PurchasePolling]'s budget, or the renewal did not produce a claim — the
     * purchase is real and will arrive, it just has not yet — or when another
     * account signed in while it polled or renewed; and
     * [Entitlement.Inactive] only when there is no account to wait for.
     */
    override suspend fun refreshAfterPurchase(): Entitlement {
        // Signed out, every read fails for want of a session and would look like a row not there yet.
        // The account that bought: if another signs in while this polls or renews, its row and its grant
        // say nothing about this purchase. Bound by account id, not credentials, so the same account
        // renewing its token is still the buyer.
        val buyer = source.account.first() ?: return Entitlement.Inactive
        // One deadline over the reads, the backoff and the renewal (#1360): the attempts bound the count, not the time.
        val confirmed = withTimeoutOrNull(purchasePolling.deadlineMs) { awaitPurchase(buyer) }
        return confirmed ?: if (source.account.first() == null) Entitlement.Inactive else Entitlement.Unknown
    }

    /** Polls until the row is active and the renewal has been read, or null once the attempts run out. */
    private suspend fun awaitPurchase(buyer: String): Entitlement? {
        var wait = purchasePolling.initialDelayMs
        repeat(purchasePolling.maxAttempts) { attempt ->
            if (attempt > 0) {
                delay(wait)
                wait = minOf(wait * 2, purchasePolling.maxDelayMs)
            }
            // Signed out meanwhile, every later read fails for want of a session and would look like
            // a row not there yet.
            stillTheBuyer(buyer)?.let { return it }
            val record = source.fetchRecord().getOrElse { failure ->
                if (failure is CancellationException) throw failure
                null
            }
            stillTheBuyer(buyer)?.let { return it }
            if (record?.isActiveAt(clock.nowEpochMs()) == true) return renewAndRead(buyer)
        }
        return null
    }

    /** Null while [buyer] is still the signed-in account; otherwise what to answer instead. */
    private suspend fun stillTheBuyer(buyer: String): Entitlement? = when (source.account.first()) {
        buyer -> null
        null -> Entitlement.Inactive
        else -> Entitlement.Unknown
    }

    private suspend fun renewAndRead(buyer: String): Entitlement {
        val renewed = source.refreshCredentials()
        renewed.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        refresh()
        // A rejected refresh token signs the account out; with no account left, there is nothing to wait for.
        // A renewal returns whatever session is stored, so another account signing in during it would
        // otherwise lend this purchase its own grant: the buyer is checked on both sides of the read.
        stillTheBuyer(buyer)?.let { return it }
        val granted = renewed.isSuccess && grantIsLive()
        stillTheBuyer(buyer)?.let { return it }
        return if (granted) Entitlement.Active else Entitlement.Unknown
    }

    /** A reading, and when an Active one stops being true, if it ever does (null for no end, or for a reading that is not Active). */
    private class Reading(val entitlement: Entitlement, val endsAtEpochMs: Long? = null)

    private suspend fun evaluate(readRow: Boolean = false): Reading {
        val now = clock.nowEpochMs()
        if (!readRow) source.credentialsGrantUntil()?.takeIf { it > now }?.let { return Reading(Entitlement.Active, endsAtEpochMs = it) }
        val record = source.fetchRecord().getOrElse { failure ->
            if (failure is CancellationException) throw failure
            return Reading(Entitlement.Unknown)
        }
        return if (record?.isActiveAt(now) == true) {
            Reading(Entitlement.Active, endsAtEpochMs = record.expiresAtEpochMs)
        } else {
            Reading(Entitlement.Inactive)
        }
    }

    private suspend fun grantIsLive(): Boolean = source.credentialsGrantUntil()?.let { it > clock.nowEpochMs() } ?: false
}

/**
 * How long [SupabaseEntitlementProvider.refreshAfterPurchase] waits for the
 * webhook. The defaults read the row 8 times, waiting 1, 2, 4, 8, 8, 8 and 8 s
 * in between: 39 s of backoff alone, which covers RevenueCat's usual delivery
 * with room to spare. The deadline is 60 s, so the reads' own time does not cut the last attempt short, and a
 * paywall never spins for minutes over a delivery that has failed.
 */
data class PurchasePolling(
    val initialDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 8_000L,
    val maxAttempts: Int = 8,
    /** The whole wait, requests and renewal included: past it the answer is [Entitlement.Unknown], whatever the server is doing. */
    val deadlineMs: Long = 60_000L,
)
