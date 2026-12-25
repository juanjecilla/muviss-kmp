package com.codingpit.muviss.core.billing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The store SDK's side of billing: who the store knows the buyer as, and restoring what they bought.
 *
 * It is **not** where entitlement comes from. The server decides that (ADR 0019): the store SDK only
 * sells, and the purchase reaches [EntitlementProvider] through the webhook, the `entitlement` row and a
 * fresh token. So this seam has no `isEntitled` and no customer info on purpose; a second path to the
 * same answer is what ADR 0019 rejected.
 *
 * Purchases themselves happen inside the store SDK's own paywall, which the profile feature presents.
 * What it needs from here is the identity (so the sale is booked to the account the server mirrors) and
 * restore.
 *
 * `purchases-kmp` publishes no web artifact, so no implementation of this can live in `commonMain`
 * beyond [NoPurchaseGateway] and the vendor-free state machine in [ConfiguredOncePurchaseGateway].
 */
interface PurchaseGateway {
    /** Whether this build can sell at all: a store SDK key is compiled in on a platform that has the SDK. */
    val isAvailable: Boolean

    /**
     * Whether the SDK is started and holds a user. The store's own paywall may only be shown while this is
     * true: it needs a configured SDK, and a purchase before there is an identity would belong to nobody.
     */
    val loggedIn: StateFlow<Boolean>

    /**
     * Books purchases to [appUserId], the Supabase user id. Configures the SDK on first use, so a build
     * or a session that never signs in never starts it. A second call with the same id changes nothing.
     */
    suspend fun logIn(appUserId: String): Result<Unit>

    /** Forgets the identity. A no-op, and a success, when the SDK was never configured. */
    suspend fun logOut(): Result<Unit>

    /** Re-reads the store's purchases for the current identity. Fails if nobody is logged in. */
    suspend fun restore(): Result<Unit>
}

/** Where there is nothing to sell: no key, or a platform without the SDK (desktop, web). */
object NoPurchaseGateway : PurchaseGateway {
    override val isAvailable: Boolean = false

    override val loggedIn: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    override suspend fun logIn(appUserId: String): Result<Unit> = Result.success(Unit)

    override suspend fun logOut(): Result<Unit> = Result.success(Unit)

    override suspend fun restore(): Result<Unit> = Result.failure(IllegalStateException("No store SDK on this build"))
}

/** What the vendor SDK is asked to do. A platform adapter implements this over `purchases-kmp`. */
interface PurchasesSdk {
    /** Starts the SDK for [appUserId]. Called once per process, before any other member. */
    fun configure(apiKey: String, appUserId: String)

    suspend fun logIn(appUserId: String)

    suspend fun logOut()

    suspend fun restore()
}

/**
 * The rules over a [PurchasesSdk], kept apart from the SDK so they are testable on every target:
 * start the SDK once and never before there is a user, skip a login that changes nothing, and
 * serialise calls so a sign-out cannot overtake the sign-in before it.
 *
 * After [logOut] the SDK is left holding an anonymous id of its own. Nothing is sold in that state:
 * the paywall is reachable only while signed in to sync, so an anonymous buyer cannot occur.
 */
class ConfiguredOncePurchaseGateway(
    private val apiKey: String,
    private val sdk: PurchasesSdk,
) : PurchaseGateway {
    private val lock = Mutex()
    private var configured = false
    private var currentUser: String? = null
    private val loggedInState = MutableStateFlow(false)

    override val isAvailable: Boolean = apiKey.isNotBlank()

    override val loggedIn: StateFlow<Boolean> = loggedInState.asStateFlow()

    override suspend fun logIn(appUserId: String): Result<Unit> = guarded {
        when {
            !configured -> {
                sdk.configure(apiKey, appUserId)
                configured = true
            }

            currentUser == appUserId -> Unit

            else -> sdk.logIn(appUserId)
        }
        currentUser = appUserId
        loggedInState.value = true
    }

    override suspend fun logOut(): Result<Unit> = if (!isAvailable) {
        Result.success(Unit)
    } else {
        guarded {
            if (configured && currentUser != null) {
                sdk.logOut()
                currentUser = null
                loggedInState.value = false
            }
        }
    }

    override suspend fun restore(): Result<Unit> = guarded {
        check(configured && currentUser != null) { "Not logged in" }
        sdk.restore()
    }

    private suspend fun guarded(block: suspend () -> Unit): Result<Unit> {
        if (!isAvailable) return Result.failure(IllegalStateException("No store SDK key in this build"))
        return lock.withLock {
            try {
                block()
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Result.failure(e)
            }
        }
    }
}
