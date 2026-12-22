@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.ui

import app.cash.turbine.test
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.resolveAsync
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.domain.CollectionEntry
import com.codingpit.muviss.feature.collection.domain.CollectionRefreshThrottle
import com.codingpit.muviss.feature.collection.domain.CollectionRepository
import com.codingpit.muviss.feature.collection.domain.MediaSnapshotSource
import com.codingpit.muviss.feature.collection.domain.ObserveCollectionUseCase
import com.codingpit.muviss.feature.collection.domain.RefreshCollectionSnapshotsUseCase
import com.codingpit.muviss.feature.collection.domain.ToggleFavoriteUseCase
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.ProductionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun entry(
    id: MediaId,
    favorite: Boolean = false,
    seenEpisodes: Int = 0,
    airedEpisodes: Int = 1,
    productionStatus: ProductionStatus = ProductionStatus.RELEASED,
) = CollectionEntry(
    mediaId = id,
    title = id.toString(),
    posterUrl = null,
    releaseYear = null,
    productionStatus = productionStatus,
    totalEpisodes = airedEpisodes,
    airedEpisodes = airedEpisodes,
    favorite = favorite,
    addedAtEpochMs = 0L,
    seenEpisodes = seenEpisodes,
)

internal class FakeCollectionRepository(entries: List<CollectionEntry>, private val failure: Throwable? = null) : CollectionRepository {
    private val flow = MutableStateFlow(entries)
    val setFavoriteCalls = mutableListOf<Pair<MediaId, Boolean>>()

    override fun observeAll(): Flow<List<CollectionEntry>> = failure?.let { kotlinx.coroutines.flow.flow { throw it } } ?: flow
    override fun observeEntry(mediaId: MediaId): Flow<CollectionEntry?> = error("not used")
    override suspend fun upsertSnapshot(details: MediaDetails) = error("not used")
    override suspend fun refreshSnapshot(details: MediaDetails) {
        // The refresh path writes here; the tests only care that it doesn't blow up.
    }
    override suspend fun remove(mediaId: MediaId) = error("not used")
    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) {
        setFavoriteCalls += mediaId to favorite
    }

    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = error("not used")
    override suspend fun setRating(mediaId: MediaId, rating: Int?) = error("not used")
    override suspend fun setNote(mediaId: MediaId, note: String?) = error("not used")

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = error("not used")

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = error("not used")
}

internal class NoopSnapshotSource : MediaSnapshotSource {
    var fetches = 0
        private set

    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> {
        fetches++
        return Result.success(MediaDetails(MediaSummary(mediaId, "x")))
    }
}

/** Fails the way a dead network does: by throwing out of the source, not by returning a failed Result. */
private class ThrowingSnapshotSource : MediaSnapshotSource {
    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> = error("network down")
}

/** Fails the way the real source does offline: a failed Result, nothing thrown. */
private class OfflineSnapshotSource : MediaSnapshotSource {
    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> = Result.failure(MetadataError.Offline())
}

/** Fails each title with its own error, as [failures] says; the rest of the library is offline-free. */
private class FailingSnapshotSource(private val failures: Map<MediaId, MetadataError>) : MediaSnapshotSource {
    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> = failures[mediaId]?.let { Result.failure(it) } ?: NoopSnapshotSource().fetch(mediaId)
}

/** Suspends every fetch on [gate], so a test can inspect state while a refresh is still in flight. */
private class GatedSnapshotSource(private val gate: CompletableDeferred<Unit>) : MediaSnapshotSource {
    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> {
        gate.await()
        return Result.success(MediaDetails(MediaSummary(mediaId, "x")))
    }
}

class CollectionViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val notStarted = entry(MediaId.tmdbMovie("1"))
    private val watching = entry(MediaId.tmdbTv("2"), seenEpisodes = 1, airedEpisodes = 5)
    private val favoriteButNotStarted = entry(MediaId.tmdbMovie("3"), favorite = true)
    private val tvNotStarted = entry(MediaId.tmdbTv("4"))

    private fun viewModel(
        repository: FakeCollectionRepository,
        source: MediaSnapshotSource = NoopSnapshotSource(),
        throttle: CollectionRefreshThrottle = CollectionRefreshThrottle(FakeClock(0L)),
    ) = CollectionViewModel(
        ObserveCollectionUseCase(repository),
        ToggleFavoriteUseCase(repository),
        RefreshCollectionSnapshotsUseCase(repository, source),
        throttle,
    )

    @Test
    fun defaults_to_not_started_filter_and_loads_entries() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, watching, favoriteButNotStarted)))
        advanceUntilIdle()

        assertEquals(CollectionFilter.NOT_STARTED, vm.state.value.filter)
        assertEquals(setOf(notStarted, favoriteButNotStarted), vm.state.value.visibleEntries.toSet())
    }

    @Test
    fun selecting_watching_filter_narrows_the_visible_list() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, watching)))
        advanceUntilIdle()

        vm.selectFilter(CollectionFilter.WATCHING)
        assertEquals(listOf(watching), vm.state.value.visibleEntries)
    }

    @Test
    fun favorites_filter_ignores_status() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, watching, favoriteButNotStarted)))
        advanceUntilIdle()

        vm.selectFilter(CollectionFilter.FAVORITES)
        assertEquals(listOf(favoriteButNotStarted), vm.state.value.visibleEntries)
    }

    @Test
    fun setFavorite_delegates_to_the_repository() = runTest {
        val repository = FakeCollectionRepository(listOf(notStarted))
        val vm = viewModel(repository)
        advanceUntilIdle()

        vm.setFavorite(notStarted.mediaId, true)
        advanceUntilIdle()

        assertEquals(listOf(notStarted.mediaId to true), repository.setFavoriteCalls)
    }

    @Test
    fun defaults_to_recently_added_sort() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted)))
        advanceUntilIdle()

        assertEquals(CollectionSort.RECENTLY_ADDED, vm.state.value.sort)
    }

    @Test
    fun recently_added_sort_orders_newest_first() = runTest {
        val older = entry(MediaId.tmdbMovie("10")).copy(addedAtEpochMs = 1L, title = "Older")
        val newer = entry(MediaId.tmdbMovie("11")).copy(addedAtEpochMs = 2L, title = "Newer")
        val vm = viewModel(FakeCollectionRepository(listOf(older, newer)))
        advanceUntilIdle()

        assertEquals(listOf(newer, older), vm.state.value.visibleEntries)
    }

    @Test
    fun rating_sort_orders_highest_first_with_unrated_last() = runTest {
        val unrated = entry(MediaId.tmdbMovie("20")).copy(title = "Unrated")
        val lowRated = entry(MediaId.tmdbMovie("21")).copy(rating = 3, title = "Low")
        val highRated = entry(MediaId.tmdbMovie("22")).copy(rating = 9, title = "High")
        val vm = viewModel(FakeCollectionRepository(listOf(unrated, lowRated, highRated)))
        advanceUntilIdle()

        vm.selectSort(CollectionSort.RATING)
        assertEquals(listOf(highRated, lowRated, unrated), vm.state.value.visibleEntries)
    }

    @Test
    fun title_sort_orders_alphabetically_case_insensitively() = runTest {
        val zebra = entry(MediaId.tmdbMovie("30")).copy(title = "zebra")
        val apple = entry(MediaId.tmdbMovie("31")).copy(title = "Apple")
        val vm = viewModel(FakeCollectionRepository(listOf(zebra, apple)))
        advanceUntilIdle()

        vm.selectSort(CollectionSort.TITLE)
        assertEquals(listOf(apple, zebra), vm.state.value.visibleEntries)
    }

    @Test
    fun loading_flips_off_once_the_library_emits() = runTest {
        val vm = viewModel(FakeCollectionRepository(emptyList()))
        vm.state.test {
            var current = awaitItem()
            while (current.loading) current = awaitItem()
            assertTrue(current.entries.isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun refreshing_clears_when_the_snapshot_source_throws() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted)), source = ThrowingSnapshotSource())
        advanceUntilIdle()

        assertFalse(vm.state.value.refreshing, "the pull-to-refresh spinner must stop even when the refresh fails")
    }

    @Test
    fun a_failed_refresh_surfaces_a_message() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted)), source = ThrowingSnapshotSource())
        advanceUntilIdle()

        assertNotNull(vm.state.value.message, "a silent failure leaves the user with a stale library and no explanation")
        assertEquals("Couldn't refresh your library", vm.state.value.message.text(), "the thrown text (\"network down\") is never shown")

        vm.consumeMessage()
        assertEquals(null, vm.state.value.message.text())
    }

    @Test
    fun the_automatic_refresh_only_runs_once_per_throttle_interval() = runTest {
        val throttle = CollectionRefreshThrottle(FakeClock(0L))
        val source = NoopSnapshotSource()

        viewModel(FakeCollectionRepository(listOf(notStarted)), source, throttle)
        advanceUntilIdle()
        assertEquals(1, source.fetches)

        viewModel(FakeCollectionRepository(listOf(notStarted)), source, throttle)
        advanceUntilIdle()
        assertEquals(1, source.fetches, "re-entering the tab must not re-fetch the whole library")
    }

    @Test
    fun the_automatic_refresh_never_shows_the_pull_to_refresh_spinner() = runTest {
        // The automatic refresh fires from init on every fresh backstack entry
        // (throttled to once per interval) and walks the whole saved library
        // over the network. It must stay invisible: driving the same
        // `refreshing` flag as an explicit pull both leaves the spinner
        // spinning for as long as that takes and locks out a manual pull.
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted)), source = GatedSnapshotSource(gate))

        assertFalse(vm.state.value.refreshing, "an automatic background refresh must not lock the pull-to-refresh gesture")

        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun an_explicit_refresh_still_shows_the_spinner_while_in_flight() = runTest {
        val throttle = CollectionRefreshThrottle(FakeClock(0L))
        throttle.recordRefresh() // consumes the automatic claim, so only the explicit call below is under test
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted)), source = GatedSnapshotSource(gate), throttle = throttle)
        advanceUntilIdle()
        assertFalse(vm.state.value.refreshing)

        vm.refresh()
        assertTrue(vm.state.value.refreshing, "a user-initiated pull-to-refresh must still show the spinner")

        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun an_explicit_refresh_ignores_the_throttle() = runTest {
        val throttle = CollectionRefreshThrottle(FakeClock(0L))
        val source = NoopSnapshotSource()
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted)), source, throttle)
        advanceUntilIdle()
        assertEquals(1, source.fetches)

        vm.refresh()
        advanceUntilIdle()

        assertEquals(2, source.fetches, "pulling to refresh must always actually refresh")
    }

    @Test
    fun the_type_filter_defaults_to_showing_everything() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, watching)))
        advanceUntilIdle()

        assertEquals(CollectionTypeFilter.ALL, vm.state.value.typeFilter)
    }

    @Test
    fun selecting_movies_hides_tv_titles() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, tvNotStarted)))
        advanceUntilIdle()

        vm.selectTypeFilter(CollectionTypeFilter.MOVIES)

        assertEquals(listOf(notStarted), vm.state.value.visibleEntries)
    }

    @Test
    fun selecting_tv_hides_movies() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, tvNotStarted)))
        advanceUntilIdle()

        vm.selectTypeFilter(CollectionTypeFilter.TV)

        assertEquals(listOf(tvNotStarted), vm.state.value.visibleEntries)
    }

    @Test
    fun the_type_filter_narrows_the_status_chip_counts_too() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, tvNotStarted)))
        advanceUntilIdle()

        assertEquals(2, vm.state.value.count(CollectionFilter.NOT_STARTED))

        vm.selectTypeFilter(CollectionTypeFilter.TV)

        assertEquals(
            1,
            vm.state.value.count(CollectionFilter.NOT_STARTED),
            "a chip reading \"Not started 2\" over a single visible poster is just wrong",
        )
    }

    @Test
    fun the_type_filter_composes_with_the_status_filter() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, tvNotStarted, watching)))
        advanceUntilIdle()

        vm.selectTypeFilter(CollectionTypeFilter.TV)
        vm.selectFilter(CollectionFilter.WATCHING)

        assertEquals(listOf(watching), vm.state.value.visibleEntries)
    }

    @Test
    fun a_pulled_refresh_that_could_not_fetch_says_so() = runTest {
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted)), OfflineSnapshotSource())
        advanceUntilIdle()
        assertNull(vm.state.value.message, "the automatic refresh stays quiet")

        vm.refresh()
        advanceUntilIdle()

        assertNotNull(vm.state.value.message)
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun a_title_the_source_no_longer_has_is_not_a_failed_refresh() = runTest {
        val source = FailingSnapshotSource(mapOf(notStarted.mediaId to MetadataError.NotFound()))
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, watching)), source)
        advanceUntilIdle()

        vm.refresh()
        advanceUntilIdle()

        assertNull(vm.state.value.message)
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun a_missing_title_does_not_hide_another_titles_failure() = runTest {
        val source = FailingSnapshotSource(mapOf(notStarted.mediaId to MetadataError.NotFound(), watching.mediaId to MetadataError.Offline()))
        val vm = viewModel(FakeCollectionRepository(listOf(notStarted, watching)), source)
        advanceUntilIdle()

        vm.refresh()
        advanceUntilIdle()

        assertEquals("You appear to be offline. Check your connection and try again.", assertNotNull(vm.state.value.message).text())
    }
}

/** What the user would read, in the test JVM's pinned en-US. */
private suspend fun UiText?.text(): String? = this?.resolveAsync()
