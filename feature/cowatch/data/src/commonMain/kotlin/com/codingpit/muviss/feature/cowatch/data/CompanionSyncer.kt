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
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncIdleLock
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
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

/** What one co-watch cycle came to. [NotEntitled] is the paywall, not a failure (ADR 0019). */
sealed interface CompanionSyncResult {
    data object Synced : CompanionSyncResult

    data object NotEntitled : CompanionSyncResult

    /** Co-watch is switched off remotely (#1158). Nothing more was read from or sent to the server. */
    data object Disabled : CompanionSyncResult

    /** No account: nothing was sent or read, so nothing is synced. */
    data object NotSignedIn : CompanionSyncResult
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

    /** Dirty link statements and pool rows, counted together: the change trigger wakes on either (#1437). */
    override val pendingChanges: Flow<Long> = combine(
        links.selectDirty().asFlow().mapToList(dispatchers.io),
        pools.selectDirtyOut().asFlow().mapToList(dispatchers.io),
    ) { dirtyLinks, dirtyPool -> (dirtyLinks.size + dirtyPool.size).toLong() }.distinctUntilChanged()

    /**
     * Runs from [com.codingpit.muviss.core.sync.SyncEngine.syncNow] once a library cycle has succeeded (#1437). It is
     * called after the engine has released its lock, so [syncNow]'s [SyncIdleLock] is not held by the caller. Its
     * outcome is not reported: the library's outcome is the one the coordinator and the Profile screen read.
     */
    override suspend fun afterLibraryCycle() {
        syncNow()
    }

    // One cycle at a time, as SyncEngine does: overlapping, a later cycle could push and clear a
    // newer edit before an earlier push of the older version lands and overwrites it on the server.
    private val cycleMutex = Mutex()

    /** One cycle: push what changed, then pull and apply. Mirrors `SyncEngine.runSync`'s order, for the same reason (ADR 0009). */
    //
    // Runs under [syncIdle] as well (#1237). Delete all data and account deletion hold it, so a pull in flight
    // cannot apply companion rows after the erase has removed them. The engine calls this only after its own cycle
    // has released that same lock (see [afterLibraryCycle]), so this cannot deadlock.
    suspend fun syncNow(fullPull: Boolean = false): Result<CompanionSyncResult> = withContext(dispatchers.io) {
        var outcome: Result<CompanionSyncResult> = Result.success(CompanionSyncResult.Disabled)
        syncIdle.runIdle {
            outcome = cycleMutex.withLock {
                // Asked inside the lock, so a cycle queued behind a slow one does not start once co-watch is off.
                if (!coWatchSwitch.isOn()) return@withLock Result.success(CompanionSyncResult.Disabled)
                val me = backend.session.first()?.userId ?: return@withLock Result.success(CompanionSyncResult.NotSignedIn)
                // A cancelled automatic run (the switch turned off, ADR 0021) must stop here, not come back as a failure.
                runCatching { cycle(me, fullPull) }.onFailure { if (it is CancellationException) throw it }
            }
        }
        outcome
    }

    private suspend fun cycle(me: String, fullPull: Boolean): CompanionSyncResult {
        val accepted = serverWillAcceptSync()
        // A renewal returns whatever session is stored, so a sign-in during it hands this cycle another
        // account's credentials. Stop before the push, as SyncEngine does: the rows are stamped for `me`.
        // Checked before the verdict too, since the grant just read may be the other account's.
        ensureStillSignedIn(me)
        if (!accepted) return CompanionSyncResult.NotEntitled
        // Asked again before the push: the switch can turn off while the renewal above waits (#1158).
        if (!coWatchSwitch.isOn()) return CompanionSyncResult.Disabled
        push(me).exceptionOrNull()?.let { failure ->
            // Refused with no live grant is the paywall. Refused under a live grant is a forged or
            // otherwise forbidden row, and stays a failure: the same answer, a different cause.
            if (failure.isSyncWriteRefusal()) {
                ensureStillSignedIn(me)
                if (!credentialsGrantSync()) return CompanionSyncResult.NotEntitled
            }
            throw failure
        }
        // Asked again before the pull: the switch can turn off while the push is in flight (#1158). It is
        // not asked between pages (#1360).
        if (!coWatchSwitch.isOn()) return CompanionSyncResult.Disabled
        pull(me, fullPull).getOrThrow()
        // An empty pull never reaches applyPage's check, and the grant below must be this account's.
        ensureStillSignedIn(me)
        // The grant can lapse mid-cycle. Whatever pages arrived are real; "synced" must not be claimed
        // over a pull that could not see anything.
        return if (credentialsGrantSync()) CompanionSyncResult.Synced else CompanionSyncResult.NotEntitled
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

    private suspend fun push(me: String): Result<Unit> {
        val dirtyLinks = links.selectDirty().awaitAsList()
        val dirtyPool = pools.selectDirtyOut().awaitAsList()
        if (dirtyLinks.isEmpty() && dirtyPool.isEmpty()) return Result.success(Unit)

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

        return companionBackend.push(changes).onSuccess {
            // Conditional on the stamp, like every other `clearDirty` since
            // EPIC 39: the push is an awaited network call and the user can edit
            // the same row while it is in flight. Clearing by key alone would
            // mark that newer edit as sent and it would never go.
            dirtyLinks.forEach { links.clearDirty(companionUserId = it.companionUserId, pushedAt = it.updatedAtEpochMs) }
            dirtyPool.forEach {
                pools.clearDirtyOut(
                    companionUserId = it.companionUserId,
                    mediaId = it.mediaId,
                    pushedAt = it.updatedAtEpochMs,
                )
            }
        }
    }

    private suspend fun pull(me: String, fullPull: Boolean): Result<Unit> {
        val after = if (fullPull) {
            emptyMap()
        } else {
            CompanionTable.entries.mapNotNull { table ->
                cursors.selectAll().awaitAsList().firstOrNull { it.tableName == table.cursorKey }
                    ?.let { table to SyncCursor(it.seq) }
            }.toMap()
        }
        val live = mutableSetOf<Pair<String, String>>()
        val result = companionBackend.pull(after) { page -> applyPage(page, me, live) }
        // Only a complete pull can say what is gone: a cascade (an account deleted) sends no tombstone, so an
        // incremental pull never mentions its rows (#1341). Run after the whole drain, never on a partial one.
        if (fullPull && result.isSuccess) dropCachedPoolNotIn(live)
        return result
    }

    private suspend fun dropCachedPoolNotIn(live: Set<Pair<String, String>>) {
        pools.selectAllIn().awaitAsList()
            .filter { (it.companionUserId to it.mediaId) !in live }
            .forEach { pools.deleteIn(companionUserId = it.companionUserId, mediaId = it.mediaId) }
    }

    private suspend fun applyPage(page: CompanionPage, me: String, live: MutableSet<Pair<String, String>>) {
        // Rows are classified against `me`, and the cursor is shared: a page read under another
        // account's credentials would be filtered out here and then skipped for good.
        if (backend.session.first()?.userId != me) throw CompanionAccountChangedException()
        page.changes.links.forEach { change -> applyLink(change, me) }
        page.changes.poolEntries.forEach { change -> applyPoolEntry(change, me)?.let(live::add) }
        cursors.upsert(tableName = page.table.cursorKey, seq = page.cursor.position)
    }

    private suspend fun applyLink(change: CompanionLinkChange, me: String) {
        if (change.userId == me) return // our own statement, coming back
        if (change.recipientId != me) return // not ours to hold — see the class KDoc
        val companionUserId = change.userId
        val existing = links.selectById(companionUserId).awaitAsOneOrNull()
        val remoteState = if (change.deleted) SqlDelightCoWatchRepository.STATE_REVOKED else change.state
        if (existing == null) {
            // They invited us, or answered a code we issued on another device.
            // Our own half starts un-accepted: both sides confirm (ADR 0022).
            links.upsert(
                companionUserId = companionUserId,
                localName = null,
                nonce = change.nonce,
                state = SqlDelightCoWatchRepository.STATE_INVITED,
                remoteState = remoteState,
                createdAtEpochMs = change.createdAtEpochMs,
                updatedAtEpochMs = change.updatedAtEpochMs,
                // Not dirty: nothing here is ours to push until the user acts.
                isDirty = false,
                deleted = false,
            )
        } else {
            // Cache only. Their statement never rewrites ours.
            links.setRemoteState(remoteState = remoteState, companionUserId = companionUserId)
        }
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
}
