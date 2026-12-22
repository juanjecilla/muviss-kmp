@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The engine's half of ADR 0019, over [FakeSyncBackend]: what it does with
 * credentials that grant nothing, with a refused write, and with "delete
 * account". The wire behaviour behind each is in `SyncEntitlementIntegrationTest`.
 */
class SyncEngineEntitlementTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { MuvissDatabase.Schema.synchronous().create(it) }
    private val database = MuvissDatabase(driver)
    private val clock = FakeClock(1_000L)
    private val backend = FakeSyncBackend()
    private var erasures = 0
    private val localDataEraser = AccountLocalDataEraser {
        erasures++
        database.transaction {
            database.collectionEntryQueries.deleteAll()
            database.syncCursorQueries.deleteAll()
            database.syncStateQueries.deleteRow()
        }
    }
    private val engine = SyncEngine(
        backend,
        database,
        ImmediateDispatchers(UnconfinedTestDispatcher()),
        clock,
        localDataEraser = localDataEraser,
    )

    private fun lastSyncedAt(): Long? = database.appSettingsQueries.selectSettings().executeAsOneOrNull()?.lastSyncedAtEpochMs

    @Test
    fun credentials_without_a_grant_are_renewed_once_and_a_renewal_that_carries_one_syncs() = runTest {
        backend.grantedUntil = null
        backend.grantAfterRefresh = Long.MAX_VALUE

        assertIs<SyncOutcome.Success>(engine.syncNow())
        assertEquals(1, backend.refreshes)
    }

    @Test
    fun credentials_that_still_grant_nothing_after_renewal_are_not_entitled_and_touch_nothing() = runTest {
        backend.grantedUntil = null

        assertEquals(SyncOutcome.NotEntitled, engine.syncNow())

        assertEquals(1, backend.refreshes)
        assertTrue(backend.pushes.isEmpty())
        assertTrue(backend.pullRequests.isEmpty(), "an unentitled pull is an empty 200; never ask for one")
        assertNull(lastSyncedAt())
        assertNull(database.syncStateQueries.selectState().executeAsOneOrNull()?.ownerAccountId, "not even the account is adopted")
    }

    @Test
    fun a_grant_in_the_past_is_no_grant() = runTest {
        backend.grantedUntil = 999L

        assertEquals(SyncOutcome.NotEntitled, engine.syncNow())
    }

    @Test
    fun a_live_grant_is_not_renewed() = runTest {
        assertIs<SyncOutcome.Success>(engine.syncNow())
        assertEquals(0, backend.refreshes, "renewing on every cycle would spend a refresh token per sync")
    }

    @Test
    fun a_renewal_that_fails_is_reported_as_the_failure_it_is() = runTest {
        backend.grantedUntil = null
        backend.refreshFailure = IOException("connection reset").let { RuntimeException(it) }

        val outcome = engine.syncNow()

        assertIs<SyncOutcome.Failed>(outcome)
        assertEquals("FAILED", database.syncStateQueries.selectState().executeAsOneOrNull()?.lastOutcome)
    }

    @Test
    fun a_refused_write_under_a_live_grant_is_a_failure_not_the_paywall() = runTest {
        backend.pushFailure = SyncWriteRefusedException(IllegalStateException("403 42501"))
        seedDirtyEntry()

        val outcome = engine.syncNow()

        assertIs<SyncOutcome.Failed>(outcome)
        assertEquals(1, backend.pushes.size)
    }

    @Test
    fun a_refused_write_once_the_grant_is_gone_is_the_paywall() = runTest {
        backend.grantedUntil = 5_000L
        backend.pushFailure = SyncWriteRefusedException(IllegalStateException("403 42501"))
        // The clock moves past the grant while the push is in flight; the
        // precheck ran at 1_000, so it is the refusal that has to be read as
        // the paywall.
        val engineWithLateClock = SyncEngine(
            object : SyncBackend by backend {
                override suspend fun push(changes: SyncChangeSet, accountId: String): Result<Unit> {
                    clock.advanceTo(5_001L)
                    return backend.push(changes, accountId)
                }
            },
            database,
            ImmediateDispatchers(UnconfinedTestDispatcher()),
            clock,
        )
        seedDirtyEntry()

        assertEquals(SyncOutcome.NotEntitled, engineWithLateClock.syncNow())
        assertNull(database.syncStateQueries.selectState().executeAsOneOrNull()?.lastOutcome, "the paywall is not recorded as a failure")
    }

    @Test
    fun a_renewal_that_lands_on_another_account_stops_before_anything_is_pushed() = runTest {
        // Another account signs in while the grant is being renewed: the renewal returns its
        // session, and the cycle that started for the first account must not push to it.
        seedDirtyEntry()
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner(FAKE_SESSION.userId)
        backend.grantedUntil = null
        val other = FAKE_SESSION.copy(userId = "someone-else")
        val switching = object : SyncBackend by backend {
            override suspend fun refreshSession(): Result<SyncSession> {
                backend.setSession(other)
                backend.grantedUntil = Long.MAX_VALUE
                return Result.success(other)
            }
        }
        val switchingEngine = SyncEngine(switching, database, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)

        assertEquals(SyncOutcome.AccountChanged(previousAccountId = FAKE_SESSION.userId, currentAccountId = "someone-else"), switchingEngine.syncNow())
        assertTrue(backend.pushes.isEmpty(), "nothing is uploaded to the account that signed in")
    }

    @Test
    fun a_resolution_whose_renewal_lands_on_another_account_changes_nothing_locally() = runTest {
        seedDirtyEntry()
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner("previous")
        backend.grantedUntil = null
        val other = FAKE_SESSION.copy(userId = "someone-else")
        val switching = object : SyncBackend by backend {
            override suspend fun refreshSession(): Result<SyncSession> {
                backend.setSession(other)
                backend.grantedUntil = Long.MAX_VALUE
                return Result.success(other)
            }
        }
        val switchingEngine = SyncEngine(switching, database, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)

        val outcome = switchingEngine.resolveAccountChange(AccountChangeResolution.DiscardLocalData)

        assertEquals(SyncOutcome.AccountChanged(previousAccountId = "previous", currentAccountId = "someone-else"), outcome)
        assertEquals("previous", database.syncStateQueries.selectState().executeAsOne().ownerAccountId)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "the choice was made for another account; nothing is discarded")
        assertTrue(backend.pushes.isEmpty())
    }

    // --- Delete account ----------------------------------------------------

    @Test
    fun a_deleted_account_erases_the_library_and_forgets_its_ownership_cursors_and_failure() = runTest {
        seedDirtyEntry()
        assertIs<SyncOutcome.Success>(engine.syncNow())
        database.syncStateQueries.recordFailure(error = "SERVER: down", attemptedAtEpochMs = 2_000L)
        database.syncCursorQueries.upsert("collectionEntry", 7L)

        val outcome = engine.deleteAccount()

        assertEquals(AccountDeletionOutcome.Deleted, outcome)
        assertEquals(1, backend.deletions)
        assertEquals(1, erasures)
        assertNull(database.syncStateQueries.selectState().executeAsOneOrNull(), "the state row belonged to the account and is erased")
        assertTrue(database.syncCursorQueries.selectAll().executeAsList().isEmpty())
        assertEquals(0, database.collectionEntryQueries.selectAll().executeAsList().size, "the library is erased with the account")
    }

    @Test
    fun deleting_an_account_never_erases_a_library_that_belongs_to_another_account() = runTest {
        // Two accounts on one device: A synced, B signed in over A's library and has not chosen yet.
        // B then deletes its own account. A's library, including edits A never uploaded, must survive.
        seedDirtyEntry()
        assertIs<SyncOutcome.Success>(engine.syncNow())
        database.collectionEntryQueries.upsert(
            mediaId = "tmdb:movie:550", mediaType = "MOVIE", title = "Fight Club", posterUrl = null, releaseYear = 1999L,
            productionStatus = "RELEASED", totalEpisodes = 0L, airedEpisodes = 0L, favorite = false, genres = "", runtimeMinutes = null,
            addedAtEpochMs = 500L, updatedAtEpochMs = 950L, isDirty = true, deleted = false, notificationsMuted = false,
            rating = null, note = null, revisitWillingness = null, coWatchPinned = false,
        )
        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))

        val outcome = engine.deleteAccount()

        assertEquals(AccountDeletionOutcome.DeletedOtherAccountsLibraryKept, outcome)
        assertEquals(1, backend.deletions, "the server still deletes the account that asked")
        assertEquals(0, erasures, "the library belongs to another account, so nothing local is erased")
        assertEquals(2, database.collectionEntryQueries.selectAll().executeAsList().size, "A's library is still there")
        assertTrue(database.collectionEntryQueries.selectAll().executeAsList().any { it.isDirty }, "A's unsent edits are still unsent")
        assertEquals(FAKE_SESSION.userId, database.syncStateQueries.selectState().executeAsOne().ownerAccountId, "still A's, not adopted by B")
    }

    @Test
    fun deleting_another_accounts_kept_library_forgets_the_expired_session_it_left_behind() = runTest {
        // A's session expired during a sync, so the failure says so. B then signed in over A's library and
        // deleted its own account. Nothing local is erased, but the session-expired notice describes A's
        // sign-in, and once B's session is gone it would read as a sign-out nobody chose.
        backend.pullFailure = SyncSessionExpiredException()
        assertIs<SyncOutcome.Failed>(engine.syncNow())
        assertEquals(SyncFailureReason.Unauthorised, engine.observeStatus().first().lastFailure)
        backend.pullFailure = null
        seedDirtyEntry()
        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))

        val outcome = engine.deleteAccount()

        assertEquals(AccountDeletionOutcome.DeletedOtherAccountsLibraryKept, outcome)
        assertNull(engine.observeStatus().first().lastFailure, "the obsolete expiry is not carried past the deletion")
        assertEquals(FAKE_SESSION.userId, database.syncStateQueries.selectState().executeAsOne().ownerAccountId, "still A's, not reset")
        assertTrue(database.collectionEntryQueries.selectAll().executeAsList().any { it.isDirty }, "A's unsent edits are still unsent")
    }

    @Test
    fun a_failed_deletion_says_why_and_changes_nothing() = runTest {
        seedDirtyEntry()
        assertIs<SyncOutcome.Success>(engine.syncNow())
        backend.deleteFailure = SyncSessionExpiredException()

        val outcome = engine.deleteAccount()

        assertEquals(AccountDeletionOutcome.Failed(SyncFailureReason.Unauthorised), outcome)
        assertEquals(FAKE_SESSION.userId, database.syncStateQueries.selectState().executeAsOne().ownerAccountId)
        assertEquals(0, erasures, "the server did not confirm, so nothing local is erased")
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size)
    }

    @Test
    fun a_local_erasure_failure_after_the_server_confirmed_is_reported_and_keeps_the_library_owned_by_the_deleted_account() = runTest {
        seedDirtyEntry()
        assertIs<SyncOutcome.Success>(engine.syncNow())
        val failingEngine = SyncEngine(
            backend,
            database,
            ImmediateDispatchers(UnconfinedTestDispatcher()),
            clock,
            localDataEraser = AccountLocalDataEraser { error("disk full") },
        )

        val outcome = failingEngine.deleteAccount()

        assertEquals(AccountDeletionOutcome.DeletedLocalDataNotErased(SyncFailureReason.Unknown), outcome)
        val state = database.syncStateQueries.selectState().executeAsOne()
        assertEquals(FAKE_SESSION.userId, state.ownerAccountId, "still the deleted account's, so no other account adopts it silently")
        assertNull(state.lastError)
        assertTrue(database.syncCursorQueries.selectAll().executeAsList().none { !it.tableName.startsWith("_") })
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "the erasure threw, so the library stays")

        // The next account to sign in is asked, instead of having the library pushed to it.
        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))
        val pushesBefore = backend.pushes.size
        val next = failingEngine.syncNow()
        assertEquals(SyncOutcome.AccountChanged(previousAccountId = FAKE_SESSION.userId, currentAccountId = "someone-else"), next)
        assertEquals(pushesBefore, backend.pushes.size, "nothing is uploaded to the new account")
    }

    @Test
    fun a_session_that_could_not_be_cleared_after_a_confirmed_deletion_still_erases_and_reports_it() = runTest {
        // #1254: the account is gone on the server, so the library is erased and the outcome says the
        // device kept its session, instead of reporting a failure that skips the erasure. The engine's
        // own second try (#1510) fails here as well: there is no table to write to.
        driver.execute(null, "DROP TABLE syncAccount", 0)
        seedDirtyEntry()
        assertIs<SyncOutcome.Success>(engine.syncNow())
        backend.deleteCleanupFailure = IllegalStateException("disk full")

        val outcome = engine.deleteAccount()

        assertEquals(AccountDeletionOutcome.DeletedLocalDataNotErased(SyncFailureReason.Unknown), outcome)
        assertEquals(1, erasures, "the erasure still ran")
        assertEquals(0, database.collectionEntryQueries.selectAll().executeAsList().size)
    }

    @Test
    fun an_engine_with_no_account_eraser_bound_does_not_report_a_deletion_that_left_the_library_behind() = runTest {
        // #1360: the default used to erase nothing and still report Deleted.
        seedDirtyEntry()
        val bare = SyncEngine(backend, database, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)

        val outcome = bare.deleteAccount()

        assertIs<AccountDeletionOutcome.DeletedLocalDataNotErased>(outcome)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "nothing was erased")
    }

    @Test
    fun a_library_that_never_synced_is_owned_by_the_deleted_account_when_the_erasure_fails() = runTest {
        // No sync ever ran, so no owner was recorded; left null, the next sign-in would adopt and upload it.
        seedDirtyEntry()
        val failingEngine = SyncEngine(
            backend,
            database,
            ImmediateDispatchers(UnconfinedTestDispatcher()),
            clock,
            localDataEraser = AccountLocalDataEraser { error("disk full") },
        )

        assertEquals(AccountDeletionOutcome.DeletedLocalDataNotErased(SyncFailureReason.Unknown), failingEngine.deleteAccount())
        assertEquals(FAKE_SESSION.userId, database.syncStateQueries.selectState().executeAsOne().ownerAccountId)

        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))
        val next = failingEngine.syncNow()
        assertEquals(SyncOutcome.AccountChanged(previousAccountId = FAKE_SESSION.userId, currentAccountId = "someone-else"), next)
        assertTrue(backend.pushes.isEmpty(), "nothing is uploaded to the new account")
    }

    @Test
    fun a_library_that_never_synced_is_owned_before_the_deletion_request_goes_out() = runTest {
        // A process killed once the server confirms runs nothing after the request: whatever protects the
        // library from the next sign-in has to be on disk before it is sent.
        seedDirtyEntry()
        var ownerWhenSent: String? = null
        backend.onDelete = { ownerWhenSent = database.syncStateQueries.selectState().executeAsOneOrNull()?.ownerAccountId }

        engine.deleteAccount()

        assertEquals(FAKE_SESSION.userId, ownerWhenSent, "with no owner on disk, the next account to sign in would adopt and upload the library")
    }

    @Test
    fun a_failed_deletion_of_a_library_that_never_synced_leaves_it_to_sync_as_its_first_sync_would() = runTest {
        seedDirtyEntry()
        backend.deleteFailure = IllegalStateException("offline")

        assertIs<AccountDeletionOutcome.Failed>(engine.deleteAccount())
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "nothing local is erased")
        assertEquals(FAKE_SESSION.userId, database.syncStateQueries.selectState().executeAsOne().ownerAccountId, "adopted by the account that asked, as its first sync would")

        backend.deleteFailure = null
        assertIs<SyncOutcome.Success>(engine.syncNow())
        assertTrue(backend.pushes.isNotEmpty(), "the same account's next sync uploads the library, as it would have")
    }

    @Test
    fun a_library_that_never_synced_is_owned_by_the_deleted_account_when_the_erasure_is_cancelled() = runTest {
        seedDirtyEntry()
        val cancelledEngine = SyncEngine(
            backend,
            database,
            ImmediateDispatchers(UnconfinedTestDispatcher()),
            clock,
            localDataEraser = AccountLocalDataEraser { throw CancellationException("left the screen") },
        )

        assertFailsWith<CancellationException> { cancelledEngine.deleteAccount() }

        assertEquals(FAKE_SESSION.userId, database.syncStateQueries.selectState().executeAsOne().ownerAccountId, "the next sign-in is asked, not handed the library")
    }

    @Test
    fun a_deletion_waiting_for_a_sync_never_deletes_an_account_that_signed_in_meanwhile() = runTest {
        val held = CompletableDeferred<Unit>()
        val holder = launch { engine.runIdle { held.await() } }
        val deletion = async { engine.deleteAccount() }
        runCurrent()

        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))
        held.complete(Unit)
        holder.join()

        assertEquals(AccountDeletionOutcome.AccountChanged, deletion.await())
        assertEquals(0, backend.deletions, "the deletion was asked for by another account")
        assertEquals(0, erasures)
    }

    @Test
    fun a_resolution_waiting_for_a_sync_is_not_applied_to_an_account_that_signed_in_meanwhile() = runTest {
        seedDirtyEntry()
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner("previous")
        val held = CompletableDeferred<Unit>()
        val holder = launch { engine.runIdle { held.await() } }
        val resolution = async { engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData) }
        runCurrent()

        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))
        held.complete(Unit)
        holder.join()

        assertEquals(SyncOutcome.AccountChanged(previousAccountId = "previous", currentAccountId = "someone-else"), resolution.await())
        assertEquals("previous", database.syncStateQueries.selectState().executeAsOne().ownerAccountId)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "the choice was made for another account")
    }

    @Test
    fun a_resolution_with_a_token_about_to_expire_renews_before_it_changes_anything() = runTest {
        seedDirtyEntry()
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner("previous")
        backend.setSession(FAKE_SESSION.copy(expiresAtEpochMs = clock.nowEpochMs() + 30_000L))
        val renewalWithoutClaim = object : SyncBackend by backend {
            override suspend fun refreshSession(): Result<SyncSession> {
                backend.grantedUntil = null
                return Result.success(FAKE_SESSION)
            }
        }
        val renewingEngine = SyncEngine(renewalWithoutClaim, database, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)

        val outcome = renewingEngine.resolveAccountChange(AccountChangeResolution.DiscardLocalData)

        assertEquals(SyncOutcome.NotEntitled, outcome)
        assertEquals("previous", database.syncStateQueries.selectState().executeAsOne().ownerAccountId)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "the first request would have renewed it anyway")
    }

    @Test
    fun a_resolution_is_bound_to_the_account_that_asked_before_it_is_dispatched() = runTest {
        seedDirtyEntry()
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner("previous")
        val queued = SyncEngine(backend, database, ImmediateDispatchers(StandardTestDispatcher(testScheduler)), clock)

        val resolution = async(start = CoroutineStart.UNDISPATCHED) { queued.resolveAccountChange(AccountChangeResolution.DiscardLocalData) }
        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))

        assertEquals(SyncOutcome.AccountChanged(previousAccountId = "previous", currentAccountId = "someone-else"), resolution.await())
        assertEquals("previous", database.syncStateQueries.selectState().executeAsOne().ownerAccountId)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "the choice was made for another account")
    }

    @Test
    fun a_deletion_is_bound_to_the_account_that_asked_before_it_is_dispatched() = runTest {
        val queued = SyncEngine(backend, database, ImmediateDispatchers(StandardTestDispatcher(testScheduler)), clock)

        val deletion = async(start = CoroutineStart.UNDISPATCHED) { queued.deleteAccount() }
        backend.setSession(FAKE_SESSION.copy(userId = "someone-else"))

        assertEquals(AccountDeletionOutcome.AccountChanged, deletion.await())
        assertEquals(0, backend.deletions)
    }

    @Test
    fun a_sign_in_while_the_pull_runs_is_not_judged_by_its_grant_and_records_no_success() = runTest {
        // #1415: the pull was the first account's. By the time it is done, another account is stored, so the
        // grant the check reads is that other account's; the cycle must answer for the account it started for.
        backend.onPulled = { backend.setSession(FAKE_SESSION.copy(userId = "user-2", accessToken = "other-token")) }

        assertIs<SyncOutcome.AccountChanged>(engine.syncNow())
        assertNull(lastSyncedAt(), "no success is recorded for the first account")
    }

    @Test
    fun a_refused_push_during_which_another_account_signed_in_is_an_account_change_not_a_paywall() = runTest {
        // #1360: the refusal was the first account's, and its grant can no longer be read, so it proves nothing about payment.
        seedDirtyEntry()
        backend.onPush = { backend.setSession(FAKE_SESSION.copy(userId = "user-2", accessToken = "other-token")) }
        backend.pushFailure = SyncWriteRefusedException(IllegalStateException("42501"))

        assertEquals("user-2", assertIs<SyncOutcome.AccountChanged>(engine.syncNow()).currentAccountId)
        assertNull(database.syncStateQueries.selectState().executeAsOne().lastOutcome, "and it is not a failure either")
    }

    @Test
    fun a_sign_in_while_the_deletion_gets_its_token_says_the_account_changed_and_erases_nothing() = runTest {
        seedDirtyEntry()
        backend.deleteFailure = SyncAccountChangedException(expectedAccountId = FAKE_SESSION.userId, currentAccountId = "user-2")
        assertEquals(AccountDeletionOutcome.AccountChanged, engine.deleteAccount())

        backend.deleteFailure = SyncAccountChangedException(expectedAccountId = FAKE_SESSION.userId, currentAccountId = null)
        assertEquals(AccountDeletionOutcome.NotSignedIn, engine.deleteAccount())

        assertEquals(0, erasures)
    }

    @Test
    fun a_renewal_between_the_grant_read_and_the_expiry_read_cannot_pass_the_check() = runTest {
        // A concurrent renewal stores a fresh token without the claim right after the grant was read:
        // the expiry then looks fresh, and the check passed on a grant the current token does not have.
        seedDirtyEntry()
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner("previous")
        backend.setSession(FAKE_SESSION.copy(expiresAtEpochMs = clock.nowEpochMs() + 30_000L))
        // Reads 1 and 2 are the session checks before and under the lock; the grant check makes the
        // next two, and the renewal lands between them.
        var reads = 0
        fun read() {
            if (++reads == 4) {
                backend.setSession(FAKE_SESSION.copy(accessToken = "renewed", expiresAtEpochMs = clock.nowEpochMs() + 3_600_000L))
                backend.grantedUntil = null
            }
        }
        val racing = object : SyncBackend by backend {
            override val session: Flow<SyncSession?> = flow {
                read()
                emitAll(backend.session)
            }

            override suspend fun syncGrantedUntil(accountId: String): Long? {
                read()
                return backend.syncGrantedUntil(accountId)
            }
        }
        val racingEngine = SyncEngine(racing, database, ImmediateDispatchers(UnconfinedTestDispatcher(testScheduler)), clock)

        val outcome = racingEngine.resolveAccountChange(AccountChangeResolution.DiscardLocalData)

        assertEquals(SyncOutcome.NotEntitled, outcome)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "nothing was discarded on a grant the token lacks")
    }

    @Test
    fun resolving_an_account_change_without_a_grant_changes_nothing_locally() = runTest {
        seedDirtyEntry()
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner("previous")
        backend.grantedUntil = null

        val outcome = engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData)

        assertEquals(SyncOutcome.NotEntitled, outcome)
        assertEquals("previous", database.syncStateQueries.selectState().executeAsOne().ownerAccountId)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size, "discarding waits for a grant the server will honour")
    }

    @Test
    fun the_erasure_can_wait_for_the_sync_lock_that_the_deletion_already_holds() = runTest {
        // The app's eraser is "Delete all data", which runs inside runIdle (#645) — the
        // lock deleteAccount already holds. A Mutex is not reentrant, so this hung for good.
        lateinit var idleEngine: SyncEngine
        idleEngine = SyncEngine(
            backend,
            database,
            ImmediateDispatchers(UnconfinedTestDispatcher(testScheduler)),
            clock,
            localDataEraser = AccountLocalDataEraser { idleEngine.runIdle { erasures++ } },
        )
        seedDirtyEntry()

        val outcome = withTimeout(5_000L) { idleEngine.deleteAccount() }

        assertEquals(AccountDeletionOutcome.Deleted, outcome)
        assertEquals(1, erasures)
    }

    @Test
    fun run_idle_from_outside_the_deletion_still_waits_for_it() = runTest {
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val heldEngine = SyncEngine(
            backend,
            database,
            ImmediateDispatchers(UnconfinedTestDispatcher(testScheduler)),
            clock,
            localDataEraser = AccountLocalDataEraser {
                release.await()
                events += "erased"
            },
        )

        val deletion = launch { heldEngine.deleteAccount() }
        val other = launch { heldEngine.runIdle { events += "other" } }
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), events, "only the deletion's own erasure may skip the lock")

        release.complete(Unit)
        deletion.join()
        other.join()
        assertEquals(listOf("erased", "other"), events)
    }

    @Test
    fun there_is_nothing_to_delete_while_signed_out() = runTest {
        backend.setSession(null)

        assertEquals(AccountDeletionOutcome.NotSignedIn, engine.deleteAccount())
        assertEquals(0, backend.deletions)
    }

    private suspend fun seedDirtyEntry() {
        database.collectionEntryQueries.upsert(
            mediaId = "tmdb:movie:603",
            mediaType = "MOVIE",
            title = "The Matrix",
            posterUrl = null,
            releaseYear = 1999L,
            productionStatus = "RELEASED",
            totalEpisodes = 0L,
            airedEpisodes = 0L,
            favorite = false,
            genres = "",
            runtimeMinutes = null,
            addedAtEpochMs = 500L,
            updatedAtEpochMs = 900L,
            isDirty = true,
            deleted = false,
            notificationsMuted = false,
            rating = null,
            note = null,
            revisitWillingness = null,
            coWatchPinned = false,
        )
    }
}
