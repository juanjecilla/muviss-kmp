@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.progress.ui

import app.cash.turbine.test
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.resolveAsync
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.FakeFeatureFlags
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.domain.CompletionDetector
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogCache
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogSource
import com.codingpit.muviss.feature.progress.domain.EpisodeProgress
import com.codingpit.muviss.feature.progress.domain.FetchEpisodeCatalogUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveLastWatchedAtUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveSeenEpisodesUseCase
import com.codingpit.muviss.feature.progress.domain.ProgressRepository
import com.codingpit.muviss.feature.progress.domain.TickEpisodeUseCase
import com.codingpit.muviss.feature.progress.domain.ToggleEpisodeSeenUseCase
import com.codingpit.muviss.feature.progress.domain.WatchNextUseCase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private fun summary(id: MediaId, title: String = id.toString(), status: WatchStatus = WatchStatus.WATCHING) = CollectionSummary(id, title, posterUrl = null, status = status)

/**
 * What is left of this suite after EPIC 22 moved the collection x catalog x
 * ticks join into `WatchNextUseCase`: the ViewModel's own behaviour — its
 * loading and refreshing flags, and turning a tap into a write. The join's
 * own rules are asserted in `WatchNextUseCaseTest`.
 */
class ProgressViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val show = MediaId.tmdbTv("1399")
    private val ep1 = EpisodeId(show, 1, 1)

    // "Today" is epoch day 100 (millis irrelevant beyond that division).
    private val today = 100L * 86_400_000L

    private fun episode(season: Int, number: Int, airDay: Long) = Episode(
        id = EpisodeId(show, season, number),
        seasonNumber = season,
        episodeNumber = number,
        name = "S${season}E$number",
        airDateEpochDay = airDay,
    )

    private val seasons = listOf(Season(1, "Season 1", listOf(episode(1, 1, 50), episode(1, 2, 60))))

    private fun viewModel(
        collectionApi: FakeCollectionApi,
        progressRepository: FakeProgressRepository,
        catalogSource: FakeEpisodeCatalogSource = FakeEpisodeCatalogSource(mapOf(show to seasons)),
        flags: FakeFeatureFlags = FakeFeatureFlags(),
    ): Pair<ProgressViewModel, EpisodeCatalogCache> {
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(catalogSource), InMemoryEpisodeCatalogStore(), DataEraseFence())
        val vm = ProgressViewModel(
            WatchNextUseCase({ collectionApi }, ObserveSeenEpisodesUseCase(progressRepository), ObserveLastWatchedAtUseCase(progressRepository), cache, FakeClock(today)),
            TickEpisodeUseCase(ToggleEpisodeSeenUseCase(progressRepository), CompletionDetector.None),
            cache,
            flags,
        )
        return vm to cache
    }

    @Test
    fun a_failing_pipeline_shows_mapped_copy_not_the_exception_text() = runTest {
        val (vm, _) = viewModel(
            FakeCollectionApi(emptyList(), failure = IllegalStateException("Timeout for https://x?api_key=SECRET")),
            FakeProgressRepository(),
        )
        advanceUntilIdle()

        assertEquals("Something went wrong", vm.state.value.error.text())
    }

    @Test
    fun a_metadata_error_in_the_pipeline_shows_its_copy() = runTest {
        val (vm, _) = viewModel(FakeCollectionApi(emptyList(), failure = MetadataError.Offline()), FakeProgressRepository())
        advanceUntilIdle()

        assertEquals(MetadataError.Offline().userMessage, vm.state.value.error.text())
    }

    @Test
    fun renders_the_watch_next_rows_it_is_given() = runTest {
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), FakeProgressRepository())
        advanceUntilIdle()

        assertEquals(listOf(show), vm.state.value.items.map { it.mediaId })
    }

    @Test
    fun tickNext_writes_the_named_episode() = runTest {
        val repository = FakeProgressRepository()
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), repository)
        advanceUntilIdle()

        vm.tickNext(vm.state.value.items.single())
        advanceUntilIdle()

        assertEquals(listOf(ep1 to true), repository.tickedEpisodes)
    }

    @Test
    fun tickNext_on_a_row_with_no_named_episode_writes_nothing() = runTest {
        val repository = FakeProgressRepository()
        val (vm, _) = viewModel(
            FakeCollectionApi(listOf(summary(show))),
            repository,
            FakeEpisodeCatalogSource(emptyMap()),
        )
        advanceUntilIdle()

        vm.tickNext(vm.state.value.items.single())
        advanceUntilIdle()

        assertEquals(emptyList(), repository.tickedEpisodes)
    }

    @Test
    fun untick_reverts_a_tick() = runTest {
        val repository = FakeProgressRepository()
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), repository)
        advanceUntilIdle()

        vm.tickNext(vm.state.value.items.single())
        advanceUntilIdle()
        vm.untick(ep1)
        advanceUntilIdle()

        assertEquals(listOf(ep1 to true, ep1 to false), repository.tickedEpisodes)
    }

    @Test
    fun a_tick_that_leaves_more_of_the_season_is_plain() = runTest {
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), FakeProgressRepository())
        advanceUntilIdle()

        assertEquals(TickOutcome.Plain, vm.tick(vm.state.value.items.single()))
    }

    @Test
    fun a_last_tick_that_fails_to_save_is_failed_not_caught_up() = runTest {
        val progress = FakeProgressRepository()
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), progress)
        advanceUntilIdle()
        vm.tick(vm.state.value.items.single())

        progress.writeFailure = IllegalStateException("disk full")

        assertEquals(TickOutcome.Failed, vm.tick(vm.state.value.items.single()))
    }

    @Test
    fun the_tick_that_sees_the_last_aired_episode_is_caught_up() = runTest {
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), FakeProgressRepository())
        advanceUntilIdle()
        vm.tick(vm.state.value.items.single())

        assertEquals(TickOutcome.CaughtUp, vm.tick(vm.state.value.items.single()))
    }

    @Test
    fun a_tick_that_finishes_a_season_with_a_later_one_aired_says_which() = runTest {
        val twoSeasons = listOf(
            Season(1, "Season 1", listOf(episode(1, 1, 50), episode(1, 2, 60))),
            Season(2, "Season 2", listOf(episode(2, 1, 70))),
        )
        val (vm, _) = viewModel(
            FakeCollectionApi(listOf(summary(show))),
            FakeProgressRepository(),
            FakeEpisodeCatalogSource(mapOf(show to twoSeasons)),
        )
        advanceUntilIdle()
        vm.tick(vm.state.value.items.single())

        assertEquals(TickOutcome.SeasonFinished(1), vm.tick(vm.state.value.items.single()))
    }

    @Test
    fun a_row_with_no_next_episode_has_nothing_to_tick() = runTest {
        val (vm, _) = viewModel(
            FakeCollectionApi(listOf(summary(show))),
            FakeProgressRepository(),
            FakeEpisodeCatalogSource(emptyMap()),
        )
        advanceUntilIdle()

        assertEquals(null, vm.tick(vm.state.value.items.single()))
    }

    @Test
    fun animateTicks_is_the_master_switch_and_the_tick_switch_together() = runTest {
        val flags = FakeFeatureFlags()
        val (vm, _) = viewModel(FakeCollectionApi(emptyList()), FakeProgressRepository(), flags = flags)
        advanceUntilIdle()
        assertEquals(true, vm.state.value.animateTicks)

        flags.setTickAnimations(false)
        advanceUntilIdle()
        assertEquals(false, vm.state.value.animateTicks)

        flags.setTickAnimations(true)
        flags.setAnimationsEnabled(false)
        advanceUntilIdle()
        assertEquals(false, vm.state.value.animateTicks)
    }

    @Test
    fun refresh_refetches_the_catalogs_and_clears_the_flag() = runTest {
        val source = FakeEpisodeCatalogSource(mapOf(show to seasons))
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), FakeProgressRepository(), source)
        advanceUntilIdle()
        val before = source.refetched.size

        vm.refresh()
        advanceUntilIdle()

        assertEquals(before + 1, source.refetched.size)
        assertEquals(false, vm.state.value.refreshing)
    }

    @Test
    fun loading_flips_off_once_summaries_emit() = runTest {
        val (vm, _) = viewModel(FakeCollectionApi(emptyList()), FakeProgressRepository())
        vm.state.test {
            var current = awaitItem()
            while (current.loading) current = awaitItem()
            assertEquals(emptyList(), current.items)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun a_refresh_that_cannot_fetch_says_so_and_still_stops_the_spinner() = runTest {
        val source = FakeEpisodeCatalogSource(mapOf(show to seasons))
        val (vm, _) = viewModel(FakeCollectionApi(listOf(summary(show))), FakeProgressRepository(), source)
        advanceUntilIdle()

        source.failure = MetadataError.Offline()
        vm.refresh()
        advanceUntilIdle()

        assertEquals(false, vm.state.value.refreshing)
        assertEquals(MetadataError.Offline().userMessage, vm.state.value.message.text())

        vm.consumeMessage()
        assertEquals(null, vm.state.value.message.text())
    }

    @Test
    fun retry_after_a_failed_pipeline_resubscribes() = runTest {
        val api = FakeCollectionApi(listOf(summary(show)), failure = MetadataError.Offline())
        val (vm, _) = viewModel(api, FakeProgressRepository())
        advanceUntilIdle()
        assertEquals(MetadataError.Offline().userMessage, vm.state.value.error.text())

        api.failure = null
        vm.retry()
        advanceUntilIdle()

        assertEquals(null, vm.state.value.error.text())
    }
}

/** What the user would read, in the test JVM's pinned en-US. */
private suspend fun UiText?.text(): String? = this?.resolveAsync()
