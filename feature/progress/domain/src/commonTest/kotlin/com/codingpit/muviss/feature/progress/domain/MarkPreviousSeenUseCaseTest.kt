package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The catch-up write owns the aired rule itself (#1215): a caller that forgets to pre-filter must still not tick an
 * unaired episode, because `WatchProgress` throws when seen exceeds aired (ADR 0005).
 */
class MarkPreviousSeenUseCaseTest {

    private val show = MediaId.tmdbTv("1399")

    @Test
    fun an_undated_episode_before_the_target_is_not_ticked() = runTest {
        val repository = FakeProgressRepository()
        val seasons = listOf(Season(1, "Season 1", listOf(testEpisode(show, 1, 1, airDay = null), testEpisode(show, 1, 2, airDay = 10))))
        val target = EpisodeId(show, 1, 2)

        val ticked = MarkPreviousSeenUseCase(repository, TODAY_CLOCK)(seasons, target)

        assertEquals(listOf(target), ticked)
        assertEquals(listOf(target to true), repository.tickedEpisodes)
    }

    @Test
    fun an_unaired_episode_before_an_aired_target_is_not_ticked_but_the_aired_ones_are() = runTest {
        val repository = FakeProgressRepository()
        val seasons = listOf(
            Season(
                1,
                "Season 1",
                listOf(testEpisode(show, 1, 1, airDay = 10), testEpisode(show, 1, 2, airDay = 500), testEpisode(show, 1, 3, airDay = 20)),
            ),
        )

        // Episode 3 has aired; episode 2 airs after today (day 100), so it sits in the prefix but must stay unticked.
        val ticked = MarkPreviousSeenUseCase(repository, TODAY_CLOCK)(seasons, EpisodeId(show, 1, 3))

        assertEquals(listOf(EpisodeId(show, 1, 1), EpisodeId(show, 1, 3)), ticked)
    }

    @Test
    fun a_catch_up_to_an_unaired_target_ticks_only_the_aired_episodes_before_it() = runTest {
        val repository = FakeProgressRepository()
        val seasons = listOf(Season(1, "Season 1", listOf(testEpisode(show, 1, 1, airDay = 10), testEpisode(show, 1, 2, airDay = 500))))

        val ticked = MarkPreviousSeenUseCase(repository, TODAY_CLOCK)(seasons, EpisodeId(show, 1, 2))

        assertEquals(listOf(EpisodeId(show, 1, 1)), ticked)
        assertEquals(listOf(EpisodeId(show, 1, 1) to true), repository.tickedEpisodes)
    }

    private companion object {
        const val DAY_MS = 86_400_000L

        /** Day 100 since the epoch: an airDate of 10 has aired, 500 has not. */
        val TODAY_CLOCK = object : AppClock {
            override fun nowEpochMs(): Long = 100L * DAY_MS
        }
    }
}
