@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPullReport
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Accepts every push, and answers a pull with one page that would move the link cursor. */
private class CountingCompanionBackend : CompanionBackend {
    var pushes = 0
    var pulls = 0

    override suspend fun push(changes: CompanionChangeSet): Result<Unit> {
        pushes++
        return Result.success(Unit)
    }

    override suspend fun pull(after: Map<CompanionTable, SyncCursor>, onPage: suspend (CompanionPage) -> Unit): Result<CompanionPullReport> = runCatching {
        pulls++
        onPage(CompanionPage(CompanionTable.LINK, CompanionChangeSet(), SyncCursor(42L)))
        LIVE_PULL
    }
}

/** The co-watch rows, cursors and cache on a device belong to the library's owner, so only that account's cycle runs. */
class CompanionSyncerOwnerTest {

    private val database = inMemoryDatabase()

    // Without a grant, so a cycle that got as far as the paid gate would renew the session.
    private val backend = GateSyncBackend(grantedUntil = null, renewedGrant = 10_000L)
    private val companion = CountingCompanionBackend()

    private fun syncer() = CompanionSyncer(
        database = database,
        backend = backend,
        companionBackend = companion,
        dispatchers = GateDispatchers(UnconfinedTestDispatcher()),
        clock = FakeClock(1_000L),
    )

    /** One row of ours to send, and one answered link with its cached copy, which a complete pull that omits them drops. */
    private suspend fun seedRows() {
        database.companionLinkQueries.upsert("friend", null, "nonce", "ACCEPTED", "ACCEPTED", 1L, 100L, true, false)
        database.companionPoolQueries.upsertOut("friend", "movie-1", "MOVIE", "Ours", null, "", null, false, false, false, 100L, true, false, "")
        database.companionPoolQueries.upsertIn("friend", "movie-2", "MOVIE", "Theirs", null, "", null, false, false, false, 100L, "")
    }

    private suspend fun everything() = listOf(
        database.companionLinkQueries.selectAll().awaitAsList(),
        database.companionPoolQueries.selectDirtyOut().awaitAsList(),
        database.companionPoolQueries.selectAllIn().awaitAsList(),
        database.syncCursorQueries.selectAll().awaitAsList(),
    )

    private suspend fun assertWaits() {
        seedRows()
        val before = everything()

        assertEquals(CompanionSyncResult.NotLibraryOwner, syncer().syncNow().getOrThrow())

        assertEquals(0, backend.refreshes + companion.pushes + companion.pulls)
        assertEquals(before, everything(), "rows, cache and cursors are as they were")
    }

    @Test
    fun `nothing is sent, read or dropped while the library is another account's`() = runTest {
        database.libraryOwnedBy("previous")
        assertWaits()
    }

    @Test
    fun `nothing is sent, read or dropped while the library is nobody's yet`() = runTest {
        assertWaits()
    }

    @Test
    fun `the owner's cycle runs`() = runTest {
        database.libraryOwnedBy("me")
        seedRows()

        assertEquals(CompanionSyncResult.Synced, syncer().syncNow().getOrThrow())

        assertEquals(1, companion.pushes)
        assertEquals(1, companion.pulls)
    }
}
