package com.codingpit.muviss.feature.profile.domain

import kotlinx.coroutines.flow.Flow

/**
 * Domain-owned contract for the sync feature (EPIC 9). The implementation
 * (`feature/profile/data`'s `CoreSyncRepository`) delegates to `:core:sync`'s
 * `SyncBackend`/`SyncEngine`, kept behind this interface for the same reason
 * every other repository in this codebase hides its data-layer
 * implementation from the domain contract (ADR 0004).
 *
 * Auth here is OAuth only ([beginSignIn] / [completeSignIn]) — see
 * [SyncAccountState.SignedIn]'s KDoc for why anonymous sign-in isn't exposed
 * at this layer, and ADR 0014 for why the email one-time-code flow this
 * replaced could not be made to work.
 */
interface SyncRepository {
    /** False when no Supabase keys are configured for this build — the UI should hide the entry point entirely rather than call anything else here. */
    val isAvailable: Boolean

    /**
     * False when this build does not ship automatic sync (`SYNC_BACKGROUND_ENABLED`
     * unset): the switch is not rendered at all, the same rule [isAvailable] follows.
     */
    val isBackgroundAvailable: Boolean

    /** How automatic sync happens on this platform, for the switch's description. */
    val automaticSyncMode: AutomaticSyncMode

    fun observeAccount(): Flow<SyncAccountState>

    /** The per-device "sync automatically" switch. Off by default. */
    fun observeAutomaticSync(): Flow<Boolean>

    /** Stores the switch. Turning it on also starts watching for local changes and asks for a sync now. */
    suspend fun setAutomaticSync(enabled: Boolean)

    fun observeSyncStatus(): Flow<SyncStatus>

    fun observeLastSyncedAt(): Flow<Long?>

    /**
     * Starts sign-in and returns the URL the caller must open in a browser.
     *
     * The domain deliberately stops at "here is a URL": opening it is a
     * platform concern (a browser on Android, nothing at all on the targets
     * that cannot come back), and the result arrives out-of-band as a
     * redirect rather than as this call's return value.
     */
    suspend fun beginSignIn(provider: SyncProvider): Result<String>

    /** Completes sign-in from the `code` carried by a [beginSignIn] redirect. */
    suspend fun completeSignIn(authCode: String): Result<Unit>

    /**
     * Why the last sign-in attempt failed, or null.
     *
     * A stream rather than [completeSignIn]'s return value because the two can
     * happen in different places: the redirect is redeemed at app scope, which
     * may be while no profile screen exists (ADR 0014). Cleared through
     * [signInFailureShown] once displayed.
     */
    fun observeSignInFailure(): Flow<SignInFailure?>

    fun signInFailureShown()

    suspend fun signOut()

    /** Runs one push+pull cycle. */
    suspend fun syncNow(): SyncOutcomeSummary

    /** Forgets where every pull stopped, sends the whole library again and pulls it all: the repair path. Slow in proportion to the library. */
    suspend fun resyncEverything(): SyncOutcomeSummary

    /**
     * Answers a [SyncOutcomeSummary.AccountChanged] with the person's [choice],
     * then syncs. Both choices make the signed-in account the owner and start
     * every pull from the beginning; nothing is pushed before this is called.
     */
    suspend fun resolveAccountChange(choice: AccountChangeChoice): SyncOutcomeSummary

    /** What deleting the signed-in account would do, to be confirmed first, or null when nobody is signed in. Changes nothing. */
    suspend fun accountDeletionRequest(): AccountDeletionRequest?

    /**
     * Deletes the account in [confirmed] and what the server holds for it, then erases this device's library if it
     * is that account's. Irreversible, and not stopped by the caller going away once it has started.
     */
    suspend fun deleteAccount(confirmed: AccountDeletionRequest): AccountDeletionVerdict
}
