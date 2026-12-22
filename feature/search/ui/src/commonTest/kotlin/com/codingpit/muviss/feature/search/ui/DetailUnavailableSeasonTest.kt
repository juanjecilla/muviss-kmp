package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A season that answered 404 stays on Detail from the stored catalog, so a bulk mark covers what the library counts (#1781). */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailUnavailableSeasonTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val show = MediaId.tmdbTv("1399")

    private fun episode(season: Int, number: Int, airDate: Long) = Episode(EpisodeId(show, season, number), season, number, "S${season}E$number", airDateEpochDay = airDate)

    private val served = Season(1, "Season 1", listOf(episode(1, 1, AIRED)))
    private val storedOnly = Season(2, "Season 2", listOf(episode(2, 1, AIRED), episode(2, 2, UNAIRED)))

    /** Stored, but neither served nor named unavailable: the source dropped it, so it must not come back. */
    private val removed = Season(3, "Season 3", listOf(episode(3, 1, AIRED)))
    private val answer = MediaDetails(MediaSummary(show, "Game of Thrones"), seasons = listOf(served), unavailableSeasons = setOf(2))

    private fun viewModel(progress: FakeProgressApi): DetailViewModel {
        val repo = FakeDetailRepo(answer)
        val collection = FakeCollectionApi()
        return DetailViewModel(
            show,
            MediaDetailUseCase(repo),
            DetailPeers(collection, progress.over(collection), DetailRepoFakes().triageApi, FakeMutingApi()),
            WatchProvidersUseCase(repo),
            MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
            FakeClock(20L * 86_400_000L),
            ConnectivityMonitor.AlwaysOnline,
            flowOf(true),
        )
    }

    @Test
    fun marking_the_show_seen_ticks_the_stored_aired_episodes_of_an_unavailable_season() = runTest {
        val progress = FakeProgressApi().apply { stored = listOf(served, storedOnly, removed) }
        val vm = viewModel(progress)
        advanceUntilIdle()

        vm.markShowSeen()
        advanceUntilIdle()

        assertEquals(setOf(EpisodeId(show, 1, 1), EpisodeId(show, 2, 1)), progress.seenIds)
    }

    @Test
    fun the_show_can_still_be_marked_when_only_the_unavailable_season_is_unseen() = runTest {
        val progress = FakeProgressApi().apply { stored = listOf(served, storedOnly) }
        progress.setEpisodeSeen(EpisodeId(show, 1, 1), seen = true)
        val vm = viewModel(progress)
        advanceUntilIdle()

        vm.markShowSeen()
        advanceUntilIdle()

        assertEquals(setOf(EpisodeId(show, 1, 1), EpisodeId(show, 2, 1)), progress.seenIds)
    }

    @Test
    fun an_unavailable_season_with_nothing_stored_leaves_the_answer_as_it_is() = runTest {
        val vm = viewModel(FakeProgressApi())
        advanceUntilIdle()

        assertEquals(answer, vm.state.value.details)
    }

    private companion object {
        const val AIRED = 10L
        const val UNAIRED = 9_999L
    }
}
