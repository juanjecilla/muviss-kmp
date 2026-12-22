package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
import com.codingpit.muviss.core.sync.companion.CompanionRecipientGoneException
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.sync.supabase.SupabaseSyncBackend
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The co-watch transport against the [FakeSupabaseServer] that models its policies (#1243).
 *
 * Each account is its own [TestDevice], so the bearer token, and with it the RLS identity, is the real one.
 * What these pin: a write the server refuses surfaces as [SyncWriteRefusedException] (the paywall or a forgery,
 * which the syncer tells apart), a read without a grant is a silent empty page, and a row is visible only to its
 * author and its addressee.
 */
class SupabaseCompanionBackendTest {

    private val server = FakeSupabaseServer()

    private fun TestDevice.companion(): CompanionBackend = (backend as SupabaseSyncBackend).companionBackend()

    private suspend fun CompanionBackend.pullAll(): List<CompanionPage> {
        val pages = mutableListOf<CompanionPage>()
        pull(emptyMap()) { pages += it }.getOrThrow()
        return pages
    }

    private fun link(from: String, to: String) = CompanionLinkChange(
        userId = from,
        recipientId = to,
        state = "INVITED",
        nonce = "nonce-$from",
        createdAtEpochMs = 100L,
        updatedAtEpochMs = 200L,
        deleted = false,
    )

    private fun poolEntry(from: String, to: String, mediaId: String = "movie-1") = CompanionPoolEntryChange(
        userId = from,
        recipientId = to,
        mediaId = mediaId,
        mediaType = "MOVIE",
        title = "A title",
        posterUrl = null,
        genres = "",
        runtimeMinutes = null,
        started = false,
        seen = false,
        pinned = false,
        updatedAtEpochMs = 300L,
        deleted = false,
    )

    @Test
    fun a_push_from_an_account_with_no_grant_is_refused_as_a_write_refusal() = runTest {
        val alice = TestDevice(server, userId = "alice", entitled = false)

        val result = alice.companion().push(CompanionChangeSet(links = listOf(link("alice", "bob"))))

        assertIs<SyncWriteRefusedException>(result.exceptionOrNull())
        assertTrue(server.rows("cowatch_link", "alice").isEmpty(), "a refused write stores nothing")
    }

    @Test
    fun a_pull_with_no_grant_is_an_empty_page_not_a_failure() = runTest {
        val alice = TestDevice(server, userId = "alice", entitled = false)
        val bob = TestDevice(server, userId = "bob")
        bob.companion().push(CompanionChangeSet(poolEntries = listOf(poolEntry("bob", "alice"))))

        val pages = alice.companion().pullAll()

        assertTrue(pages.isEmpty(), "an unentitled pull reads as nothing new, which is why the syncer checks the grant itself")
    }

    @Test
    fun an_author_pushes_and_the_addressee_pulls_the_row_with_its_author_id() = runTest {
        val alice = TestDevice(server, userId = "alice")
        val bob = TestDevice(server, userId = "bob")

        alice.companion().push(CompanionChangeSet(links = listOf(link("alice", "bob"))))
        val received = bob.companion().pullAll().flatMap { it.changes.links }

        assertEquals(listOf("alice"), received.map { it.userId })
        assertEquals(listOf("bob"), received.map { it.recipientId })
    }

    @Test
    fun a_stranger_pulls_nothing_addressed_to_someone_else() = runTest {
        val alice = TestDevice(server, userId = "alice")
        val carol = TestDevice(server, userId = "carol")
        alice.companion().push(CompanionChangeSet(poolEntries = listOf(poolEntry("alice", "bob"))))

        val pages = carol.companion().pullAll()

        assertTrue(pages.isEmpty(), "row policy: author and addressee only")
    }

    @Test
    fun a_forged_author_under_a_live_grant_is_refused_and_stored_nowhere() = runTest {
        val alice = TestDevice(server, userId = "alice")

        val result = alice.companion().push(CompanionChangeSet(poolEntries = listOf(poolEntry("bob", "carol"))))

        assertIs<SyncWriteRefusedException>(result.exceptionOrNull())
        assertTrue(server.rows("cowatch_pool_entry", "bob").isEmpty())
    }

    @Test
    fun an_addressee_cannot_write_the_authors_row() = runTest {
        val alice = TestDevice(server, userId = "alice")
        val bob = TestDevice(server, userId = "bob")
        alice.companion().push(CompanionChangeSet(links = listOf(link("alice", "bob"))))

        val result = bob.companion().push(CompanionChangeSet(links = listOf(link("alice", "bob").copy(state = "REVOKED", deleted = true))))

        assertIs<SyncWriteRefusedException>(result.exceptionOrNull())
    }

    @Test
    fun a_row_addressed_to_a_deleted_account_is_refused_as_a_missing_recipient() = runTest {
        val alice = TestDevice(server, userId = "alice")
        TestDevice(server, userId = "bob").backend.deleteAccount("bob").getOrThrow()

        val links = alice.companion().push(CompanionChangeSet(links = listOf(link("alice", "bob"), link("alice", "carol"))))
        val pool = alice.companion().push(CompanionChangeSet(poolEntries = listOf(poolEntry("alice", "bob"))))

        assertIs<CompanionRecipientGoneException>(links.exceptionOrNull())
        assertIs<CompanionRecipientGoneException>(pool.exceptionOrNull())
        assertTrue(server.rows("cowatch_link", "alice").isEmpty(), "one refused row refuses the whole request")
    }

    /** The same status and code, for the author's own key: every row of theirs is refused, whoever it is for. */
    @Test
    fun a_push_from_a_deleted_account_is_not_a_missing_recipient() = runTest {
        val alice = TestDevice(server, userId = "alice")
        // The session is kept: this is another device of the same account, whose token still verifies.
        val otherDevice = TestDevice(server, userId = "alice")
        otherDevice.backend.deleteAccount("alice").getOrThrow()

        val failure = alice.companion().push(CompanionChangeSet(links = listOf(link("alice", "bob")))).exceptionOrNull()

        assertNotNull(failure)
        assertFalse(failure is CompanionRecipientGoneException, "$failure")
    }

    @Test
    fun deleting_an_author_leaves_no_copy_for_the_addressee_and_sends_no_tombstone() = runTest {
        val alice = TestDevice(server, userId = "alice")
        val bob = TestDevice(server, userId = "bob")
        alice.companion().push(CompanionChangeSet(poolEntries = listOf(poolEntry("alice", "bob"))))
        assertEquals(1, bob.companion().pullAll().sumOf { it.changes.poolEntries.size })

        alice.backend.deleteAccount("alice").getOrThrow()

        val afterDelete = bob.companion().pullAll().flatMap { it.changes.poolEntries }
        assertTrue(afterDelete.isEmpty(), "the cascade removes the row, and a later pull has nothing to say about it")
    }
}
