@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.CoWatchSwitch
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.ServerEntitlement
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.sync.SyncWriteRefusedException
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.cowatch.domain.PoolItem
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class GateDispatchers(d: CoroutineDispatcher) : AppDispatchers {
    override val default = d
    override val io = d
}

/**
 * A signed-in session whose grant is [grantedUntil] (null: no `sync_until` claim); a renewal grants
 * [renewedGrant], and runs [onRefresh] first so a test can sign another account in during it.
 */
private class GateSyncBackend(var grantedUntil: Long?, private val renewedGrant: Long? = null) : SyncBackend {
    val current = MutableStateFlow<SyncSession?>(
        SyncSession(SyncBackendId.SUPABASE, "me", null, "access", null, null),
    )
    var refreshes = 0
    var onRefresh: () -> Unit = {}
    override val id = SyncBackendId.SUPABASE
    override val session: Flow<SyncSession?> = current

    override suspend fun syncGrantedUntil(): Long? = grantedUntil

    override suspend fun refreshSession(): Result<SyncSession> {
        refreshes++
        onRefresh()
        grantedUntil = renewedGrant
        return Result.success(current.value!!)
    }

    override suspend fun signInAnonymously(): Result<SyncSession> = error("not used by the syncer")
    override suspend fun beginOAuth(provider: OAuthProvider, redirectUri: String): Result<String> = error("not used by the syncer")
    override suspend fun completeOAuth(authCode: String): Result<SyncSession> = error("not used by the syncer")
    override suspend fun signOut() = Unit
    override suspend fun push(changes: SyncChangeSet): Result<Unit> = error("not used by the syncer")
    override suspend fun pull(after: Map<SyncTable, SyncCursor>, onPage: suspend (SyncPage) -> Unit): Result<Unit> = error("not used by the syncer")
    override suspend fun fetchEntitlement(): Result<ServerEntitlement?> = error("not used by the syncer")
    override suspend fun deleteAccount(accountId: String): Result<Unit> = error("not used by the syncer")
}

/** The co-watch transport, scripted: [onPush] and [onPull] run first, so a test can make the grant lapse at that moment. */
private class ScriptedCompanionBackend(
    var pushResult: Result<Unit> = Result.success(Unit),
    var onPush: () -> Unit = {},
    var onPull: () -> Unit = {},
    var pushGate: CompletableDeferred<Unit>? = null,
    var pages: List<CompanionPage> = emptyList(),
) : CompanionBackend {
    var pushes = 0
    var pulls = 0
    val pushed = mutableListOf<CompanionChangeSet>()

    override suspend fun push(changes: CompanionChangeSet): Result<Unit> {
        pushes++
        pushed += changes
        onPush()
        pushGate?.await()
        return pushResult
    }

    override suspend fun pull(
        after: Map<CompanionTable, SyncCursor>,
        onPage: suspend (CompanionPage) -> Unit,
    ): Result<Unit> {
        pulls++
        onPull()
        return runCatching { pages.forEach { onPage(it) } }
    }
}

/** #285: the co-watch syncer applies the same `sync_until` gate as the library engine (ADR 0019). */
class CompanionSyncerGateTest {

    private lateinit var database: MuvissDatabase
    private val clock = FakeClock(1_000L)
    private val live = 10_000L
    private val lapsed: Long? = null

    @BeforeTest
    fun setUp() {
        database = inMemoryDatabase()
    }

    private fun syncer(backend: SyncBackend, companion: CompanionBackend, switch: CoWatchSwitch = CoWatchSwitch.AlwaysOn) = CompanionSyncer(
        database = database,
        backend = backend,
        companionBackend = companion,
        dispatchers = GateDispatchers(UnconfinedTestDispatcher()),
        clock = clock,
        coWatchSwitch = switch,
    )

    /** One dirty link, so a push has something to send. */
    private suspend fun dirtyLink() {
        database.companionLinkQueries.upsert(
            companionUserId = "friend",
            localName = null,
            nonce = "nonce",
            state = SqlDelightCoWatchRepository.STATE_INVITED,
            remoteState = null,
            createdAtEpochMs = 500L,
            updatedAtEpochMs = 600L,
            isDirty = true,
            deleted = false,
        )
    }

    @Test
    fun `a switched off co-watch touches nothing, not even to renew the session`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = lapsed, renewedGrant = live)
        val companion = ScriptedCompanionBackend()
        val off = object : CoWatchSwitch {
            override val enabled = MutableStateFlow(false)

            override suspend fun isOn() = false
        }

        assertEquals(CompanionSyncResult.Disabled, syncer(backend, companion, off).syncNow().getOrThrow())
        assertEquals(0, backend.refreshes)
        assertEquals(0, companion.pushes + companion.pulls)
        assertEquals(1, database.companionLinkQueries.selectDirty().awaitAsList().size)
    }

    @Test
    fun `an unpaid account with nothing to renew is not entitled and touches neither push nor pull`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = lapsed)
        val companion = ScriptedCompanionBackend()

        val result = syncer(backend, companion).syncNow().getOrThrow()

        assertEquals(CompanionSyncResult.NotEntitled, result)
        assertEquals(1, backend.refreshes, "a stale token is renewed once before giving up")
        assertEquals(0, companion.pushes, "a dirty row is waiting, and still nothing is sent")
        assertEquals(0, companion.pulls, "an unpaid pull is 200 [] and must not read as synced")
    }

    @Test
    fun `a renewal that carries the grant lets the cycle run`() = runTest {
        val backend = GateSyncBackend(grantedUntil = lapsed, renewedGrant = live)
        val companion = ScriptedCompanionBackend()

        assertEquals(CompanionSyncResult.Synced, syncer(backend, companion).syncNow().getOrThrow())
        assertEquals(1, companion.pulls)
    }

    @Test
    fun `a push refused after the grant lapsed is the paywall and pulls nothing`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend(
            pushResult = Result.failure(SyncWriteRefusedException(IllegalStateException("403 42501"))),
            onPush = { backend.grantedUntil = lapsed },
        )

        assertEquals(CompanionSyncResult.NotEntitled, syncer(backend, companion).syncNow().getOrThrow())
        assertEquals(0, companion.pulls)
    }

    @Test
    fun `a push refused under a live grant stays a failure`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend(
            pushResult = Result.failure(SyncWriteRefusedException(IllegalStateException("403 42501"))),
        )

        val failure = syncer(backend, companion).syncNow().exceptionOrNull()

        assertIs<SyncWriteRefusedException>(failure, "a forged row gets the same 403 and is not the paywall")
        assertEquals(0, companion.pulls)
    }

    @Test
    fun `a grant that lapses during the pull is not reported as synced`() = runTest {
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend(onPull = { backend.grantedUntil = lapsed })

        assertEquals(CompanionSyncResult.NotEntitled, syncer(backend, companion).syncNow().getOrThrow())
    }

    @Test
    fun `a paid cycle pushes what it has, pulls, and clears the rows it sent`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend()

        assertEquals(CompanionSyncResult.Synced, syncer(backend, companion).syncNow().getOrThrow())
        assertEquals(1, companion.pushes)
        val link = companion.pushed.single().links.single()
        assertEquals("me", link.userId)
        assertEquals("friend", link.recipientId)
        assertEquals(600L, link.updatedAtEpochMs)
        assertEquals(1, companion.pulls)
        assertTrue(database.companionLinkQueries.selectDirty().awaitAsList().isEmpty())
    }

    @Test
    fun `a switch that turns off during the push stops the cycle before the pull`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend()
        val turnsOffOnPush = object : CoWatchSwitch {
            override val enabled = MutableStateFlow(true)

            override suspend fun isOn() = companion.pushes == 0
        }

        assertEquals(CompanionSyncResult.Disabled, syncer(backend, companion, turnsOffOnPush).syncNow().getOrThrow())
        assertEquals(1, companion.pushes, "what was already in flight is sent")
        assertEquals(0, companion.pulls, "nothing is read once the switch is off")
    }

    @Test
    fun `signed out is not reported as synced`() = runTest {
        val backend = GateSyncBackend(grantedUntil = live).also { it.current.value = null }
        val companion = ScriptedCompanionBackend()

        assertEquals(CompanionSyncResult.NotSignedIn, syncer(backend, companion).syncNow().getOrThrow())
        assertEquals(0, companion.pushes)
        assertEquals(0, companion.pulls)
    }

    @Test
    fun `a second cycle waits for the one in flight`() = runTest {
        // Overlapping, the later cycle could push and clear a newer edit before the earlier push of the
        // older one lands, which would then overwrite it on the server.
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend(pushGate = CompletableDeferred())
        val syncer = syncer(backend, companion)

        val first = async { syncer.syncNow() }
        val second = async { syncer.syncNow() }
        testScheduler.advanceUntilIdle()
        assertEquals(1, companion.pushes, "the second cycle has not started")

        companion.pushGate!!.complete(Unit)
        first.await().getOrThrow()
        second.await().getOrThrow()
        assertEquals(2, companion.pulls)
    }

    @Test
    fun `a page that arrives after another account signed in is not applied and does not move the cursor`() = runTest {
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend(
            onPull = { backend.current.value = backend.current.value!!.copy(userId = "someone-else") },
            pages = listOf(CompanionPage(CompanionTable.LINK, CompanionChangeSet(), SyncCursor(42L))),
        )

        val result = syncer(backend, companion).syncNow()

        assertTrue(result.isFailure, "a cycle for an account that is no longer signed in is not a success")
        assertTrue(database.syncCursorQueries.selectAll().awaitAsList().none { it.seq == 42L })
    }

    @Test
    fun `a renewal that hands back another account's session stops the cycle before the push`() = runTest {
        // The renewal returns whatever session is stored, so a sign-in during it hands the cycle
        // another account's credentials: rows stamped for "me" must not go out under them.
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = lapsed, renewedGrant = live)
        backend.onRefresh = { backend.current.value = backend.current.value!!.copy(userId = "someone-else") }
        val companion = ScriptedCompanionBackend()

        val result = syncer(backend, companion).syncNow()

        assertIs<CompanionAccountChangedException>(result.exceptionOrNull())
        assertEquals(0, companion.pushes)
        assertEquals(0, companion.pulls)
        assertEquals(1, database.companionLinkQueries.selectDirty().awaitAsList().size, "the row stays waiting for its own account")
    }

    @Test
    fun `a renewal that hands back another account without a grant is an account change, not the paywall`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = lapsed, renewedGrant = lapsed)
        backend.onRefresh = { backend.current.value = backend.current.value!!.copy(userId = "someone-else") }
        val companion = ScriptedCompanionBackend()

        val result = syncer(backend, companion).syncNow()

        assertIs<CompanionAccountChangedException>(result.exceptionOrNull())
        assertEquals(0, companion.pushes + companion.pulls)
    }

    @Test
    fun `a push refused after another account signed in is an account change, not the paywall`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend(
            pushResult = Result.failure(SyncWriteRefusedException(IllegalStateException("403 42501"))),
            onPush = {
                backend.current.value = backend.current.value!!.copy(userId = "someone-else")
                backend.grantedUntil = lapsed
            },
        )

        val result = syncer(backend, companion).syncNow()

        assertIs<CompanionAccountChangedException>(result.exceptionOrNull())
        assertEquals(0, companion.pulls)
    }

    @Test
    fun `an empty pull after another account signed in is not reported as synced`() = runTest {
        val backend = GateSyncBackend(grantedUntil = live)
        val companion = ScriptedCompanionBackend(
            onPull = { backend.current.value = backend.current.value!!.copy(userId = "someone-else") },
        )

        val result = syncer(backend, companion).syncNow()

        assertIs<CompanionAccountChangedException>(result.exceptionOrNull(), "the other account's live grant says nothing about this cycle")
    }

    @Test
    fun `a switch that turns off during the renewal stops the cycle before the push`() = runTest {
        dirtyLink()
        val backend = GateSyncBackend(grantedUntil = lapsed, renewedGrant = live)
        val companion = ScriptedCompanionBackend()
        val offOnceRenewed = object : CoWatchSwitch {
            override val enabled = MutableStateFlow(true)

            override suspend fun isOn() = backend.refreshes == 0
        }

        assertEquals(CompanionSyncResult.Disabled, syncer(backend, companion, offOnceRenewed).syncNow().getOrThrow())
        assertEquals(0, companion.pushes + companion.pulls)
        assertEquals(1, database.companionLinkQueries.selectDirty().awaitAsList().size)
    }

    /**
     * #1887: an incoming link row is not checked against a code this account issued (ADR 0022's 2026-12 amendment).
     * What bounds it is this: an unsolicited row is only ever an invitation, and nothing is published to its author
     * until this account confirms.
     */
    @Test
    fun `an unsolicited link addressed to me is only an invitation and nothing is published to its author`() = runTest {
        val backend = GateSyncBackend(grantedUntil = live)
        val stranger = "00000000-0000-4000-8000-000000000001"
        val unsolicited = CompanionLinkChange(
            userId = stranger,
            recipientId = "me",
            state = SqlDelightCoWatchRepository.STATE_ACCEPTED,
            nonce = "0000000000000000",
            createdAtEpochMs = 500L,
            updatedAtEpochMs = 600L,
            deleted = false,
        )
        val companion = ScriptedCompanionBackend(pages = listOf(CompanionPage(CompanionTable.LINK, CompanionChangeSet(links = listOf(unsolicited)), SyncCursor(1L))))

        syncer(backend, companion).syncNow().getOrThrow()
        val repository = SqlDelightCoWatchRepository(database, backend, clock, GateDispatchers(UnconfinedTestDispatcher()))
        repository.publishPool(
            listOf(PoolItem(MediaId.tmdbMovie("1"), MediaType.MOVIE, "A film", null, emptyList(), null, started = false, seen = false, pinned = true)),
        )

        val link = database.companionLinkQueries.selectById(stranger).awaitAsOneOrNull()
        assertEquals(SqlDelightCoWatchRepository.STATE_INVITED, link?.state, "our own half stays un-accepted until the person confirms")
        assertEquals(emptyList(), database.companionPoolQueries.selectDirtyOut().awaitAsList(), "no pool row is published to someone we have not confirmed")
        assertEquals(emptyList(), database.companionLinkQueries.selectDirty().awaitAsList(), "nothing is pushed back at them either")
    }
}
