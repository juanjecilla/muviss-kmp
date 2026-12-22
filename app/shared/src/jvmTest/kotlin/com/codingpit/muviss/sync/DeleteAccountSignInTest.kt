@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.sync

import com.codingpit.muviss.core.sync.AccountDeletionOutcome
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.sync.SyncSessionStore
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val CLOCK_BASE = 1_800_000_000_000L

/**
 * Deleting an account while another one signs in (#1511, follow-up of #1442), through the real engine,
 * the real backend and the real eraser. The sign-in completes while the `delete-account` request is out,
 * so it is in place before the server confirms and before the erase runs.
 */
class DeleteAccountSignInTest {

    private var app: SyncApp? = null

    @AfterTest
    fun tearDown() {
        app?.close()
    }

    @Test
    fun a_sign_in_during_the_deletion_survives_it_and_the_library_is_erased() = runTest {
        val server = FakeSupabaseServer()
        server.grantEntitlement("alice")
        val device = SyncApp(server, UnconfinedTestDispatcher(testScheduler), LambdaClock { CLOCK_BASE + testScheduler.currentTime }).also { app = it }
        device.signInWithOAuth("alice")
        device.addMovie()
        assertIs<SyncOutcome.Success>(device.engine.syncNow())
        server.clearRecordedRequests()
        var bobSignedIn = false
        server.onRequest = { request ->
            if (request.path == "/functions/v1/delete-account" && !bobSignedIn) {
                bobSignedIn = true
                device.signInWithOAuth("bob")
            }
        }

        val outcome = device.engine.deleteAccount()

        assertTrue(bobSignedIn, "the sign-in must land inside the request, or this proves nothing")
        assertEquals(AccountDeletionOutcome.Deleted, outcome)
        assertTrue(server.isDeleted("alice"))
        assertEquals(0, device.collection.observeSummaries().first().size, "alice's library is erased")
        assertTrue(server.requests.none { it.path == "/auth/v1/logout" }, "no sign-out is sent for bob")
        assertEquals("bob", device.koin.get<SyncBackend>().session.first()?.userId, "bob is still signed in")
        assertEquals("bob", device.koin.get<SyncSessionStore>().load()?.userId, "and a restart restores bob")
    }
}
