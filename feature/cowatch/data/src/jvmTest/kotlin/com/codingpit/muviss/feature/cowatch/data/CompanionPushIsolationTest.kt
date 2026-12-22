@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionRecipientGoneException
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Refuses a request with a row for one of [gone], as the server's foreign key does, and [failFor] with another failure. */
private class RefusingCompanionBackend(private val gone: Set<String>, private val failFor: String? = null) : CompanionBackend {
    val requests = mutableListOf<Set<String>>()
    var pulls = 0
    var onPush: suspend (Set<String>) -> Unit = {}

    override suspend fun push(changes: CompanionChangeSet): Result<Unit> {
        val recipients = (changes.links.map { it.recipientId } + changes.poolEntries.map { it.recipientId }).toSet()
        requests += recipients
        onPush(recipients)
        return when {
            recipients.any { it in gone } -> Result.failure(CompanionRecipientGoneException())
            failFor in recipients -> Result.failure(IllegalStateException("offline"))
            else -> Result.success(Unit)
        }
    }

    override suspend fun pull(after: Map<CompanionTable, SyncCursor>, onPage: suspend (CompanionPage) -> Unit): Result<Unit> {
        pulls++
        return Result.success(Unit)
    }
}

/** #1741: rows for a deleted account are refused on their own, and everybody else's co-watch goes on. */
class CompanionPushIsolationTest {

    private val database = inMemoryDatabase()
    private val backend = GateSyncBackend(grantedUntil = 10_000L)

    private fun syncer(companion: CompanionBackend) = CompanionSyncer(
        database = database,
        backend = backend,
        companionBackend = companion,
        dispatchers = GateDispatchers(UnconfinedTestDispatcher()),
        clock = FakeClock(1_000L),
    )

    /** A full pull is not due, so a failed push would end the cycle. */
    private suspend fun pulledRecently() = database.syncCursorQueries.upsert("_lastCompanionFullPullAt", 999L)

    private suspend fun dirtyLink(companion: String) = database.companionLinkQueries.upsert(companion, null, "nonce", "ACCEPTED", null, 1L, 100L, true, false)

    private suspend fun dirtyPool(companion: String) = database.companionPoolQueries.upsertOut(companion, "movie-1", "MOVIE", "A title", null, "", null, false, false, false, 100L, true, false, "")

    private suspend fun waiting(): Set<String> = (
        database.companionLinkQueries.selectDirty().awaitAsList().map { it.companionUserId } +
            database.companionPoolQueries.selectDirtyOut().awaitAsList().map { it.companionUserId }
        ).toSet()

    @Test
    fun `only the gone account's rows are refused, and the cycle still pulls`() = runTest {
        pulledRecently()
        listOf("gone", "friend").forEach { dirtyLink(it) }
        listOf("gone", "carol").forEach { dirtyPool(it) }
        val companion = RefusingCompanionBackend(gone = setOf("gone"))

        val result = syncer(companion).syncNow().getOrThrow()

        assertEquals(CompanionSyncResult.Synced, result)
        assertEquals(1, companion.pulls)
        assertEquals(listOf(setOf("gone", "friend", "carol"), setOf("gone"), setOf("friend"), setOf("carol")), companion.requests)
        assertEquals(emptySet(), waiting(), "rows nobody can receive are not kept for the next cycle")
    }

    @Test
    fun `with nobody gone everything goes in one request`() = runTest {
        pulledRecently()
        listOf("friend", "carol").forEach { dirtyLink(it) }
        val companion = RefusingCompanionBackend(gone = emptySet())

        syncer(companion).syncNow().getOrThrow()

        assertEquals(listOf(setOf("friend", "carol")), companion.requests)
    }

    @Test
    fun `another failure while going one by one is still a failure, and keeps what was not sent`() = runTest {
        pulledRecently()
        listOf("friend", "gone", "offline", "later").forEach { dirtyLink(it) }
        val companion = RefusingCompanionBackend(gone = setOf("gone"), failFor = "offline")

        val failure = syncer(companion).syncNow().exceptionOrNull()

        assertEquals("offline", failure?.message)
        assertEquals(0, companion.pulls)
        assertEquals(setOf("offline", "later"), waiting())
    }

    @Test
    fun `an edit made while a gone account's row is refused stays waiting`() = runTest {
        pulledRecently()
        dirtyLink("gone")
        val companion = RefusingCompanionBackend(gone = setOf("gone"))
        companion.onPush = { database.companionLinkQueries.setState(state = "ACCEPTED", now = 200L, companionUserId = "gone") }

        syncer(companion).syncNow().getOrThrow()

        assertEquals(setOf("gone"), waiting(), "only the version that was refused is settled")
    }

    private suspend fun ownedBy(account: String) {
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner(account)
    }

    @Test
    fun `a link to the signed-in account itself is deleted with its pool rows, and not sent`() = runTest {
        pulledRecently()
        ownedBy("me")
        listOf("me", "friend").forEach { dirtyLink(it) }
        listOf("me", "friend").forEach { dirtyPool(it) }
        val companion = RefusingCompanionBackend(gone = emptySet())

        assertEquals(CompanionSyncResult.Synced, syncer(companion).syncNow().getOrThrow())

        assertEquals(listOf(setOf("friend")), companion.requests)
        assertEquals(listOf("friend"), database.companionLinkQueries.selectAll().awaitAsList().map { it.companionUserId })
        assertEquals(emptySet(), waiting())
    }

    @Test
    fun `while the library is still another account's, its link to the signed-in one is kept`() = runTest {
        pulledRecently()
        ownedBy("previous")
        dirtyLink("me")

        syncer(RefusingCompanionBackend(gone = emptySet(), failFor = "me")).syncNow()

        assertEquals(listOf("me"), database.companionLinkQueries.selectAll().awaitAsList().map { it.companionUserId })
    }
}
