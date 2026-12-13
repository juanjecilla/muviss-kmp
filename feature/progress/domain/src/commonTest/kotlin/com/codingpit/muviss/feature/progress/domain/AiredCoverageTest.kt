package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a progress write counts as aired (ADR 0037, ADR 0038); the raise itself is tested against the database. */
class AiredCoverageTest {

    private val show = MediaId.tmdbTv("1399")

    private fun ep(season: Int, number: Int, airDate: Long? = 10L) = Episode(EpisodeId(show, season, number), season, number, "e$season/$number", airDateEpochDay = airDate)

    private fun coverage(vararg stored: Season) = CatalogAiredCoverage(InMemoryEpisodeCatalogStore(mapOf(show to stored.toList())), TODAY_CLOCK)

    @Test
    fun covers_the_stored_catalogs_aired_episodes_and_what_the_caller_shows() = runTest {
        val stored = Season(1, "S1", listOf(ep(1, 1), ep(1, 2, airDate = 900L)))

        val covered = coverage(stored).of(show, listOf(EpisodeId(show, 1, 3)))

        assertEquals(setOf(EpisodeId(show, 1, 1), EpisodeId(show, 1, 3)), covered)
    }

    @Test
    fun count_leaves_specials_out_and_keeps_the_movie_sentinel() {
        val episodes = listOf(EpisodeId(show, 1, 1), EpisodeId(show, 0, 1), EpisodeId.forMovie(MediaId.tmdbMovie("603")))

        assertEquals(2, snapshotCount(episodes))
    }

    private companion object {
        const val DAY_MS = 86_400_000L

        /** Day 100 since the epoch, so the airDate of 10 has aired and a date past 100 has not. */
        val TODAY_CLOCK = object : AppClock {
            override fun nowEpochMs(): Long = 100L * DAY_MS
        }
    }
}
