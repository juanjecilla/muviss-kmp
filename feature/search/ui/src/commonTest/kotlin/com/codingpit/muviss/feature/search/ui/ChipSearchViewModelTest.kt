@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.feature.search.domain.ChipFilters
import com.codingpit.muviss.feature.search.domain.ChipSearchUseCase
import com.codingpit.muviss.feature.search.domain.FoundEntities
import com.codingpit.muviss.feature.search.domain.GenresUseCase
import com.codingpit.muviss.feature.search.domain.SearchChips
import com.codingpit.muviss.feature.search.domain.SearchEntitiesUseCase
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.FilmSeries
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonCredit
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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

/** What a chip search needs, with answers and a Taste Profile a test can change. */
internal class ChipsRig {
    val greta = PersonSummary(PersonId.tmdb("45400"), "Greta Gerwig")
    val a24 = Company(41077, "A24", "US")
    val drama = Genre("18", "Drama")

    class Repository(private val delegate: SearchRepository) : SearchRepository by delegate {
        val asked = mutableListOf<Triple<MediaType, Int, ChipFilters>>()
        val lookedUp = mutableListOf<String>()
        var answer: suspend (page: Int, filters: ChipFilters) -> Result<PagedResult<MediaSummary>> = { page, _ -> Result.success(PagedResult(listOf(film(page)), page, 3)) }
        var found: suspend (String) -> FoundEntities = { FoundEntities(keywords = listOf(Keyword(1, it))) }

        var tvGenres: Result<List<Genre>>? = null
        val genreListsAsked = mutableListOf<MediaType>()

        override suspend fun genres(type: MediaType, fresh: Boolean): Result<List<Genre>> {
            genreListsAsked += type
            return tvGenres?.takeIf { type == MediaType.TV } ?: delegate.genres(type, fresh)
        }

        override suspend fun discoverByChips(type: MediaType, page: Int, filters: ChipFilters): Result<PagedResult<MediaSummary>> {
            asked += Triple(type, page, filters)
            return answer(page, filters)
        }

        override suspend fun entities(query: String): FoundEntities {
            lookedUp += query
            return found(query)
        }

        override suspend fun person(id: PersonId): Result<PersonDetails> = Result.success(
            PersonDetails(id, "Person", credits = listOf(PersonCredit(MediaSummary(MediaId.tmdbTv("7"), "Their show"), acting = true, voteCount = 5))),
        )
    }

    val repository = Repository(FakeRepo(movieGenresResult = Result.success(listOf(drama, Genre("28", "Action"))), tvGenresResult = Result.success(listOf(drama))))
    val taste = MutableStateFlow<List<TasteItem>>(emptyList())
    val netflix = TasteItem(TasteKind.SERVICE, "8", "Netflix")
    val online = MutableStateFlow(true)

    fun viewModel(settings: SettingsApi = FakeMutingApi()) = ChipSearchViewModel(
        SearchEntitiesUseCase(repository),
        ChipSearchUseCase(repository),
        GenresUseCase(repository),
        settings,
        taste,
        object : ConnectivityMonitor {
            override val isOnline: Flow<Boolean> = online
        },
    )
}

/** Search by chips (EPIC 55). */
class ChipSearchViewModelTest {

    private val rig = ChipsRig()
    private val ChipSearchViewModel.now get() = state.value
    private val ChipSearchViewModel.titles get() = now.results.items.map { it.id.external }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun entities_are_looked_up_once_the_typing_pauses() = runTest {
        val viewModel = rig.viewModel()

        viewModel.onQueryChange("ali")
        advanceTimeBy(200)
        viewModel.onQueryChange("alien")
        advanceTimeBy(299)
        runCurrent()
        assertEquals(emptyList(), rig.repository.lookedUp)
        advanceUntilIdle()

        assertEquals(listOf("alien"), rig.repository.lookedUp)
        assertEquals(listOf(Keyword(1, "alien")), viewModel.now.found.keywords)
    }

    @Test
    fun a_late_answer_for_older_text_is_dropped() = runTest {
        val gate = CompletableDeferred<Unit>()
        rig.repository.found = { query ->
            if (query == "alien") gate.await()
            FoundEntities(series = listOf(FilmSeries(1, query)))
        }
        val viewModel = rig.viewModel()
        viewModel.onQueryChange("alien")
        advanceUntilIdle()
        viewModel.onQueryChange("batman")
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("batman"), viewModel.now.found.series.map { it.name })
    }

    @Test
    fun a_text_too_short_clears_what_was_found() = runTest {
        val viewModel = rig.viewModel()
        viewModel.onQueryChange("alien")
        advanceUntilIdle()

        viewModel.onQueryChange("al")

        assertTrue(viewModel.now.found.isEmpty)
    }

    @Test
    fun the_filters_button_starts_with_popular_films_and_the_genres_to_choose_from() = runTest {
        val viewModel = rig.viewModel()
        advanceUntilIdle()
        assertEquals(emptyList(), rig.repository.asked)

        viewModel.open()
        advanceUntilIdle()

        assertTrue(viewModel.now.open)
        assertEquals(Triple(MediaType.MOVIE, 1, ChipFilters()), rig.repository.asked.single())
        assertEquals(setOf(MediaType.MOVIE, MediaType.TV), viewModel.now.genres.keys)
    }

    @Test
    fun a_change_of_chips_starts_again_and_drops_the_answer_in_flight() = runTest {
        val gate = CompletableDeferred<Unit>()
        rig.repository.answer = { page, filters ->
            if (filters.minRating == null) gate.await()
            Result.success(PagedResult(listOf(film(filters.minRating ?: 1)), page, 1))
        }
        val viewModel = rig.viewModel()
        viewModel.open()
        advanceUntilIdle()

        viewModel.change(viewModel.now.chips.copy(minRating = 8))
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("8"), viewModel.titles)
        assertFalse(viewModel.now.results.loading)
    }

    @Test
    fun a_failed_next_page_keeps_the_titles_and_waits_for_a_retry() = runTest {
        val viewModel = rig.viewModel()
        viewModel.open()
        advanceUntilIdle()
        rig.repository.answer = { _, _ -> Result.failure(MetadataError.Offline()) }

        viewModel.loadMore()
        advanceUntilIdle()
        viewModel.loadMore()
        advanceUntilIdle()

        assertEquals(listOf(1, 2), rig.repository.asked.map { it.second })
        assertNotNull(viewModel.now.results.error)
        assertEquals(listOf("1"), viewModel.titles)

        rig.repository.answer = { page, _ -> Result.success(PagedResult(listOf(film(page)), page, 3)) }
        viewModel.retry()
        advanceUntilIdle()
        assertEquals(listOf("1", "2"), viewModel.titles)
        assertNull(viewModel.now.results.error)
    }

    @Test
    fun a_failed_first_page_loads_when_the_connection_returns() = runTest {
        rig.repository.answer = { _, _ -> Result.failure(MetadataError.Offline()) }
        val viewModel = rig.viewModel()
        viewModel.open()
        advanceUntilIdle()
        rig.repository.answer = { page, _ -> Result.success(PagedResult(listOf(film(page)), page, 1)) }

        rig.online.value = false
        runCurrent()
        rig.online.value = true
        advanceUntilIdle()

        assertEquals(listOf("1"), viewModel.titles)
    }

    @Test
    fun muting_follows_the_choice_for_typed_search() = runTest {
        val settings = FakeMutingApi(configured = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "99"))))
        val viewModel = rig.viewModel(settings)
        viewModel.open()
        advanceUntilIdle()

        settings.inSearch.value = true
        advanceUntilIdle()

        assertEquals(listOf(emptySet(), setOf("99")), rig.repository.asked.map { it.third.excludedGenreIds })
    }

    @Test
    fun my_services_are_offered_only_with_a_service_and_go_with_the_last_one() = runTest {
        val viewModel = rig.viewModel()
        advanceUntilIdle()
        assertFalse(viewModel.now.servicesOffered)

        rig.taste.value = listOf(rig.netflix)
        advanceUntilIdle()
        assertTrue(viewModel.now.servicesOffered)
        viewModel.change(viewModel.now.chips.copy(onMyServices = true))
        advanceUntilIdle()
        assertTrue(8 in rig.repository.asked.last().third.services)

        rig.taste.value = emptyList()
        advanceUntilIdle()
        assertFalse(viewModel.now.chips.onMyServices)
        assertEquals(emptySet(), rig.repository.asked.last().third.services)
    }

    @Test
    fun shows_with_a_person_never_ask_for_a_filtered_browse() = runTest {
        val viewModel = rig.viewModel()
        viewModel.change(SearchChips().plus(rig.greta))
        advanceUntilIdle()
        val asked = rig.repository.asked.size

        viewModel.setType(MediaType.TV)
        advanceUntilIdle()

        assertEquals(asked, rig.repository.asked.size)
        assertEquals(listOf("7"), viewModel.titles)
    }

    private val action = Genre("28", "Action")

    /** Films with Drama and Action chosen, then TV while TV's genre list cannot be had. */
    private fun TestScope.switchedToShowsWithoutTheirGenres(): ChipSearchViewModel {
        rig.repository.tvGenres = Result.failure(MetadataError.Offline())
        val viewModel = rig.viewModel()
        viewModel.open()
        advanceUntilIdle()
        viewModel.change(viewModel.now.chips.toggle(rig.drama).toggle(action))
        advanceUntilIdle()
        viewModel.setType(MediaType.TV)
        advanceUntilIdle()
        return viewModel
    }

    @Test
    fun genres_are_kept_and_asked_for_again_when_the_other_types_list_did_not_load() = runTest {
        rig.repository.tvGenres = Result.failure(MetadataError.Offline())
        val viewModel = rig.viewModel()
        viewModel.open()
        advanceUntilIdle()
        viewModel.change(viewModel.now.chips.toggle(rig.drama).toggle(action))
        advanceUntilIdle()
        val listsAsked = rig.repository.genreListsAsked.count { it == MediaType.TV }

        viewModel.setType(MediaType.TV)
        advanceUntilIdle()

        assertEquals(listOf(rig.drama, action), viewModel.now.chips.genres)
        assertEquals(listsAsked + 1, rig.repository.genreListsAsked.count { it == MediaType.TV })
    }

    @Test
    fun kept_genres_are_cut_to_the_other_types_once_its_list_arrives() = runTest {
        val viewModel = switchedToShowsWithoutTheirGenres()

        rig.repository.tvGenres = Result.success(listOf(rig.drama))
        rig.online.value = false
        runCurrent()
        rig.online.value = true
        advanceUntilIdle()

        assertEquals(listOf(rig.drama), viewModel.now.chips.genres)
        assertEquals(setOf("18"), rig.repository.asked.last().third.genreIds)
    }

    @Test
    fun switching_back_before_the_list_arrives_loses_no_genre() = runTest {
        val viewModel = switchedToShowsWithoutTheirGenres()

        viewModel.setType(MediaType.MOVIE)
        advanceUntilIdle()

        assertEquals(listOf(rig.drama, action), viewModel.now.chips.genres)
        assertEquals(setOf("18", "28"), rig.repository.asked.last().third.genreIds)
    }

    @Test
    fun closing_forgets_the_chips() = runTest {
        val viewModel = rig.viewModel()
        viewModel.change(SearchChips().plus(rig.a24))
        advanceUntilIdle()

        viewModel.close()

        assertEquals(false to SearchChips(), viewModel.now.open to viewModel.now.chips)
    }
}
