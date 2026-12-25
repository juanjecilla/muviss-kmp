package com.codingpit.muviss.core.sync

import app.cash.sqldelight.db.QueryResult
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Defects 7 and 9: whose data a device is syncing, and what has never been sent. */
class SyncOwnershipTest {

    @Test
    fun rows_that_were_never_pushed_are_sent_on_the_first_sync_even_when_marked_clean() = runTest {
        // Rewatch history from before `7.sqm`: the migration carried `isDirty`
        // across unchanged, and those ticks had long since been pushed, so the
        // plays derived from them were clean and would never have been sent.
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        device.tick("tmdb:tv:1", episode = 1, updatedAt = 1_000L, isDirty = false)
        device.play("tmdb:tv:1", episode = 1, watchedAt = 1_000L, isDirty = false)
        device.play("tmdb:tv:1", episode = 1, watchedAt = 2_000L, isDirty = false)

        device.sync()

        assertEquals(2, server.rows("episode_play", "alice").size, "history that predates sync never reached the server")
        assertEquals(1, server.rows("episode_progress", "alice").size)
    }

    @Test
    fun one_accounts_unsent_rows_are_not_pushed_into_another_account() = runTest {
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        device.saveEntry("tmdb:movie:1")
        device.sync()
        // An edit made while signed in as alice and not yet sent.
        device.saveEntry("tmdb:movie:2")

        device.signInAs("bob")
        device.sync()

        assertTrue(
            server.rows("collection_entry", "bob").isEmpty(),
            "the second account received the first account's library",
        )
    }

    /** A companion link and both halves of its pool belong to the account being left, like the library (#1679). */
    @Test
    fun replacing_with_the_new_account_clears_the_previous_accounts_companions() = runTest {
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        device.sync()
        val db = device.database
        db.companionLinkQueries.upsert("carol", "Carol", "nonce", "ACTIVE", null, 1_000L, 1_000L, true, false)
        db.companionPoolQueries.upsertOut("carol", "tmdb:movie:1", "MOVIE", "Alice's pick", null, "", null, false, false, false, 1_000L, true, false, "")
        db.companionPoolQueries.upsertIn("carol", "tmdb:movie:2", "MOVIE", "Carol's pick", null, "", null, false, false, false, 1_000L, "")

        device.signInAs("bob")
        val resolved = device.engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData)

        assertIs<SyncOutcome.Success>(resolved)
        assertNull(db.companionLinkQueries.selectById("carol").executeAsOneOrNull())
        assertEquals(0L, device.countRows("companionPoolOut"))
        assertEquals(0L, device.countRows("companionPoolIn"))
    }

    /** Neither is synced, but both were made for the library being replaced (#1707). */
    @Test
    fun replacing_with_the_new_account_clears_the_deck_position_and_the_for_you_copy() = runTest {
        val server = FakeSupabaseServer()
        val device = TestDevice(server)
        device.sync()
        device.database.triageDeckCursorQueries.upsert("deck", 4L, 5L, 2L, 3L, 1_000L)
        device.database.forYouCacheQueries.upsert("foryou:1", "{}")

        device.signInAs("bob")
        val resolved = device.engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData)

        assertIs<SyncOutcome.Success>(resolved)
        assertEquals(0L, device.countRows("triageDeckCursor"))
        assertEquals(0L, device.countRows("forYouCache"))
    }

    /** Counts every row, tombstones included. */
    private fun TestDevice.countRows(table: String): Long = driver.executeQuery(
        identifier = null,
        sql = "SELECT COUNT(*) FROM $table",
        mapper = { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0)!!)
        },
        parameters = 0,
    ).value
}
