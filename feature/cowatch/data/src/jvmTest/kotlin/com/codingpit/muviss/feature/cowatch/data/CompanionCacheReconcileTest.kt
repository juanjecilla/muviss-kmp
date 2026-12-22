@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
import com.codingpit.muviss.core.sync.companion.CompanionPullReport
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val DAY_MS = 24L * 60 * 60 * 1000
private const val NOW = 100 * DAY_MS
private const val FULL_PULL_KEY = "_lastCompanionFullPullAt"

/** The co-watch transport: [pages] are what the server returns for the pull, or [failure] if it fails. */
private class ReconcileCompanionBackend(
    var pages: List<CompanionPage> = emptyList(),
    var failure: Throwable? = null,
    var pushFailure: Throwable? = null,
    var onPull: () -> Unit = {},
    var report: CompanionPullReport = LIVE_PULL,
) : CompanionBackend {
    /** Where each pull started from: empty is a pull from the beginning. */
    val pulledFrom = mutableListOf<Map<CompanionTable, SyncCursor>>()

    override suspend fun push(changes: CompanionChangeSet): Result<Unit> = pushFailure?.let { Result.failure(it) } ?: Result.success(Unit)

    override suspend fun pull(
        after: Map<CompanionTable, SyncCursor>,
        onPage: suspend (CompanionPage) -> Unit,
    ): Result<CompanionPullReport> {
        pulledFrom += after
        onPull()
        return runCatching {
            pages.forEach { onPage(it) }
            failure?.let { throw it }
            report
        }
    }
}

/**
 * #1341, #1438: what a Companion published is dropped here by a pulled tombstone only. Deleting their account cascades
 * its rows server-side with no tombstone, so an incremental pull never mentions them. Once a week the pull starts from
 * the beginning, and what it does not return is gone.
 */
class CompanionCacheReconcileTest {

    private lateinit var database: MuvissDatabase
    private val clock = FakeClock(NOW)
    private val backend = GateSyncBackend(grantedUntil = NOW + DAY_MS)

    @BeforeTest
    fun setUp() = runTest {
        database = inMemoryDatabase()
        database.libraryOwnedBy("me")
    }

    private suspend fun cache(companion: String, mediaId: String) = database.companionPoolQueries.upsertIn(
        companionUserId = companion,
        mediaId = mediaId,
        mediaType = "MOVIE",
        title = "cached",
        posterUrl = null,
        genres = "",
        runtimeMinutes = null,
        started = false,
        seen = false,
        pinned = false,
        publishedAtEpochMs = 100L,
        flatrateProviderIds = "",
    )

    private suspend fun link(companion: String, mine: String, theirs: String?) = database.companionLinkQueries.upsert(
        companionUserId = companion,
        localName = null,
        nonce = "nonce",
        state = mine,
        remoteState = theirs,
        createdAtEpochMs = 100L,
        updatedAtEpochMs = 200L,
        isDirty = false,
        deleted = false,
    )

    private fun syncer(companion: CompanionBackend) = CompanionSyncer(
        database = database,
        backend = backend,
        companionBackend = companion,
        dispatchers = GateDispatchers(UnconfinedTestDispatcher()),
        clock = clock,
    )

    /** A device whose last complete pull was at [atEpochMs], and which has pulled since. */
    private suspend fun pulledFullyAt(atEpochMs: Long) {
        database.syncCursorQueries.upsert(FULL_PULL_KEY, atEpochMs)
        database.syncCursorQueries.upsert(CompanionTable.POOL_ENTRY.wireName, 7L)
    }

    private suspend fun lastFullPullAt(): Long? = database.syncCursorQueries.selectByName(FULL_PULL_KEY).awaitAsOneOrNull()?.seq

    private suspend fun linkTo(companion: String) = database.companionLinkQueries.selectById(companion).awaitAsOneOrNull()

    private suspend fun cachedKeys(): List<Pair<String, String>> = database.companionPoolQueries.selectAllIn().awaitAsList().map { it.companionUserId to it.mediaId }.sortedBy { it.second }

    private fun liveRowFrom(companion: String, mediaId: String) = CompanionPoolEntryChange(
        userId = companion,
        recipientId = "me",
        mediaId = mediaId,
        mediaType = "MOVIE",
        title = "live",
        posterUrl = null,
        genres = "",
        runtimeMinutes = null,
        started = false,
        seen = false,
        pinned = false,
        updatedAtEpochMs = 300L,
        deleted = false,
    )

    private fun poolPage(vararg rows: CompanionPoolEntryChange) = CompanionPage(CompanionTable.POOL_ENTRY, CompanionChangeSet(poolEntries = rows.toList()), SyncCursor(9L))

    private fun linkPage(vararg rows: CompanionLinkChange) = CompanionPage(CompanionTable.LINK, CompanionChangeSet(links = rows.toList()), SyncCursor(8L))

    private fun statementFrom(companion: String, state: String = "ACCEPTED", deleted: Boolean = false) = CompanionLinkChange(
        userId = companion,
        recipientId = "me",
        state = state,
        nonce = "nonce",
        createdAtEpochMs = 100L,
        updatedAtEpochMs = 300L,
        deleted = deleted,
    )

    @Test
    fun `a complete pull drops cached copies the server no longer returns, including a deleted companion's`() = runTest {
        cache("friend", "movie-1")
        cache("friend", "movie-2")
        cache("deleted-account", "movie-3")

        syncer(ReconcileCompanionBackend(listOf(poolPage(liveRowFrom("friend", "movie-1"))))).syncNow().getOrThrow()

        assertEquals(listOf("friend" to "movie-1"), cachedKeys())
        assertEquals(NOW, lastFullPullAt())
    }

    @Test
    fun `a pull inside the week starts from the cursors and leaves cached copies alone`() = runTest {
        val before = NOW - 7 * DAY_MS + 1
        pulledFullyAt(before)
        cache("friend", "movie-1")
        cache("deleted-account", "movie-3")
        link("deleted-account", mine = "ACCEPTED", theirs = "ACCEPTED")
        val transport = ReconcileCompanionBackend()

        syncer(transport).syncNow().getOrThrow()

        assertEquals(listOf(mapOf(CompanionTable.POOL_ENTRY to SyncCursor(7L))), transport.pulledFrom)
        assertEquals(2, cachedKeys().size)
        assertEquals("ACCEPTED", linkTo("deleted-account")?.remoteState)
        assertEquals(before, lastFullPullAt(), "an incremental pull is not a complete one")
    }

    @Test
    fun `a week after the last complete pull the next one starts from the beginning`() = runTest {
        pulledFullyAt(NOW - 7 * DAY_MS)
        cache("deleted-account", "movie-3")
        val transport = ReconcileCompanionBackend()

        syncer(transport).syncNow().getOrThrow()

        assertEquals(listOf(emptyMap()), transport.pulledFrom)
        assertEquals(emptyList(), cachedKeys())
        assertEquals(NOW, lastFullPullAt())
    }

    @Test
    fun `a complete pull that fails part-way drops nothing and is still due`() = runTest {
        cache("friend", "movie-1")
        cache("friend", "movie-2")
        link("friend", mine = "ACCEPTED", theirs = "ACCEPTED")

        syncer(ReconcileCompanionBackend(listOf(poolPage(liveRowFrom("friend", "movie-1"))), failure = IllegalStateException("offline"))).syncNow()

        assertEquals(listOf("friend" to "movie-1", "friend" to "movie-2"), cachedKeys())
        assertEquals("ACCEPTED", linkTo("friend")?.remoteState)
        assertNull(lastFullPullAt())
    }

    /** An unentitled pull is `200 []`, which looks exactly like "everything is gone". */
    @Test
    fun `a grant that lapses during a complete pull drops nothing and is still due`() = runTest {
        cache("friend", "movie-1")
        link("friend", mine = "ACCEPTED", theirs = "ACCEPTED")

        val result = syncer(ReconcileCompanionBackend(onPull = { backend.grantedUntil = null })).syncNow().getOrThrow()

        assertEquals(CompanionSyncResult.NotEntitled, result)
        assertEquals(listOf("friend" to "movie-1"), cachedKeys())
        assertEquals("ACCEPTED", linkTo("friend")?.remoteState)
        assertNull(lastFullPullAt())
    }

    /** #1742: the server may have ended it already, since the device does not know the server's time exactly. */
    @Test
    fun `a complete pull that ends with a minute or less left on the grant drops nothing and is still due`() = runTest {
        cache("friend", "movie-1")

        syncer(ReconcileCompanionBackend(report = CompanionPullReport(grantLeftMs = 60_000))).syncNow().getOrThrow()
        assertEquals(listOf("friend" to "movie-1"), cachedKeys())
        assertNull(lastFullPullAt())

        syncer(ReconcileCompanionBackend(report = CompanionPullReport(grantLeftMs = 60_001))).syncNow().getOrThrow()
        assertEquals(emptyList(), cachedKeys())
        assertEquals(NOW, lastFullPullAt())
    }

    /** #1862: a renewal during the pull leaves a live grant stored, which says nothing about the reads made before it. */
    @Test
    fun `a complete pull that lost its grant at any point drops nothing, keeps what arrived and is still due`() = runTest {
        cache("friend", "movie-1")
        link("friend", mine = "ACCEPTED", theirs = "ACCEPTED")
        link("deleted-account", mine = "INVITED", theirs = "ACCEPTED")
        val transport = ReconcileCompanionBackend(listOf(poolPage(liveRowFrom("friend", "movie-2"))), report = CompanionPullReport(grantLeftMs = 0))

        val result = syncer(transport).syncNow().getOrThrow()

        assertEquals(CompanionSyncResult.NotEntitled, result)
        assertEquals(listOf("friend" to "movie-1", "friend" to "movie-2"), cachedKeys())
        assertEquals("ACCEPTED", linkTo("friend")?.remoteState)
        assertNotNull(linkTo("deleted-account"))
        assertNull(lastFullPullAt())
    }

    @Test
    fun `another account signing in during a complete pull drops nothing and is still due`() = runTest {
        cache("friend", "movie-1")
        val transport = ReconcileCompanionBackend(
            onPull = { backend.current.value = SyncSession(SyncBackendId.SUPABASE, "someone-else", null, "access", null, null) },
        )

        val failure = syncer(transport).syncNow().exceptionOrNull()

        assertIs<CompanionAccountChangedException>(failure)
        assertEquals(listOf("friend" to "movie-1"), cachedKeys())
        assertNull(lastFullPullAt())
    }

    @Test
    fun `a companion whose statement is gone is no longer linked, and nothing of ours is re-sent`() = runTest {
        link("friend", mine = "ACCEPTED", theirs = "ACCEPTED")
        link("deleted-account", mine = "ACCEPTED", theirs = "ACCEPTED")

        syncer(ReconcileCompanionBackend(listOf(linkPage(statementFrom("friend"))))).syncNow().getOrThrow()

        assertEquals("ACCEPTED", linkTo("friend")?.remoteState)
        val gone = assertNotNull(linkTo("deleted-account"), "our own statement is ours to withdraw")
        assertNull(gone.remoteState)
        assertEquals("ACCEPTED", gone.state)
        assertEquals(200L, gone.updatedAtEpochMs)
        assertFalse(gone.isDirty)
    }

    @Test
    fun `a companion who revoked the link is still served and stays revoked`() = runTest {
        link("friend", mine = "ACCEPTED", theirs = "ACCEPTED")

        syncer(ReconcileCompanionBackend(listOf(linkPage(statementFrom("friend", deleted = true))))).syncNow().getOrThrow()

        assertEquals("REVOKED", linkTo("friend")?.remoteState)
    }

    /** That row holds nothing but their invitation. Kept without it, it would read as one we sent. */
    @Test
    fun `an invitation we never answered goes with the account that sent it`() = runTest {
        link("deleted-account", mine = "INVITED", theirs = "ACCEPTED")

        syncer(ReconcileCompanionBackend()).syncNow().getOrThrow()

        assertNull(linkTo("deleted-account"))
    }

    /** The server refuses a row addressed to a deleted account, so without this the pull that shows it is gone never runs. */
    @Test
    fun `a push that fails does not stop a complete pull that is due, and is still reported`() = runTest {
        cache("deleted-account", "movie-3")
        link("deleted-account", mine = "ACCEPTED", theirs = "ACCEPTED")
        database.companionLinkQueries.setState(state = "ACCEPTED", now = 300L, companionUserId = "deleted-account")
        val refused = IllegalStateException("409 23503")
        val transport = ReconcileCompanionBackend(pushFailure = refused)

        val failure = syncer(transport).syncNow().exceptionOrNull()

        assertEquals(refused, failure)
        assertEquals(emptyList(), cachedKeys())
        assertNull(linkTo("deleted-account")?.remoteState)
        assertEquals(NOW, lastFullPullAt())

        syncer(transport).syncNow()
        assertEquals(1, transport.pulledFrom.size, "with none due, a failed push still ends the cycle")
    }
}
