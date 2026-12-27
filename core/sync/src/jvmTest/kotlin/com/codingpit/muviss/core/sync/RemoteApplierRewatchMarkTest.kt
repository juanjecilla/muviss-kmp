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
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, true, false, false)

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
        database.episodePlayQueries.upsert(PLAY_ID, EPISODE, SERIES, 1_000L, 2_000L, true, false, true)

        RemoteApplier(database, FakeClock(3_000L)).applyPage(page(updatedAt = 1_500L, deleted = false, rewatch = false))

        assertTrue(database.episodePlayQueries.selectById(PLAY_ID).awaitAsOne().rewatch)
    }

    private fun page(updatedAt: Long, deleted: Boolean, rewatch: Boolean = true) = SyncPage(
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
