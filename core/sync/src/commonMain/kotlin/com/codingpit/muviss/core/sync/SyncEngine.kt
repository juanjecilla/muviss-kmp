package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOne
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.widget.AppWidgets
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** The outcome of one [SyncEngine.syncNow] run. */
sealed interface SyncOutcome {
    /** No [SyncBackend] session exists — sync was skipped, not attempted. Not an error: this is the default, pre-sign-in state. */
    data object NotSignedIn : SyncOutcome

    /**
     * [EntitlementGate] said no — sync was skipped, not attempted, and not an
     * error either. Distinct from [NotSignedIn] because the two need opposite
     * things from the user: one a sign-in, the other a purchase.
     */
    data object NotEntitled : SyncOutcome

    /**
     * The signed-in account is not the one this device's library belongs to
     * ([previousAccountId]). Nothing was pushed or pulled: sending one person's
     * library into another's account, or merging two, is not a decision the
     * engine makes on its own. The caller decides and answers with
     * [SyncEngine.resolveAccountChange].
     */
    data class AccountChanged(val previousAccountId: String, val currentAccountId: String) : SyncOutcome

    data class Success(val pushedCount: Int, val pulledCount: Int, val syncedAtEpochMs: Long) : SyncOutcome

    /**
     * An automatic trigger asked, and the build or the user's "sync automatically"
     * switch said no ([AutoSyncPolicy]). Nothing was attempted. Never returned
     * for [SyncTrigger.Manual].
     */
    data object Disabled : SyncOutcome

    /**
     * The cycle ran and failed. [reason] is what a screen keys its copy off;
     * [detail] is the exception text, for a log — it is never shown to a person,
     * because it is whatever a socket or a proxy happened to say.
     */
    data class Failed(val reason: SyncFailureReason, val detail: String) : SyncOutcome
}

/** What to do with a library that belongs to a different account than the one now signed in. See [SyncEngine.resolveAccountChange]. */
enum class AccountChangeResolution {
    /** Delete this device's library and take the new account's. The safe default: nothing of the previous person survives on the device. */
    DiscardLocalData,

    /** Keep this device's library and merge it into the new account, as if it had always been theirs. */
    MergeLocalDataIntoAccount,
}

/**
 * Replays local dirty rows to [backend] and merges remote changes back in —
 * the concrete implementation of the "SyncEngine" abstraction CONTEXT.md and
 * ADR 0002 named before any backend existed. See ADR 0009 for the full
 * design, ADR 0020 for what changed in EPIC 39, and docs/SYNC.md for the
 * schema/RLS this expects server-side.
 *
 * **Order**: push local dirty rows first, then pull. A push is safe to
 * attempt unconditionally (never gated on first reading the remote value)
 * because the backend's own last-write-wins guard — a Postgres trigger, see
 * docs/SYNC.md — silently discards a push whose `updated_at_epoch_ms` is
 * older than what's already stored, rather than this engine needing to
 * read-before-write. The pull side applies the same rule client-side (see
 * [RemoteApplier]), so tombstones (`deleted = true`) propagate exactly like
 * any other field and a stale delete/undelete can never resurrect a newer
 * local write, or vice versa.
 *
 * **Except on joining.** The first cycle after an account becomes the
 * library's owner reads the account's titles before it pushes, so that a value
 * nobody set on one side does not erase one set on the other: see
 * [AccountJoinMerge] (#1677).
 *
 * **Whose data this is.** `syncState.ownerAccountId` records the account the
 * local library belongs to. The first sync from a database with no owner
 * adopts the signed-in account and puts every local row on the change-log —
 * which is also the one full reconcile an upgraded install needs. A different
 * account than the recorded one stops the cycle with
 * [SyncOutcome.AccountChanged] until [resolveAccountChange] says what to do.
 *
 * Conflict granularity is the whole row, not per-field (joining excepted) — simple and
 * predictable, matching CONTEXT.md's "episode ticks are idempotent
 * booleans" note (no merge needed there beyond LWW) and accepted as a
 * known, documented limitation for the richer rows (ADR 0009).
 */
@Suppress("LongParameterList") // a composition root for one service: the optional ones default to "off" so callers name only what they use
class SyncEngine(
    private val backend: SyncBackend,
    private val database: MuvissDatabase,
    private val dispatchers: AppDispatchers,
    private val clock: AppClock,
    private val entitlementGate: EntitlementGate = EntitlementGate.AlwaysEntitled,
    private val widgetRefresher: WidgetRefresher = AppWidgets,
    private val automatic: AutomaticSyncSettings = AutomaticSyncSettings(),
    private val titleRefresher: TitleRefresher = NoOpTitleRefresher,
    private val localDataEraser: AccountLocalDataEraser = UnboundAccountLocalDataEraser,
    private val syncSwitch: SyncSwitch = SyncSwitch.AlwaysOn,
) : SyncRunner,
    SyncIdleLock {
    private val availability get() = automatic.availability
    private val syncAutomatically get() = automatic.switch

    private val changeLog = LocalChangeLog(database)
    private val applier = RemoteApplier(database, clock)
    private val joinMerge = AccountJoinMerge(database)

    /**
     * One cycle at a time. Two callers can otherwise overlap — `MuvissApp`'s
     * `AutoSyncOnForeground` fires on every `ON_START` while the profile
     * screen's "Sync now" button is a tap away — and interleaving them would
     * push and pull the same rows twice over. The second caller waits rather
     * than returning early, so a manual tap still reflects everything the user
     * just did.
     *
     * The mutex serialises *syncs*, not *writes*: the user can still edit a
     * row while a cycle is in flight. That is what the conditional
     * `clearDirty` is for.
     */
    private val syncMutex = Mutex()

    /**
     * Marks the coroutine that holds [syncMutex] for [deleteAccount]. Its erasure
     * is Settings' "Delete all data", which takes [runIdle] itself (#645); a
     * [Mutex] is not reentrant, so without this the erasure waited on its own
     * caller for good. One instance per engine, compared by identity: another
     * engine's marker, or a coroutine outside the deletion, still waits.
     */
    private val deletionHoldsLock = HeldSyncLock()

    /** The last time [syncNow] completed a full cycle, or null if it never has. Backs the profile screen's "last synced" label. */
    fun observeLastSyncedAt(): Flow<Long?> = database.appSettingsQueries.selectSettings()
        .asFlow()
        .mapToOneOrNull(dispatchers.io)
        .map { it?.lastSyncedAtEpochMs }

    private val lastFinished = MutableStateFlow<Long?>(null)

    override val lastFinishedAtEpochMs: Long? get() = lastFinished.value

    /** Waits for the cycle in flight, then holds [syncMutex] so no cycle starts until [block] returns. */
    override suspend fun runIdle(block: suspend () -> Unit) {
        if (currentCoroutineContext()[HeldSyncLock] === deletionHoldsLock) return block()
        syncMutex.withLock { block() }
    }

    /** A manual sync: what the "Sync now" button and the end of sign-in ask for. */
    suspend fun syncNow(): SyncOutcome = syncNow(SyncTrigger.Manual)

    /**
     * Runs one cycle for [trigger], if [AutoSyncPolicy] allows it — the one
     * place the automatic-sync switch, the build flag, the session and the
     * entitlement are all enforced (ADR 0018, ADR 0021). Every automatic
     * trigger that fails the policy returns [SyncOutcome.Disabled] (or
     * [SyncOutcome.NotSignedIn] / [SyncOutcome.NotEntitled]) having touched
     * neither the database nor the network.
     */
    override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome = serialised(trigger) { userId -> guarded(userId) { syncCycle(userId) } }

    /**
     * Where the last attempt stands, for the Profile status line: when this
     * device last synced, whether the last attempt failed and why, and how many
     * local changes are waiting to be sent.
     */
    fun observeStatus(): Flow<SyncStatusSnapshot> = combine(
        database.syncStateQueries.selectState().asFlow().mapToOneOrNull(dispatchers.io),
        observeLastSyncedAt(),
        observePendingChanges(),
    ) { state, lastSyncedAt, pending ->
        val failed = state?.lastOutcome == OUTCOME_FAILED
        SyncStatusSnapshot(
            lastSyncedAtEpochMs = lastSyncedAt,
            ownerAccountId = state?.ownerAccountId,
            lastAttemptAtEpochMs = state?.lastAttemptAtEpochMs,
            lastAttemptFailed = failed,
            lastFailure = if (failed) SyncFailureReason.fromStored(state.lastError) ?: SyncFailureReason.Unknown else null,
            consecutiveFailures = state?.consecutiveFailures?.toInt() ?: 0,
            pendingChanges = pending,
        )
    }.distinctUntilChanged()

    /** How many local rows are waiting to be sent, across all synced tables. */
    fun observePendingChanges(): Flow<Long> = database.syncStateQueries.countDirtyRows().asFlow().mapToOne(dispatchers.io).distinctUntilChanged()

    /** Forgets the last failure. Called on an explicit sign-out, so a "session expired" notice does not outlive the choice to leave. */
    suspend fun forgetLastFailure() = withContext(dispatchers.io) {
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.clearFailure()
    }

    /**
     * Answers a [SyncOutcome.AccountChanged] and then syncs. A no-op resolution
     * if the owner is not actually different by now (another caller resolved it
     * first), so it is safe to call twice.
     *
     * Bound to the account signed in when this is called: if another one signs
     * in before it runs, the choice is not applied and the answer is
     * [SyncOutcome.AccountChanged] again. Like a cycle, it checks the grant
     * (renewing credentials close to expiry) before Discard or Merge touches
     * the library.
     */
    suspend fun resolveAccountChange(resolution: AccountChangeResolution): SyncOutcome = serialised(SyncTrigger.Manual, boundToCaller = true) { userId ->
        guarded(userId) {
            // Before either choice touches the library: Discard erases it and Merge marks it all for
            // upload, and neither may happen for a cycle the server will refuse (ADR 0019).
            if (!serverWillAcceptSync(userId)) return@guarded sessionMovedFrom(userId) ?: SyncOutcome.NotEntitled
            // Asked again after the renewal, which can wait on the network: Discard erases the library and
            // Merge marks it all for upload, and neither may follow a switch turned off meanwhile (#1158).
            if (!syncSwitch.isOn()) return@guarded SyncOutcome.Disabled
            sessionMovedFrom(userId)?.let { return@guarded it }
            val owner = currentOwner()
            if (owner != null && owner != userId) {
                when (resolution) {
                    AccountChangeResolution.DiscardLocalData -> discardLocalData(userId)
                    AccountChangeResolution.MergeLocalDataIntoAccount -> adoptAccount(userId)
                }
            }
            syncCycle(userId)
        }
    }

    /**
     * The repair path: forgets where every pull stopped, puts every local row
     * back on the change-log, then runs a normal cycle — a full pull, a full
     * push and a full reconciliation. It is also the fallback if the server's
     * sequence ever leaves a gap an incremental pull cannot see (ADR 0020).
     * Idempotent, and slow in proportion to the library.
     */
    suspend fun resyncEverything(): SyncOutcome = serialised(SyncTrigger.Manual) { userId ->
        guarded(userId) {
            syncCycle(userId) {
                database.transaction {
                    changeLog.markAllDirty()
                    changeLog.resetCursors()
                }
            }
        }
    }

    /** Gates, then runs [block] with the signed-in account's id, one cycle at a time. */
    private suspend fun serialised(
        trigger: SyncTrigger,
        boundToCaller: Boolean = false,
        block: suspend (userId: String) -> SyncOutcome,
    ): SyncOutcome {
        // Read on the caller's side, before the dispatch: a resolution is bound to the account that
        // asked, and another one can sign in while the body waits to run.
        val session = backend.session.first()
        return withContext(dispatchers.io) { gateAndRun(trigger, session, boundToCaller, block) }
    }

    private suspend fun gateAndRun(
        trigger: SyncTrigger,
        session: SyncSession?,
        boundToCaller: Boolean,
        block: suspend (userId: String) -> SyncOutcome,
    ): SyncOutcome {
        // The remote switch outranks every trigger, [SyncTrigger.Manual] included (#1158).
        if (!syncSwitch.isOn()) return SyncOutcome.Disabled
        val available = availability.isBackgroundAvailable()
        val switchOn = trigger.isAutomatic && available && syncAutomatically.first()
        // The entitlement gate can be a store lookup, so it is only asked once
        // an automatic trigger has got past the build flag and the switch.
        val mayAsk = !trigger.isAutomatic || switchOn
        val decision = AutoSyncPolicy.decide(
            trigger = trigger,
            backgroundAvailable = available,
            switchOn = switchOn,
            signedIn = session != null,
            entitled = mayAsk && session != null && entitlementGate.isEntitled(),
        )
        return when (decision) {
            SyncDecision.Disabled -> SyncOutcome.Disabled

            SyncDecision.NotSignedIn -> SyncOutcome.NotSignedIn

            SyncDecision.NotEntitled -> SyncOutcome.NotEntitled

            SyncDecision.Run -> syncMutex.withLock {
                // Asked again after the wait: an automatic run queued behind a
                // long manual sync must not go ahead if the switch was turned
                // off meanwhile.
                if (!syncSwitch.isOn() || (trigger.isAutomatic && !syncAutomatically.first())) {
                    SyncOutcome.Disabled
                } else {
                    // The session read above is stale if the wait was for Delete all data, which
                    // signs out under this lock (#678). Read it again now the lock is held.
                    val current = backend.session.first() ?: return@withLock SyncOutcome.NotSignedIn
                    // A choice the person made for one account (resolving an account change) must not
                    // be applied to another that signed in while it waited for the lock.
                    if (boundToCaller && current.userId != session?.userId) {
                        return@withLock SyncOutcome.AccountChanged(previousAccountId = currentOwner() ?: current.userId, currentAccountId = current.userId)
                    }
                    // A cycle the remote switch stopped did not finish: stamping it would make the coordinator
                    // skip the next foreground run if the switch comes back on within its window.
                    block(current.userId).also { if (it != SyncOutcome.Disabled) lastFinished.value = clock.nowEpochMs() }
                }
            }
        }
    }

    /**
     * Turns a failure into [SyncOutcome.Failed] and records it — but never a
     * cancellation. A [CancellationException] is how a coroutine is told to
     * stop, so swallowing it into a "failed" result both lies to the caller
     * and counts a user backing out as a sync failure.
     */
    private suspend fun guarded(userId: String, block: suspend () -> SyncOutcome): SyncOutcome = runCatching { block() }.getOrElse { failure ->
        if (failure is CancellationException) throw failure
        // The backend sent nothing for another account (#1313): the cycle stops here, as a sign-in found before it started would.
        if (failure is SyncAccountChangedException) {
            return@getOrElse failure.currentAccountId?.let { SyncOutcome.AccountChanged(previousAccountId = failure.expectedAccountId, currentAccountId = it) } ?: SyncOutcome.NotSignedIn
        }
        // A refused push is the paywall only when the credentials that made it
        // carry no live grant (ADR 0019). The same refusal answers a write the
        // policy forbids for any other reason — a forged co-watch row is the
        // known one — and that stays a failure.
        if (failure.isSyncWriteRefusal() && !credentialsGrantSync(userId)) return@getOrElse SyncOutcome.NotEntitled
        val reason = SyncFailureReason.classify(failure)
        val detail = failure.message ?: failure::class.simpleName ?: "Sync failed"
        recordFailure(reason, detail)
        SyncOutcome.Failed(reason, detail)
    }

    private suspend fun syncCycle(userId: String, beforePush: suspend () -> Unit = {}): SyncOutcome {
        // Before anything, including adopting the account: a server that will
        // refuse every push and answer every pull with nothing must not be
        // talked to as though it were syncing (ADR 0019).
        if (!serverWillAcceptSync(userId)) return sessionMovedFrom(userId) ?: SyncOutcome.NotEntitled
        // Asked again after the renewal, which can wait on the network: nothing is adopted or pushed once
        // the switch is off (#1158).
        if (!syncSwitch.isOn()) return SyncOutcome.Disabled
        sessionMovedFrom(userId)?.let { return it }
        database.syncStateQueries.ensureRow()
        val owner = currentOwner()
        when {
            owner == null -> adoptAccount(userId)
            owner != userId -> return SyncOutcome.AccountChanged(previousAccountId = owner, currentAccountId = userId)
        }
        if (changeLog.isJoinPending()) finishJoining(userId)?.let { return it }
        beforePush()
        database.appSettingsQueries.ensureRow()

        val pushed = changeLog.pushDirty { backend.push(it, accountId = userId) }
        // Asked again before the pull: the switch can turn off while the push is in flight (#1158).
        // What was pushed stays pushed. The engine does not ask the switch between pages (#1360), but
        // a pull can still stop part-way: a failure, or the coordinator cancelling a change-triggered run when
        // automatic sync turns off (ADR 0021). Foreground, resume and timer runs are not cancelled by it.
        // Its cursors are not saved, so the next completed pull re-applies those pages and reconciles them.
        if (!syncSwitch.isOn()) return SyncOutcome.Disabled

        var cursors = changeLog.loadCursors()
        val now = clock.nowEpochMs()
        // The bound on the sequence-gap risk (ADR 0020): a commit that lands
        // out of order can hide a row from an incremental pull, so once a week
        // this device pulls from the beginning.
        if (cursors.isNotEmpty() && FullPullSchedule.isDue(changeLog.lastFullPullAt(), now)) {
            changeLog.resetCursors()
            cursors = emptyMap()
        }
        val fullPull = cursors.isEmpty()
        val advanced = cursors.toMutableMap()
        val touched = mutableSetOf<String>()
        var pulled = 0
        backend.pull(cursors, accountId = userId) { page ->
            pulled += page.changes.size
            touched += applier.applyPage(page)
            advanced[page.table] = page.cursor
        }.getOrThrow()
        // Cursors move only now — after every table drained and reconciled, in
        // that last transaction. A pull that fails anywhere leaves all six where
        // they were, and the retry re-applies the same rows to the same result.
        applier.reconcile(touched) {
            changeLog.saveCursors(advanced)
            if (fullPull) changeLog.recordFullPull(now)
        }
        if (pulled > 0) refreshWidgets()
        if (touched.isNotEmpty()) refreshTitles(touched)

        // The grant can lapse mid-cycle — a 401 renewal mid-pull mints a token
        // without the claim — and an unentitled pull is `200 []`, which looks
        // exactly like "nothing new". Whatever pages did arrive were real and
        // stay applied; what must not happen is "last synced" advancing over
        // a pull that could not see anything. Not renewed first: a renewal now
        // could grant again and hide that the pages above were read without one.
        // Read for the cycle's account, and only after checking the stored session is still it: a sign-in during
        // the pull must not have the grant of the account that signed in judged, nor a success recorded for this one.
        sessionMovedFrom(userId)?.let { return it }
        if (!credentialsGrantSync(userId)) return SyncOutcome.NotEntitled

        // "Last synced" answers "when did this device last complete a cycle",
        // and must advance even when the pull came back empty.
        val finishedAt = clock.nowEpochMs()
        database.appSettingsQueries.updateLastSyncedAt(finishedAt)
        database.syncStateQueries.recordSuccess(finishedAt)
        return SyncOutcome.Success(pushedCount = pushed, pulledCount = pulled, syncedAtEpochMs = finishedAt)
    }

    /** Whether the session's credentials carry a grant the server will still honour now. Local; no network. */
    private suspend fun credentialsExpireSoon(): Boolean = backend.session.first()?.expiresAtEpochMs?.let { clock.nowEpochMs() >= it - RENEW_BEFORE_EXPIRY_MS } ?: false

    private suspend fun credentialsGrantSync(userId: String): Boolean = backend.syncGrantedUntil(userId)?.let { it > clock.nowEpochMs() } ?: false

    /**
     * Null while the session still belongs to [userId], the account this cycle started for. A renewal
     * returns whatever session is stored, so a sign-in during it hands the cycle another account's
     * credentials: the cycle stops there, before an owner check, a discard, a merge or a push.
     */
    private suspend fun sessionMovedFrom(userId: String): SyncOutcome? {
        val current = backend.session.first()?.userId ?: return SyncOutcome.NotSignedIn
        if (current == userId) return null
        return SyncOutcome.AccountChanged(previousAccountId = currentOwner() ?: userId, currentAccountId = current)
    }

    /**
     * Whether the server will accept this cycle at all. Credentials are minted
     * with the grant they had at the time, so a purchase — on this device or on
     * another — reaches the server's gate only through new ones. The engine
     * only gets here once [EntitlementGate] has said yes, so credentials that
     * say no are the stale ones: renew them once and ask again. A renewal that
     * fails propagates (offline, or a dead session) and is reported as such.
     *
     * Credentials about to expire are renewed first even when they grant: the
     * cycle's first request would renew them anyway, and a renewal without the
     * claim must be found here, before a discard or merge touches the library.
     */
    private suspend fun serverWillAcceptSync(userId: String): Boolean {
        // Expiry first, grant last: a renewal landing between the two reads would otherwise pair the
        // old token's grant with the new token's expiry. Read last, the grant is the current token's.
        if (!credentialsExpireSoon() && credentialsGrantSync(userId)) return true
        backend.refreshSession().getOrThrow()
        return credentialsGrantSync(userId)
    }

    /**
     * Deletes the signed-in account and everything the server holds for it
     * (ADR 0019), then erases this device's library, one cycle's lock held so no
     * push can race it into a 409 on the vanished user.
     *
     * When the library belongs to the deleted account, it is **erased**, and the
     * person must be told before this is called, and the confirmation must say
     * which library it erases (the confirmation copy belongs to the UI that
     * calls it). The erasure is the injected [AccountLocalDataEraser], which is
     * Settings' "Delete all data", so the two cannot drift apart.
     *
     * When the library belongs to a different account (signed in over it and
     * not yet resolved), nothing local is erased and the library keeps its
     * owner: that account can still sync, and its unsent edits are its own. The
     * outcome is [AccountDeletionOutcome.DeletedOtherAccountsLibraryKept].
     *
     * The deletion is bound to the account signed in when this is called: if
     * another one has signed in by the time it runs, nothing is deleted and the
     * answer is [AccountDeletionOutcome.AccountChanged].
     *
     * Before the request goes out, a library that never synced is adopted by
     * the account that asked, as its first sync would adopt it, so the library
     * has an owner on disk whatever happens next, a killed process included.
     *
     * The erasure runs only after the server confirms, and a failed server call
     * leaves the library's data untouched. It can still sign the device out: a
     * 401 renews the session, and a refresh token the server rejects clears it,
     * as any renewal does. If the server confirmed but the local erasure throws,
     * the account is still gone, so the engine drops its cursors and last
     * failure and reports [AccountDeletionOutcome.DeletedLocalDataNotErased]
     * rather than a success. The erasure is one transaction, so the library
     * keeps its owner unless it is erased: any other account that signs in next
     * gets [SyncOutcome.AccountChanged] and chooses, instead of adopting the
     * leftover library and uploading it unasked.
     */
    suspend fun deleteAccount(): AccountDeletionOutcome {
        // Bound on the caller's side, before the dispatch and the wait: the person confirmed deleting
        // *this* account, and another one can sign in while the body waits to run or a sync holds the lock.
        val requestedBy = backend.session.first()?.userId ?: return AccountDeletionOutcome.NotSignedIn
        return withContext(dispatchers.io) {
            syncMutex.withLock {
                withContext(deletionHoldsLock) { deleteAccountLocked(requestedBy) }
            }
        }
    }

    private suspend fun deleteAccountLocked(requestedBy: String): AccountDeletionOutcome {
        val session = backend.session.first() ?: return AccountDeletionOutcome.NotSignedIn
        if (session.userId != requestedBy) return AccountDeletionOutcome.AccountChanged
        // On disk before the request goes out: a process killed once the server confirms runs nothing
        // after it, and a library with no owner would be adopted and uploaded by the next account to
        // sign in. Adopting is what this account's own first sync would do, so a failed deletion leaves
        // nothing that sync would not have done anyway.
        database.syncStateQueries.ensureRow()
        if (currentOwner() == null) adoptAccount(requestedBy)
        // Read under the sync lock held for the whole call, so no other account can take the library in between.
        val libraryIsRequesters = currentOwner() == requestedBy
        val failure = backend.deleteAccount(requestedBy).exceptionOrNull()
        if (failure == null) return confirmedDeletion(libraryIsRequesters, sessionNotCleared = null)
        if (failure is CancellationException) throw failure
        // The server deleted the account and only the local session clear failed (#1254): erase all the same.
        if (failure is SyncDeletionCleanupException) {
            val sessionNotCleared = if (clearDeletedAccountsSession(requestedBy)) null else failure.cause ?: failure
            return confirmedDeletion(libraryIsRequesters, sessionNotCleared)
        }
        return AccountDeletionOutcome.Failed(SyncFailureReason.classify(failure))
    }

    /**
     * The server has confirmed the deletion. The library is erased when it is the requester's, and the outcome
     * is not a success while either the erasure or the session clear failed: [sessionNotCleared] is the clear's
     * failure, if it had one and the second try ([clearDeletedAccountsSession]) failed too.
     *
     * When the library is another account's it is kept, but the deleted account's last failure goes with the
     * session: a session-expired notice describes the sign-in that failed, and with that session gone it would
     * read as a sign-out nobody chose ([CoreSyncRepository] reads it so). Owner, cursors and unsent edits stay.
     */
    private suspend fun confirmedDeletion(libraryIsRequesters: Boolean, sessionNotCleared: Throwable?): AccountDeletionOutcome {
        val erasure = if (libraryIsRequesters) eraseLibraryAfterAccountDeleted() else forgetObsoleteSessionExpiry()
        refreshWidgets()
        val notErased = erasure ?: sessionNotCleared
        return when {
            notErased != null -> AccountDeletionOutcome.DeletedLocalDataNotErased(SyncFailureReason.classify(notErased))
            libraryIsRequesters -> AccountDeletionOutcome.Deleted
            else -> AccountDeletionOutcome.DeletedOtherAccountsLibraryKept
        }
    }

    /**
     * A second try at a session clear that failed after the server confirmed the deletion (#1510), so a restart does
     * not restore the deleted account. The row is cleared only while it still holds [deletedAccountId]: a sign-in
     * since the confirmation has replaced it with a session that must survive. Returns whether the deleted account's
     * session is off the disk. Before the erasure, which can be cancelled, and for a kept library too, which has none.
     */
    private suspend fun clearDeletedAccountsSession(deletedAccountId: String): Boolean = withContext(NonCancellable) {
        runCatching { database.syncAccountQueries.clearSessionOf(deletedAccountId) }.isSuccess
    }

    /** Clears the last failure only, non-cancellably: the server has confirmed the deletion whatever the caller does. Returns null, as an erasure that did not fail does. */
    private suspend fun forgetObsoleteSessionExpiry(): Throwable? {
        withContext(NonCancellable) {
            database.syncStateQueries.ensureRow()
            database.syncStateQueries.clearFailure()
        }
        return null
    }

    /**
     * Runs once the server has confirmed the deletion. The library already has an owner on disk
     * ([deleteAccountLocked] made sure of it before the request), and the erasure is one transaction,
     * so neither a cancellation nor a process killed at any point here leaves a library the next
     * sign-in would adopt. If the erasure does not complete, the deleted account's cursors and last
     * failure are dropped, non-cancellably: the account is gone whatever the caller does.
     */
    private suspend fun eraseLibraryAfterAccountDeleted(): Throwable? {
        val erasure = runCatching { localDataEraser.eraseLocalData() }.exceptionOrNull() ?: return null
        withContext(NonCancellable) { forgetDeletedAccountsSyncState() }
        if (erasure is CancellationException) throw erasure
        return erasure
    }

    /**
     * The cursors and the last failure belonged to an account that no longer exists. The owner is
     * left as it is on purpose: with none, the next sign-in would adopt this library and push it.
     */
    private suspend fun forgetDeletedAccountsSyncState() {
        // Best effort: the account is already gone, and a database that refuses this write must not turn the
        // outcome into an exception the caller never sees (#1360). The owner is still on disk either way.
        runCatching {
            database.syncStateQueries.ensureRow()
            database.transaction {
                database.syncStateQueries.clearFailure()
                changeLog.resetCursors()
            }
        }
    }

    private suspend fun currentOwner(): String? = database.syncStateQueries.selectState().awaitAsOneOrNull()?.ownerAccountId

    /**
     * Makes [userId] the owner of whatever is on this device, and puts all of it on the change-log for the full reconcile
     * that follows. The join is left pending: [finishJoining] has to run before any of it is sent.
     */
    private suspend fun adoptAccount(userId: String) {
        database.transaction {
            changeLog.markAllDirty()
            changeLog.resetCursors()
            changeLog.recordJoinPending()
            database.syncStateQueries.setOwner(userId)
        }
    }

    /**
     * The one time the account is read before this device sends anything (#1677, ADR 0009): a title added here with
     * nothing said about it is the later row, and pushing it as it is would erase the rating and note the account
     * holds. Returns null once the two sides are merged, or why the cycle has to stop with the join still pending.
     */
    private suspend fun finishJoining(userId: String): SyncOutcome? {
        // A device with no titles has nothing to fill or to fill from; the pull brings the library.
        if (!joinMerge.hasLocalRows()) {
            changeLog.recordJoined()
            return null
        }
        val accountRows = mutableListOf<CollectionEntryChange>()
        backend.pullTable(SyncTable.COLLECTION_ENTRY, accountId = userId) { accountRows += it.changes.collectionEntries }.getOrThrow()
        // Asked again after the read. Without a grant it is `200 []`, which looks exactly like an account with
        // nothing in it, and taking it for one would erase what this step is here to keep.
        sessionMovedFrom(userId)?.let { return it }
        if (!credentialsGrantSync(userId)) return SyncOutcome.NotEntitled
        if (!syncSwitch.isOn()) return SyncOutcome.Disabled
        database.transaction {
            joinMerge.merge(accountRows)
            changeLog.recordJoined()
        }
        return null
    }

    private suspend fun discardLocalData(userId: String) {
        database.transaction {
            changeLog.deleteAllUserData()
            changeLog.resetCursors()
            database.syncStateQueries.setOwner(userId)
        }
        refreshWidgets()
    }

    private suspend fun recordFailure(reason: SyncFailureReason, detail: String) {
        runCatching {
            database.syncStateQueries.ensureRow()
            database.syncStateQueries.recordFailure(error = SyncFailureReason.encode(reason, detail), attemptedAtEpochMs = clock.nowEpochMs())
        }.onFailure { if (it is CancellationException) throw it }
    }

    /** A stale widget is a stale row on a home screen; it must not turn a completed sync into a failed one. */
    private suspend fun refreshWidgets() {
        runCatching { widgetRefresher.refresh() }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Best-effort, bounded to the titles this pull actually touched (#101) —
     * not the whole library, and not a reason to fail an otherwise-successful
     * cycle: a TMDB hiccup here leaves the same staleness the Library screen's
     * own next visit already fixes.
     */
    private suspend fun refreshTitles(mediaIds: Set<String>) {
        runCatching { titleRefresher.refresh(mediaIds) }.onFailure { if (it is CancellationException) throw it }
    }
}

private const val OUTCOME_FAILED = "FAILED"

/** How close to expiry credentials are renewed before a cycle acts; the backend's own request leeway (SupabaseSyncBackend). */
private const val RENEW_BEFORE_EXPIRY_MS = 60_000L

/** The outcome of [SyncEngine.deleteAccount]. Copy keys off [Failed.reason]; there is no text to show. */
sealed interface AccountDeletionOutcome {
    /** The server deleted the account and its data, and this device is signed out and its library erased. */
    data object Deleted : AccountDeletionOutcome

    /**
     * The server deleted the account and this device is signed out, but the
     * library on this device belongs to a different account (signed in over it,
     * not yet resolved). That library is kept as it is, owner included, so the
     * other account still finds its unsent edits; nothing local was erased.
     */
    data object DeletedOtherAccountsLibraryKept : AccountDeletionOutcome

    /**
     * The server deleted the account and this device is signed out, but the
     * local library could not be erased. The account is gone either way, so this
     * is not [Failed]: the UI should say the account was deleted and offer
     * "Delete all data" for the rest. [reason] says what went wrong, with no text.
     */
    data class DeletedLocalDataNotErased(val reason: SyncFailureReason) : AccountDeletionOutcome

    /** There was no account to delete. */
    data object NotSignedIn : AccountDeletionOutcome

    /** Another account signed in before the deletion could start. Nothing was deleted; ask again. */
    data object AccountChanged : AccountDeletionOutcome

    /** Nothing was deleted (or the server cannot say it was). The library's data is untouched (one that never synced is now owned by the account, as its first sync would make it); the session too, unless its refresh token was rejected, which signs the device out. */
    data class Failed(val reason: SyncFailureReason) : AccountDeletionOutcome
}

/** What [SyncEngine.observeStatus] reports; everything the Profile status line needs, and no copy. */
data class SyncStatusSnapshot(
    val lastSyncedAtEpochMs: Long?,
    /** The account this device's library belongs to (`syncState.ownerAccountId`), or null before the first sync. */
    val ownerAccountId: String?,
    val lastAttemptAtEpochMs: Long?,
    val lastAttemptFailed: Boolean,
    val lastFailure: SyncFailureReason?,
    val consecutiveFailures: Int,
    val pendingChanges: Long,
)

/**
 * True while this device's library belongs to an account other than [session]'s:
 * every sync answers [SyncOutcome.AccountChanged] and nothing moves until
 * [SyncEngine.resolveAccountChange] gets an explicit choice. The one definition
 * the Profile dialog and the app-level nav badge (#274) both read.
 */
fun SyncStatusSnapshot.belongsToAnotherAccountThan(session: SyncSession?): Boolean = ownerAccountId != null && session != null && ownerAccountId != session.userId

/**
 * The two inputs to [AutoSyncPolicy] that are not the session or the
 * entitlement: whether the build ships background sync, and the per-device
 * switch. Defaults to "no", so an engine built without them can only ever run
 * [SyncTrigger.Manual].
 */
class AutomaticSyncSettings(
    val availability: SyncAvailability = SyncAvailability { false },
    val switch: Flow<Boolean> = kotlinx.coroutines.flow.flowOf(false),
    val syncSwitch: SyncSwitch = SyncSwitch.AlwaysOn,
) {
    /**
     * Whether automatic sync is on as far as this device can tell: the build
     * ships it and the person switched it on. What the platform triggers
     * (WorkManager scheduling, the coordinator's watching) follow. The session
     * and entitlement are deliberately not part of it: they are the engine's to
     * check on every run, and a sign-in must not need a re-schedule.
     */
    val enabled: Flow<Boolean> = combine(switch, syncSwitch.enabled) { on, remote -> on && remote && availability.isBackgroundAvailable() }.distinctUntilChanged()
}
