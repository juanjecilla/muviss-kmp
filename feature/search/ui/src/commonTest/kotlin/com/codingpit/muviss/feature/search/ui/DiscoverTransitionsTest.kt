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
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.SourceId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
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

/**
 * Every transition that lands on Discover or an "On my services" browse, against everything those screens keep
 * (#1136). One row per transition; each row says what the screen must show once the transition has settled:
 *
 * | transition                                   | loading | error | Discover shelves | service shelf | service browse          |
 * |----------------------------------------------|---------|-------|------------------|---------------|-------------------------|
 * | query typed, then cleared                    | off     | none  | shown            | US            | -                       |
 * | cold load cancelled by typing, then cleared  | off     | none  | loaded again     | US            | -                       |
 * | cold load cancelled, search failed, cleared  | off     | none  | loaded again     | US            | -                       |
 * | cold load failed, typed, then cleared        | off     | none  | loaded again     | US            | -                       |
 * | search failed over loaded Discover, cleared  | off     | none  | kept             | US            | -                       |
 * | region change on Discover                    | off     | none  | kept             | ES, asked anew| -                       |
 * | muting change on Discover                    | off     | none  | kept             | US            | -                       |
 * | refresh                                      | off     | none  | kept             | US            | -                       |
 * | offline, then online                         | off     | none  | kept             | US            | -                       |
 * | services change in a browse                  | off     | none  | kept             | US            | page 1 again            |
 * | region change in a browse                    | off     | none  | kept             | ES            | ES page 1 only          |
 * | region change while page 2 is pending        | off     | none  | kept             | ES            | ES page 1, no US page 2 |
 * | region change under a pending typed search   | off     | none  | kept             | ES            | search runs, not browse |
 * | typed in a service browse, Back in debounce  | off     | none  | kept, refreshable| US            | -, query cleared        |
 * | typed in a genre browse, Back in debounce    | off     | none  | reloads on mute  | US            | -, query cleared        |
 * | genre tapped during cold load, then Back     | off     | none  | loaded again     | US            | -                       |
 * | services tapped during cold load, then Back  | off     | none  | loaded again     | US            | -                       |
 * | genre chip tapped during the debounce        | off     | none  | kept             | US            | genre, query cleared    |
 * | services chip tapped during the debounce     | off     | none  | kept             | US            | page 1, query cleared   |
 * | Retry on a browse error during the debounce  | off     | none  | kept             | US            | search runs at once     |
 *
 * Returning from another tab is not a transition here: navigation keeps this ViewModel, so the screen is whatever the
 * last row it went through left, and the region row is what covers a region changed in Settings meanwhile.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverTransitionsTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** What a row's repository does, switched by the row as it goes. */
    private class Knobs {
        /** Holds Discover's popular-titles requests until completed or cleared; only a load still running waits on it. */
        var discoverGate: CompletableDeferred<Unit>? = null
        var discoverFails = false

        /** Discover's own popular-titles requests (no genre), so a row can tell a reload from a refusal. */
        var discoverCalls = 0
        var searchFails = false

        /** Holds a browse's later pages until completed. */
        var servicePageGate: CompletableDeferred<Unit>? = null
    }

    private class GridRepo(val knobs: Knobs) :
        SearchRepository by FakeRepo(
            searchResult = { page ->
                if (knobs.searchFails) Result.failure(IllegalStateException("offline")) else Result.success(PagedResult(listOf(FOUND), page, page))
            },
            discoverResult = { type, page, genreId ->
                if (genreId == null) knobs.discoverCalls++
                if (knobs.discoverFails) Result.failure(IllegalStateException("offline")) else Result.success(PagedResult(listOf(popular(type)), page, page))
            },
            discoverGate = { _, genreId -> if (genreId == null) knobs.discoverGate?.await() },
        ) {
        /** Region and page of every services request. */
        val serviceRequests = mutableListOf<Pair<String?, Int>>()

        override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>, fresh: Boolean, region: String?): Result<PagedResult<MediaSummary>> {
            serviceRequests += region to page
            if (page > 1) knobs.servicePageGate?.await()
            return Result.success(PagedResult(listOf(onService(region, type, page)), page = page, totalPages = 3))
        }
    }

    private class Grid(val vm: SearchViewModel, val repo: GridRepo, val settings: FakeMutingApi, val online: MutableStateFlow<Boolean>, val taste: MutableStateFlow<List<TasteItem>>)

    /** The screen once a row has settled. [shelfRegion] null means no shelf; [browse] null means no browse expected. */
    private data class Expect(
        val mode: SearchMode = SearchMode.DISCOVER,
        val shelves: Boolean = true,
        val shelfRegion: String? = "US",
        val browse: List<String>? = null,
        val query: String = "",
    )

    private class Row(val name: String, val arrange: Knobs.() -> Unit = {}, val act: suspend TestScope.(Grid) -> Unit, val expect: Expect)

    private val rows = listOf(
        Row("query typed then cleared", act = { g ->
            g.vm.onQueryChange("dune")
            advanceTimeBy(100)
            g.vm.onQueryChange("")
        }, expect = Expect()),
        Row("cold load cancelled by typing then cleared", arrange = { discoverGate = CompletableDeferred() }, act = { g ->
            g.vm.onQueryChange("dune")
            advanceTimeBy(100)
            g.repo.knobs.discoverGate = null
            g.vm.onQueryChange("")
        }, expect = Expect()),
        Row("cold load cancelled then search failed then cleared", arrange = { discoverGate = CompletableDeferred() }, act = { g ->
            g.repo.knobs.searchFails = true
            g.vm.onQueryChange("dune")
            advanceTimeBy(400)
            assertTrue(g.vm.state.value.error != null, "the search failed")
            g.repo.knobs.discoverGate = null
            g.vm.onQueryChange("")
        }, expect = Expect()),
        Row("cold load failed then typed then cleared", arrange = { discoverFails = true }, act = { g ->
            assertTrue(g.vm.state.value.error != null, "the cold load failed")
            g.repo.knobs.discoverFails = false
            g.vm.onQueryChange("dune")
            advanceTimeBy(400)
            g.vm.onQueryChange("")
        }, expect = Expect()),
        Row("search failed over loaded discover then cleared", act = { g ->
            g.repo.knobs.searchFails = true
            g.vm.onQueryChange("dune")
            advanceTimeBy(400)
            g.vm.onQueryChange("")
        }, expect = Expect()),
        Row("region change on discover", act = { g -> g.settings.region.value = "ES" }, expect = Expect(shelfRegion = "ES")),
        Row("muting change on discover", act = { g -> g.settings.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "27"))) }, expect = Expect()),
        Row("refresh", act = { g -> g.vm.refresh() }, expect = Expect()),
        Row("offline then online", act = { g ->
            g.online.value = false
            advanceUntilIdle()
            g.online.value = true
        }, expect = Expect()),
        Row("services change in a browse", act = { g ->
            g.vm.selectServices(MediaType.MOVIE)
            advanceUntilIdle()
            g.taste.value = listOf(NETFLIX, TasteItem(TasteKind.SERVICE, "337", "Disney+"))
        }, expect = Expect(mode = SearchMode.SERVICE_BROWSE, browse = listOf("US movie p1"))),
        Row("region change in a browse", act = { g ->
            g.vm.selectServices(MediaType.MOVIE)
            advanceUntilIdle()
            g.vm.loadMore()
            advanceUntilIdle()
            g.settings.region.value = "ES"
        }, expect = Expect(mode = SearchMode.SERVICE_BROWSE, shelfRegion = "ES", browse = listOf("ES movie p1"))),
        Row("region change while page two is pending", act = { g ->
            g.vm.selectServices(MediaType.MOVIE)
            advanceUntilIdle()
            val gate = CompletableDeferred<Unit>()
            g.repo.knobs.servicePageGate = gate
            g.vm.loadMore()
            advanceUntilIdle()
            g.settings.region.value = "ES"
            gate.complete(Unit)
        }, expect = Expect(mode = SearchMode.SERVICE_BROWSE, shelfRegion = "ES", browse = listOf("ES movie p1"))),
        Row("region change under a pending typed search", act = { g ->
            g.vm.selectServices(MediaType.MOVIE)
            advanceUntilIdle()
            g.vm.onQueryChange("dune")
            g.settings.region.value = "ES"
            advanceTimeBy(400)
        }, expect = Expect(mode = SearchMode.SEARCH_RESULTS, shelfRegion = "ES", query = "dune")),
        Row("typed in a service browse then back during the debounce then refresh", act = { g ->
            g.vm.selectServices(MediaType.MOVIE)
            advanceUntilIdle()
            g.vm.onQueryChange("dune")
            advanceTimeBy(100)
            g.vm.clearGenre()
            advanceUntilIdle()
            assertEquals("", g.vm.state.value.query, "Back drops the query whose search it cancelled")
            val before = g.repo.knobs.discoverCalls
            g.vm.refresh()
            advanceUntilIdle()
            assertTrue(g.repo.knobs.discoverCalls > before, "Refresh is not refused after Back")
        }, expect = Expect()),
        Row("typed in a genre browse then back during the debounce then a muting change", act = { g ->
            g.vm.selectGenre(ACTION, MediaType.MOVIE)
            advanceUntilIdle()
            g.vm.onQueryChange("dune")
            advanceTimeBy(100)
            g.vm.clearGenre()
            advanceUntilIdle()
            val before = g.repo.knobs.discoverCalls
            g.settings.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "27")))
            advanceUntilIdle()
            assertTrue(g.repo.knobs.discoverCalls > before, "the automatic reload is not refused after Back")
        }, expect = Expect()),
        Row("genre tapped during the cold load then back", arrange = { discoverGate = CompletableDeferred() }, act = { g ->
            g.vm.selectGenre(ACTION, MediaType.MOVIE)
            advanceUntilIdle()
            g.repo.knobs.discoverGate = null
            g.vm.clearGenre()
        }, expect = Expect()),
        Row("services tapped during the cold load then back", arrange = { discoverGate = CompletableDeferred() }, act = { g ->
            g.vm.selectServices(MediaType.MOVIE)
            advanceUntilIdle()
            g.repo.knobs.discoverGate = null
            g.vm.clearGenre()
        }, expect = Expect()),
        Row("genre chip tapped during the debounce", act = { g ->
            g.vm.onQueryChange("dune")
            advanceTimeBy(100)
            g.vm.selectGenre(ACTION, MediaType.MOVIE)
            advanceUntilIdle()
            assertTrue(g.vm.state.value.results.isEmpty(), "the dropped query's search never runs")
        }, expect = Expect(mode = SearchMode.GENRE_BROWSE)),
        Row("services chip tapped during the debounce", act = { g ->
            g.vm.onQueryChange("dune")
            advanceTimeBy(100)
            g.vm.selectServices(MediaType.MOVIE)
            advanceUntilIdle()
            assertTrue(g.vm.state.value.results.isEmpty(), "the dropped query's search never runs")
        }, expect = Expect(mode = SearchMode.SERVICE_BROWSE, browse = listOf("US movie p1"))),
        Row("retry on a browse error during the debounce", act = { g ->
            g.repo.knobs.discoverFails = true
            g.vm.selectGenre(ACTION, MediaType.MOVIE)
            advanceUntilIdle()
            assertTrue(g.vm.state.value.error != null, "the browse failed")
            g.repo.knobs.discoverFails = false
            g.vm.onQueryChange("dune")
            advanceTimeBy(100)
            g.vm.retry()
        }, expect = Expect(mode = SearchMode.SEARCH_RESULTS, query = "dune")),
    )

    @Test
    fun every_transition_leaves_discover_and_the_services_results_consistent() = runTest {
        for (row in rows) {
            val knobs = Knobs().apply(row.arrange)
            val repo = GridRepo(knobs)
            val settings = FakeMutingApi()
            val online = MutableStateFlow(true)
            val taste = MutableStateFlow(listOf(NETFLIX))
            val vm = viewModel(repo, settings, online, taste)
            advanceUntilIdle()

            row.act(this, Grid(vm, repo, settings, online, taste))
            advanceUntilIdle()

            val s = vm.state.value
            val e = row.expect
            assertEquals(e.mode, s.mode, "${row.name}: mode")
            assertEquals(e.query, s.query, "${row.name}: query")
            assertFalse(s.loading, "${row.name}: loading must be off")
            assertFalse(s.loadingMore, "${row.name}: loadingMore must be off")
            assertNull(s.error, "${row.name}: no error")
            assertEquals(e.shelves, s.popularMovies.isNotEmpty(), "${row.name}: Discover shelves")
            if (e.shelfRegion == null) {
                assertTrue(s.serviceShelf.isEmpty(), "${row.name}: no service shelf")
            } else {
                assertEquals(listOf("${e.shelfRegion} movie p1", "${e.shelfRegion} tv p1"), s.serviceShelf.map { it.title }, "${row.name}: service shelf")
            }
            if (e.browse != null) assertEquals(e.browse, s.genreResults.map { it.title }, "${row.name}: service browse")
            if (e.mode == SearchMode.SEARCH_RESULTS) assertEquals(listOf(FOUND), s.results, "${row.name}: the typed search ran")
        }
    }

    /** A page asked for in the old region never reaches the browse: after the change, page 2 is asked in ES. */
    @Test
    fun a_browse_restarted_by_a_region_change_pages_on_in_the_new_region() = runTest {
        val repo = GridRepo(Knobs())
        val settings = FakeMutingApi()
        val vm = viewModel(repo, settings, MutableStateFlow(true), MutableStateFlow(listOf(NETFLIX)))
        advanceUntilIdle()
        vm.selectServices(MediaType.MOVIE)
        advanceUntilIdle()
        settings.region.value = "ES"
        advanceUntilIdle()
        repo.serviceRequests.clear()

        vm.loadMore()
        advanceUntilIdle()

        assertEquals(listOf<Pair<String?, Int>>("ES" to 2), repo.serviceRequests)
        assertEquals(listOf("ES movie p1", "ES movie p2"), vm.state.value.genreResults.map { it.title })
    }

    /** Every services request names its region: none is left to the repository's shared locale. */
    @Test
    fun no_services_request_is_left_to_the_shared_locale() = runTest {
        val repo = GridRepo(Knobs())
        val settings = FakeMutingApi()
        val vm = viewModel(repo, settings, MutableStateFlow(true), MutableStateFlow(listOf(NETFLIX)))
        advanceUntilIdle()
        vm.selectServices(MediaType.TV)
        advanceUntilIdle()
        vm.loadMore()
        settings.region.value = "ES"
        advanceUntilIdle()

        assertTrue(repo.serviceRequests.isNotEmpty())
        assertTrue(repo.serviceRequests.none { it.first == null }, "every request carries a region: ${repo.serviceRequests}")
    }

    private fun viewModel(repo: SearchRepository, settings: FakeMutingApi, online: MutableStateFlow<Boolean>, taste: Flow<List<TasteItem>>) = SearchViewModel(
        SearchMediaUseCase(repo),
        DiscoverMediaUseCase(repo),
        RecommendationsUseCase(repo),
        FakeSearchCollectionApi(emptyList<CollectionSummary>()),
        FakeTriageApi(),
        settings,
        DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
        object : ConnectivityMonitor {
            override val isOnline: Flow<Boolean> get() = online
        },
        MutableStateFlow(false),
        taste,
    )

    private companion object {
        val NETFLIX = TasteItem(TasteKind.SERVICE, "8", "Netflix")
        val FOUND = MediaSummary(MediaId.tmdbMovie("900"), "Dune")
        val ACTION = Genre("28", "Action")

        fun popular(type: MediaType) = MediaSummary(MediaId(SourceId.TMDB, type, "100"), "Popular $type")

        fun onService(region: String?, type: MediaType, page: Int): MediaSummary {
            val label = if (type == MediaType.MOVIE) "movie" else "tv"
            return MediaSummary(MediaId(SourceId.TMDB, type, "${region.hashCode() and 0xffff}$page"), "$region $label p$page")
        }
    }
}
