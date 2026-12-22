package com.codingpit.muviss.feature.profile.data

import com.codingpit.muviss.core.billing.EntitlementProvider
import com.codingpit.muviss.core.common.flags.FeatureFlags
import com.codingpit.muviss.core.sync.AccountChangeResolution
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.OAuthRedirectTarget
import com.codingpit.muviss.core.sync.SignInFeedback
import com.codingpit.muviss.core.sync.SyncAvailability
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncCoordinator
import com.codingpit.muviss.core.sync.SyncEngine
import com.codingpit.muviss.core.sync.SyncFailureReason
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.sync.SyncSwitch
import com.codingpit.muviss.core.sync.belongsToAnotherAccountThan
import com.codingpit.muviss.feature.profile.domain.AccountChangeChoice
import com.codingpit.muviss.feature.profile.domain.AccountDeletionRequest
import com.codingpit.muviss.feature.profile.domain.AccountDeletionVerdict
import com.codingpit.muviss.feature.profile.domain.AutomaticSyncMode
import com.codingpit.muviss.feature.profile.domain.SignInFailure
import com.codingpit.muviss.feature.profile.domain.SyncAccountState
import com.codingpit.muviss.feature.profile.domain.SyncFailureKind
import com.codingpit.muviss.feature.profile.domain.SyncOutcomeSummary
import com.codingpit.muviss.feature.profile.domain.SyncProvider
import com.codingpit.muviss.feature.profile.domain.SyncRepository
import com.codingpit.muviss.feature.profile.domain.SyncStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * [SyncRepository] over `:core:sync`'s [SyncBackend]/[SyncEngine] — this is
 * the only place in the codebase where a feature depends on `:core:sync`
 * directly (allowed: it's core infra, like `:core:database`, not a peer
 * feature — ADR 0004's "peers only via `:api`" rule doesn't apply to core
 * modules). Everything above this class (the profile ViewModel) only ever
 * sees [SyncRepository]'s domain-shaped types.
 */
@Suppress("LongParameterList") // the one place `:core:sync`, `:core:billing` and the flag registry meet; each is a distinct seam
class CoreSyncRepository(
    private val availability: SyncAvailability,
    private val backend: SyncBackend,
    private val engine: SyncEngine,
    private val entitlements: EntitlementProvider,
    private val signInFeedback: SignInFeedback,
    private val redirectTarget: OAuthRedirectTarget,
    private val flags: FeatureFlags,
    private val coordinator: SyncCoordinator,
    override val automaticSyncMode: AutomaticSyncMode = platformAutomaticSyncMode(),
    private val syncSwitch: SyncSwitch = SyncSwitch.AlwaysOn,
) : SyncRepository {

    override val isAvailable: Boolean get() = availability.isConfigured()

    override val isBackgroundAvailable: Boolean get() = availability.isBackgroundAvailable()

    /**
     * Combined rather than read once, because an entitlement changes while the
     * app is open — a purchase completes, a subscription lapses, a refund
     * lands — and the sync section has to follow it without a restart.
     *
     * The session states outrank Locked (#286): an entitlement is learned
     * *through* an account — a desktop user who paid on a phone is entitled
     * only once signed in (ADR 0019) — so a signed-out user is shown sign-in,
     * never a paywall with no way past it. Locked is for a signed-in account
     * without a grant, and carries its email so signing out stays reachable.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeAccount(): Flow<SyncAccountState> = syncSwitch.enabled.flatMapLatest { on ->
        // Off, the entitlement is not even collected: learning it asks the server (#1158).
        if (isAvailable && on) observeAvailableAccount() else flowOf(SyncAccountState.Unavailable)
    }.distinctUntilChanged()

    private fun observeAvailableAccount(): Flow<SyncAccountState> = combine(
        backend.session,
        entitlements.entitlement,
        engine.observeStatus(),
    ) { session, entitlement, status ->
        when {
            // A dead session is a sign-out nobody chose. The failure it left
            // behind is what tells the two apart; an explicit sign-out clears it.
            session == null && status.lastFailure == SyncFailureReason.Unauthorised -> SyncAccountState.SessionExpired

            session == null -> SyncAccountState.SignedOut

            !entitlement.isEntitled -> SyncAccountState.Locked(session.email)

            else -> SyncAccountState.SignedIn(session.email)
        }
    }

    override fun observeAutomaticSync(): Flow<Boolean> = flags.syncAutomatically

    /**
     * The coordinator already follows the flag on its own; starting it here as
     * well is what makes a first toggle work in a host that never called
     * [SyncCoordinator.start]. Turning it on also asks for a pull straight away,
     * because the coordinator only wakes for local writes and the person has
     * just said they want the other devices' changes.
     */
    override suspend fun setAutomaticSync(enabled: Boolean) {
        flags.setSyncAutomatically(enabled)
        if (enabled) {
            coordinator.start()
            coordinator.onForeground()
        }
    }

    override fun observeSyncStatus(): Flow<SyncStatus> = combine(engine.observeStatus(), backend.session, syncSwitch.enabled) { snapshot, session, on ->
        SyncStatus(
            lastSyncedAtEpochMs = snapshot.lastSyncedAtEpochMs,
            pendingChanges = snapshot.pendingChanges,
            lastFailure = snapshot.lastFailure?.toDomain(),
            accountChanged = on && snapshot.belongsToAnotherAccountThan(session),
        )
    }.distinctUntilChanged()

    override fun observeLastSyncedAt(): Flow<Long?> = engine.observeLastSyncedAt()

    /**
     * The redirect comes from [OAuthRedirectTarget] rather than a constant
     * because desktop's is a loopback URL whose port is not known until a
     * socket is bound (ADR 0017). Reserving it is therefore a step that can
     * fail, and a failure here has to release it again: an attempt that never
     * reached the browser must not leave a port listening for a code that is
     * never coming.
     */
    override suspend fun beginSignIn(provider: SyncProvider): Result<String> = runCatching { redirectTarget.reserve() }
        .mapCatching { redirectUri -> backend.beginOAuth(provider = provider.toBackend(), redirectUri = redirectUri).getOrThrow() }
        .onFailure { redirectTarget.release() }

    override suspend fun completeSignIn(authCode: String): Result<Unit> = backend.completeOAuth(authCode).map { }

    override fun observeSignInFailure(): Flow<SignInFailure?> = signInFeedback.lastFailure.map { it?.toDomain() }

    override fun signInFailureShown() = signInFeedback.consume()

    private fun SyncProvider.toBackend(): OAuthProvider = when (this) {
        SyncProvider.GITHUB -> OAuthProvider.GITHUB
        SyncProvider.GOOGLE -> OAuthProvider.GOOGLE
    }

    override suspend fun signOut() {
        // Leaving on purpose must not read as "session expired" afterwards —
        // nor for a moment during: forgotten first, or the account flow sees
        // the session gone while the Unauthorised failure is still stored.
        engine.forgetLastFailure()
        backend.signOut()
    }

    override suspend fun syncNow(): SyncOutcomeSummary = if (isAvailable) summarise(engine.syncNow()) else SyncOutcomeSummary.Unavailable

    override suspend fun resyncEverything(): SyncOutcomeSummary = if (isAvailable) summarise(engine.resyncEverything()) else SyncOutcomeSummary.Unavailable

    override suspend fun resolveAccountChange(choice: AccountChangeChoice): SyncOutcomeSummary = if (isAvailable) summarise(engine.resolveAccountChange(choice.toEngine())) else SyncOutcomeSummary.Unavailable

    /** A library with no owner yet counts as this account's: the engine adopts it before it asks the server (ADR 0019). */
    override suspend fun accountDeletionRequest(): AccountDeletionRequest? {
        val session = if (isAvailable) backend.session.first() else null
        return session?.let {
            AccountDeletionRequest(
                accountId = it.userId,
                email = it.email,
                libraryWillBeErased = !engine.observeStatus().first().belongsToAnotherAccountThan(it),
            )
        }
    }

    // Not cancellable: leaving the screen while the request is out must not leave an account the server deleted with
    // its library still here, which is what a cancelled request that did arrive would do.
    override suspend fun deleteAccount(confirmed: AccountDeletionRequest): AccountDeletionVerdict = withContext(NonCancellable) {
        engine.deleteAccount(confirmedAccountId = confirmed.accountId).toVerdict()
    }

    private fun AccountChangeChoice.toEngine(): AccountChangeResolution = when (this) {
        AccountChangeChoice.ReplaceWithAccountLibrary -> AccountChangeResolution.DiscardLocalData
        AccountChangeChoice.AddDeviceLibraryToAccount -> AccountChangeResolution.MergeLocalDataIntoAccount
    }

    private fun SyncFailureReason.toDomain(): SyncFailureKind = when (this) {
        SyncFailureReason.Offline -> SyncFailureKind.Offline
        SyncFailureReason.Unauthorised -> SyncFailureKind.Unauthorised
        SyncFailureReason.Server -> SyncFailureKind.Server
        SyncFailureReason.Unknown -> SyncFailureKind.Unknown
    }

    private fun com.codingpit.muviss.core.sync.SignInFailure.toDomain(): SignInFailure = when (this) {
        com.codingpit.muviss.core.sync.SignInFailure.Generic -> SignInFailure.Generic
        is com.codingpit.muviss.core.sync.SignInFailure.TimedOut -> SignInFailure.TimedOut(minutes)
        com.codingpit.muviss.core.sync.SignInFailure.NoCode -> SignInFailure.NoCode
        is com.codingpit.muviss.core.sync.SignInFailure.Declined -> SignInFailure.Declined(reason)
    }

    private fun summarise(outcome: SyncOutcome): SyncOutcomeSummary = when (outcome) {
        SyncOutcome.NotSignedIn -> SyncOutcomeSummary.NotSignedIn

        // Only an automatic trigger is ever refused for being switched off,
        // and none of them comes through here.
        SyncOutcome.Disabled -> SyncOutcomeSummary.Unavailable

        SyncOutcome.NotEntitled -> SyncOutcomeSummary.NotEntitled

        is SyncOutcome.Success -> SyncOutcomeSummary.Success(outcome.syncedAtEpochMs)

        is SyncOutcome.Failed -> SyncOutcomeSummary.Failed(outcome.reason.toDomain())

        // Nothing moved. The Profile screen asks which library to keep and
        // answers through [resolveAccountChange]; until then every trigger,
        // automatic or not, keeps landing here rather than silently syncing
        // one person's library into another's.
        is SyncOutcome.AccountChanged -> SyncOutcomeSummary.AccountChanged
    }
}
