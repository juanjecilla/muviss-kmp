@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.CoWatchSwitch
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPullReport
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.cowatch.domain.InviteCode
import com.codingpit.muviss.feature.cowatch.domain.PoolItem
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Records what reached the co-watch transport. Nothing here is ever scripted to fail. */
private class RecordingCompanionBackend : CompanionBackend {
    val pushes = mutableListOf<CompanionChangeSet>()

    override suspend fun push(changes: CompanionChangeSet): Result<Unit> {
        pushes += changes
        return Result.success(Unit)
    }

    override suspend fun pull(
        after: Map<CompanionTable, SyncCursor>,
        onPage: suspend (CompanionPage) -> Unit,
    ): Result<CompanionPullReport> = Result.success(LIVE_PULL)
}

private fun switch(on: Boolean) = object : CoWatchSwitch {
    override val enabled = MutableStateFlow(on)

    override suspend fun isOn() = on
}

/**
 * #1439, the decision this pins: co-watch switched off remotely keeps its local writes. Invite, accept, pool
 * edits and unlink still write rows, and those rows wait in the database for the switch to come back, when the
 * companion cycle sends them. The switch is enforced at the network edge (`CompanionSyncer`), not in the repository.
 */
class CoWatchSwitchedOffLocalWritesTest {

    private lateinit var database: MuvissDatabase
    private lateinit var clock: FakeClock
    private lateinit var dispatchers: AppDispatchers
    private val friend = InviteCode(userId = "friend", nonce = "nonce-1")

    @BeforeTest
    fun setUp() = runTest {
        database = inMemoryDatabase()
        database.libraryOwnedBy("me")
        clock = FakeClock(1_000L)
        dispatchers = GateDispatchers(Dispatchers.Unconfined)
    }

    // One session for the repository and the syncer, as in the app: a grant that never lapses.
    private val session = GateSyncBackend(grantedUntil = 10_000L)

    private fun repository() = SqlDelightCoWatchRepository(database, session, clock, dispatchers)

    private fun syncer(transport: CompanionBackend, on: CoWatchSwitch) = CompanionSyncer(
        database = database,
        backend = session,
        companionBackend = transport,
        dispatchers = dispatchers,
        clock = clock,
        coWatchSwitch = on,
    )

    private fun pool(id: String) = PoolItem(
        mediaId = MediaId.tmdbMovie(id),
        mediaType = MediaType.MOVIE,
        title = "Title $id",
        posterUrl = null,
        genres = emptyList(),
        runtimeMinutes = 100,
        started = false,
        seen = false,
        pinned = false,
    )

    @Test
    fun switched_off_writes_are_kept_locally_and_nothing_is_sent() = runTest {
        val repo = repository()
        val transport = RecordingCompanionBackend()
        val off = switch(false)

        // Accept and then publish a pool, the way a person does before the switch went off.
        repo.acceptInvite("me", friend).getOrThrow()
        database.companionLinkQueries.setRemoteState(remoteState = "ACCEPTED", companionUserId = "friend")
        repo.publishPool("me", listOf(pool("tmdb:movie:603")))
        assertEquals(1, database.companionLinkQueries.selectDirty().awaitAsList().size)
        assertEquals(1, database.companionPoolQueries.selectDirtyOut().awaitAsList().size)

        // The cycle the coordinator would run while the switch is off.
        assertEquals(CompanionSyncResult.Disabled, syncer(transport, off).syncNow().getOrThrow())

        assertTrue(transport.pushes.isEmpty(), "a switched-off co-watch sends nothing")
        assertEquals(1, database.companionLinkQueries.selectDirty().awaitAsList().size, "the link waits for the switch")
        assertEquals(1, database.companionPoolQueries.selectDirtyOut().awaitAsList().size, "the pool entry waits for the switch")
    }

    @Test
    fun a_local_co_watch_write_is_counted_as_pending_so_the_change_trigger_can_wake() = runTest {
        val repo = repository()
        val transport = RecordingCompanionBackend()
        val syncer = syncer(transport, switch(true))

        assertEquals(0L, syncer.pendingChanges.first())

        repo.acceptInvite("me", friend).getOrThrow()
        assertEquals(1L, syncer.pendingChanges.first(), "an invite accepted here is a change waiting to be sent")

        syncer.syncNow().getOrThrow()
        assertEquals(0L, syncer.pendingChanges.first(), "once sent, nothing is pending")
    }

    @Test
    fun unlink_while_switched_off_tombstones_locally_and_is_sent_when_the_switch_returns() = runTest {
        val repo = repository()
        val transport = RecordingCompanionBackend()
        repo.acceptInvite("me", friend).getOrThrow()
        database.companionLinkQueries.setRemoteState(remoteState = "ACCEPTED", companionUserId = "friend")
        repo.publishPool("me", listOf(pool("tmdb:movie:603")))

        // Unlink with the switch off: the local tombstone is written, and the cache for them is dropped at once.
        repo.unlink("friend")

        val link = assertNotNull(database.companionLinkQueries.selectById("friend").awaitAsOneOrNull())
        assertTrue(link.deleted, "unlink still tombstones the link while switched off")
        assertTrue(database.companionPoolQueries.selectOutForCompanion("friend").awaitAsList().isEmpty(), "our published copy is cleared as before")
        assertTrue(transport.pushes.isEmpty(), "the tombstone waits for the switch")

        // Switch back on: the cycle sends the tombstones and clears them.
        assertEquals(CompanionSyncResult.Synced, syncer(transport, switch(true)).syncNow().getOrThrow())

        val sentLinks = transport.pushes.flatMap { it.links }
        assertTrue(sentLinks.any { it.recipientId == "friend" && it.deleted }, "the unlink reaches the server once the switch is on")
        assertTrue(database.companionLinkQueries.selectDirty().awaitAsList().isEmpty(), "sent rows are no longer dirty")
    }
}
