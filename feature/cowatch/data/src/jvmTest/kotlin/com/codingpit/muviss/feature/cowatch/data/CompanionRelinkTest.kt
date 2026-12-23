@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPullReport
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private class OneLinkBackend(private val link: CompanionLinkChange) : CompanionBackend {
    override suspend fun push(changes: CompanionChangeSet): Result<Unit> = Result.success(Unit)

    override suspend fun pull(
        after: Map<CompanionTable, SyncCursor>,
        onPage: suspend (CompanionPage) -> Unit,
    ): Result<CompanionPullReport> = runCatching {
        onPage(CompanionPage(CompanionTable.LINK, CompanionChangeSet(links = listOf(link)), SyncCursor(8L)))
        LIVE_PULL
    }
}

/** #1886: a companion this device unlinked can ask to link again. */
class CompanionRelinkTest {

    private lateinit var database: MuvissDatabase

    @BeforeTest
    fun setUp() = runTest {
        database = inMemoryDatabase()
        database.libraryOwnedBy("me")
        database.companionLinkQueries.upsert("friend", null, "old-nonce", SqlDelightCoWatchRepository.STATE_REVOKED, "ACCEPTED", 1L, UNLINKED_AT, false, true)
    }

    private suspend fun pull(nonce: String, updatedAt: Long, deleted: Boolean = false) = CompanionSyncer(
        database = database,
        backend = GateSyncBackend(grantedUntil = 10_000L),
        companionBackend = OneLinkBackend(CompanionLinkChange("friend", "me", "ACCEPTED", nonce, 1L, updatedAt, deleted)),
        dispatchers = GateDispatchers(UnconfinedTestDispatcher()),
        clock = FakeClock(1_000L),
    ).syncNow()

    private suspend fun visible() = database.companionLinkQueries.selectAll().awaitAsList()
        .map { listOf(it.companionUserId, it.state, it.remoteState, it.nonce) }

    @Test
    fun `an acceptance made after the unlink is shown as a request`() = runTest {
        pull(nonce = "new-nonce", updatedAt = UNLINKED_AT + 1)

        assertEquals(listOf(listOf("friend", SqlDelightCoWatchRepository.STATE_INVITED, "ACCEPTED", "new-nonce")), visible())
        assertEquals(false, database.companionLinkQueries.selectById("friend").awaitAsOneOrNull()?.isDirty)
    }

    @Test
    fun `what they wrote before the unlink does not bring the link back`() = runTest {
        pull(nonce = "new-nonce", updatedAt = UNLINKED_AT - 1)

        assertEquals(emptyList(), visible())
    }

    @Test
    fun `an edit of the link that was unlinked does not bring it back`() = runTest {
        pull(nonce = "old-nonce", updatedAt = UNLINKED_AT + 1)

        assertEquals(emptyList(), visible())
    }

    @Test
    fun `their own unlink does not bring it back`() = runTest {
        pull(nonce = "new-nonce", updatedAt = UNLINKED_AT + 1, deleted = true)

        assertEquals(emptyList(), visible())
    }

    private companion object {
        const val UNLINKED_AT = 500L
    }
}
