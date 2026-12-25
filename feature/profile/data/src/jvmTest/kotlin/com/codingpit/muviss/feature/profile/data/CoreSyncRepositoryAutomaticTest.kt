@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.profile.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.billing.Entitlement
import com.codingpit.muviss.core.billing.EntitlementProvider
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.AutomaticSyncSettings
import com.codingpit.muviss.core.sync.DeepLinkRedirectTarget
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.SignInFeedback
import com.codingpit.muviss.core.sync.SyncAvailability
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCoordinator
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncEngine
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSessionExpiredException
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.profile.domain.AccountChangeChoice
import com.codingpit.muviss.feature.profile.domain.SyncAccountState
import com.codingpit.muviss.feature.profile.domain.SyncFailureKind
import com.codingpit.muviss.feature.profile.domain.SyncOutcomeSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** EPIC 40's additions to [CoreSyncRepository]: the switch, the status line's inputs, typed failures and a session that dies. */
class CoreSyncRepositoryAutomaticTest {

    private class ImmediateDispatchers(d: CoroutineDispatcher) : AppDispatchers {
        override val default = d
        override val io = d
    }

    private class ScriptedBackend(session: SyncSession?) : SyncBackend {
        override val id = SyncBackendId.SUPABASE
        val sessionState = MutableStateFlow(session)
        override val session: Flow<SyncSession?> = sessionState
        var failure: Throwable? = null
        var pushes = 0

        /** Runs while a push is on the wire, which is when an edit leaves its row dirty. */
        var onPush: suspend () -> Unit = {}

        override suspend fun signInAnonymously() = error("not used")
        override suspend fun beginOAuth(provider: OAuthProvider, redirectUri: String) = error("not used")
        override suspend fun completeOAuth(authCode: String) = error("not used")
        override suspend fun signOut() {
            sessionState.value = null
        }

        override suspend fun push(changes: SyncChangeSet): Result<Unit> {
            pushes++
            onPush()
            return failure?.let { Result.failure(it) } ?: Result.success(Unit)
        }

        override suspend fun pull(after: Map<SyncTable, SyncCursor>, onPage: suspend (SyncPage) -> Unit): Result<Unit> = failure?.let { Result.failure(it) } ?: Result.success(Unit)

        override suspend fun syncGrantedUntil(): Long? = Long.MAX_VALUE
        override suspend fun refreshSession() = error("not used")
        override suspend fun fetchEntitlement() = error("not used")
        override suspend fun deleteAccount(accountId: String) = error("not used")
    }

    private class Rig(scope: TestScope, backgroundAvailable: Boolean = true, watching: Boolean = false) {
        val flags = FakeFeatureFlags()
        val database: MuvissDatabase = inMemoryDatabase()
        val backend = ScriptedBackend(SyncSession(SyncBackendId.SUPABASE, "user-1", "person@example.com", "token", null, null))
        val clock = FakeClock(1_000L)
        val engine = SyncEngine(
            backend,
            database,
            ImmediateDispatchers(UnconfinedTestDispatcher(scope.testScheduler)),
            clock,
            automatic = AutomaticSyncSettings(
                availability = object : SyncAvailability {
                    override fun isConfigured() = true
                    override fun isBackgroundAvailable() = backgroundAvailable
                },
                switch = flags.syncAutomatically,
            ),
        )
        val repository = CoreSyncRepository(
            availability = SyncAvailability { true },
            backend = backend,
            engine = engine,
            entitlements = object : EntitlementProvider {
                override val entitlement: Flow<Entitlement> = MutableStateFlow(Entitlement.Active)
                override suspend fun refresh() = Unit
            },
            signInFeedback = SignInFeedback(),
            redirectTarget = DeepLinkRedirectTarget(),
            flags = flags,
            coordinator = if (watching) {
                SyncCoordinator(engine, engine.observePendingChanges(), flags.syncAutomatically, clock, scope.backgroundScope).also { it.start() }
            } else {
                idleCoordinator(engine, clock, scope.backgroundScope)
            },
        )
    }

    private suspend fun dirtyRow(database: MuvissDatabase) {
        database.collectionEntryQueries.upsert(
            "tmdb:movie:603", "MOVIE", "The Matrix", null, 1999L, "RELEASED", 0L, 0L, false, "", null, 500L, 900L, true, false, false, null, null, null, false,
        )
    }

    /**
     * #1707: the row edited while it was being sent keeps the pending count at 1, so only a recheck after the run finds
     * it. Every run the person asks for from Profile has to go through the coordinator to get one.
     */
    private fun editDuring(run: suspend (CoreSyncRepository) -> SyncOutcomeSummary) = runTest {
        val rig = Rig(this, watching = true)
        rig.database.syncStateQueries.ensureRow()
        rig.database.syncStateQueries.setOwner("previous-account".takeIf { run === resolveAsMerge } ?: "user-1")
        dirtyRow(rig.database)
        rig.backend.onPush = {
            rig.backend.onPush = {}
            rig.database.collectionEntryQueries.setFavorite(favorite = true, now = 950L, mediaId = "tmdb:movie:603")
        }

        // The change run for this row finds nobody signed in, so the watcher has used up the only change it will hear of.
        val session = rig.backend.sessionState.value
        rig.backend.sessionState.value = null
        rig.repository.setAutomaticSync(true)
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(0, rig.backend.pushes)
        rig.backend.sessionState.value = session

        assertTrue(run(rig.repository) is SyncOutcomeSummary.Success)
        assertEquals(1, rig.database.collectionEntryQueries.selectDirty().awaitAsList().size, "the edit made meanwhile is still waiting")
        val before = rig.backend.pushes

        advanceTimeBy(60.seconds)
        runCurrent()

        assertEquals(before + 1, rig.backend.pushes)
        assertEquals(emptyList(), rig.database.collectionEntryQueries.selectDirty().awaitAsList())
    }

    private val resolveAsMerge: suspend (CoreSyncRepository) -> SyncOutcomeSummary = { it.resolveAccountChange(AccountChangeChoice.AddDeviceLibraryToAccount) }

    @Test
    fun an_edit_made_during_sync_now_is_sent_without_another_trigger() = editDuring { it.syncNow() }

    @Test
    fun an_edit_made_during_a_full_resync_is_sent_without_another_trigger() = editDuring { it.resyncEverything() }

    @Test
    fun an_edit_made_while_an_account_choice_syncs_is_sent_without_another_trigger() = editDuring(resolveAsMerge)

    @Test
    fun the_switch_starts_off_and_round_trips_through_the_flag() = runTest {
        val rig = Rig(this)

        assertFalse(rig.repository.observeAutomaticSync().first())
        rig.repository.setAutomaticSync(true)
        assertTrue(rig.repository.observeAutomaticSync().first())
        rig.repository.setAutomaticSync(false)
        assertFalse(rig.repository.observeAutomaticSync().first())
    }

    @Test
    fun turning_it_on_asks_for_a_sync_straight_away() = runTest {
        val rig = Rig(this)
        assertNull(rig.engine.lastFinishedAtEpochMs)

        rig.repository.setAutomaticSync(true)
        runCurrent()

        assertNotNull(rig.engine.lastFinishedAtEpochMs, "the person just said they want the other devices' changes")
    }

    @Test
    fun turning_it_off_does_not_sync() = runTest {
        val rig = Rig(this)

        rig.repository.setAutomaticSync(false)
        runCurrent()

        assertNull(rig.engine.lastFinishedAtEpochMs)
        assertEquals(0, rig.backend.pushes)
    }

    @Test
    fun a_build_without_background_sync_reports_it_and_a_stored_switch_still_cannot_sync() = runTest {
        val rig = Rig(this, backgroundAvailable = false)
        dirtyRow(rig.database)

        rig.repository.setAutomaticSync(true)
        runCurrent()

        assertFalse(rig.repository.isBackgroundAvailable)
        assertEquals(0, rig.backend.pushes, "the engine, not the screen, refuses")
    }

    @Test
    fun a_failed_sync_is_typed_and_carries_no_exception_text() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.backend.failure = IllegalStateException("java.net.SocketException: Connection reset by 10.0.0.7")

        val outcome = rig.repository.syncNow()

        assertEquals(SyncOutcomeSummary.Failed(SyncFailureKind.Unknown), outcome)
    }

    @Test
    fun a_failure_is_remembered_for_the_status_line_and_cleared_by_success() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.backend.failure = IllegalStateException("boom")
        rig.repository.syncNow()

        val failed = rig.repository.observeSyncStatus().first()
        assertEquals(SyncFailureKind.Unknown, failed.lastFailure)
        assertEquals(1L, failed.pendingChanges)

        rig.backend.failure = null
        rig.repository.syncNow()
        val recovered = rig.repository.observeSyncStatus().first()
        assertNull(recovered.lastFailure)
        assertEquals(0L, recovered.pendingChanges)
        assertEquals(1_000L, recovered.lastSyncedAtEpochMs)
    }

    @Test
    fun a_session_that_dies_reads_as_expired_not_as_never_signed_in() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.backend.failure = SyncSessionExpiredException()
        rig.repository.syncNow()

        rig.backend.sessionState.value = null

        assertEquals(SyncAccountState.SessionExpired, rig.repository.observeAccount().first())
    }

    @Test
    fun signing_out_on_purpose_is_not_an_expired_session() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.backend.failure = SyncSessionExpiredException()
        rig.repository.syncNow()

        rig.repository.signOut()

        assertEquals(SyncAccountState.SignedOut, rig.repository.observeAccount().first())
    }

    @Test
    fun signing_out_on_purpose_never_passes_through_an_expired_session() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.backend.failure = SyncSessionExpiredException()
        rig.repository.syncNow()
        val seen = mutableListOf<SyncAccountState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            rig.repository.observeAccount().collect { seen += it }
        }
        runCurrent()

        rig.repository.signOut()
        runCurrent()

        assertFalse(SyncAccountState.SessionExpired in seen, "seen: $seen")
        assertEquals(SyncAccountState.SignedOut, seen.last())
    }

    @Test
    fun a_different_account_is_reported_in_the_status_and_nothing_moves() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.database.syncStateQueries.ensureRow()
        rig.database.syncStateQueries.setOwner("someone-else")

        assertTrue(rig.repository.observeSyncStatus().first().accountChanged)
        assertEquals(SyncOutcomeSummary.AccountChanged, rig.repository.syncNow())
        assertEquals(0, rig.backend.pushes)
    }

    @Test
    fun signing_out_keeps_the_local_library_and_whose_it_is() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.repository.syncNow()

        rig.repository.signOut()

        assertEquals(1, rig.database.collectionEntryQueries.selectAll().awaitAsList().size, "sign-out is not a wipe")
        assertEquals("user-1", rig.database.syncStateQueries.selectState().awaitAsOne().ownerAccountId)
    }

    @Test
    fun signing_back_in_as_someone_else_after_a_sign_out_asks_rather_than_syncs() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.repository.syncNow()
        rig.repository.signOut()
        val pushesBefore = rig.backend.pushes

        rig.backend.sessionState.value = SyncSession(SyncBackendId.SUPABASE, "user-2", "other@example.com", "token", null, null)

        assertTrue(rig.repository.observeSyncStatus().first().accountChanged)
        assertEquals(SyncOutcomeSummary.AccountChanged, rig.repository.syncNow())
        assertEquals(pushesBefore, rig.backend.pushes)
    }

    @Test
    fun replacing_takes_the_new_accounts_library_and_drops_this_devices() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.database.syncStateQueries.ensureRow()
        rig.database.syncStateQueries.setOwner("someone-else")

        val outcome = rig.repository.resolveAccountChange(AccountChangeChoice.ReplaceWithAccountLibrary)

        assertEquals(SyncOutcomeSummary.Success(syncedAtEpochMs = 1_000L), outcome)
        assertTrue(rig.database.collectionEntryQueries.selectAll().awaitAsList().isEmpty())
        assertEquals("user-1", rig.database.syncStateQueries.selectState().awaitAsOne().ownerAccountId)
        assertFalse(rig.repository.observeSyncStatus().first().accountChanged)
    }

    @Test
    fun adding_keeps_this_devices_library_and_sends_it() = runTest {
        val rig = Rig(this)
        dirtyRow(rig.database)
        rig.database.syncStateQueries.ensureRow()
        rig.database.syncStateQueries.setOwner("someone-else")

        val outcome = rig.repository.resolveAccountChange(AccountChangeChoice.AddDeviceLibraryToAccount)

        assertEquals(SyncOutcomeSummary.Success(syncedAtEpochMs = 1_000L), outcome)
        assertEquals(1, rig.database.collectionEntryQueries.selectAll().awaitAsList().size)
        assertTrue(rig.backend.pushes > 0)
        assertEquals("user-1", rig.database.syncStateQueries.selectState().awaitAsOne().ownerAccountId)
    }

    @Test
    fun resync_everything_runs_a_cycle_and_reports_it() = runTest {
        val rig = Rig(this)

        val outcome = rig.repository.resyncEverything()

        assertEquals(SyncOutcomeSummary.Success(syncedAtEpochMs = 1_000L), outcome)
    }
}
