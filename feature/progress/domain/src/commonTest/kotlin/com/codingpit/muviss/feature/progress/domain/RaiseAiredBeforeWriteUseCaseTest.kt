package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The aired count a progress write raises the library snapshot to (ADR 0037, ADR 0038). Each row is a
 * state the snapshot can be in when a tick lands; the expected value is what must be on the row after it.
 */
class RaiseAiredBeforeWriteUseCaseTest {

    private val show = MediaId.tmdbTv("1399")
    private val movie = MediaId.tmdbMovie("603")

    private fun ep(season: Int, number: Int, airDate: Long? = 10L) = Episode(EpisodeId(show, season, number), season, number, "e$season/$number", airDateEpochDay = airDate)

    private fun regular(count: Int, airDate: Long? = 10L) = Season(1, "S1", (1..count).map { ep(1, it, airDate) })

    private class Harness(stored: List<Season>) {
        val repository = FakeProgressRepository()
        val catalog = InMemoryEpisodeCatalogStore(mapOf(MediaId.tmdbTv("1399") to stored))
        val raiser = RecordingRaiser()
        val raise = RaiseAiredBeforeWriteUseCase(repository, catalog, raiser, TODAY_CLOCK)
    }

    private class RecordingRaiser : AiredSnapshotRaiser {
        val raised = mutableListOf<Pair<MediaId, Int>>()
        override suspend fun raise(mediaId: MediaId, airedEpisodes: Int) {
            raised += mediaId to airedEpisodes
        }
    }

    @Test
    fun tick_on_an_episode_the_stale_catalog_lacks_raises_to_include_it() = runTest {
        // Catalog knows 1..5; all five are seen; episode 6 has since aired and is ticked now.
        val h = Harness(listOf(regular(5)))
        (1..5).forEach { h.repository.setSeen(EpisodeId(show, 1, it), true) }

        ToggleEpisodeSeenUseCase(h.repository, h.raise).invoke(EpisodeId(show, 1, 6), seen = true)

        assertEquals(listOf(show to 6), h.raiser.raised)
    }

    @Test
    fun untick_never_raises_whatever_the_snapshot_says() = runTest {
        val h = Harness(listOf(regular(5)))
        h.repository.setSeen(EpisodeId(show, 1, 1), true)

        ToggleEpisodeSeenUseCase(h.repository, h.raise).invoke(EpisodeId(show, 1, 1), seen = false)

        assertEquals(emptyList(), h.raiser.raised)
    }

    @Test
    fun aired_special_in_the_stored_catalog_does_not_count() = runTest {
        // Ten regular episodes and one aired special: the snapshot counts the ten (ADR 0038).
        val specials = Season(0, "Specials", listOf(ep(0, 1)))
        val h = Harness(listOf(regular(10), specials))
        (1..10).forEach { h.repository.setSeen(EpisodeId(show, 1, it), true) }

        h.raise.beforeWrite(show, emptyList())

        assertEquals(listOf(show to 10), h.raiser.raised)
    }

    @Test
    fun ticking_a_special_leaves_the_regular_count_alone() = runTest {
        // Three regular episodes seen and a special ticked: the special is not a regular count.
        val h = Harness(listOf(regular(3)))
        (1..3).forEach { h.repository.setSeen(EpisodeId(show, 1, it), true) }

        ToggleEpisodeSeenUseCase(h.repository, h.raise).invoke(EpisodeId(show, 0, 1), seen = true)

        assertEquals(listOf(show to 3), h.raiser.raised)
    }

    @Test
    fun a_seen_special_alone_raises_nothing() = runTest {
        val h = Harness(emptyList())
        h.repository.setSeen(EpisodeId(show, 0, 1), true)

        h.raise.beforeWrite(show, emptyList())

        assertEquals(emptyList(), h.raiser.raised)
    }

    @Test
    fun movie_sentinel_is_kept_and_raises_to_one() = runTest {
        val h = Harness(emptyList())
        val sentinel = EpisodeId.forMovie(movie)

        ToggleEpisodeSeenUseCase(h.repository, h.raise).invoke(sentinel, seen = true)

        assertEquals(listOf(movie to 1), h.raiser.raised)
    }

    @Test
    fun first_plays_for_two_shows_raise_each_show_with_its_own_ids() = runTest {
        val other = MediaId.tmdbTv("2")
        val h = Harness(listOf(regular(2)))
        val otherCatalog = listOf(Season(1, "S1", listOf(Episode(EpisodeId(other, 1, 1), 1, 1, "x", airDateEpochDay = 10L))))
        h.catalog.save(other, otherCatalog)

        RecordFirstPlaysUseCase(h.repository, h.raise).invoke(
            listOf(EpisodeId(show, 1, 1), EpisodeId(show, 1, 2), EpisodeId(other, 1, 1)),
            watchedAtEpochMs = 0L,
        )

        assertEquals(setOf(show to 2, other to 1), h.raiser.raised.toSet())
    }

    private companion object {
        const val DAY_MS = 86_400_000L

        /** Day 100 since the epoch, so the airDate of 10 has aired and a date past 100 has not. */
        val TODAY_CLOCK = object : AppClock {
            override fun nowEpochMs(): Long = 100L * DAY_MS
        }
    }
}
