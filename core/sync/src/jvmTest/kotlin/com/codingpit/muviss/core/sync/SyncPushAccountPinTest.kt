package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1313, end to end: a cycle is for one account, and so is every request it makes. A push is split into chunks and a
 * pull into pages, each with its own token lookup. The engine checks the account before the push and after the pull
 * only; between those, it is the backend's per-request pin (`pushAs`/`pullAs`, [SyncAccountMovedException]) that keeps
 * an account signing in mid-cycle from receiving the rest of this one's rows, or from having its rows read into it.
 */
class SyncPushAccountPinTest {

    @Test
    fun a_sign_in_between_two_push_chunks_sends_no_more_rows_with_the_new_accounts_token() = runTest {
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        // Three chunks (PUSH_CHUNK_ROWS is 500): the sign-in lands while the first one is on the wire.
        repeat(1_200) { device.tick("tmdb:tv:1", episode = it + 1, updatedAt = 1_000L + it) }
        var newAccount: String? = null
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "episode_progress" && newAccount == null) {
                newAccount = device.backend.signInAnonymously().getOrThrow().userId
            }
        }

        val outcome = device.sync()

        val other = checkNotNull(newAccount) { "the push never reached episode_progress" }
        val otherToken = device.backend.session.first()!!.accessToken
        assertEquals(SyncOutcome.AccountChanged(previousAccountId = "alice", currentAccountId = other), outcome)
        assertTrue(server.requests.none { it.headers.values.any { value -> value == "Bearer $otherToken" } }, "a request carried the account that signed in mid-push")
        assertEquals(0, server.rows("episode_progress", other).size, "alice's rows were written into the account that signed in")
        val landed = server.rows("episode_progress", "alice").size
        assertTrue(landed in 1 until 1_200, "the first chunk lands and the rest do not (landed $landed)")
        val dirty = device.database.episodeProgressQueries.selectAll().executeAsList().count { it.isDirty }
        assertEquals(1_200 - landed, dirty, "every row the server did not take stays dirty for alice")
    }

    @Test
    fun a_sign_in_between_pull_pages_reads_nothing_with_the_new_accounts_token() = runTest {
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        // Two pages of alice's collection (PULL_PAGE_ROWS is 500): the sign-in lands while the first is on the wire.
        repeat(600) { server.seed("collection_entry", "alice", entryRow("tmdb:movie:${it + 1}")) }
        var newAccount: String? = null
        server.onRequest = { request ->
            // collection_entry is not read before the push, so its first select is the cycle's pull.
            if (request.isSelect && request.table == "collection_entry" && newAccount == null) {
                val other = device.backend.signInAnonymously().getOrThrow().userId
                server.seed("collection_entry", other, entryRow("tmdb:movie:999999"))
                newAccount = other
            }
        }

        val outcome = device.sync()

        val other = checkNotNull(newAccount) { "the pull never reached collection_entry" }
        val otherToken = device.backend.session.first()!!.accessToken
        assertEquals(SyncOutcome.AccountChanged(previousAccountId = "alice", currentAccountId = other), outcome)
        assertTrue(server.requests.none { it.headers.values.any { value -> value == "Bearer $otherToken" } }, "a page was read with the account that signed in mid-pull")
        val pages = server.requests.count { it.isSelect && it.table == "collection_entry" }
        assertEquals(1, pages, "no page after the sign-in was asked for")
        val local = device.database.collectionEntryQueries.selectAll().executeAsList().map { it.mediaId }
        assertTrue("tmdb:movie:999999" !in local, "the new account's row was applied into alice's library")
        assertEquals(emptyList(), device.database.syncCursorQueries.selectAll().executeAsList().filterNot { it.tableName.startsWith("_") }, "no cursor moved")
    }

    private fun entryRow(mediaId: String) = JsonObject(
        mapOf(
            "media_id" to JsonPrimitive(mediaId),
            "media_type" to JsonPrimitive("MOVIE"),
            "title" to JsonPrimitive("Title"),
            "production_status" to JsonPrimitive("RELEASED"),
            "added_at_epoch_ms" to JsonPrimitive(1L),
            "updated_at_epoch_ms" to JsonPrimitive(1L),
        ),
    )
}
