package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.CoWatchSwitch
import com.codingpit.muviss.core.sync.CompanionSync
import com.codingpit.muviss.core.sync.FullPullSchedule
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncIdleLock
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
import com.codingpit.muviss.core.sync.companion.CompanionPullReport
import com.codingpit.muviss.core.sync.companion.CompanionRecipientGoneException
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.sync.isSyncWriteRefusal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.codingpit.muviss.core.database.CompanionLink as CompanionLinkRow
import com.codingpit.muviss.core.database.CompanionPoolOut as CompanionPoolOutRow

/** What one co-watch cycle came to. [NotEntitled] is the paywall, not a failure (ADR 0019). */
sealed interface CompanionSyncResult {
    data object Synced : CompanionSyncResult

    data object NotEntitled : CompanionSyncResult

    /** Co-watch is switched off remotely (#1158). Nothing more was read from or sent to the server. */
    data object Disabled : CompanionSyncResult

    /** No account: nothing was sent or read, so nothing is synced. */
    data object NotSignedIn : CompanionSyncResult

    /** This device's library is not the signed-in account's, or nobody's yet. Its co-watch rows wait for the library cycle to settle that. */
    data object NotLibraryOwner : CompanionSyncResult
}

/** The session changed accounts mid-cycle; what was read for the old one is not applied. */
internal class CompanionAccountChangedException : IllegalStateException("The signed-in account changed during a co-watch sync")

/**
 * Moves co-watch rows to and from the cloud (EPIC 41, ADR 0022).
 *
 * The paid gate (ADR 0019, #285) is the same one [com.codingpit.muviss.core.sync.SyncEngine] applies to
 * the library, and it is checked here before any table is touched: no live `sync_until` claim renews the
 * session once, and still none means [CompanionSyncResult.NotEntitled] with no push and no pull. An
 * unpaid pull is `200 []` and would read as "nothing new"; an unpaid push is a 403 that would read as a
 * failure. Neither is reported as such.
 *
 * The rows are the library owner's (`syncState.ownerAccountId`, ADR 0020) and do not record who wrote them, so a cycle
 * runs only for that account. The library cycle's own owner check does not stand in for this one: a cycle can fail
 * before it, and another account can sign in after it.
 *
 * The part worth reading is [applyPage]. A pull returns rows in both
 * directions — the policy grants a read to the author and to the addressee — so
 * every inbound row is classified before anything is written:
 *
 * - **Authored by this account** (`user_id == me`): our own copy coming back.
 *   Nothing to do; the local row is the original.
 * - **Addressed to this account** (`recipient_id == me`): a Companion's data. It
 *   lands in cache — `companionPoolIn`, or `companionLink.remoteState` — and
 *   never in anything this account owns.
 * - **Neither**: impossible if RLS is doing its job, and therefore exactly the
 *   thing not to trust. Dropped rather than stored.
 *
 * That last branch is the one to keep. RLS is the only boundary this system has
 * (the anon key ships in the binary), so the client refusing to store a row it
 * was never supposed to see is the difference between a policy bug being a
 * visible nothing and a silent leak into someone's local database.
 */
@Suppress("LongParameterList") // one Koin binding per dependency; a parameter object would only rename them
internal class CompanionSyncer(
    private val database: MuvissDatabase,
    private val backend: SyncBackend,
    private val companionBackend: CompanionBackend,
    private val dispatchers: AppDispatchers,
    private val clock: AppClock,
    private val coWatchSwitch: CoWatchSwitch = CoWatchSwitch.AlwaysOn,
    private val syncIdle: SyncIdleLock = SyncIdleLock.None,
) : CompanionSync {
    private val links = database.companionLinkQueries
    private val pools = database.companionPoolQueries
    private val cursors = database.syncCursorQueries

    /** What a pull from the beginning returned. Only once it is complete does it say what is gone. */
    private class Served {
        /** Authors of a link statement addressed to this account, a revoked one included. */
        val links = mutableSetOf<String>()

        /** Live pool rows addressed to this account, by author and media id. */
        val pool = mutableSetOf<Pair<String, String>>()
    }

    /** Dirty link statements and pool rows, counted together: the change trigger wakes on either (#1437). */
    override val pendingChanges: Flow<Long> = combine(
        links.selectDirty().asFlow().mapToList(dispatchers.io),
        pools.selectDirtyOut().asFlow().mapToList(dispatchers.io),
    ) { dirtyLinks, dirtyPool -> (dirtyLinks.size + dirtyPool.size).toLong() }.distinctUntilChanged()

    /**
     * Runs from [com.codingpit.muviss.core.sync.SyncEngine.syncNow] once a library cycle has run, failed or not (#1437). It is
     * called after the engine has released its lock, so [syncNow]'s [SyncIdleLock] is not held by the caller. Its
     * outcome is not reported: the library's outcome is the one the coordinator and the Profile screen read.
     */
    override suspend fun afterLibraryCycle() {
        syncNow()
    }

    // One cycle at a time, as SyncEngine does: overlapping, a later cycle could push and clear a
    // newer edit before an earlier push of the older version lands and overwrites it on the server.
    private val cycleMutex = Mutex()

    /**
     * One cycle: push what changed, then pull and apply. Mirrors `SyncEngine.runSync`'s order, for the same reason (ADR 0009).
     * Like the library, it pulls from the beginning once a week ([FullPullSchedule]); see [reconcile] for why.
     */
    //
    // Runs under [syncIdle] as well (#1237). Delete all data and account deletion hold it, so a pull in flight
    // cannot apply companion rows after the erase has removed them. The engine calls this only after its own cycle
    // has released that same lock (see [afterLibraryCycle]), so this cannot deadlock.
    suspend fun syncNow(): Result<CompanionSyncResult> = withContext(dispatchers.io) {
        var outcome: Result<CompanionSyncResult> = Result.success(CompanionSyncResult.Disabled)
        syncIdle.runIdle {
            outcome = cycleMutex.withLock {
                // Asked inside the lock, so a cycle queued behind a slow one does not start once co-watch is off.
                if (!coWatchSwitch.isOn()) return@withLock Result.success(CompanionSyncResult.Disabled)
                val me = backend.session.first()?.userId ?: return@withLock Result.success(CompanionSyncResult.NotSignedIn)
                // A cancelled automatic run (the switch turned off, ADR 0021) must stop here, not come back as a failure.
                runCatching { cycle(me) }.onFailure { if (it is CancellationException) throw it }
            }
        }
        outcome
    }

    private suspend fun cycle(me: String): CompanionSyncResult {
        // One check is enough: the owner only changes under the engine's lock, which [syncIdle] holds for this whole
        // cycle, and [ensureStillSignedIn] covers the session. The pull needs it as much as the push: the cursors and
        // the cached rows are the owner's too.
        if (database.syncStateQueries.selectState().awaitAsOneOrNull()?.ownerAccountId != me) return CompanionSyncResult.NotLibraryOwner
        val accepted = serverWillAcceptSync()
        // A renewal returns whatever session is stored, so a sign-in during it hands this cycle another
        // account's credentials. Stop before the push, as SyncEngine does: the rows are stamped for `me`.
        // Checked before the verdict too, since the grant just read may be the other account's.
        ensureStillSignedIn(me)
        if (!accepted) return CompanionSyncResult.NotEntitled
        // Asked again before the push: the switch can turn off while the renewal above waits (#1158).
        if (!coWatchSwitch.isOn()) return CompanionSyncResult.Disabled
        val now = clock.nowEpochMs()
        val fullPull = FullPullSchedule.isDue(cursors.selectByName(FULL_PULL_KEY).awaitAsOneOrNull()?.seq, now)
        dropSelfLink(me)
        val pushed = push(me)
        pushed.exceptionOrNull()?.let { failure ->
            // Refused with no live grant is the paywall. Refused under a live grant is a forged or
            // otherwise forbidden row, and stays a failure: the same answer, a different cause.
            if (failure.isSyncWriteRefusal()) {
                ensureStillSignedIn(me)
                if (!credentialsGrantSync()) return CompanionSyncResult.NotEntitled
            }
            // A complete pull is what shows that a Companion is gone, so one that is due runs anyway and the failure
            // waits for it. (A row addressed to one is not a failure: see [pushByRecipient].)
            if (!fullPull || failure.isSyncWriteRefusal() || failure is CancellationException) throw failure
        }
        // Asked again before the pull: the switch can turn off while the push is in flight (#1158). It is
        // not asked between pages (#1360).
        if (!coWatchSwitch.isOn()) return CompanionSyncResult.Disabled
        val served = Served()
        val pulled = pull(me, fullPull, served).getOrThrow()
        // An empty pull never reaches applyPage's check, and the grant below must be this account's.
        ensureStillSignedIn(me)
        // The grant can lapse mid-cycle. Whatever pages arrived are real; "synced" must not be claimed
        // over a pull that could not see anything. Nor may a complete one be reconciled: without a grant it is
        // `200 []`, which reads as "everything is gone". The stored token is not enough on its own: a purchase
        // confirmed during the pull renews it, so it can carry a grant although a table was read without one (#1862).
        if (pulled.grantLeftMs <= 0 || !credentialsGrantSync()) return CompanionSyncResult.NotEntitled
        // The device knows the server's time only to within a second and the request's latency, so a grant about to end
        // may already have ended there (#1742). The pull stays due, and the next cycle knows.
        if (fullPull && pulled.grantLeftMs > RECONCILE_MARGIN_MS) reconcile(served, now)
        pushed.getOrThrow()
        return CompanionSyncResult.Synced
    }

    /** The grant and the session are the signed-in account's; a verdict drawn from them is this cycle's only while that is still [me]. */
    private suspend fun ensureStillSignedIn(me: String) {
        if (backend.session.first()?.userId != me) throw CompanionAccountChangedException()
    }

    /** Whether the credentials carry a grant the server will still honour now. Local; no network. */
    private suspend fun credentialsGrantSync(): Boolean = backend.syncGrantedUntil()?.let { it > clock.nowEpochMs() } ?: false

    /**
     * Whether the server will accept this cycle. Credentials keep the grant they were minted with, so a
     * purchase reaches them only through new ones: renew once, then ask again. A renewal that fails
     * propagates and is reported as a failure, since it is not a verdict on the account.
     */
    private suspend fun serverWillAcceptSync(): Boolean {
        if (credentialsGrantSync()) return true
        backend.refreshSession().getOrThrow()
        return credentialsGrantSync()
    }

    /**
     * Drops a link from this account to itself. `AcceptInviteUseCase` refuses one, but a link does not record which
     * account wrote it: one that another account on this device made to [me] becomes a self-link when [me] takes the
     * library over ("Add this device's library"), or signs back in to its own. The server refuses such a row, and
     * the whole request with it, on every cycle (`cowatch_link_not_self`).
     *
     * [cycle] only gets here once the library is [me]'s; until the person chooses, the link is still the previous account's.
     */
    private suspend fun dropSelfLink(me: String) {
        if (links.selectById(me).awaitAsOneOrNull() == null) return
        database.transaction {
            links.delete(me)
            pools.deleteOutForCompanion(me)
            pools.deleteInForCompanion(me)
        }
    }

    private suspend fun push(me: String): Result<Unit> {
        val dirtyLinks = links.selectDirty().awaitAsList()
        val dirtyPool = pools.selectDirtyOut().awaitAsList()
        if (dirtyLinks.isEmpty() && dirtyPool.isEmpty()) return Result.success(Unit)

        val pushed = send(me, dirtyLinks, dirtyPool)
        return if (pushed.exceptionOrNull() is CompanionRecipientGoneException) pushByRecipient(me, dirtyLinks, dirtyPool) else pushed
    }

    /**
     * One row addressed to an account that is gone refuses the whole request, so the same rows go again one recipient
     * at a time and only that recipient's are refused (#1741).
     *
     * Those are marked sent. Deleting the account took its rows off the server, so there is nothing left to tell or
     * withdraw, and an id is never reused, so they could only be refused again every cycle. What this device holds of
     * that Companion goes with them (#1775), in the same transaction: with nothing left to send, no later refusal
     * would say it again. One nothing is addressed to is found by the next complete pull ([reconcile]).
     *
     * Any other failure stops here, as it does for a single request; the recipients already sent stay sent.
     */
    private suspend fun pushByRecipient(me: String, dirtyLinks: List<CompanionLinkRow>, dirtyPool: List<CompanionPoolOutRow>): Result<Unit> {
        val linksFor = dirtyLinks.groupBy { it.companionUserId }
        val poolFor = dirtyPool.groupBy { it.companionUserId }
        (linksFor.keys + poolFor.keys).forEach { recipient ->
            val theirLinks = linksFor[recipient].orEmpty()
            val theirPool = poolFor[recipient].orEmpty()
            send(me, theirLinks, theirPool).onFailure { failure ->
                if (failure !is CompanionRecipientGoneException) return Result.failure(failure)
                database.transaction {
                    markSent(theirLinks, theirPool)
                    pools.deleteInForCompanion(recipient)
                    // Read now, not from the rows sent: the person can accept an invitation while it is refused.
                    links.selectById(recipient).awaitAsOneOrNull()?.let { dropTheirStatement(it.companionUserId, it.state) }
                }
            }
        }
        return Result.success(Unit)
    }

    private suspend fun send(me: String, dirtyLinks: List<CompanionLinkRow>, dirtyPool: List<CompanionPoolOutRow>): Result<Unit> {
        val changes = CompanionChangeSet(
            links = dirtyLinks.map { row ->
                CompanionLinkChange(
                    userId = me,
                    recipientId = row.companionUserId,
                    state = row.state,
                    nonce = row.nonce,
                    createdAtEpochMs = row.createdAtEpochMs,
                    updatedAtEpochMs = row.updatedAtEpochMs,
                    deleted = row.deleted,
                )
            },
            poolEntries = dirtyPool.map { row ->
                CompanionPoolEntryChange(
                    userId = me,
                    recipientId = row.companionUserId,
                    mediaId = row.mediaId,
                    mediaType = row.mediaType,
                    title = row.title,
                    posterUrl = row.posterUrl,
                    genres = row.genres,
                    runtimeMinutes = row.runtimeMinutes?.toInt(),
                    started = row.started,
                    seen = row.seen,
                    pinned = row.pinned,
                    updatedAtEpochMs = row.updatedAtEpochMs,
                    deleted = row.deleted,
                    flatrateProviderIds = row.flatrateProviderIds,
                )
            },
        )

        return companionBackend.push(changes).onSuccess { markSent(dirtyLinks, dirtyPool) }
    }

    // Conditional on the stamp, like every other `clearDirty` since
    // EPIC 39: the push is an awaited network call and the user can edit
    // the same row while it is in flight. Clearing by key alone would
    // mark that newer edit as sent and it would never go.
    private suspend fun markSent(dirtyLinks: List<CompanionLinkRow>, dirtyPool: List<CompanionPoolOutRow>) {
        dirtyLinks.forEach { links.clearDirty(companionUserId = it.companionUserId, pushedAt = it.updatedAtEpochMs) }
        dirtyPool.forEach {
            pools.clearDirtyOut(
                companionUserId = it.companionUserId,
                mediaId = it.mediaId,
                pushedAt = it.updatedAtEpochMs,
            )
        }
    }

    private suspend fun pull(me: String, fullPull: Boolean, served: Served): Result<CompanionPullReport> {
        val after = if (fullPull) {
            emptyMap()
        } else {
            CompanionTable.entries.mapNotNull { table ->
                cursors.selectAll().awaitAsList().firstOrNull { it.tableName == table.cursorKey }
                    ?.let { table to SyncCursor(it.seq) }
            }.toMap()
        }
        return companionBackend.pull(after) { page -> applyPage(page, me, served) }
    }

    /**
     * Drops what a complete pull no longer returned. Deleting an account cascades its rows with no tombstone, so an
     * incremental pull never mentions them (#1341, #1438). Only cache is touched, so nothing here is stamped or sent:
     *
     * - a pool copy goes;
     * - a link loses their statement and is as it was before they answered. Ours stays until this account unlinks;
     * - an invitation this account never answered was nothing but their statement, so the row goes.
     */
    private suspend fun reconcile(served: Served, pulledAtEpochMs: Long) = database.transaction {
        pools.selectAllIn().awaitAsList()
            .filter { (it.companionUserId to it.mediaId) !in served.pool }
            .forEach { pools.deleteIn(companionUserId = it.companionUserId, mediaId = it.mediaId) }
        links.selectAnswered().awaitAsList().filter { it.companionUserId !in served.links }.forEach { dropTheirStatement(it.companionUserId, it.state) }
        cursors.upsert(tableName = FULL_PULL_KEY, seq = pulledAtEpochMs)
    }

    /** Takes a Companion's statement off their link, which this account left in [state]. An invitation this account never answered was nothing else, so its row goes. */
    private suspend fun dropTheirStatement(companionUserId: String, state: String) {
        if (state == SqlDelightCoWatchRepository.STATE_INVITED) {
            links.delete(companionUserId)
        } else {
            links.setRemoteState(remoteState = null, companionUserId = companionUserId)
        }
    }

    private suspend fun applyPage(page: CompanionPage, me: String, served: Served) {
        // Rows are classified against `me`, and the cursor is shared: a page read under another
        // account's credentials would be filtered out here and then skipped for good.
        if (backend.session.first()?.userId != me) throw CompanionAccountChangedException()
        page.changes.links.forEach { change -> applyLink(change, me)?.let(served.links::add) }
        page.changes.poolEntries.forEach { change -> applyPoolEntry(change, me)?.let(served.pool::add) }
        cursors.upsert(tableName = page.table.cursorKey, seq = page.cursor.position)
    }

    // Returns the companion whose statement it cached, so a complete pull knows who still has one.
    private suspend fun applyLink(change: CompanionLinkChange, me: String): String? {
        if (change.userId == me) return null // our own statement, coming back
        if (change.recipientId != me) return null // not ours to hold — see the class KDoc
        val companionUserId = change.userId
        val existing = links.selectById(companionUserId).awaitAsOneOrNull()
        val remoteState = if (change.deleted) SqlDelightCoWatchRepository.STATE_REVOKED else change.state
        // Unlinked here, and they have since used another code (#1886). The nonce keeps an edit of the
        // unlinked link from bringing it back, and the stamp does the same for anything written before.
        val asksAgain = existing != null && existing.deleted && !change.deleted &&
            change.nonce != existing.nonce && change.updatedAtEpochMs > existing.updatedAtEpochMs
        if (existing == null || asksAgain) {
            // They invited us, or answered a code we issued on another device.
            // Our own half starts un-accepted: both sides confirm (ADR 0022).
            links.upsert(
                companionUserId = companionUserId,
                localName = existing?.localName,
                nonce = change.nonce,
                state = SqlDelightCoWatchRepository.STATE_INVITED,
                remoteState = remoteState,
                createdAtEpochMs = change.createdAtEpochMs,
                updatedAtEpochMs = change.updatedAtEpochMs,
                // Not dirty: nothing here is ours to push until the user acts. An unlink still
                // waiting to be sent stays waiting.
                isDirty = existing?.isDirty == true,
                deleted = false,
            )
        } else {
            // Cache only. Their statement never rewrites ours.
            links.setRemoteState(remoteState = remoteState, companionUserId = companionUserId)
        }
        return companionUserId
    }

    // Returns the companion and media id of a live row it cached, so a complete pull knows which copies are still served.
    private suspend fun applyPoolEntry(change: CompanionPoolEntryChange, me: String): Pair<String, String>? {
        if (change.userId == me) return null
        if (change.recipientId != me) return null
        if (change.deleted) {
            // Cache has nothing to preserve, so a tombstone simply removes it.
            pools.deleteIn(companionUserId = change.userId, mediaId = change.mediaId)
            return null
        }
        pools.upsertIn(
            companionUserId = change.userId,
            mediaId = change.mediaId,
            mediaType = change.mediaType,
            title = change.title,
            posterUrl = change.posterUrl,
            genres = change.genres,
            runtimeMinutes = change.runtimeMinutes?.toLong(),
            started = change.started,
            seen = change.seen,
            pinned = change.pinned,
            publishedAtEpochMs = change.updatedAtEpochMs,
            flatrateProviderIds = change.flatrateProviderIds,
        )
        return change.userId to change.mediaId
    }

    private val CompanionTable.cursorKey: String get() = wireName

    private companion object {
        /**
         * When this device last completed a pull from the beginning, in `syncCursor` under a reserved name. Its own, not the
         * library's `_lastFullPullAt`, so neither stands in for the other. `resetCursors()` clears it with the cursors.
         */
        const val FULL_PULL_KEY = "_lastCompanionFullPullAt"

        /** How long the grant must still run on every table's last read for a complete pull to be believed about what it did not return. */
        const val RECONCILE_MARGIN_MS = 60_000L
    }
}
