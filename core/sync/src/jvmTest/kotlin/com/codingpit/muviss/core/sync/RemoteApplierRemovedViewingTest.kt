package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1709: a play within the merge window of a viewing the person removed, recorded no later than the removal, is that
 * viewing (`PlayState.inferredRemovals`), so it stays removed even when this device meets it after the removal, and
 * nothing else is caught by it.
 */
class RemoteApplierRemovedViewingTest {

    @Test
    fun `a merge tombstone in a removed viewing's window becomes an inferred removal instead of coming back`() = runTest {
        val database = seeded()
        removal(database, at = 0L, removedAt = DAY)
        play(database, at = 2 * MINUTE, deleted = true, merged = true)

        reconcile(database)

        val row = database.episodePlayQueries.selectById(id(2 * MINUTE)).awaitAsOne()
        assertTrue(row.deleted)
        assertEquals(DAY, row.removedAtEpochMs, "inferred: the server refuses an unmarked revival, a marked copy wins")
        assertTrue(row.isDirty)
        assertEquals(listOf(REWATCH_AT), live(database))
    }

    @Test
    fun `a live unmarked play recorded before the removal in its window is removed too`() = runTest {
        val database = seeded()
        removal(database, at = 2 * MINUTE, removedAt = DAY)
        play(database, at = 0L)

        reconcile(database)

        assertEquals(listOf(REWATCH_AT), live(database))
        assertEquals(DAY, database.episodePlayQueries.selectById(id(0L)).awaitAsOne().removedAtEpochMs)
    }

    @Test
    fun `a play recorded after the removal is a new viewing and stays`() = runTest {
        val database = seeded()
        removal(database, at = 0L, removedAt = MINUTE)
        play(database, at = 2 * MINUTE)

        reconcile(database)

        assertEquals(listOf(2 * MINUTE, REWATCH_AT), live(database))
    }

    @Test
    fun `a removal written for a late duplicate does not catch a re-tick on the next sync`() = runTest {
        val database = seeded()
        removal(database, at = 10 * MINUTE, removedAt = 11 * MINUTE)
        play(database, at = 12 * MINUTE)
        // Another device's tick of the removed viewing, met here only now.
        play(database, at = 10 * MINUTE + 30_000L)

        reconcile(database)
        RemoteApplier(database, FakeClock(6 * DAY)).reconcile(setOf(SERIES)) {}

        assertEquals(listOf(12 * MINUTE, REWATCH_AT), live(database))
    }

    @Test
    fun `a marked play in a removed viewing's window stays`() = runTest {
        val database = seeded()
        removal(database, at = 0L, removedAt = DAY)
        play(database, at = 2 * MINUTE, rewatch = true)

        reconcile(database)

        assertEquals(listOf(2 * MINUTE, REWATCH_AT), live(database))
    }

    @Test
    fun `an unmarked play outside the removed viewing's window stays`() = runTest {
        val database = seeded()
        removal(database, at = 0L, removedAt = DAY)
        play(database, at = 6 * MINUTE, deleted = true, merged = true)

        reconcile(database)

        assertEquals(listOf(6 * MINUTE, REWATCH_AT), live(database))
    }

    @Test
    fun `clearing history with the clock behind the row keeps the removal time and a later tick stays`() = runTest {
        // #1709 r6: the row's stamp is ahead of the clear (the clock moved back). The stamp keeps the newer value, for
        // last-write-wins on this row, but the cutoff is when the person cleared it.
        val database = inMemoryDatabase()
        database.episodeProgressQueries.upsert(EPISODE, SERIES, 1L, 1L, true, 15 * MINUTE + 35_000L, false)
        database.episodePlayQueries.upsert(id(15 * MINUTE), EPISODE, SERIES, 15 * MINUTE, 1_000_000L, false, false, false, false)
        database.episodePlayQueries.deleteAllForEpisode(updatedAtEpochMs = 990_000L, episodeId = EPISODE)
        // A correctly dated tick after the clear, from another device.
        play(database, at = 995_000L)

        reconcile(database)

        val cleared = database.episodePlayQueries.selectById(id(15 * MINUTE)).awaitAsOne()
        assertEquals(1_000_000L, cleared.updatedAtEpochMs)
        assertEquals(990_000L, cleared.removedAtEpochMs)
        assertEquals(listOf(995_000L), live(database))
    }

    @Test
    fun `clearing history replaces an inferred removal's cutoff with the person's time`() = runTest {
        val database = seeded()
        database.episodePlayQueries.upsertFromElsewhere(id(0L), EPISODE, SERIES, 0L, 2 * DAY, false, true, false, true, MINUTE)

        database.episodePlayQueries.deleteAllForEpisode(updatedAtEpochMs = 4 * DAY, episodeId = EPISODE)

        val row = database.episodePlayQueries.selectById(id(0L)).awaitAsOne()
        assertEquals(false, row.merged)
        assertEquals(4 * DAY, row.removedAtEpochMs)
    }

    @Test
    fun `undoing one viewing writes its removal time apart from the stamp`() = runTest {
        val database = seeded()
        play(database, at = 0L)

        database.episodePlayQueries.deleteById(updatedAtEpochMs = DAY, id = id(0L))

        assertEquals(DAY, database.episodePlayQueries.selectById(id(0L)).awaitAsOne().removedAtEpochMs)
    }

    @Test
    fun `an un-tick removes the episode's viewings at the un-tick's time, not their newer stamp`() = runTest {
        val database = inMemoryDatabase()
        database.episodeProgressQueries.upsert(EPISODE, SERIES, 1L, 1L, false, 10 * MINUTE, false)
        database.episodePlayQueries.upsert(id(0L), EPISODE, SERIES, 0L, DAY, false, false, false, false)

        reconcile(database)

        val row = database.episodePlayQueries.selectById(id(0L)).awaitAsOne()
        assertTrue(row.deleted)
        assertEquals(DAY, row.updatedAtEpochMs)
        assertEquals(10 * MINUTE, row.removedAtEpochMs)
    }

    @Test
    fun `a push does not acknowledge a removal time it did not carry`() = runTest {
        // A restore during a push can change the cutoff alone, keeping the stamp and every flag.
        val database = seeded()
        database.episodePlayQueries.upsertFromElsewhere(id(0L), EPISODE, SERIES, 0L, DAY, true, true, false, true, null)
        val pushed = database.episodePlayQueries.selectById(id(0L)).awaitAsOne()
        database.episodePlayQueries.upsertFromElsewhere(id(0L), EPISODE, SERIES, 0L, DAY, true, true, false, true, MINUTE)

        with(pushed) { database.episodePlayQueries.clearDirty(id, updatedAtEpochMs, rewatch, deleted, merged, removedAtEpochMs) }

        assertTrue(database.episodePlayQueries.selectById(id(0L)).awaitAsOne().isDirty)
        with(pushed.copy(removedAtEpochMs = MINUTE)) {
            database.episodePlayQueries.clearDirty(id, updatedAtEpochMs, rewatch, deleted, merged, removedAtEpochMs)
        }
        assertEquals(false, database.episodePlayQueries.selectById(id(0L)).awaitAsOne().isDirty)
    }

    /** Seen, with a marked rewatch days later that keeps it seen whatever happens to the first viewing. */
    private suspend fun seeded(): MuvissDatabase = inMemoryDatabase().also { database ->
        database.episodeProgressQueries.upsert(EPISODE, SERIES, 1L, 1L, true, REWATCH_AT, false)
        play(database, at = REWATCH_AT, rewatch = true)
    }

    private suspend fun removal(database: MuvissDatabase, at: Long, removedAt: Long) = database.episodePlayQueries.upsert(id(at), EPISODE, SERIES, at, removedAt, false, true, false, false)

    private suspend fun play(database: MuvissDatabase, at: Long, deleted: Boolean = false, merged: Boolean = false, rewatch: Boolean = false) = database.episodePlayQueries.upsert(id(at), EPISODE, SERIES, at, at, false, deleted, rewatch, merged)

    private suspend fun reconcile(database: MuvissDatabase) = RemoteApplier(database, FakeClock(5 * DAY)).reconcile(setOf(SERIES)) {}

    private suspend fun live(database: MuvissDatabase): List<Long> = database.episodePlayQueries.selectMergeCandidatesForMediaIds(listOf(SERIES)).awaitAsList().filterNot { it.deleted }.map { it.watchedAtEpochMs }

    private fun id(at: Long) = "$EPISODE@$at"

    private companion object {
        const val SERIES = "tmdb:tv:1399"
        const val EPISODE = "tmdb:tv:1399/1/1"
        const val MINUTE = 60_000L
        const val DAY = 86_400_000L
        const val REWATCH_AT = 3 * DAY
    }
}
