@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.NoDiscoverCache
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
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

/** Discover after a cancelled load (#1673), and a next page that fails (#1674). */
class SearchRecoveryViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val genre = Genre("18", "Drama")

    private fun title(id: Int) = MediaSummary(MediaId.tmdbMovie("$id"), "Title $id")

    /** While set, Discover's shelf requests wait on it. */
    private var holdDiscover: CompletableDeferred<Unit>? = null

    /** While set, a genre browse waits on it. */
    private var holdGenre: CompletableDeferred<Unit>? = null

    private var secondPageFails = true

    /** While set, a second search page waits on it. */
    private var holdPage: CompletableDeferred<Unit>? = null

    private val online = MutableStateFlow(true)

    /** Every search page asked for. */
    private val searchedPages = mutableListOf<Int>()

    private fun page(page: Int): Result<PagedResult<MediaSummary>> = if (page > 1 && secondPageFails) Result.failure(MetadataError.Offline()) else Result.success(PagedResult(listOf(title(page)), page, 2))

    private fun viewModel(): SearchViewModel {
        val repo = FakeRepo(
            searchResult = {
                searchedPages += it
                if (it > 1) holdPage?.await()
                page(it)
            },
            movieGenresResult = Result.success(listOf(genre)),
            discoverResult = { _, page, genreId -> if (genreId == null) Result.success(PagedResult(listOf(title(9)), 1, 1)) else page(page) },
            discoverGate = { _, genreId -> if (genreId == null) holdDiscover?.await() else holdGenre?.await() },
        )
        return SearchViewModel(
            SearchMediaUseCase(repo),
            DiscoverMediaUseCase(repo),
            RecommendationsUseCase(repo),
            FakeSearchCollectionApi(),
            FakeTriageApi(),
            FakeMutingApi(),
            DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
            connectivity = object : ConnectivityMonitor {
                override val isOnline: Flow<Boolean> = online
            },
        )
    }

    @Test
    fun clearing_a_query_typed_during_the_first_load_reloads_discover() = runTest {
        val hold = CompletableDeferred<Unit>()
        holdDiscover = hold
        val vm = viewModel()

        vm.onQueryChange("dune")
        holdDiscover = null
        vm.onQueryChange("")
        advanceUntilIdle()

        assertEquals(listOf(title(9)), vm.state.value.popularMovies)
        assertEquals(listOf(genre), vm.state.value.movieGenres)
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun leaving_a_genre_picked_during_the_first_load_reloads_discover() = runTest {
        holdDiscover = CompletableDeferred()
        val vm = viewModel()

        vm.selectGenre(genre, MediaType.MOVIE)
        holdDiscover = null
        vm.clearGenre()
        advanceUntilIdle()

        assertEquals(listOf(title(9)), vm.state.value.popularMovies)
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun leaving_a_genre_while_it_loads_does_not_leave_discover_loading() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        holdGenre = CompletableDeferred()

        vm.selectGenre(genre, MediaType.MOVIE)
        vm.clearGenre()
        advanceUntilIdle()

        assertFalse(vm.state.value.loading)
    }

    @Test
    fun a_failed_next_search_page_keeps_the_results_and_retries_that_page() = runTest {
        val vm = viewModel()
        vm.onQueryChange("dune")
        advanceUntilIdle()

        vm.loadMore()
        advanceUntilIdle()

        assertEquals(listOf(title(1)), vm.state.value.results)
        assertNull(vm.state.value.error)
        assertNotNull(vm.state.value.pageError)
        assertFalse(vm.state.value.loadingMore)

        secondPageFails = false
        vm.loadMore()
        advanceUntilIdle()
        assertEquals(1, vm.state.value.results.size, "scrolling alone must not ask for a failed page again")

        vm.retryNextPage()
        advanceUntilIdle()

        assertEquals(listOf(title(1), title(2)), vm.state.value.results)
        assertNull(vm.state.value.pageError)
    }

    @Test
    fun a_failed_next_genre_page_keeps_the_results_and_retries_that_page() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        vm.selectGenre(genre, MediaType.MOVIE)
        advanceUntilIdle()

        vm.loadMore()
        advanceUntilIdle()

        assertEquals(listOf(title(1)), vm.state.value.genreResults)
        assertNull(vm.state.value.error)
        assertNotNull(vm.state.value.pageError)

        secondPageFails = false
        vm.retryNextPage()
        advanceUntilIdle()

        assertEquals(listOf(title(1), title(2)), vm.state.value.genreResults)
        assertNull(vm.state.value.pageError)
    }

    @Test
    fun a_reconnection_during_a_page_request_retries_its_failure_once() = runTest {
        val vm = viewModel()
        vm.onQueryChange("dune")
        advanceUntilIdle()
        val hold = CompletableDeferred<Unit>()
        holdPage = hold

        vm.loadMore()
        online.value = false
        online.value = true
        holdPage = null
        hold.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(1, 2, 2), searchedPages)
        assertEquals(listOf(title(1)), vm.state.value.results)
    }

    @Test
    fun a_reconnection_that_retried_a_failed_page_leaves_no_second_retry_owed() = runTest {
        val vm = viewModel()
        vm.onQueryChange("dune")
        advanceUntilIdle()
        vm.loadMore()
        advanceUntilIdle()

        online.value = false
        online.value = true
        advanceUntilIdle()

        assertEquals(listOf(1, 2, 2), searchedPages)
        assertNotNull(vm.state.value.pageError)
    }
}
