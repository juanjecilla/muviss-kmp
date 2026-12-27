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
