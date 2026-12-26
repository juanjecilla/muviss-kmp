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

internal class FakeCollectionApi(summaries: List<CollectionSummary>, var failure: Throwable? = null) : CollectionApi {
    val flow = MutableStateFlow(summaries)
    override fun observeMembership(mediaId: MediaId): Flow<CollectionMembership?> = error("not used")
    override fun observeSummaries(): Flow<List<CollectionSummary>> = failure?.let { flow { throw it } } ?: flow
    override suspend fun add(details: MediaDetails) = error("not used")
    override suspend fun remove(mediaId: MediaId) = error("not used")
    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) = error("not used")
    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = error("not used")
    override suspend fun setRating(mediaId: MediaId, rating: Int?) = error("not used")
    override suspend fun setNote(mediaId: MediaId, note: String?) = error("not used")

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = error("not used")

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = error("not used")
    override suspend fun refreshAndFindNewEpisodes(): List<NewEpisodesResult> = error("not used")
}

internal class FakeProgressRepository : ProgressRepository {
    private val seenByMedia = mutableMapOf<MediaId, MutableStateFlow<Set<EpisodeId>>>()
    val tickedEpisodes = mutableListOf<Pair<EpisodeId, Boolean>>()
    var writeFailure: Exception? = null

    // Stands in for the newest Play per title: each tick is "later" than the last.
    private val lastWatched = MutableStateFlow<Map<MediaId, Long>>(emptyMap())
    private var playClock = 0L

    private fun flowFor(mediaId: MediaId) = seenByMedia.getOrPut(mediaId) { MutableStateFlow(emptySet()) }

    override fun observeForMedia(mediaId: MediaId): Flow<List<EpisodeProgress>> = flowFor(mediaId)
        .map { seen -> seen.map { EpisodeProgress(it, seen = true, updatedAtEpochMs = 0L) } }

    override fun observeSeenCount(mediaId: MediaId): Flow<Int> = flowFor(mediaId).map { it.size }

    override fun observeSeenActivityEpochDays(): Flow<Set<Long>> = error("not used")

    override suspend fun setSeen(episodeId: EpisodeId, seen: Boolean, aired: Set<EpisodeId>?) {
        writeFailure?.let { throw it }
        tickedEpisodes += episodeId to seen
        lastWatched.value = if (seen) lastWatched.value + (episodeId.show to ++playClock) else lastWatched.value - episodeId.show
        val flow = flowFor(episodeId.show)
        flow.value = if (seen) flow.value + episodeId else flow.value - episodeId
    }

    override suspend fun setSeenBulk(episodeIds: List<EpisodeId>, seen: Boolean, aired: Set<EpisodeId>?) {
        episodeIds.forEach { setSeen(it, seen) }
    }

    override suspend fun clearForMedia(mediaId: MediaId) {
        flowFor(mediaId).value = emptySet()
    }

    override fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = flowFor(mediaId).map { seen -> seen.associateWith { 1 } }

    override fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = flowFor(episodeId.show).map { seen ->
        if (episodeId in seen) listOf(EpisodePlay(episodeId, 0L)) else emptyList()
    }

    override fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = flowOf(emptyMap())

    override fun observeLastWatchedAt(): Flow<Map<MediaId, Long>> = lastWatched

    override fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = flowOf(emptyList())

    override suspend fun recordPlay(episodeId: EpisodeId, aired: Set<EpisodeId>?) = setSeen(episodeId, true)

    override suspend fun recordPlaysForUnseen(episodeIds: List<EpisodeId>, aired: Set<EpisodeId>?): List<EpisodeId> {
        val unseen = episodeIds.filterNot { it in flowFor(it.show).value }
        unseen.forEach { setSeen(it, true) }
        return unseen
    }

    override suspend fun removeLatestPlay(episodeId: EpisodeId) = setSeen(episodeId, false)

    override suspend fun removeLatestPlays(episodeIds: List<EpisodeId>) {
        episodeIds.filter { it in flowFor(it.show).value }.forEach { setSeen(it, false) }
    }

    override suspend fun clearPlays(episodeId: EpisodeId) = setSeen(episodeId, false)

    override suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long, aired: Set<EpisodeId>?) = episodeIds.forEach { setSeen(it, true) }

    override suspend fun removePlay(playId: String) = error("not used")
}

internal class FakeEpisodeCatalogSource(private val bySeasons: Map<MediaId, List<Season>>) : EpisodeCatalogSource {
    val refetched = mutableListOf<MediaId>()

    /** Makes every fetch fail, like a pull-to-refresh with no connection (#73). */
    var failure: Throwable? = null

    override suspend fun fetch(mediaId: MediaId): Result<List<Season>> {
        refetched += mediaId
        failure?.let { return Result.failure(it) }
        return Result.success(bySeasons[mediaId].orEmpty())
    }
}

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
        countSpecials: Flow<Boolean> = flowOf(false),
    ): Pair<ProgressViewModel, EpisodeCatalogCache> {
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(catalogSource), InMemoryEpisodeCatalogStore(), DataEraseFence())
        val vm = ProgressViewModel(
            WatchNextUseCase({ collectionApi }, ObserveSeenEpisodesUseCase(progressRepository), ObserveLastWatchedAtUseCase(progressRepository), cache, FakeClock(today), countSpecials),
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

    /** #842 and its switch: the specials-left row is in the list while the switch is on, and gone while it is off. */
    @Test
    fun the_specials_left_row_follows_the_show_specials_left_switch() = runTest {
        val withSpecial = seasons + Season(0, "Specials", listOf(episode(0, 1, 40)))
        val flags = FakeFeatureFlags()
        val (vm, _) = viewModel(
            FakeCollectionApi(listOf(summary(show))),
            FakeProgressRepository(),
            FakeEpisodeCatalogSource(mapOf(show to withSpecial)),
            flags = flags,
            countSpecials = flowOf(true),
        )
        advanceUntilIdle()
        vm.tick(vm.state.value.items.single())
        vm.tick(vm.state.value.items.single())
        assertEquals(true, vm.state.value.items.single().hasOnlySpecialsLeft)

        flags.showSpecialsLeft.value = false
        advanceUntilIdle()
        assertEquals(emptyList(), vm.state.value.items)

        flags.showSpecialsLeft.value = true
        advanceUntilIdle()
        assertEquals(true, vm.state.value.items.single().hasOnlySpecialsLeft)
    }

    /** #842. The last regular tick leaves an aired special unseen: the row stays (specials left), so the tick is not "caught up". */
    @Test
    fun a_last_regular_tick_with_an_aired_special_left_is_plain_not_caught_up() = runTest {
        val withSpecial = seasons + Season(0, "Specials", listOf(episode(0, 1, 40)))
        val (vm, _) = viewModel(
            FakeCollectionApi(listOf(summary(show))),
            FakeProgressRepository(),
            FakeEpisodeCatalogSource(mapOf(show to withSpecial)),
            countSpecials = flowOf(true),
        )
        advanceUntilIdle()
        vm.tick(vm.state.value.items.single())

        assertEquals(TickOutcome.Plain, vm.tick(vm.state.value.items.single()))
        assertEquals(true, vm.state.value.items.single().hasOnlySpecialsLeft)
    }

    /** #842. With the switch off the specials-left row leaves the screen, but the tick must still read the specials left. */
    @Test
    fun a_last_regular_tick_with_an_aired_special_left_and_the_switch_off_is_still_plain() = runTest {
        val withSpecial = seasons + Season(0, "Specials", listOf(episode(0, 1, 40)))
        val flags = FakeFeatureFlags().apply { showSpecialsLeft.value = false }
        val (vm, _) = viewModel(
            FakeCollectionApi(listOf(summary(show))),
            FakeProgressRepository(),
            FakeEpisodeCatalogSource(mapOf(show to withSpecial)),
            flags = flags,
            countSpecials = flowOf(true),
        )
        advanceUntilIdle()
        vm.tick(vm.state.value.items.single())

        assertEquals(TickOutcome.Plain, vm.tick(vm.state.value.items.single()))
        assertEquals(emptyList(), vm.state.value.items)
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
