package com.codingpit.muviss.core.sync.companion

import com.codingpit.muviss.core.sync.InMemorySessionStore
import com.codingpit.muviss.core.sync.SyncWriteRefusedException
import com.codingpit.muviss.core.sync.TEST_BASE_URL
import com.codingpit.muviss.core.sync.productionLikeClient
import com.codingpit.muviss.core.sync.sessionFor
import com.codingpit.muviss.core.sync.supabase.SupabaseSyncBackend
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The real [SupabaseCompanionBackend] against [FakeSupabaseServer]'s model of the co-watch tables (#285): what it
 * puts on the wire, and what two accounts see of each other's rows.
 */
class SupabaseCompanionBackendWireTest {

    private val server = FakeSupabaseServer()

    private fun companion(userId: String, entitled: Boolean = true): CompanionBackend {
        val accessToken = server.signUp(userId, entitled = entitled)
        return SupabaseSyncBackend(
            client = productionLikeClient(server.engine),
            baseUrl = TEST_BASE_URL,
            anonKey = "anon",
            sessionStore = InMemorySessionStore(sessionFor(userId, accessToken = accessToken)),
            clock = FakeClock(1_000L),
        ).companionBackend()
    }

    private fun link(author: String, recipient: String) = CompanionLinkChange(author, recipient, "INVITED", "n1", 1L, 5L, false)

    private fun pool(author: String, recipient: String, mediaId: String) = CompanionPoolEntryChange(
        userId = author, recipientId = recipient, mediaId = mediaId, mediaType = "MOVIE", title = "T", posterUrl = null,
        genres = "", runtimeMinutes = null, started = false, seen = false, pinned = false, updatedAtEpochMs = 5L, deleted = false,
    )

    private suspend fun CompanionBackend.pullAll(): List<CompanionPage> {
        val pages = mutableListOf<CompanionPage>()
        pull(emptyMap()) { pages += it }.getOrThrow()
        return pages
    }

    @Test
    fun a_companion_pulls_the_rows_addressed_to_it_and_the_author_pulls_her_own_copy() = runTest {
        val alice = companion("alice")
        val bob = companion("bob")
        alice.push(CompanionChangeSet(links = listOf(link("alice", "bob")), poolEntries = listOf(pool("alice", "bob", "m1")))).getOrThrow()

        for (reader in listOf(alice, bob)) {
            val pages = reader.pullAll()
            assertEquals(listOf("alice"), pages.flatMap { it.changes.links }.map { it.userId })
            assertEquals(listOf("m1"), pages.flatMap { it.changes.poolEntries }.map { it.mediaId })
        }
    }

    @Test
    fun a_push_sends_null_columns_explicitly_and_the_authors_own_id() = runTest {
        companion("bob")
        companion("alice").push(CompanionChangeSet(poolEntries = listOf(pool("alice", "bob", "m1")))).getOrThrow()

        val body = server.requestsTo("cowatch_pool_entry", "POST").single().body
        assertTrue("\"poster_url\":null" in body && "\"runtime_minutes\":null" in body, body)
        assertTrue("\"user_id\":\"alice\"" in body, body)
    }

    @Test
    fun an_unpaid_push_is_a_write_refusal_and_an_unpaid_pull_is_empty() = runTest {
        val unpaid = companion("carol", entitled = false)
        // A row addressed to the unpaid account exists on the server; without the claim it is hidden, not an error.
        companion("bob").push(CompanionChangeSet(links = listOf(link("bob", "carol")))).getOrThrow()

        assertFailsWith<SyncWriteRefusedException> { unpaid.push(CompanionChangeSet(links = listOf(link("carol", "bob")))).getOrThrow() }
        assertEquals(emptyList(), unpaid.pullAll().flatMap { it.changes.links }, "200 [] reads as nothing new")
    }

    @Test
    fun a_forged_author_is_a_write_refusal_under_a_live_claim() = runTest {
        companion("alice")
        val bob = companion("bob")

        assertFailsWith<SyncWriteRefusedException> { bob.push(CompanionChangeSet(poolEntries = listOf(pool("alice", "bob", "m1")))).getOrThrow() }

        assertEquals(emptyList(), server.rows("cowatch_pool_entry", "alice"))
    }

    @Test
    fun a_pull_resumes_after_the_cursor_it_was_given() = runTest {
        companion("bob")
        val alice = companion("alice")
        alice.push(CompanionChangeSet(poolEntries = listOf(pool("alice", "bob", "m1"), pool("alice", "bob", "m2")))).getOrThrow()
        val last = alice.pullAll().last()

        val pages = mutableListOf<CompanionPage>()
        alice.pull(mapOf(CompanionTable.POOL_ENTRY to last.cursor)) { pages += it }.getOrThrow()

        assertEquals(emptyList(), pages.flatMap { it.changes.poolEntries })
    }
}
