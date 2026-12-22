package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.database.CollectionEntry
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val MOVIE = "tmdb:movie:1"

/** What a person can say about a title, without the columns that are not part of the question. */
private data class Answers(val favorite: Boolean, val rating: Long?, val note: String?, val revisit: Boolean?, val pinned: Boolean)

private val NOTHING = Answers(favorite = false, rating = null, note = null, revisit = null, pinned = false)
private val EVERYTHING = Answers(favorite = true, rating = 8, note = "with Ana", revisit = false, pinned = true)

private fun CollectionEntry.answers() = Answers(favorite, rating, note, revisitWillingness, coWatchPinned)

/**
 * #1677, ADR 0009's amendment: when a device joins an account, a value nobody set
 * never beats one somebody did. Two devices throughout, over both ways of
 * joining: the first sign-in, and "Add this device's library" on a device that
 * held another account's.
 */
class SyncJoinFillTest {

    private enum class Path { FirstSignIn, AddLibrary }

    private suspend fun TestDevice.save(answers: Answers, updatedAt: Long, deleted: Boolean = false) = saveEntry(
        MOVIE,
        updatedAt = updatedAt,
        favorite = answers.favorite,
        rating = answers.rating?.toInt(),
        note = answers.note,
        revisitWillingness = answers.revisit,
        coWatchPinned = answers.pinned,
        deleted = deleted,
    )

    /** Alice's first device, already synced. */
    private suspend fun accountHolding(server: FakeSupabaseServer, answers: Answers, updatedAt: Long, deleted: Boolean = false): TestDevice {
        val first = TestDevice(server)
        first.save(answers, updatedAt, deleted)
        assertIs<SyncOutcome.Success>(first.sync())
        return first
    }

    /** A second device about to join alice's account, holding the same title. [join] does it. */
    private suspend fun deviceHolding(path: Path, server: FakeSupabaseServer, answers: Answers, updatedAt: Long, deleted: Boolean = false): TestDevice = when (path) {
        Path.FirstSignIn -> TestDevice(server).also { it.save(answers, updatedAt, deleted) }

        Path.AddLibrary -> TestDevice(server, userId = "bob").also {
            it.save(answers, updatedAt, deleted)
            assertIs<SyncOutcome.Success>(it.sync())
            it.signInAs("alice")
            assertIs<SyncOutcome.AccountChanged>(it.sync())
        }
    }

    private suspend fun TestDevice.join(path: Path): SyncOutcome = when (path) {
        Path.FirstSignIn -> sync()
        Path.AddLibrary -> engine.resolveAccountChange(AccountChangeResolution.MergeLocalDataIntoAccount)
    }

    private fun onBothPaths(block: suspend (Path) -> Unit) = Path.entries.forEach { path -> runTest { block(path) } }

    private fun assertEverywhere(expected: Answers, path: Path, vararg devices: TestDevice) {
        devices.forEachIndexed { index, device -> assertEquals(expected, device.entry(MOVIE)!!.answers(), "$path, device $index") }
        val row = devices.first().server.row("collection_entry", "alice", MOVIE)!!
        assertEquals(JsonPrimitive(expected.favorite), row["favorite"], "$path, server")
        assertEquals(expected.rating?.toString() ?: "null", row["rating"].toString(), "$path, server")
        assertEquals(expected.revisit?.toString() ?: "null", row["revisit_willingness"].toString(), "$path, server")
        assertEquals(JsonPrimitive(expected.pinned), row["cowatch_pinned"], "$path, server")
    }

    @Test
    fun a_newer_row_with_nothing_set_does_not_erase_what_the_account_holds() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        val first = accountHolding(server, EVERYTHING, updatedAt = 1_000L)
        val second = deviceHolding(path, server, NOTHING, updatedAt = 5_000L)

        assertIs<SyncOutcome.Success>(second.join(path))
        first.sync()

        assertEverywhere(EVERYTHING, path, first, second)
    }

    @Test
    fun an_account_row_with_nothing_set_does_not_erase_what_the_joining_device_holds() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        val first = accountHolding(server, NOTHING, updatedAt = 5_000L)
        val second = deviceHolding(path, server, EVERYTHING, updatedAt = 1_000L)

        assertIs<SyncOutcome.Success>(second.join(path))
        first.sync()

        assertEverywhere(EVERYTHING, path, first, second)
    }

    @Test
    fun each_side_fills_only_what_the_other_left_unset() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        val first = accountHolding(server, NOTHING.copy(rating = 8, revisit = false), updatedAt = 5_000L)
        val second = deviceHolding(path, server, NOTHING.copy(rating = 3, note = "mine", revisit = true), updatedAt = 1_000L)

        second.join(path)
        first.sync()

        // Rating and revisit are set on both sides, so the later row's stand; "no" is an answer, not an empty value.
        assertEverywhere(NOTHING.copy(rating = 8, note = "mine", revisit = false), path, first, second)
    }

    @Test
    fun when_both_sides_set_a_value_the_later_row_wins() = onBothPaths { path ->
        val theirs = Answers(favorite = true, rating = 8, note = "account", revisit = true, pinned = true)
        val ours = Answers(favorite = true, rating = 3, note = "device", revisit = false, pinned = true)
        listOf(5_000L to ours, 500L to theirs).forEach { (deviceStamp, winner) ->
            val server = FakeSupabaseServer()
            val first = accountHolding(server, theirs, updatedAt = 1_000L)
            val second = deviceHolding(path, server, ours, updatedAt = deviceStamp)

            second.join(path)
            first.sync()

            assertEverywhere(winner, path, first, second)
        }
    }

    @Test
    fun after_joining_a_clear_wins_on_either_device() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        val first = accountHolding(server, EVERYTHING, updatedAt = 1_000L)
        val second = deviceHolding(path, server, NOTHING, updatedAt = 5_000L)
        second.join(path)
        first.sync()

        second.save(NOTHING, updatedAt = 6_000L)
        second.sync()
        first.sync()
        assertEverywhere(NOTHING, path, first, second)

        first.save(EVERYTHING, updatedAt = 7_000L)
        first.sync()
        second.sync()
        first.save(NOTHING, updatedAt = 8_000L)
        first.sync()
        // The repair path re-sends everything, and is not a join either.
        assertIs<SyncOutcome.Success>(second.engine.resyncEverything())
        assertEverywhere(NOTHING, path, first, second)
    }

    @Test
    fun a_removal_is_decided_by_the_later_row_and_never_undone_by_a_fill() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        val first = accountHolding(server, NOTHING, updatedAt = 5_000L, deleted = true)
        val second = deviceHolding(path, server, EVERYTHING, updatedAt = 1_000L)

        second.join(path)
        first.sync()

        assertTrue(first.entry(MOVIE)!!.deleted, "$path: the removal was undone")
        assertTrue(second.entry(MOVIE)!!.deleted, "$path: the removal did not reach the joining device")
    }

    @Test
    fun a_join_whose_read_failed_still_fills_on_the_next_sync() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        val first = accountHolding(server, EVERYTHING, updatedAt = 1_000L)
        val second = deviceHolding(path, server, NOTHING, updatedAt = 5_000L)
        server.dropConnection(times = 1) { it.isSelect && it.table == "collection_entry" }
        server.clearRecordedRequests()

        assertIs<SyncOutcome.Failed>(second.join(path))
        assertTrue(server.requests.none { it.isUpsert }, "$path: rows were sent before the account's were read")

        assertIs<SyncOutcome.Success>(second.sync())
        first.sync()
        assertEverywhere(EVERYTHING, path, first, second)
    }

    /** An unentitled read is `200 []`, which looks exactly like an account with nothing in it (ADR 0019). */
    @Test
    fun a_join_whose_grant_lapsed_during_the_read_is_not_taken_for_an_empty_account() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        val first = accountHolding(server, EVERYTHING, updatedAt = 1_000L)
        val second = deviceHolding(path, server, NOTHING, updatedAt = 5_000L)
        var lapsed = false
        server.onRequest = { request ->
            if (request.isSelect && !lapsed) {
                lapsed = true
                server.revokeEntitlement("alice")
                server.expireAccessToken(FakeSupabaseServer.accessToken("alice"))
            }
        }

        assertEquals<SyncOutcome>(SyncOutcome.NotEntitled, second.join(path))
        server.grantEntitlement("alice")
        assertIs<SyncOutcome.Success>(second.sync())

        assertEverywhere(EVERYTHING, path, second)
        assertEquals(EVERYTHING, first.entry(MOVIE)!!.answers())
    }

    /** Deleting an account adopts a library that never synced, before asking the server (ADR 0019). That is not yet a join. */
    @Test
    fun a_library_adopted_by_a_failed_account_deletion_still_fills_on_its_first_sync() = runTest {
        val server = FakeSupabaseServer()
        val first = accountHolding(server, EVERYTHING, updatedAt = 1_000L)
        val second = TestDevice(server).also { it.save(NOTHING, updatedAt = 5_000L) }
        server.failWith(500, times = 1) { it.path == "/functions/v1/delete-account" }
        assertIs<AccountDeletionOutcome.Failed>(second.engine.deleteAccount())

        assertIs<SyncOutcome.Success>(second.sync())
        first.sync()

        assertEverywhere(EVERYTHING, Path.FirstSignIn, first, second)
    }

    @Test
    fun a_fill_is_not_stamped_as_a_new_edit() = onBothPaths { path ->
        val server = FakeSupabaseServer()
        accountHolding(server, NOTHING.copy(rating = 8), updatedAt = 5_000L)
        val second = deviceHolding(path, server, NOTHING.copy(note = "mine"), updatedAt = 1_000L)
        second.clock.advanceTo(90_000L)

        second.join(path)

        assertEquals(NOTHING.copy(rating = 8, note = "mine"), second.entry(MOVIE)!!.answers(), "$path")
        assertEquals(5_000L, second.entry(MOVIE)!!.updatedAtEpochMs, "$path: another device's real edit could lose to it")
    }

    @Test
    fun titles_only_one_side_has_are_untouched_and_a_device_with_none_reads_the_library_once() = runTest {
        val server = FakeSupabaseServer()
        accountHolding(server, EVERYTHING, updatedAt = 1_000L)
        val second = TestDevice(server).also { it.saveEntry("tmdb:movie:2", rating = 4) }
        second.sync()
        assertEquals(EVERYTHING, second.entry(MOVIE)!!.answers())
        assertEquals(4L, second.entry("tmdb:movie:2")!!.rating)
        assertNotNull(server.row("collection_entry", "alice", "tmdb:movie:2"))

        val fresh = TestDevice(server)
        server.clearRecordedRequests()
        fresh.sync()
        assertNotNull(fresh.entry(MOVIE))
        // One page and the empty one that ends it: nothing local to fill, so no read before the pull.
        assertEquals(2, server.requestsTo("collection_entry", method = "GET").size)
    }
}
