@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.sync.supabase.SupabaseSyncBackend
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1510: the server confirmed the deletion and the session store's clear threw. The session is in the
 * device's own database here, as in the app, so what a restart restores is what the disk really holds.
 */
class DeletedAccountSessionTest {

    private val server = FakeSupabaseServer()
    private val device = TestDevice(server)
    private val stored = SqlDelightSyncSessionStore(device.database.syncAccountQueries)

    /** The real store, whose [clear] throws after running [beforeFailure]. */
    private inner class ClearFailingStore(private val beforeFailure: suspend () -> Unit = {}) : SyncSessionStore by stored {
        override suspend fun clear() {
            beforeFailure()
            error("database is locked")
        }
    }

    /** What a process start builds: nothing in memory, the session read back from the database. */
    private fun backendOver(store: SyncSessionStore) = SupabaseSyncBackend(productionLikeClient(server.engine), TEST_BASE_URL, "anon-key", store, device.clock)

    private fun engineOver(store: SyncSessionStore) = SyncEngine(
        backendOver(store),
        device.database,
        ImmediateDispatchers(UnconfinedTestDispatcher()),
        device.clock,
        localDataEraser = { device.database.collectionEntryQueries.deleteAll() },
    )

    private suspend fun signedInAsAlice() = stored.save(sessionFor("alice"))

    @Test
    fun a_restart_does_not_restore_the_account_whose_session_clear_failed() = runTest {
        signedInAsAlice()
        device.saveEntry("tmdb:movie:603")

        val outcome = engineOver(ClearFailingStore()).deleteAccount()

        assertTrue(server.isDeleted("alice"))
        assertNull(device.entry("tmdb:movie:603"))
        assertNull(backendOver(stored).session.first(), "a restart must not present the deleted account as signed in")
        assertEquals(AccountDeletionOutcome.Deleted, outcome, "the second try cleared it, so nothing is left to report")
    }

    @Test
    fun the_session_goes_when_the_library_is_another_accounts_and_is_kept() = runTest {
        signedInAsAlice()
        device.saveEntry("tmdb:movie:603")
        device.database.alreadyOwnedBy("bob")

        val outcome = engineOver(ClearFailingStore()).deleteAccount()

        assertEquals(AccountDeletionOutcome.DeletedOtherAccountsLibraryKept, outcome)
        assertNotNull(device.entry("tmdb:movie:603"), "nothing is erased on this path")
        assertNull(backendOver(stored).session.first())
    }

    @Test
    fun a_session_that_replaced_the_deleted_accounts_is_left_alone() = runTest {
        signedInAsAlice()
        val store = ClearFailingStore(beforeFailure = { stored.save(sessionFor("bob")) })

        engineOver(store).deleteAccount()

        assertEquals("bob", backendOver(stored).session.first()?.userId, "only the deleted account's row may be cleared")
    }
}
