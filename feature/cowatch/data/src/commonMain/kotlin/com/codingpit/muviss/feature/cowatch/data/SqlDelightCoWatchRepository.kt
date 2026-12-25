package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.feature.cowatch.api.CoWatchAvailability
import com.codingpit.muviss.feature.cowatch.api.CoWatchUnavailableException
import com.codingpit.muviss.feature.cowatch.api.CompanionState
import com.codingpit.muviss.feature.cowatch.api.LinkedCompanion
import com.codingpit.muviss.feature.cowatch.api.PoolSettings
import com.codingpit.muviss.feature.cowatch.api.PoolSource
import com.codingpit.muviss.feature.cowatch.domain.CoWatchRepository
import com.codingpit.muviss.feature.cowatch.domain.InviteCode
import com.codingpit.muviss.feature.cowatch.domain.PoolItem
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.codingpit.muviss.core.database.CompanionLink as CompanionLinkRow
import com.codingpit.muviss.core.database.CompanionPoolIn as CompanionPoolInRow

/**
 * Local storage for co-watch (EPIC 41, ADR 0022).
 *
 * Three things about this class are load-bearing rather than incidental.
 *
 * **Link state is two statements, not one.** `companionLink.state` is what this
 * account said; `remoteState` is what they said, and it is cache — pulled,
 * replaced, never pushed. [CompanionState] is derived from the pair, which is
 * how a relation exists at all without a row that two accounts can write.
 *
 * **Publishing is a diff, and removals are tombstones.** [publishPool] writes
 * what is in the pool now and soft-deletes what used to be. Last-write-wins has
 * nothing to compare an absent row against, so a hard delete is undone by the
 * next pull — the same trap ADR 0013 documents for rewatch history.
 *
 * **Only the library's owner reads or writes here.** A write compares the owner in its own
 * transaction ([asOwner]), so the answer cannot change between the check and the row.
 */
internal class SqlDelightCoWatchRepository(
    private val database: MuvissDatabase,
    private val backend: SyncBackend,
    private val clock: AppClock,
    private val dispatchers: AppDispatchers,
) : CoWatchRepository {

    private val links = database.companionLinkQueries
    private val pools = database.companionPoolQueries
    private val settings = database.appSettingsQueries

    override fun observeAvailability(): Flow<CoWatchAvailability> = combine(
        backend.session,
        database.syncStateQueries.selectState().asFlow().mapToOneOrNull(dispatchers.io),
    ) { session, state -> availabilityOf(signedIn = session?.userId, owner = state?.ownerAccountId) }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> whenAvailable(rows: () -> Flow<List<T>>): Flow<List<T>> = observeAvailability()
        .flatMapLatest { if (it == CoWatchAvailability.AVAILABLE) rows() else flowOf(emptyList()) }

    private suspend fun signedInAccount(): String? = backend.session.first()?.userId

    private suspend fun libraryOwner(): String? = database.syncStateQueries.selectState().awaitAsOneOrNull()?.ownerAccountId

    /**
     * Runs [write] if co-watch is available to the signed-in account and, given [account], that is still the one signed in.
     * The owner is read in the write's transaction. The session is not the database's, so it is read before.
     */
    private suspend fun asOwner(account: String? = null, write: suspend () -> Unit): Boolean = withContext(dispatchers.io) {
        val me = signedInAccount()
        database.transactionWithResult {
            val available = availabilityOf(me, libraryOwner()) == CoWatchAvailability.AVAILABLE && (account == null || account == me)
            if (available) write()
            available
        }
    }

    private suspend fun asOwnerResult(account: String? = null, write: suspend () -> Unit): Result<Unit> = runCatching {
        if (!asOwner(account, write)) throw CoWatchUnavailableException()
    }.onFailure { if (it is CancellationException) throw it }

    override fun observeCompanions(): Flow<List<LinkedCompanion>> = whenAvailable {
        links.selectAll().asFlow().mapToList(dispatchers.io).map { rows -> rows.map { it.toCompanion() } }
    }

    override fun observeCompanionPool(companionUserId: String): Flow<List<PoolItem>> = whenAvailable {
        combine(
            links.selectById(companionUserId).asFlow().mapToOneOrNull(dispatchers.io),
            pools.selectInForCompanion(companionUserId).asFlow().mapToList(dispatchers.io),
        ) { link, rows ->
            // Kept while unlinked, for a later link with the same person, and never shown meanwhile (#1742).
            if (link?.state() == CompanionState.ACTIVE) rows.map { it.toPoolItem() } else emptyList()
        }
    }

    override fun observePoolSettings(): Flow<PoolSettings> = settings.selectSettings().asFlow().mapToOneOrNull(dispatchers.io).map { row ->
        PoolSettings(
            source = row?.coWatchPoolListId?.let { PoolSource.Named(it) } ?: PoolSource.NotStarted,
            includeSeenByDefault = row?.coWatchIncludeSeen ?: true,
        )
    }

    override suspend fun availableAccount(): String? = withContext(dispatchers.io) {
        signedInAccount()?.takeIf { availabilityOf(it, libraryOwner()) == CoWatchAvailability.AVAILABLE }
    }

    override suspend fun recordIssuedInvite(code: InviteCode) = withContext(dispatchers.io) {
        // Nothing is addressed yet: this row only remembers the nonce, so an
        // acceptance that comes back can be matched against a code this account
        // actually issued. It is not pushed until somebody answers.
        Unit
    }

    override suspend fun acceptInvite(account: String, code: InviteCode): Result<Unit> = asOwnerResult(account) {
        val now = clock.nowEpochMs()
        val existing = links.selectById(code.userId).awaitAsOneOrNull()
        links.upsert(
            companionUserId = code.userId,
            localName = existing?.localName,
            nonce = code.nonce,
            state = STATE_ACCEPTED,
            remoteState = existing?.remoteState,
            createdAtEpochMs = existing?.createdAtEpochMs ?: now,
            updatedAtEpochMs = now,
            isDirty = true,
            deleted = false,
        )
    }

    override suspend fun confirmCompanion(companionUserId: String): Result<Unit> = asOwnerResult {
        links.setState(state = STATE_ACCEPTED, now = clock.nowEpochMs(), companionUserId = companionUserId)
    }

    override suspend fun setLocalName(companionUserId: String, localName: String?) {
        // Not stamped and not dirtied: what one person calls another never
        // leaves this device, so it is not a change anyone else can observe.
        asOwner { links.setLocalName(localName = localName?.trim()?.ifBlank { null }, companionUserId = companionUserId) }
    }

    override suspend fun unlink(companionUserId: String) {
        asOwner {
            val now = clock.nowEpochMs()
            // Both halves together. Revoking the link but leaving the pool rows
            // would leave a readable copy on the server, addressed to someone
            // this account no longer has a relationship with.
            links.softDelete(now = now, companionUserId = companionUserId)
            pools.softDeleteAllOutForCompanion(now = now, companionUserId = companionUserId)
            // Their titles stay stored and stop being shown ([observeCompanionPool]).
            // They do not republish what has not changed, so a new link would
            // otherwise start empty (#1742). What their own device already
            // pulled of ours is beyond reach until it next syncs — the UI says
            // so rather than implying otherwise (ADR 0022).
        }
    }

    override suspend fun setPoolSource(source: PoolSource) = writeSettings {
        settings.updateCoWatchPoolListId((source as? PoolSource.Named)?.listId)
    }

    override suspend fun setIncludeSeenByDefault(include: Boolean) = writeSettings {
        settings.updateCoWatchIncludeSeen(include)
    }

    /** The defaults are this device's, not an account's, so they need no owner; they only wait for a pending account choice. */
    private suspend fun writeSettings(write: suspend () -> Unit) = withContext(dispatchers.io) {
        val me = signedInAccount()
        database.transaction {
            if (availabilityOf(me, libraryOwner()) == CoWatchAvailability.ACCOUNT_CHOICE_PENDING) return@transaction
            settings.ensureRow()
            write()
        }
    }

    override suspend fun publishPool(account: String, items: List<PoolItem>) {
        asOwner(account) {
            val now = clock.nowEpochMs()
            val wanted = items.associateBy { it.mediaId.toString() }
            links.selectAll().awaitAsList().filter { it.toCompanion().state == CompanionState.ACTIVE }.forEach { link ->
                publishTo(link.companionUserId, wanted, now)
            }
        }
    }

    private suspend fun publishTo(companionUserId: String, wanted: Map<String, PoolItem>, now: Long) {
        val published = pools.selectOutForCompanion(companionUserId).awaitAsList()
        published.filterNot { it.mediaId in wanted }.forEach { gone ->
            pools.softDeleteOut(now = now, companionUserId = companionUserId, mediaId = gone.mediaId)
        }
        wanted.forEach { (mediaId, item) ->
            // Only re-stamp what actually changed: a stamp is what the
            // server compares, so restamping an unchanged row would let
            // this device beat another one's real edit for no reason.
            if (published.firstOrNull { it.mediaId == mediaId }?.unchangedFrom(item) == true) return@forEach
            pools.upsertOut(
                companionUserId = companionUserId,
                mediaId = mediaId,
                mediaType = item.mediaType.wireName,
                title = item.title,
                posterUrl = item.posterUrl,
                genres = item.genres.joinToString(","),
                runtimeMinutes = item.runtimeMinutes?.toLong(),
                started = item.started,
                seen = item.seen,
                pinned = item.pinned,
                updatedAtEpochMs = now,
                isDirty = true,
                deleted = false,
                flatrateProviderIds = item.providerIds.joinToString(","),
            )
        }
    }

    private suspend fun CompanionLinkRow.toCompanion() = LinkedCompanion(
        userId = companionUserId,
        localName = localName,
        state = state(),
        poolPublishedAtEpochMs = pools.lastPublishedAt(companionUserId).awaitAsOneOrNull()?.lastPublishedAtEpochMs,
    )

    private fun CompanionLinkRow.state(): CompanionState = stateOf(state, remoteState, deleted)

    private fun CompanionPoolInRow.toPoolItem() = PoolItem(
        mediaId = MediaId.parse(mediaId),
        mediaType = MediaType.fromWire(mediaType),
        title = title,
        posterUrl = posterUrl,
        genres = if (genres.isBlank()) emptyList() else genres.split(","),
        runtimeMinutes = runtimeMinutes?.toInt(),
        started = started,
        seen = seen,
        pinned = pinned,
        providerIds = if (flatrateProviderIds.isBlank()) emptySet() else flatrateProviderIds.split(",").toSet(),
    )

    private fun com.codingpit.muviss.core.database.CompanionPoolOut.unchangedFrom(item: PoolItem) = title == item.title &&
        posterUrl == item.posterUrl &&
        started == item.started &&
        seen == item.seen &&
        pinned == item.pinned &&
        runtimeMinutes?.toInt() == item.runtimeMinutes &&
        (if (flatrateProviderIds.isBlank()) emptySet() else flatrateProviderIds.split(",").toSet()) == item.providerIds &&
        !deleted

    internal companion object {
        const val STATE_ACCEPTED = "ACCEPTED"
        const val STATE_INVITED = "INVITED"
        const val STATE_REVOKED = "REVOKED"

        fun availabilityOf(signedIn: String?, owner: String?): CoWatchAvailability = when {
            signedIn == null || owner == null -> CoWatchAvailability.NOT_READY
            signedIn == owner -> CoWatchAvailability.AVAILABLE
            else -> CoWatchAvailability.ACCOUNT_CHOICE_PENDING
        }

        /**
         * Both halves decide the state, which is why neither column alone is
         * enough: a link is an agreement between two rows with different owners.
         */
        fun stateOf(mine: String, theirs: String?, deleted: Boolean): CompanionState = when {
            deleted || mine == STATE_REVOKED || theirs == STATE_REVOKED -> CompanionState.REVOKED
            mine == STATE_ACCEPTED && theirs == STATE_ACCEPTED -> CompanionState.ACTIVE
            theirs == STATE_ACCEPTED -> CompanionState.AWAITING_CONFIRMATION
            else -> CompanionState.INVITED
        }
    }
}
