@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.progress.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The `rewatch` mark on a viewing (#1680): set by "watched again" on a seen episode, and never cleared. */
class RewatchMarkTest {

    private val database: MuvissDatabase = inMemoryDatabase()
    private val clock = FakeClock(1_000L)
    private val repository = SqlDelightProgressRepository(
        database.episodeProgressQueries,
        database.episodePlayQueries,
        object : AppDispatchers {
            override val default = UnconfinedTestDispatcher()
            override val io = UnconfinedTestDispatcher()
        },
        clock,
        NoOpWidgetRefresher,
    )
    private val episode = EpisodeId(MediaId.tmdbTv("1399"), 1, 1)

    private suspend fun markOf(watchedAt: Long): Boolean = database.episodePlayQueries.selectById(EpisodePlay.idOf(episode, watchedAt)).awaitAsOne().rewatch

    @Test
    fun `watched again marks the second viewing only`() = runTest {
        repository.recordPlay(episode)
        clock.epochMs = 2_000L
        repository.recordPlay(episode)

        assertFalse(markOf(1_000L))
        assertTrue(markOf(2_000L))
    }

    @Test
    fun `a viewing recreated on the id of a removed marked one keeps the mark`() = runTest {
        repository.recordPlay(episode)
        clock.epochMs = 2_000L
        repository.recordPlay(episode)
        clock.epochMs = 3_000L
        repository.removeLatestPlay(episode)
        repository.removeLatestPlay(episode)

        // A first viewing dated by hand at the removed rewatch's millisecond lands on its id.
        repository.recordFirstPlays(listOf(episode), watchedAtEpochMs = 2_000L, aired = null)

        assertTrue(markOf(2_000L))
    }

    /**
     * #1709 r5 (the review's body): removing one viewing, by id or as the latest, writes that viewing alone. A merge
     * tombstone elsewhere in the episode stays the merge's, so a marked copy of it can still bring it back.
     */
    @Test
    fun `removing one viewing leaves the episode's other merge tombstones as they were`() = runTest {
        repository.recordPlay(episode)
        val folded = EpisodePlay.idOf(episode, 1_500L)
        database.episodePlayQueries.upsert(folded, episode.toString(), episode.show.toString(), 1_500L, 1_600L, false, true, false, true)
        val before = database.episodePlayQueries.selectById(folded).awaitAsOne()
        clock.epochMs = 5_000L
        repository.recordPlay(episode)
        clock.epochMs = 6_000L
        repository.recordPlay(episode)

        clock.epochMs = 7_000L
        repository.removePlay(EpisodePlay.idOf(episode, 5_000L))
        clock.epochMs = 8_000L
        repository.removeLatestPlay(episode)

        assertEquals(before, database.episodePlayQueries.selectById(folded).awaitAsOne())
    }
}
