package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1680: the rewatch mark is only ever set, so a pulled mark lands even when the rest of the pulled row loses to a
 * dirty local one. Left off, the merge that runs after the pull could tombstone the rewatch the mark names.
 */
class RemoteApplierRewatchMarkTest {

    @Test
    fun `a pulled rewatch mark lands on a dirty local viewing that wins last-write-wins`() = runTest {
        val database = inMemoryDatabase()
        // Rebuilt from the tick alone: same id and stamp, no mark, not pushed yet.
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, true, false, false, false)

        RemoteApplier(database, FakeClock(3_000L)).applyPage(page(updatedAt = 2_000L, deleted = true))

        val local = database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne()
        assertTrue(local.rewatch)
        assertEquals(2_000L, local.updatedAtEpochMs)
        assertTrue(local.isDirty, "still waiting to be pushed")
        assertFalse(local.deleted, "only the mark travels; the rest of the losing row does not")
    }

    @Test
    fun `an unmarked pulled row that loses leaves a local mark alone`() = runTest {
        val database = inMemoryDatabase()
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, true, false, true, false)

        RemoteApplier(database, FakeClock(3_000L)).applyPage(page(updatedAt = 1_500L, deleted = false, rewatch = false))

        assertTrue(database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne().rewatch)
    }

    @Test
    fun `a newer unmarked pulled row keeps a mark only this device has queued to send`() = runTest {
        val database = inMemoryDatabase()
        // Marked by a restore; the server has never seen the mark.
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, false, false, true, false)

        RemoteApplier(database, FakeClock(4_000L)).applyPage(page(updatedAt = 3_000L, deleted = true, rewatch = false))

        val local = database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne()
        assertEquals(3_000L, local.updatedAtEpochMs)
        assertTrue(local.deleted)
        assertTrue(local.rewatch)
        assertTrue(local.isDirty, "the mark still has to reach the server")
    }

    @Test
    fun `a newer marked pulled row is applied clean`() = runTest {
        val database = inMemoryDatabase()
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, false, false, true, false)

        RemoteApplier(database, FakeClock(4_000L)).applyPage(page(updatedAt = 3_000L, deleted = false))

        assertFalse(database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne().isDirty)
    }

    @Test
    fun `reconciliation recreating a removed marked viewing keeps the mark`() = runTest {
        val database = inMemoryDatabase()
        // Seen at 2000 with no live viewing; the viewing at that id was removed earlier, stamped 1500 (a clock set back).
        database.episodeProgressQueries.upsert(EPISODE, SERIES, 1L, 1L, true, 2_000L, false)
        database.episodePlayQueries.upsert("$EPISODE@2000", EPISODE, SERIES, 2_000L, 1_500L, false, true, true, false)

        RemoteApplier(database, FakeClock(3_000L)).reconcile(setOf(SERIES)) {}

        val row = database.episodePlayQueries.selectById("$EPISODE@2000").awaitAsOne()
        assertFalse(row.deleted)
        assertTrue(row.rewatch)
    }

    @Test
    fun `a push that left before a restore marked the row does not clear it`() = runTest {
        val database = inMemoryDatabase()
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, true, false, false, false)
        val sent = mutableListOf<Boolean>()

        LocalChangeLog(database).pushDirty(mutedGenreChoiceStamp = null) { changes ->
            sent += changes.episodePlays.map { it.rewatch }
            // A restore lands while this push is in flight.
            if (changes.episodePlays.isNotEmpty()) database.episodePlayQueries.markRewatchDirty(PLAY_ID)
            Result.success(Unit)
        }
        assertTrue(database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne().isDirty)

        LocalChangeLog(database).pushDirty(mutedGenreChoiceStamp = null) { changes ->
            sent += changes.episodePlays.map { it.rewatch }
            Result.success(Unit)
        }
        assertEquals(listOf(false, true), sent)
        assertFalse(database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne().isDirty)
    }

    @Test
    fun `a removal finalized while its merge tombstone was being pushed stays queued`() = runTest {
        val database = inMemoryDatabase()
        // Folded into another viewing by the merge, stamped 10 000, and on its way to the server.
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 10_000L, true, true, false, true)
        val sent = mutableListOf<Boolean>()

        LocalChangeLog(database).pushDirty(mutedGenreChoiceStamp = null) { changes ->
            sent += changes.episodePlays.map { it.merged }
            // The person clears the episode's history, with the clock behind the row.
            if (changes.episodePlays.isNotEmpty()) database.episodePlayQueries.deleteAllForEpisode(9_000L, EPISODE)
            Result.success(Unit)
        }
        assertTrue(database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne().isDirty)

        LocalChangeLog(database).pushDirty(mutedGenreChoiceStamp = null) { changes ->
            sent += changes.episodePlays.map { it.merged }
            Result.success(Unit)
        }
        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun `a pending removal by the person survives a newer pulled merge revival`() = runTest {
        val database = inMemoryDatabase()
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, true, true, false, false)

        RemoteApplier(database, FakeClock(4_000L)).applyPage(page(updatedAt = 3_000L, deleted = false, rewatch = false, merged = true))

        val local = database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne()
        assertTrue(local.deleted)
        assertFalse(local.merged)
        assertTrue(local.isDirty, "still to be sent")
    }

    @Test
    fun `a removal the server kept over this device's revival is adopted though its stamp is older`() = runTest {
        val database = inMemoryDatabase()
        // This device revived the viewing at 5 000 and has edited it since, so the row is still dirty.
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 5_000L, true, false, false, true)

        RemoteApplier(database, FakeClock(6_000L)).applyPage(page(updatedAt = 2_000L, deleted = true, rewatch = false))

        val local = database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne()
        assertTrue(local.deleted)
        assertFalse(local.merged)
    }

    private fun page(updatedAt: Long, deleted: Boolean, rewatch: Boolean = true, merged: Boolean = false) = SyncPage(
        SyncTable.EPISODE_PLAY,
        SyncChangeSet(
            episodePlays = listOf(
                EpisodePlayChange(
                    id = PLAY_ID,
                    episodeId = EPISODE,
                    mediaId = SERIES,
                    watchedAtEpochMs = 1_000L,
                    updatedAtEpochMs = updatedAt,
                    deleted = deleted,
                    rewatch = rewatch,
                    merged = merged,
                ),
            ),
        ),
        SyncCursor(1L),
    )

    private companion object {
        const val SERIES = "tmdb:tv:1399"
        const val EPISODE = "tmdb:tv:1399/1/1"
        const val PLAY_ID = "$EPISODE@1000"
    }
}
