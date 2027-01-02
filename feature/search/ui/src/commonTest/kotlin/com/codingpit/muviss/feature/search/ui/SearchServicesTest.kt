package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.NoDiscoverCache
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.feature.settings.api.GenreMuting
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "On my services" (#1136): the chip, the Discover shelf and the browse grid, all narrowed to the Taste Profile's services. */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchServicesTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val netflix = TasteItem(TasteKind.SERVICE, "8", "Netflix")
    private val movie = MediaSummary(MediaId.tmdbMovie("1"), "Movie on Netflix")
    private val show = MediaSummary(MediaId.tmdbTv("2"), "Show on Netflix")
    private val action = Genre("28", "Action")

    /** Records every services request, and answers the Taste Profile's services with [movie] and [show]. */
    private class ServicesRepo(private val base: FakeRepo, private val onServices: (MediaType, Set<Int>, Set<String>) -> List<MediaSummary>) : SearchRepository by base {
        val requests = mutableListOf<Triple<MediaType, Set<Int>, Set<String>>>()

        /** The region and page of every services request, in order. */
        val regions = mutableListOf<Pair<String?, Int>>()

        /** The page count every answer reports; null means the requested page is the last one. */
        var pagesTotal: Int? = null

        /** Every services request fails while this is set, as a browse does when the network is gone. */
        var failServices = false

        override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>, fresh: Boolean, region: String?): Result<PagedResult<MediaSummary>> {
            requests += Triple(type, services, excludedGenreIds)
            regions += region to page
            if (failServices) return Result.failure(IllegalStateException("offline"))
            return Result.success(PagedResult(onServices(type, services, excludedGenreIds), page = page, totalPages = pagesTotal ?: page))
        }
    }

    /** A connection the test switches: [online] is its current state, and changes arrive as the test sets it. */
    private class FakeConnectivity(initial: Boolean) : ConnectivityMonitor {
        val online = MutableStateFlow(initial)
        override val isOnline: Flow<Boolean> get() = online
    }

    private fun viewModel(
        repo: SearchRepository,
        muted: MutedGenres = MutedGenres(),
        tasteItems: List<TasteItem>,
        connectivity: ConnectivityMonitor = ConnectivityMonitor.AlwaysOnline,
        taste: Flow<List<TasteItem>>? = null,
    ) = SearchViewModel(
        SearchMediaUseCase(repo),
        DiscoverMediaUseCase(repo),
        RecommendationsUseCase(repo),
        FakeSearchCollectionApi(emptyList<CollectionSummary>()),
        FakeTriageApi(),
        FakeMutingApi(configured = muted),
        DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
        connectivity,
        flowOf(false),
        taste ?: flowOf(tasteItems),
    )

    @Test
    fun no_services_means_no_chip_and_no_shelf_and_no_request() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        val vm = viewModel(repo, tasteItems = emptyList())
        advanceUntilIdle()

        assertFalse(vm.state.value.servicesAvailable)
        assertTrue(vm.state.value.serviceShelf.isEmpty())
        assertTrue(repo.requests.isEmpty())
    }

    @Test
    fun a_service_offers_the_chip_and_fills_the_shelf_with_movies_then_shows() = runTest {
        val repo = ServicesRepo(FakeRepo(), { type, _, _ -> listOf(if (type == MediaType.MOVIE) movie else show) })
        val vm = viewModel(repo, tasteItems = listOf(netflix))
        advanceUntilIdle()

        assertTrue(vm.state.value.servicesAvailable)
        assertEquals(listOf(movie, show), vm.state.value.serviceShelf)
        assertEquals(setOf(8), repo.requests.first().second)
    }

    @Test
    fun a_saved_service_also_matches_the_id_another_region_lists_for_it() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        viewModel(repo, tasteItems = listOf(TasteItem(TasteKind.SERVICE, "9", "Amazon Prime Video")))
        advanceUntilIdle()

        assertEquals(setOf(9, 119), repo.requests.first().second)
    }

    @Test
    fun offline_there_is_no_chip_no_shelf_and_no_request_for_either() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        val vm = viewModel(repo, tasteItems = listOf(netflix), connectivity = FakeConnectivity(initial = false))
        advanceUntilIdle()

        assertFalse(vm.state.value.servicesAvailable)
        assertTrue(vm.state.value.serviceShelf.isEmpty())
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()

        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)
        assertTrue(repo.requests.isEmpty())
        assertNull(vm.state.value.error, "the chip must not surface an error offline")
    }

    @Test
    fun coming_back_online_offers_the_chip_and_fills_the_shelf() = runTest {
        val repo = ServicesRepo(FakeRepo(), { type, _, _ -> listOf(if (type == MediaType.MOVIE) movie else show) })
        val connectivity = FakeConnectivity(initial = false)
        val vm = viewModel(repo, tasteItems = listOf(netflix), connectivity = connectivity)
        advanceUntilIdle()
        assertFalse(vm.state.value.servicesAvailable)

        connectivity.online.value = true
        advanceUntilIdle()

        assertTrue(vm.state.value.servicesAvailable)
        assertEquals(listOf(movie, show), vm.state.value.serviceShelf)
    }

    @Test
    fun a_non_numeric_service_value_is_not_a_service() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        val vm = viewModel(repo, tasteItems = listOf(TasteItem(TasteKind.SERVICE, "netflix", "Netflix")))
        advanceUntilIdle()

        assertFalse(vm.state.value.servicesAvailable)
        assertTrue(repo.requests.isEmpty())
    }

    @Test
    fun the_chip_browses_one_type_on_the_services_and_leaves_muted_genres_out() = runTest {
        // An action movie: its genre is muted, so it must be gone from both the browse grid and the shelf.
        val actionMovie = movie.copy(id = MediaId.tmdbMovie("3"), title = "Action on Netflix", genreIds = listOf(action.id))
        val repo = ServicesRepo(FakeRepo(), { type, _, _ -> if (type == MediaType.MOVIE) listOf(movie, actionMovie) else listOf(show) })
        val vm = viewModel(repo, muted = MutedGenres(setOf(GenreKey(MediaType.MOVIE, action.id))), tasteItems = listOf(netflix))
        advanceUntilIdle()

        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()

        assertEquals(SearchMode.SERVICE_BROWSE, vm.state.value.mode)
        assertEquals(MediaType.MOVIE, vm.state.value.selectedGenreType)
        assertEquals(listOf(movie), vm.state.value.genreResults)
        assertEquals(listOf(movie, show), vm.state.value.serviceShelf)
        val last = repo.requests.last()
        assertEquals(MediaType.MOVIE, last.first)
        assertEquals(setOf(8), last.second, "the browse asks for the Taste Profile's services")
        assertEquals(setOf(action.id), last.third)
    }

    @Test
    fun offline_a_browse_does_not_ask_for_its_next_page() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        repo.pagesTotal = 3
        val connectivity = FakeConnectivity(initial = true)
        val vm = viewModel(repo, tasteItems = listOf(netflix), connectivity = connectivity)
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertTrue(vm.state.value.canLoadMoreGenreResults)
        val requestsBefore = repo.requests.size

        connectivity.online.value = false
        advanceUntilIdle()
        vm.loadMore()
        advanceUntilIdle()

        assertEquals(requestsBefore, repo.requests.size, "no page request while offline")
        assertEquals(SearchMode.SERVICE_BROWSE, vm.state.value.mode)
        assertNull(vm.state.value.error)
    }

    @Test
    fun a_services_change_restarts_an_open_browse_on_the_new_services() = runTest {
        val other = TasteItem(TasteKind.SERVICE, "9", "Prime")
        val primeMovie = MediaSummary(MediaId.tmdbMovie("4"), "Movie on Prime")
        val taste = MutableStateFlow(listOf(netflix))
        val repo = ServicesRepo(FakeRepo(), { _, ids, _ -> if (9 in ids) listOf(primeMovie) else listOf(movie) })
        val vm = viewModel(repo, tasteItems = emptyList(), taste = taste)
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertEquals(listOf(movie), vm.state.value.genreResults)

        taste.value = listOf(other)
        advanceUntilIdle()

        assertEquals(SearchMode.SERVICE_BROWSE, vm.state.value.mode)
        assertEquals(listOf(primeMovie), vm.state.value.genreResults, "only the new services' titles remain")
        assertEquals(setOf(9, 119), repo.requests.last().second, "the new services, with the id another region lists for them")
        assertTrue(vm.state.value.serviceShelf.none { it == movie }, "the shelf no longer shows the old services' titles")
    }

    @Test
    fun a_failed_shelf_refresh_shows_no_shelf_rather_than_the_old_filters_titles() = runTest {
        var failing = false
        val repo = object : SearchRepository by FakeRepo() {
            override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>, fresh: Boolean, region: String?): Result<PagedResult<MediaSummary>> = if (failing) Result.failure(IllegalStateException("offline")) else Result.success(PagedResult(listOf(movie), page = 1, totalPages = 1))
        }
        val vm = viewModel(repo, tasteItems = listOf(netflix))
        advanceUntilIdle()
        assertEquals(listOf(movie, movie), vm.state.value.serviceShelf)

        failing = true
        vm.retry()
        advanceUntilIdle()

        assertTrue(vm.state.value.serviceShelf.isEmpty(), "a failed refresh must not keep the previous shelf")
        assertNull(vm.state.value.error, "the shelf reports no error of its own")
    }

    @Test
    fun removing_every_service_while_browsing_returns_to_discover() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        val taste = MutableStateFlow(listOf(netflix))
        val vm = viewModel(repo, tasteItems = emptyList(), taste = taste)
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()

        taste.value = emptyList()
        advanceUntilIdle()

        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)
        assertTrue(vm.state.value.genreResults.isEmpty())
    }

    @Test
    fun clearing_the_browse_returns_to_discover() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        val vm = viewModel(repo, tasteItems = listOf(netflix))
        advanceUntilIdle()

        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        vm.clearGenre()

        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)
        assertTrue(vm.state.value.genreResults.isEmpty())
    }

    /**
     * The Taste Profile can answer before the first muting does. The shelf waits for the muting, so its first request
     * already leaves out the muted genre, and nothing is asked unmuted.
     */
    @Test
    fun the_shelf_waits_for_the_first_muting_and_never_loads_unmuted() = runTest {
        val repo = ServicesRepo(FakeRepo(), { type, _, _ -> listOf(if (type == MediaType.MOVIE) movie else show) })
        val muting = LateMuting(MutedGenres(setOf(GenreKey(MediaType.MOVIE, action.id))))
        val vm = SearchViewModel(
            SearchMediaUseCase(repo),
            DiscoverMediaUseCase(repo),
            RecommendationsUseCase(repo),
            FakeSearchCollectionApi(emptyList<CollectionSummary>()),
            FakeTriageApi(),
            muting,
            DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
            ConnectivityMonitor.AlwaysOnline,
            flowOf(false),
            flowOf(listOf(netflix)),
        )
        advanceUntilIdle()

        assertTrue(repo.requests.isEmpty(), "no shelf request before the first muting")
        assertTrue(vm.state.value.serviceShelf.isEmpty())

        muting.release()
        advanceUntilIdle()

        assertEquals(listOf(movie, show), vm.state.value.serviceShelf)
        assertTrue(repo.requests.isNotEmpty())
        assertTrue(repo.requests.all { it.third == if (it.first == MediaType.MOVIE) setOf(action.id) else emptySet() })
    }

    /** Removing every service while the browse's first page is still pending clears its loading, not only its results. */
    @Test
    fun removing_every_service_during_a_pending_first_page_clears_its_loading() = runTest {
        val taste = MutableStateFlow(listOf(netflix))
        var browsing = false
        val never = CompletableDeferred<Unit>()
        val repo = object : SearchRepository by FakeRepo() {
            override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>, fresh: Boolean, region: String?): Result<PagedResult<MediaSummary>> {
                if (browsing) never.await()
                return Result.success(PagedResult(listOf(movie), page = page, totalPages = page))
            }
        }
        val vm = viewModel(repo, tasteItems = emptyList(), taste = taste)
        advanceUntilIdle()
        browsing = true
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertTrue(vm.state.value.loading, "the browse's first page is pending")

        taste.value = emptyList()
        advanceUntilIdle()

        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)
        assertFalse(vm.state.value.loading, "the cancelled browse must not leave the skeleton up")
    }

    /** A services browse whose first page is still pending, and a query typed then cleared before the debounce ends. */
    @Test
    fun clearing_a_typed_query_over_a_pending_services_browse_clears_its_loading() = runTest {
        var browsing = false
        val never = CompletableDeferred<Unit>()
        val repo = object : SearchRepository by FakeRepo() {
            override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>, fresh: Boolean, region: String?): Result<PagedResult<MediaSummary>> {
                if (browsing) never.await()
                return Result.success(PagedResult(listOf(movie), page = page, totalPages = page))
            }
        }
        val vm = viewModel(repo, tasteItems = listOf(netflix))
        advanceUntilIdle()
        browsing = true
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertTrue(vm.state.value.loading, "the browse's first page is pending")

        vm.onQueryChange("dune")
        advanceTimeBy(100)
        vm.onQueryChange("")
        advanceUntilIdle()

        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)
        assertFalse(vm.state.value.loading, "clearing the query returns to Discover without the browse's skeleton")
    }

    /** A genre browse whose first page is still pending, and a query typed then cleared before the debounce ends. */
    @Test
    fun clearing_a_typed_query_over_a_pending_genre_browse_clears_its_loading() = runTest {
        var browsing = false
        val never = CompletableDeferred<Unit>()
        val repo = FakeRepo(discoverGate = { _, genreId -> if (browsing && genreId != null) never.await() })
        val vm = viewModel(repo, tasteItems = emptyList())
        advanceUntilIdle()
        browsing = true
        vm.selectGenre(action, MediaType.MOVIE)
        advanceUntilIdle()
        assertTrue(vm.state.value.loading, "the genre's first page is pending")

        vm.onQueryChange("dune")
        advanceTimeBy(100)
        vm.onQueryChange("")
        advanceUntilIdle()

        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)
        assertFalse(vm.state.value.loading, "clearing the query returns to Discover without the genre's skeleton")
        assertTrue(vm.state.value.genreResults.isEmpty(), "the genre's titles do not outlive the browse")
    }

    /** A typed search that has already run (its first page pending), then cleared: the same skeleton must not stay up. */
    @Test
    fun clearing_a_query_whose_first_search_page_is_pending_clears_its_loading() = runTest {
        val never = CompletableDeferred<Unit>()
        val repo = FakeRepo(searchResult = { _ ->
            never.await()
            Result.success(PagedResult(emptyList(), 1, 1))
        })
        val vm = viewModel(repo, tasteItems = emptyList())
        advanceUntilIdle()
        vm.onQueryChange("dune")
        advanceTimeBy(400)
        advanceUntilIdle()
        assertTrue(vm.state.value.loading, "the search's first page is pending")

        vm.onQueryChange("")
        advanceUntilIdle()

        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)
        assertFalse(vm.state.value.loading, "clearing the query cancels the search and must not leave its skeleton up")
    }

    /** Discover's first load is still pending when the person types; clearing the query starts it again. */
    @Test
    fun a_cold_discover_load_cancelled_by_typing_loads_again_when_the_query_clears() = runTest {
        var discoverCalls = 0
        val never = CompletableDeferred<Unit>()
        val repo = FakeRepo(
            discoverResult = { _, page, _ -> Result.success(PagedResult(listOf(movie), page, page)) },
            discoverGate = { _, genreId -> if (genreId == null && ++discoverCalls == 1) never.await() },
        )
        val vm = viewModel(repo, tasteItems = emptyList())
        advanceUntilIdle()
        assertTrue(vm.state.value.loading, "the cold Discover load is pending")

        vm.onQueryChange("dune")
        advanceTimeBy(100)
        vm.onQueryChange("")
        advanceUntilIdle()

        assertFalse(vm.state.value.loading, "the cancelled load must not leave Discover's skeleton up")
        assertEquals(listOf(movie), vm.state.value.popularMovies, "Discover loads again once the query is cleared")
    }

    /** An explicit Refresh asks TMDB for a current service shelf; the first load and a muting change stay cached. */
    @Test
    fun a_refresh_asks_for_a_fresh_service_shelf_and_a_plain_load_does_not() = runTest {
        val freshFlags = mutableListOf<Boolean>()
        val repo = object : SearchRepository by FakeRepo() {
            override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>, fresh: Boolean, region: String?): Result<PagedResult<MediaSummary>> {
                freshFlags += fresh
                return Result.success(PagedResult(listOf(movie), page = 1, totalPages = 1))
            }
        }
        val vm = viewModel(repo, tasteItems = listOf(netflix))
        advanceUntilIdle()
        assertTrue(freshFlags.isNotEmpty(), "the first load fills the shelf")
        assertTrue(freshFlags.none { it }, "a plain load is served from the cache")

        val beforeRefresh = freshFlags.size
        vm.refresh()
        advanceUntilIdle()

        val refreshed = freshFlags.drop(beforeRefresh)
        assertTrue(refreshed.isNotEmpty(), "Refresh reloads the shelf")
        assertTrue(refreshed.all { it }, "Refresh bypasses the HTTP cache for the shelf")
    }

    /** Services that arrive before the first muting show no chip and start no browse until the muting is known. */
    @Test
    fun services_wait_for_the_first_muting_before_the_chip_or_a_browse() = runTest {
        val repo = ServicesRepo(FakeRepo(), { _, _, _ -> listOf(movie) })
        val muting = LateMuting(MutedGenres())
        val vm = SearchViewModel(
            SearchMediaUseCase(repo),
            DiscoverMediaUseCase(repo),
            RecommendationsUseCase(repo),
            FakeSearchCollectionApi(emptyList<CollectionSummary>()),
            FakeTriageApi(),
            muting,
            DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
            ConnectivityMonitor.AlwaysOnline,
            flowOf(false),
            flowOf(listOf(netflix)),
        )
        advanceUntilIdle()
        assertFalse(vm.state.value.servicesAvailable, "no chip before the first muting")

        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertTrue(repo.requests.isEmpty(), "no browse before the first muting")
        assertEquals(SearchMode.DISCOVER, vm.state.value.mode)

        muting.release()
        advanceUntilIdle()
        assertTrue(vm.state.value.servicesAvailable, "the chip appears once the muting is known")
    }

    /** Offline, a muting change leaves its hidden titles out of an open browse; reconnection loads it again on that muting. */
    @Test
    fun a_muting_change_while_offline_takes_its_titles_out_of_an_open_browse_and_reloads_on_reconnection() = runTest {
        val actionMovie = MediaSummary(MediaId.tmdbMovie("5"), "Action on Netflix", genreIds = listOf(action.id))
        // After reconnection the service answers with a title it did not have before. The shelf goes to serviceShelf, so only
        // a browse reload can put this title in genreResults: a shelf reload alone cannot satisfy the final assertion.
        val fresh = MediaSummary(MediaId.tmdbMovie("6"), "Fresh on Netflix")
        var reconnected = false
        val repo = ServicesRepo(FakeRepo(), { _, _, excluded ->
            val base = if (action.id in excluded) listOf(movie) else listOf(movie, actionMovie)
            if (reconnected) base + fresh else base
        })
        val connectivity = FakeConnectivity(initial = true)
        val muting = FakeMutingApi()
        val vm = SearchViewModel(
            SearchMediaUseCase(repo),
            DiscoverMediaUseCase(repo),
            RecommendationsUseCase(repo),
            FakeSearchCollectionApi(emptyList<CollectionSummary>()),
            FakeTriageApi(),
            muting,
            DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
            connectivity,
            flowOf(false),
            flowOf(listOf(netflix)),
        )
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertEquals(listOf(movie, actionMovie), vm.state.value.genreResults)

        // Taken before the offline muting change, so a request made during that change is not missed.
        val requestsBeforeOffline = repo.requests.size
        connectivity.online.value = false
        advanceUntilIdle()
        muting.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, action.id)))
        advanceUntilIdle()

        assertEquals(SearchMode.SERVICE_BROWSE, vm.state.value.mode)
        assertEquals(listOf(movie), vm.state.value.genreResults, "the newly muted title leaves the open browse while offline")
        assertFalse(vm.state.value.loading)
        assertEquals(requestsBeforeOffline, repo.requests.size, "offline, the muting change requests nothing")

        reconnected = true
        connectivity.online.value = true
        advanceUntilIdle()

        assertTrue(
            repo.requests.drop(requestsBeforeOffline).any { it.first == MediaType.MOVIE && it.third == setOf(action.id) },
            "reconnection reloads the browse with the current muting",
        )
        assertEquals(listOf(movie, fresh), vm.state.value.genreResults, "the browse reload's answer reaches the grid")
    }

    /** Offline, typing a query keeps the open browse; reconnecting before the debounce ends lets the typed search run. */
    @Test
    fun a_pending_search_in_an_open_browse_survives_reconnection() = runTest {
        val typed = MediaSummary(MediaId.tmdbMovie("9"), "Typed match")
        val repo = ServicesRepo(FakeRepo(searchResult = { Result.success(PagedResult(listOf(typed), it, it)) }), { _, _, _ -> listOf(movie) })
        val connectivity = FakeConnectivity(initial = true)
        val vm = SearchViewModel(
            SearchMediaUseCase(repo),
            DiscoverMediaUseCase(repo),
            RecommendationsUseCase(repo),
            FakeSearchCollectionApi(emptyList<CollectionSummary>()),
            FakeTriageApi(),
            FakeMutingApi(),
            DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
            connectivity,
            flowOf(false),
            flowOf(listOf(netflix)),
        )
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        connectivity.online.value = false
        advanceUntilIdle()

        vm.onQueryChange("typed")
        connectivity.online.value = true
        advanceUntilIdle()

        assertEquals("typed", vm.state.value.query)
        assertEquals(SearchMode.SEARCH_RESULTS, vm.state.value.mode, "the pending search runs instead of being replaced by the browse")
        assertEquals(listOf(typed), vm.state.value.results)
    }

    /** A reconnection with a service browse's error on screen: the error retry must not cancel the typed search waiting on its debounce. */
    @Test
    fun a_reconnection_with_a_browse_error_leaves_a_pending_typed_search_to_run() = runTest {
        val typed = MediaSummary(MediaId.tmdbMovie("9"), "Typed match")
        val repo = ServicesRepo(FakeRepo(searchResult = { Result.success(PagedResult(listOf(typed), it, it)) }), { _, _, _ -> listOf(movie) })
        repo.failServices = true
        val connectivity = FakeConnectivity(initial = true)
        val vm = browseViewModel(repo, connectivity)
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertTrue(vm.state.value.error != null, "the browse failed, so the error is on screen")

        connectivity.online.value = false
        advanceUntilIdle()
        repo.failServices = false
        vm.onQueryChange("typed")
        connectivity.online.value = true
        advanceUntilIdle()

        assertEquals(SearchMode.SEARCH_RESULTS, vm.state.value.mode, "the typed search runs instead of the browse retrying over it")
        assertEquals(listOf(typed), vm.state.value.results)
    }

    /** The reconnection that a pending search skipped is still owed: when the search fails, it is retried once. */
    @Test
    fun a_reconnection_skipped_for_a_pending_search_is_retried_when_that_search_fails() = runTest {
        val typed = MediaSummary(MediaId.tmdbMovie("9"), "Typed match")
        var searches = 0
        val repo = ServicesRepo(
            FakeRepo(searchResult = {
                searches++
                if (searches == 1) Result.failure(IllegalStateException("offline")) else Result.success(PagedResult(listOf(typed), it, it))
            }),
            { _, _, _ -> listOf(movie) },
        )
        val connectivity = FakeConnectivity(initial = true)
        val vm = browseViewModel(repo, connectivity)
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        repo.failServices = true
        vm.retry()
        advanceUntilIdle()
        assertTrue(vm.state.value.error != null)

        connectivity.online.value = false
        advanceUntilIdle()
        vm.onQueryChange("typed")
        connectivity.online.value = true
        advanceUntilIdle()

        assertEquals(2, searches, "the owed retry runs the failed search once more, and not before")
        assertEquals(listOf(typed), vm.state.value.results)
    }

    /** A services change while a typed search waits: the open browse is invalidated, and the search still runs. */
    @Test
    fun a_services_change_during_a_pending_typed_search_keeps_the_search() = runTest {
        val typed = MediaSummary(MediaId.tmdbMovie("9"), "Typed match")
        val repo = ServicesRepo(FakeRepo(searchResult = { Result.success(PagedResult(listOf(typed), it, it)) }), { _, _, _ -> listOf(movie) })
        val taste = MutableStateFlow(listOf(netflix))
        val vm = browseViewModel(repo, taste = taste)
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        assertEquals(listOf(movie), vm.state.value.genreResults)

        vm.onQueryChange("typed")
        taste.value = listOf(netflix, TasteItem(TasteKind.SERVICE, "337", "Disney+"))
        advanceUntilIdle()

        assertEquals(SearchMode.SEARCH_RESULTS, vm.state.value.mode, "the services change does not replace the typed search")
        assertEquals(listOf(typed), vm.state.value.results)
    }

    /** A muting change in an open service browse while a typed search waits: the search runs on the new muting. */
    @Test
    fun a_muting_change_in_a_service_browse_leaves_a_pending_typed_search_to_run() = runTest {
        val typed = MediaSummary(MediaId.tmdbMovie("9"), "Typed match")
        val repo = ServicesRepo(FakeRepo(searchResult = { Result.success(PagedResult(listOf(typed), it, it)) }), { _, _, _ -> listOf(movie) })
        val muting = FakeMutingApi()
        val vm = browseViewModel(repo, muting = muting)
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()

        vm.onQueryChange("typed")
        muting.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, action.id)))
        advanceUntilIdle()

        assertEquals(SearchMode.SEARCH_RESULTS, vm.state.value.mode, "the muting change does not replace the typed search")
        assertEquals(listOf(typed), vm.state.value.results)
    }

    /** A muting change in an open genre browse while a typed search waits: the same guard, on the genre path. */
    @Test
    fun a_muting_change_in_a_genre_browse_leaves_a_pending_typed_search_to_run() = runTest {
        val typed = MediaSummary(MediaId.tmdbMovie("9"), "Typed match")
        val repo = FakeRepo(searchResult = { Result.success(PagedResult(listOf(typed), it, it)) })
        val muting = FakeMutingApi()
        val vm = browseViewModel(repo, muting = muting)
        advanceUntilIdle()
        vm.selectGenre(action, MediaType.MOVIE)
        advanceUntilIdle()
        assertEquals(SearchMode.GENRE_BROWSE, vm.state.value.mode)

        vm.onQueryChange("typed")
        muting.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "99")))
        advanceUntilIdle()

        assertEquals(SearchMode.SEARCH_RESULTS, vm.state.value.mode, "the muting change does not replace the typed search")
        assertEquals(listOf(typed), vm.state.value.results)
    }

    /** Regression: with a search's own error on screen (no pending debounce), a reconnection still reruns that search. */
    @Test
    fun a_reconnection_still_reruns_a_failed_search_when_no_search_is_pending() = runTest {
        val typed = MediaSummary(MediaId.tmdbMovie("9"), "Typed match")
        var searches = 0
        val repo = FakeRepo(searchResult = {
            searches++
            if (searches == 1) Result.failure(IllegalStateException("offline")) else Result.success(PagedResult(listOf(typed), it, it))
        })
        val connectivity = FakeConnectivity(initial = true)
        val vm = browseViewModel(repo, connectivity)
        advanceUntilIdle()
        vm.onQueryChange("typed")
        advanceUntilIdle()
        assertTrue(vm.state.value.error != null)

        connectivity.online.value = false
        advanceUntilIdle()
        connectivity.online.value = true
        advanceUntilIdle()

        assertEquals(2, searches)
        assertEquals(listOf(typed), vm.state.value.results)
    }

    private fun browseViewModel(
        repo: SearchRepository,
        connectivity: ConnectivityMonitor = ConnectivityMonitor.AlwaysOnline,
        muting: FakeMutingApi = FakeMutingApi(),
        taste: Flow<List<TasteItem>> = flowOf(listOf(netflix)),
    ) = SearchViewModel(
        SearchMediaUseCase(repo),
        DiscoverMediaUseCase(repo),
        RecommendationsUseCase(repo),
        FakeSearchCollectionApi(emptyList<CollectionSummary>()),
        FakeTriageApi(),
        muting,
        DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
        connectivity,
        flowOf(false),
        taste,
    )

    /** A settings api whose muting arrives only when the test releases it. */
    private class LateMuting(private val configured: MutedGenres) : SettingsApi by FakeMutingApi(configured) {
        private val gate = MutableStateFlow(false)

        fun release() {
            gate.value = true
        }

        override fun observeMuting(): Flow<GenreMuting> = gate.filter { it }.map { GenreMuting(configured, false, false) }
    }
}
