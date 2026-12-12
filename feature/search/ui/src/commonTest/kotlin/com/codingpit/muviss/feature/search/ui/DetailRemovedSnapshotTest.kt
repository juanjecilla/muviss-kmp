@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.refresh_failed
import com.codingpit.muviss.feature.search.ui.generated.resources.removed_offline
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.ProductionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Detail for a title the person removed (#1256). Offline, the network cannot answer, so the title renders from its
 * stored snapshot, read-only, and Add restores it. Writes that would change progress or the library are not taken
 * until then, and the Undo of an earlier removal still is.
 */
class DetailRemovedSnapshotTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val movie = MediaId.tmdbMovie("603")
    private val snapshot = MediaDetails(
        summary = MediaSummary(movie, "The Matrix", year = 1999),
        genres = listOf("Action"),
        runtimeMinutes = 136,
        productionStatus = ProductionStatus.RELEASED,
    )
    private val fresh = snapshot.copy(summary = snapshot.summary.copy(overview = "Fresh from TMDB"))

    private fun viewModel(
        collection: FakeCollectionApi,
        progress: FakeProgressApi = FakeProgressApi().over(collection),
        detailsToLoad: MediaDetails = snapshot,
        detailsFailure: Throwable? = null,
    ): DetailViewModel {
        val repoFakes = DetailRepoFakes(detailsFailure = detailsFailure)
        val repo = FakeDetailRepo(detailsToLoad, repoFakes.watchProviders, repoFakes.recommendations, repoFakes.similar, repoFakes.detailsFailure)
        return DetailViewModel(
            movie,
            MediaDetailUseCase(repo),
            DetailPeers(collection, progress, repoFakes.triageApi, FakeMutingApi()),
            WatchProvidersUseCase(repo),
            MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
            FakeClock(20L * 86_400_000L),
            ConnectivityMonitor.AlwaysOnline,
            flowOf(true),
        )
    }

    /** The same wiring as [viewModel], over a repository the test keeps, so it can change what the network answers. */
    private fun viewModelOver(repo: FakeDetailRepo, collection: FakeCollectionApi, progress: FakeProgressApi): DetailViewModel = DetailViewModel(
        movie,
        MediaDetailUseCase(repo),
        DetailPeers(collection, progress, FakeTriageApi(), FakeMutingApi()),
        WatchProvidersUseCase(repo),
        MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
        FakeClock(20L * 86_400_000L),
        ConnectivityMonitor.AlwaysOnline,
        flowOf(true),
    )

    /** A movie the person removed, offline: the snapshot is the only copy on the device. */
    private suspend fun removedOffline(): Pair<FakeCollectionApi, FakeProgressApi> {
        val collection = FakeCollectionApi().apply { removedSnapshot = snapshot }
        collection.add(snapshot)
        collection.remove(movie)
        val progress = FakeProgressApi().over(collection)
        return collection to progress
    }

    @Test
    fun offline_removed_title_shows_its_snapshot_read_only_not_the_error_page() = runTest {
        val (collection, progress) = removedOffline()

        val vm = viewModel(collection, progress, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals("The Matrix", state.details?.summary?.title)
        assertEquals(1999, state.details?.summary?.year)
        assertEquals(listOf("Action"), state.details?.genres)
        assertNull(state.error)
        assertFalse(state.loading)
        assertFalse(state.saved)
        assertTrue(state.removedSnapshot)
        assertTrue(state.readOnly)
        assertEquals(UiText.Resource(Res.string.removed_offline), state.staleNotice)
    }

    @Test
    fun a_read_only_removed_title_offers_no_progress_write() = runTest {
        val (collection, progress) = removedOffline()
        val vm = viewModel(collection, progress, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()

        vm.markMovieWatched()
        advanceUntilIdle()

        assertTrue(progress.seenIds.isEmpty())
        assertTrue(collection.restored.isEmpty(), "a write that restores the title is an Add, not a tick")
        assertNull(vm.state.value.pendingUndo)
        assertFalse(vm.state.value.saved)
    }

    @Test
    fun a_read_only_removed_title_takes_no_favorite_edit() = runTest {
        val (collection, progress) = removedOffline()
        val vm = viewModel(collection, progress, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()

        vm.toggleFavorite()
        advanceUntilIdle()

        assertFalse(vm.state.value.favorite)
        assertFalse(vm.state.value.saved)
    }

    @Test
    fun add_restores_a_read_only_removed_title_and_it_becomes_writable() = runTest {
        val (collection, progress) = removedOffline()
        val vm = viewModel(collection, progress, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()

        vm.addToLibrary()
        advanceUntilIdle()

        assertEquals(listOf(movie), collection.restored)
        val state = vm.state.value
        assertTrue(state.saved)
        assertFalse(state.removedSnapshot)
        assertFalse(state.readOnly)

        vm.markMovieWatched()
        advanceUntilIdle()

        assertTrue(progress.seenIds.isNotEmpty())
        assertNotNull(vm.state.value.pendingUndo)
    }

    @Test
    fun add_replaces_the_removal_notice_with_the_stale_copy_notice() = runTest {
        // The title is writable again, so "Removed from your library, read-only" must not stay on screen (#1256).
        val (collection, progress) = removedOffline()
        val vm = viewModel(collection, progress, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()
        assertEquals(UiText.Resource(Res.string.removed_offline), vm.state.value.staleNotice)

        vm.addToLibrary()
        advanceUntilIdle()

        assertFalse(vm.state.value.readOnly)
        // The same message a saved title offline gets (see a_saved_title_offline_keeps_its_refresh_notice).
        assertEquals(MetadataError.Offline().userMessage, vm.state.value.staleNotice.text())
    }

    @Test
    fun a_retry_that_fails_differently_is_the_notice_add_keeps() = runTest {
        // The first refresh fails offline, then Retry fails rate-limited: Add must show the latest failure (#1256).
        val (collection, progress) = removedOffline()
        val repo = FakeDetailRepo(snapshot, detailsFailure = MetadataError.Offline())
        val vm = viewModelOver(repo, collection, progress)
        advanceUntilIdle()

        repo.detailsFailure = MetadataError.RateLimited(retryAfterSeconds = 12)
        vm.load()
        advanceUntilIdle()
        assertEquals(UiText.Resource(Res.string.removed_offline), vm.state.value.staleNotice)

        vm.addToLibrary()
        advanceUntilIdle()

        assertEquals(MetadataError.RateLimited(retryAfterSeconds = 12).toUiText(UiText.Resource(Res.string.refresh_failed)), vm.state.value.staleNotice)
    }

    @Test
    fun a_restore_that_lands_while_the_removed_copy_is_read_is_not_shown_as_removed() = runTest {
        // The library says saved before the fallback commits: the title is writable, so it must not come up removed.
        val collection = FakeCollectionApi().apply { removedSnapshot = snapshot }
        collection.add(snapshot)
        collection.remove(movie)
        // The read suspends after the restore lands, so the library's report reaches the screen before the fallback commits.
        val readGate = CompletableDeferred<Unit>()
        collection.onRemovedDetailsAnswered = {
            collection.add(snapshot)
            readGate.await()
        }

        val vm = viewModel(collection, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()
        assertTrue(vm.state.value.saved, "fixture: the library's saved report must land while the read is held")

        readGate.complete(Unit)
        advanceUntilIdle()

        val state = vm.state.value
        assertTrue(state.saved)
        assertFalse(state.removedSnapshot)
        assertFalse(state.readOnly)
        assertEquals(MetadataError.Offline().userMessage, state.staleNotice.text())
    }

    @Test
    fun an_earlier_retry_that_fails_after_a_later_one_started_leaves_no_notice_over_its_answer() = runTest {
        // Retry A then Retry B over the removal banner; A fails, then B answers: B's fresh details, with no notice (#1256).
        val (collection, progress) = removedOffline()
        val repo = FakeDetailRepo(fresh, detailsFailure = MetadataError.Offline())
        val vm = viewModelOver(repo, collection, progress)
        advanceUntilIdle()
        val a = CompletableDeferred<Result<MediaDetails>>()
        val b = CompletableDeferred<Result<MediaDetails>>()
        repo.heldAnswers.addAll(listOf(a, b))
        vm.load()
        vm.load()

        a.complete(Result.failure(MetadataError.Offline()))
        advanceUntilIdle()
        b.complete(Result.success(fresh))
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals("Fresh from TMDB", state.details?.summary?.overview)
        assertFalse(state.removedSnapshot)
        assertFalse(state.loading)
        assertNull(state.staleNotice)
    }

    @Test
    fun only_the_latest_retry_decides_the_screen_whatever_order_they_answer_in() = runTest {
        // B, the later Retry, fails first; A answers after it. The screen is B's outcome, and A's late answer is dropped.
        val (collection, progress) = removedOffline()
        val repo = FakeDetailRepo(fresh, detailsFailure = MetadataError.Offline())
        val vm = viewModelOver(repo, collection, progress)
        advanceUntilIdle()
        val a = CompletableDeferred<Result<MediaDetails>>()
        val b = CompletableDeferred<Result<MediaDetails>>()
        repo.heldAnswers.addAll(listOf(a, b))
        vm.load()
        vm.load()

        b.complete(Result.failure(MetadataError.RateLimited(retryAfterSeconds = 12)))
        advanceUntilIdle()
        a.complete(Result.success(fresh))
        advanceUntilIdle()

        assertTrue(vm.state.value.removedSnapshot)
        assertEquals(UiText.Resource(Res.string.removed_offline), vm.state.value.staleNotice)
        vm.addToLibrary()
        advanceUntilIdle()
        assertEquals(MetadataError.RateLimited(retryAfterSeconds = 12).toUiText(UiText.Resource(Res.string.refresh_failed)), vm.state.value.staleNotice)
    }

    @Test
    fun a_failed_first_load_still_reading_the_removed_copy_does_not_cover_a_later_answer() = runTest {
        // The first load fails and suspends reading the snapshot; a Retry answers meanwhile. The snapshot must not land on top.
        val (collection, progress) = removedOffline()
        val readGate = CompletableDeferred<Unit>()
        collection.onRemovedDetailsAnswered = { readGate.await() }
        val repo = FakeDetailRepo(fresh, detailsFailure = MetadataError.Offline())
        val vm = viewModelOver(repo, collection, progress)
        advanceUntilIdle()

        repo.detailsFailure = null
        vm.load()
        advanceUntilIdle()
        readGate.complete(Unit)
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals("Fresh from TMDB", state.details?.summary?.overview)
        assertFalse(state.removedSnapshot)
        assertNull(state.staleNotice)
        assertNull(state.error)
    }

    @Test
    fun a_first_load_still_reading_the_saved_copy_does_not_cover_a_later_answer() = runTest {
        // The first load's library read is held; a Retry answers meanwhile. The older saved copy must not replace it.
        val collection = FakeCollectionApi().apply { saved = snapshot }
        collection.add(snapshot)
        val readGate = CompletableDeferred<Unit>()
        collection.holdNextSavedRead = readGate
        val repo = FakeDetailRepo(fresh)
        val vm = viewModelOver(repo, collection, FakeProgressApi().over(collection))
        advanceUntilIdle()

        vm.load()
        advanceUntilIdle()
        readGate.complete(Unit)
        advanceUntilIdle()

        assertEquals("Fresh from TMDB", vm.state.value.details?.summary?.overview)
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun a_title_removed_again_after_add_is_not_read_only() = runTest {
        val (collection, progress) = removedOffline()
        val vm = viewModel(collection, progress, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()
        vm.addToLibrary()
        advanceUntilIdle()

        vm.removeFromLibrary()
        advanceUntilIdle()

        assertFalse(vm.state.value.saved)
        assertFalse(vm.state.value.readOnly, "a removal after a restore is an ordinary removal, with its Undo")
        assertNotNull(vm.state.value.pendingUndo)
    }

    @Test
    fun undo_of_a_removal_still_restores_a_title_that_was_saved_offline() = runTest {
        // A saved title that the network cannot refresh is not read-only: its removal's Undo must still take effect.
        val collection = FakeCollectionApi().apply { saved = snapshot }
        collection.add(snapshot)
        val vm = viewModel(collection, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()
        assertFalse(vm.state.value.readOnly)

        vm.removeFromLibrary()
        advanceUntilIdle()
        val undo = assertNotNull(vm.state.value.pendingUndo)
        vm.undoBulkMark(undo)
        advanceUntilIdle()

        assertEquals(listOf(movie), collection.restored)
        assertTrue(vm.state.value.saved)
    }

    @Test
    fun online_removed_title_shows_the_network_answer_and_is_not_read_only() = runTest {
        val (collection, progress) = removedOffline()

        val vm = viewModel(collection, progress, detailsToLoad = fresh)
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals("Fresh from TMDB", state.details?.summary?.overview)
        assertFalse(state.removedSnapshot)
        assertFalse(state.readOnly)
        assertNull(state.staleNotice)
    }

    @Test
    fun a_removed_title_with_no_snapshot_still_shows_the_error_page() = runTest {
        val collection = FakeCollectionApi()

        val vm = viewModel(collection, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()

        assertNull(vm.state.value.details)
        assertNotNull(vm.state.value.error)
        assertFalse(vm.state.value.removedSnapshot)
    }

    @Test
    fun a_saved_title_offline_keeps_its_refresh_notice_and_is_not_read_only() = runTest {
        val collection = FakeCollectionApi().apply { saved = snapshot }
        collection.add(snapshot)

        val vm = viewModel(collection, detailsFailure = MetadataError.Offline())
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals(MetadataError.Offline().userMessage, state.staleNotice.text())
        assertFalse(state.removedSnapshot)
        assertFalse(state.readOnly)
    }
}
