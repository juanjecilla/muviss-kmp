package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #1313: a cycle is for one account, and so must every request it makes. A push
 * is split into chunks, each with its own token lookup; a sign-in between two of
 * them must not hand the rest to the other account.
 */
class SyncPushAccountPinTest {

    @Test
    fun a_sign_in_between_two_push_chunks_sends_no_more_rows_with_the_new_accounts_token() = runTest {
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        // Three chunks of 500 rows: the sign-in lands after the first one is on the wire.
        repeat(1_200) { device.tick("tmdb:tv:1", episode = it + 1, updatedAt = 1_000L + it) }
        var newAccountToken: String? = null
        var signedIn = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "episode_progress" && !signedIn) {
                signedIn = true
                device.backend.signInAnonymously()
                newAccountToken = device.backend.session.first()!!.accessToken
            }
        }

        val outcome = device.sync()

        val token = newAccountToken!!
        val newAccountId = device.backend.session.first()!!.userId
        assertTrue(server.requests.none { it.headers.values.any { value -> value == "Bearer $token" } }, "a request was sent with the account that signed in mid-push")
        assertEquals(0, server.rows("episode_progress", newAccountId).size, "alice's rows were written into the account that signed in")
        assertEquals(SyncOutcome.AccountChanged(previousAccountId = "alice", currentAccountId = newAccountId), outcome)
        assertIs<SyncOutcome.AccountChanged>(outcome)
        assertTrue(device.database.episodeProgressQueries.selectAll().executeAsList().any { it.isDirty }, "the rows that were not sent stay dirty")
    }

    @Test
    fun a_sign_in_between_pull_pages_fetches_nothing_for_the_new_account() = runTest {
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        var newAccountToken: String? = null
        var signedIn = false
        server.onRequest = { request ->
            // The first read of the pull: every table after it is asked for under alice's token only.
            if (request.isSelect && !signedIn) {
                signedIn = true
                device.backend.signInAnonymously()
                newAccountToken = device.backend.session.first()!!.accessToken
            }
        }

        val outcome = device.sync()

        val token = newAccountToken!!
        assertTrue(server.requests.none { it.headers.values.any { value -> value == "Bearer $token" } }, "a pull was requested with the account that signed in mid-pull")
        assertIs<SyncOutcome.AccountChanged>(outcome)
    }
}
