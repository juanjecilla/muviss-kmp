@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.feature.search.domain.BuiltinShelf
import com.codingpit.muviss.feature.search.domain.DiscoverCache
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverShelves
import com.codingpit.muviss.feature.search.domain.Lineup
import com.codingpit.muviss.feature.search.domain.LineupRepository
import com.codingpit.muviss.feature.search.domain.Saved
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.feature.search.domain.Shelf
import com.codingpit.muviss.feature.search.domain.ShelfCategory
import com.codingpit.muviss.feature.search.domain.ShelfFilters
import com.codingpit.muviss.feature.search.domain.ShelfKey
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.feature.search.domain.Studio
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** EPIC 54: Discover's rows follow the Lineup, and never under the person's finger. */
class ShelvesViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val rig = ShelvesRig()

    private fun ids(viewModel: ShelvesViewModel) = viewModel.rows.value.map { it.id }

    private fun row(viewModel: ShelvesViewModel, id: String) = assertIs<DiscoverRow.Titles>(viewModel.rows.value.single { it.id == id })

    @Test
    fun rows_follow_the_lineups_order_with_the_built_in_sections_among_them() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics"), rig.builtin(BuiltinShelf.POPULAR_TV), rig.shelf("varda", ShelfSource.Person(PersonId.tmdb("6817"), null)))
        val viewModel = rig.viewModel()

        assertEquals(listOf("classics", "popularTv", "varda"), ids(viewModel))
        assertEquals(20, row(viewModel, "classics").items.size)
        assertEquals("classics title", row(viewModel, "classics").title)
        assertEquals(PersonId.tmdb("6817"), row(viewModel, "varda").person)
    }

    @Test
    fun a_newly_fetched_lineup_waits_for_the_next_load() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = rig.viewModel()
        rig.lineups.next = listOf(rig.shelf("christmas"), rig.shelf("classics"))

        viewModel.onForeground()
        viewModel.onForeground()
        assertEquals(listOf("classics"), ids(viewModel))

        rig.clock.now += DiscoverFeed.TTL_MS + 1
        viewModel.onForeground()
        assertEquals(listOf("christmas", "classics"), ids(viewModel))
    }

    @Test
    fun the_persons_refresh_shows_a_newer_lineup_and_asks_for_every_shelf_again() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = rig.viewModel()
        rig.lineups.next = listOf(rig.shelf("christmas"), rig.shelf("classics"))
        val asked = rig.repository.asked

        viewModel.refresh()

        assertEquals(listOf("christmas", "classics"), ids(viewModel))
        assertEquals(asked + 2, rig.repository.asked)
    }

    @Test
    fun a_language_change_renames_the_shelves_on_the_next_foreground() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics").copy(titles = mapOf("en" to "Classics", "es" to "Clásicos")))
        val viewModel = rig.viewModel()
        rig.cache.language = "es-ES"

        viewModel.onForeground()

        assertEquals("Clásicos", row(viewModel, "classics").title)
    }

    @Test
    fun a_region_change_reads_the_lineup_again_on_the_next_foreground() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("spain").copy(regions = setOf("ES")), rig.shelf("us").copy(regions = setOf("US")))
        val viewModel = rig.viewModel()
        assertEquals(listOf("spain"), ids(viewModel))
        rig.lineups.region = "US"

        viewModel.onForeground()

        assertEquals(listOf("us"), ids(viewModel))
    }

    @Test
    fun a_mute_that_lands_during_the_first_reading_does_not_lose_the_lineup() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        rig.lineups.gate = CompletableDeferred()
        val viewModel = rig.viewModel()

        rig.settings.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "27")))
        rig.lineups.gate?.complete(Unit)

        assertEquals(20, row(viewModel, "classics").items.size)
    }

    @Test
    fun a_refresh_cut_short_by_a_mute_still_asks_for_the_shelves_again() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = rig.viewModel()
        val gate = CompletableDeferred<Unit>()
        rig.repository.answer = { page ->
            gate.await()
            Result.success(PagedResult((101..120).map { film(it) }, page, 5))
        }
        viewModel.refresh()

        rig.settings.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "27")))
        gate.complete(Unit)

        assertEquals("101", row(viewModel, "classics").items.first().id.external)
    }

    @Test
    fun see_all_opens_the_shelf_on_screen_after_a_newer_lineup_dropped_it() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = rig.viewModel()
        rig.lineups.next = listOf(rig.shelf("christmas"))
        viewModel.onForeground()
        assertEquals(listOf("classics"), ids(viewModel))

        val page = ShelfViewModel("classics", rig.shelves, rig.settings).state.value

        assertEquals("classics title", page.title)
        assertEquals(20, page.items.size)
    }

    @Test
    fun a_shelf_is_a_placeholder_until_it_answers_and_a_failed_one_is_not_there() = runTest {
        val gate = CompletableDeferred<Unit>()
        rig.repository.answer = {
            gate.await()
            Result.failure(IllegalStateException())
        }
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = rig.viewModel()
        assertTrue(row(viewModel, "classics").loading)

        gate.complete(Unit)

        assertEquals(false to 0, row(viewModel, "classics").let { it.loading to it.items.size })
    }

    @Test
    fun a_failed_shelf_is_asked_for_again_when_the_connection_returns() = runTest {
        rig.repository.answer = { Result.failure(IllegalStateException()) }
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = rig.viewModel()
        rig.repository.answer = rig.twentyFilms

        rig.online.value = false
        rig.online.value = true

        assertEquals(20, row(viewModel, "classics").items.size)
    }

    @Test
    fun a_mute_filters_the_rows_without_a_request() = runTest {
        rig.repository.answer = { Result.success(PagedResult((1..20).map { film(it, genre = if (it <= 10) "27" else "35") }, 1, 1)) }
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = rig.viewModel()
        val asked = rig.repository.asked

        rig.settings.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "27")))

        assertEquals((11..20).map { "$it" }, row(viewModel, "classics").items.map { it.id.external })
        assertEquals(asked, rig.repository.asked)
    }

    @Test
    fun a_shelfs_page_lists_every_page_once_and_stops_at_the_last() = runTest {
        rig.repository.answer = { page -> Result.success(PagedResult((page * 10..page * 10 + 10).map { film(it) }, page, 2)) }
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = ShelfViewModel("classics", rig.shelves, rig.settings)

        viewModel.loadMore()
        viewModel.loadMore()

        assertEquals((10..30).map { "$it" }, viewModel.state.value.items.map { it.id.external })
        assertEquals("classics title", viewModel.state.value.title)
        assertEquals(2, rig.repository.asked)
    }

    @Test
    fun a_failed_page_keeps_the_grid_and_waits_for_retry() = runTest {
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = ShelfViewModel("classics", rig.shelves, rig.settings)
        rig.repository.answer = { Result.failure(IllegalStateException()) }

        viewModel.loadMore()
        val asked = rig.repository.asked
        viewModel.loadMore()

        assertEquals(20, viewModel.state.value.items.size)
        assertNotNull(viewModel.state.value.error)
        assertEquals(asked, rig.repository.asked)

        rig.repository.answer = { page -> Result.success(PagedResult(listOf(film(100 + page)), page, 9)) }
        viewModel.retry()
        assertEquals(21, viewModel.state.value.items.size)
        assertNull(viewModel.state.value.error)
    }

    @Test
    fun see_all_opens_the_studio_page_for_a_studio_shelf_only() = runTest {
        rig.lineups.fetched = listOf(
            rig.shelf("a24", ShelfSource.Discover(MediaType.MOVIE, ShelfFilters(companyIds = setOf(41077)))),
            rig.shelf("horror", ShelfSource.Discover(MediaType.MOVIE, ShelfFilters(companyIds = setOf(41077), genreIds = setOf("27")))),
        )
        val viewModel = rig.viewModel()

        assertEquals(StudioRoute(41077, "MOVIE", isNetwork = false, name = "a24 title"), row(viewModel, "a24").seeAllRoute())
        assertEquals(ShelfRoute("horror"), row(viewModel, "horror").seeAllRoute())
    }

    @Test
    fun a_muted_genre_hides_from_the_studios_row_and_not_from_its_page() = runTest {
        rig.repository.answer = { page -> Result.success(PagedResult((1..20).map { film(it, genre = if (it <= 10) "27" else "35") }, page, 1)) }
        rig.settings.configured.value = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "27")))
        rig.lineups.fetched = listOf(rig.shelf("a24", ShelfSource.Discover(MediaType.MOVIE, ShelfFilters(companyIds = setOf(41077)))))

        assertEquals(10, row(rig.viewModel(), "a24").items.size)
        val page = NamedTitlesViewModel(Studio(41077, MediaType.MOVIE, isNetwork = false).source, "A24", rig.repository).state.value

        assertEquals(20, page.items.size)
        assertEquals("A24", page.title)
    }

    @Test
    fun a_studios_page_asks_for_the_whole_studio_keeps_its_grid_on_a_failure_and_retries() = runTest {
        val viewModel = NamedTitlesViewModel(Studio(49, MediaType.TV, isNetwork = true).source, "HBO", rig.repository)
        rig.repository.answer = { Result.failure(IllegalStateException()) }

        viewModel.loadMore()
        val asked = rig.repository.asked
        viewModel.loadMore()

        assertEquals(ShelfSource.Discover(MediaType.TV, ShelfFilters(networkIds = setOf(49))), rig.repository.source)
        assertEquals(20, viewModel.state.value.items.size)
        assertNotNull(viewModel.state.value.error)
        assertEquals(asked, rig.repository.asked)

        rig.repository.answer = { page -> Result.success(PagedResult(listOf(film(100)), page, page)) }
        viewModel.retry()
        assertEquals(21, viewModel.state.value.items.size)
        assertEquals(false, viewModel.state.value.hasMore)
    }

    @Test
    fun a_shelf_that_left_the_lineup_opens_on_an_empty_page() = runTest {
        val state = ShelfViewModel("gone", rig.shelves, rig.settings).state.value

        assertEquals(ShelfUiState(loading = false, hasMore = false), state)
    }
}

internal fun film(id: Int, genre: String? = null) = MediaSummary(MediaId.tmdbMovie("$id"), "Film $id", genreIds = listOfNotNull(genre))

/** Everything the shelves' view models need, with a Lineup, titles and a clock a test can change. */
internal class ShelvesRig {
    class Clock(var now: Long = 1_000_000_000_000L) : AppClock {
        override fun nowEpochMs(): Long = now
        override fun utcOffsetMsAt(epochMs: Long): Long = 0
    }

    /** [fetched] is the stored Lineup; [next] is what the server has, stored by the next fetch. */
    class Lineups : LineupRepository {
        var fetched: List<Shelf> = emptyList()
        var next: List<Shelf>? = null
        var region = "ES"
        var gate: CompletableDeferred<Unit>? = null
        override fun region(): String = region
        override suspend fun lineup(): Lineup {
            gate?.await()
            return Lineup(fetched)
        }
        override suspend fun refreshIfStale() {
            next?.let { fetched = it }
        }
    }

    class Cache : DiscoverCache {
        var language = "en-US"
        private val pages = mutableMapOf<Triple<ShelfKey, Int, String>, Saved<PagedResult<MediaSummary>>>()
        override fun language(): String = language
        override suspend fun genres(type: MediaType, language: String): Saved<List<Genre>>? = null
        override suspend fun saveGenres(type: MediaType, genres: List<Genre>, fetchedAtEpochMs: Long, language: String) = Unit
        override suspend fun popular(type: MediaType, page: Int, language: String): Saved<PagedResult<MediaSummary>>? = null
        override suspend fun savePopular(type: MediaType, page: Int, result: PagedResult<MediaSummary>, fetchedAtEpochMs: Long, language: String) = Unit
        override suspend fun shelf(key: ShelfKey, page: Int, language: String) = pages[Triple(key, page, language)]
        override suspend fun saveShelf(key: ShelfKey, page: Int, result: PagedResult<MediaSummary>, fetchedAtEpochMs: Long, language: String) {
            pages[Triple(key, page, language)] = Saved(result, fetchedAtEpochMs)
        }
    }

    class Repository(var answer: suspend (Int) -> Result<PagedResult<MediaSummary>>, delegate: SearchRepository = FakeRepo()) : SearchRepository by delegate {
        var asked = 0
        var source: ShelfSource? = null
        override suspend fun shelf(source: ShelfSource, page: Int): Result<PagedResult<MediaSummary>> {
            this.source = source
            asked++
            return answer(page)
        }
    }

    val twentyFilms: suspend (Int) -> Result<PagedResult<MediaSummary>> = { page -> Result.success(PagedResult((1..20).map { film(it) }, page, 5)) }
    val clock = Clock()
    val lineups = Lineups()
    val cache = Cache()
    val repository = Repository(twentyFilms)
    val settings = FakeMutingApi()
    val online = MutableStateFlow(true)
    val shelves = DiscoverShelves(lineups, repository, cache, clock)

    fun viewModel() = ShelvesViewModel(
        shelves,
        settings,
        clock,
        object : ConnectivityMonitor {
            override val isOnline = online
        },
    )

    fun shelf(id: String, source: ShelfSource = ShelfSource.TmdbList(1)) = Shelf(id, ShelfCategory.EDITORIAL, mapOf("en" to "$id title"), null, emptySet(), source, sourceKey = "$id$source")

    fun builtin(section: BuiltinShelf) = shelf(section.key, ShelfSource.Builtin(section)).copy(titles = emptyMap())
}
