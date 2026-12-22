@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.core.testing.assertMatchesGolden
import com.codingpit.muviss.feature.search.domain.Decade
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.FoundEntities
import com.codingpit.muviss.feature.search.domain.NoDiscoverCache
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchChips
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.FilmSeries
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** EPIC 55 on screen: what typed text names, the chips, and the titles they list. */
class ChipSearchScreenTest {

    private val rig = ChipsRig()
    private val opened = mutableListOf<String>()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun searchViewModel(repo: SearchRepository) = SearchViewModel(
        SearchMediaUseCase(repo),
        DiscoverMediaUseCase(repo),
        RecommendationsUseCase(repo),
        FakeSearchCollectionApi(),
        FakeTriageApi(),
        FakeMutingApi(),
        DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
    )

    private fun ComposeUiTest.search(repo: SearchRepository = rig.repository): ChipSearchViewModel {
        val chips = rig.viewModel()
        val viewModel = searchViewModel(repo)
        setContent {
            MuvissTheme(darkTheme = false) {
                SearchScreen(
                    viewModel,
                    onOpenDetail = {},
                    onOpenTriage = {},
                    pullToRefresh = true,
                    chips = chips,
                    onOpenSeries = { opened += it.name },
                    onOpenStudio = { studio, type -> opened += "${studio.id} $type" },
                )
            }
        }
        return chips
    }

    private fun ComposeUiTest.type(text: String) {
        onNode(hasSetTextAction()).performTextInput(text)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(rig.greta.name).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun foundEverything() {
        rig.repository.found = {
            FoundEntities(listOf(rig.greta), listOf(Keyword(1, "coming of age")), listOf(FilmSeries(10, "Star Wars Collection")), listOf(rig.a24, Company(2, "A24", "GB")))
        }
    }

    @Test
    fun a_person_found_by_typing_becomes_a_chip_and_the_text_goes() = runComposeUiTest {
        foundEverything()
        val chips = search()
        type("greta")
        onNodeWithText("No matches", substring = true).assertDoesNotExist()
        onNodeWithText("A24 · GB").assertExists()

        onNodeWithText(rig.greta.name).performClick()
        waitForIdle()

        assertEquals(listOf(rig.greta), chips.state.value.chips.people)
        onNodeWithTag(CHIP_ROW_TAG).assertIsDisplayed()
        onNodeWithTag(FOUND_ENTITIES_TAG).assertDoesNotExist()
        onNodeWithContentDescription("Remove Greta Gerwig").performClick()
        assertEquals(SearchChips(), chips.state.value.chips)
    }

    @Test
    fun entities_that_arrive_after_the_titles_are_in_sight() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        val titles = object : SearchRepository by rig.repository {
            override suspend fun search(query: String, page: Int) = Result.success(PagedResult((1..40).map { film(it) }, 1, 1))
        }
        rig.repository.found = {
            gate.await()
            FoundEntities(people = listOf(rig.greta))
        }
        search(titles)
        onNode(hasSetTextAction()).performTextInput("greta")
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Film 1").fetchSemanticsNodes().isNotEmpty() && rig.repository.lookedUp.isNotEmpty() }

        gate.complete(Unit)
        waitForIdle()

        onNodeWithText(rig.greta.name).assertIsDisplayed()
    }

    @Test
    fun a_collection_opens_its_page_and_makes_no_chip() = runComposeUiTest {
        foundEverything()
        val chips = search()
        type("star wars")

        onNodeWithText("Star Wars Collection").performClick()

        assertEquals(listOf("Star Wars Collection"), opened)
        assertEquals(false, chips.state.value.open)
    }

    @Test
    fun the_filters_button_takes_discovers_place_and_back_returns_it() = runComposeUiTest {
        val chips = search()
        onNodeWithTag(FILTERS_BUTTON_TAG).performClick()
        onNodeWithTag(CHIP_ROW_TAG).assertIsDisplayed()
        onNodeWithTag(FILTERS_BUTTON_TAG).assertDoesNotExist()

        onNodeWithText("Back to discover").performClick()

        onNodeWithTag(CHIP_ROW_TAG).assertDoesNotExist()
        onNodeWithTag(FILTERS_BUTTON_TAG).assertIsDisplayed()
        assertEquals(false, chips.state.value.open)
    }

    @Test
    fun a_discover_that_failed_does_not_hide_the_chips() = runComposeUiTest {
        val broken = FakeRepo(discoverResult = { _, _, _ -> Result.failure(MetadataError.Offline()) }, movieGenresResult = Result.failure(MetadataError.Offline()))
        search(broken)

        onNodeWithTag(FILTERS_BUTTON_TAG).performClick()

        onNodeWithTag(CHIP_ROW_TAG).assertIsDisplayed()
        onNodeWithText("Film 1").assertExists()
    }

    @Test
    fun a_menu_sets_a_filter_and_any_clears_it() = runComposeUiTest {
        val chips = search()
        onNodeWithTag(FILTERS_BUTTON_TAG).performClick()

        onNodeWithTag(CHIP_ROW_TAG).performScrollToNode(hasText("Rating"))
        onNodeWithText("Rating").performClick()
        onNodeWithText("Rated 7+").performClick()
        assertEquals(7, chips.state.value.chips.minRating)

        onNodeWithText("Rated 7+").performClick()
        onNodeWithText("Any").performClick()
        assertEquals(null, chips.state.value.chips.minRating)
    }

    private fun state(chips: SearchChips) = ChipSearchUiState(
        open = true,
        chips = chips,
        genres = mapOf(MediaType.MOVIE to listOf(rig.drama), MediaType.TV to listOf(rig.drama)),
        servicesOffered = true,
        results = ShelfUiState(items = (1..8).map { film(it) }),
    )

    @Composable
    private fun Chips(chips: SearchChips, results: ShelfUiState? = null) {
        val state = state(chips)
        ChipSearch(
            state.copy(results = results ?: state.results),
            listOf(Decade(2020), Decade(2010)),
            ChipActions({}, {}, {}, { studio, type -> opened += "${studio.id} $type" }, ChipTitleActions({}, {}, {})),
        )
    }

    @Test
    fun a_person_on_tv_turns_off_what_their_work_cannot_answer_and_says_so() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Chips(SearchChips(type = MediaType.TV).plus(rig.greta).plus(Keyword(1, "coming of age")).plus(rig.a24)) } }

        onNodeWithText("TV shows with a person", substring = true).assertIsDisplayed()
        onNodeWithContentDescription("Remove coming of age").assertIsNotEnabled()
        onNodeWithContentDescription("Remove A24 · US").assertIsNotEnabled()
        onNodeWithContentDescription("Remove Greta Gerwig").assertIsEnabled()
        listOf("Genre" to true, "Decade" to true, "Rating" to true, "Language" to false, "On my services" to false).forEach { (label, enabled) ->
            onNodeWithTag(CHIP_ROW_TAG).performScrollToNode(hasText(label))
            onNodeWithText(label).run { if (enabled) assertIsEnabled() else assertIsNotEnabled() }
        }
    }

    @Test
    fun a_studio_alone_offers_its_page() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Chips(SearchChips(type = MediaType.TV).plus(rig.a24)) } }

        onNodeWithText("Open studio page").performClick()

        assertEquals(listOf("41077 TV"), opened)
    }

    @Test
    fun a_studio_with_another_entity_offers_no_page() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Chips(SearchChips().plus(rig.a24).plus(rig.greta)) } }

        onNodeWithText("Open studio page").assertDoesNotExist()
    }

    @Test
    fun chips_that_match_nothing_say_to_take_one_away() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Chips(SearchChips(), ShelfUiState(loading = false)) } }

        onNodeWithText("Try taking a filter away.").assertIsDisplayed()
    }

    @Test
    fun the_chips_scroll_away_with_the_titles_on_a_landscape_phone() = runComposeUiTest {
        setContent {
            MuvissTheme(darkTheme = false) {
                Box(Modifier.size(width = 800.dp, height = 300.dp)) {
                    Chips(SearchChips(type = MediaType.TV).plus(rig.greta), ShelfUiState(items = (1..40).map { film(it) }))
                }
            }
        }
        onNodeWithTag(CHIP_ROW_TAG).assertIsDisplayed()

        onNodeWithTag(SHELF_GRID_TAG).performScrollToIndex(40)

        // Far off screen, a lazy item is not there at all.
        onNodeWithTag(CHIP_ROW_TAG).assertDoesNotExist()
        onNodeWithText("TV shows with a person", substring = true).assertDoesNotExist()
        onNodeWithText("Back to discover").assertIsDisplayed()
    }

    @Test
    fun the_genre_menu_stays_open_while_the_titles_reload() = runComposeUiTest {
        val chips = search()
        onNodeWithTag(FILTERS_BUTTON_TAG).performClick()
        onNodeWithText("Genre").performClick()

        onNodeWithText("Drama").performClick()
        waitForIdle()
        onNodeWithText("Action").performClick()
        waitForIdle()

        assertEquals(listOf("18", "28"), chips.state.value.chips.genres.map { it.id })
    }

    @Test
    fun a_first_page_of_one_title_still_asks_for_the_next() = runComposeUiTest {
        search()

        onNodeWithTag(FILTERS_BUTTON_TAG).performClick()
        waitForIdle()

        assertTrue(rig.repository.asked.any { it.second == 2 }, "asked for ${rig.repository.asked.map { it.second }}")
    }

    @Test
    fun a_genre_whose_list_did_not_load_can_still_be_taken_away() = runComposeUiTest {
        var changed: SearchChips? = null
        val chosen = SearchChips(type = MediaType.TV).toggle(rig.drama)
        setContent {
            MuvissTheme(darkTheme = false) {
                ChipSearch(
                    ChipSearchUiState(open = true, chips = chosen),
                    emptyList(),
                    ChipActions({ changed = it }, {}, {}, { _, _ -> }, ChipTitleActions({}, {}, {})),
                )
            }
        }

        onNodeWithText("Drama").performClick()
        onAllNodesWithText("Drama").onLast().performClick()

        assertEquals(emptyList(), changed?.genres)
    }

    @Test
    fun a_film_series_page_lists_its_films() = runComposeUiTest {
        val shelves = ShelvesRig()
        shelves.repository.answer = { page -> Result.success(PagedResult<MediaSummary>(listOf(film(1)), page, 1)) }
        val viewModel = NamedTitlesViewModel(ShelfSource.TmdbCollection(10), "Star Wars Collection", shelves.repository)
        setContent { MuvissTheme(darkTheme = false) { FilmSeriesScreen(viewModel, onBack = {}, onOpenDetail = {}) } }

        onNodeWithText("Star Wars Collection").assertIsDisplayed()
        assertEquals(ShelfSource.TmdbCollection(10), shelves.repository.source)
    }

    @Test
    fun chips_golden() = golden("chip-search", darkTheme = false) { Chips(everyKind) }

    @Test
    fun chips_golden_dark() = golden("chip-search-dark", darkTheme = true) { Chips(everyKind) }

    @Test
    fun found_entities_golden() = golden("found-entities", darkTheme = false) { Found() }

    @Test
    fun found_entities_golden_dark() = golden("found-entities-dark", darkTheme = true) { Found() }

    private val everyKind = SearchChips(type = MediaType.TV, decade = Decade(2010)).plus(rig.greta).plus(Keyword(1, "coming of age")).plus(rig.a24).toggle(rig.drama)

    @Composable
    private fun Found() = FoundEntitiesRows(
        FoundEntities(listOf(rig.greta), listOf(Keyword(1, "coming of age"), Keyword(2, "age gap")), listOf(FilmSeries(10, "Star Wars Collection")), listOf(rig.a24)),
        FoundActions({}, {}),
    )

    private fun golden(name: String, darkTheme: Boolean, content: @Composable () -> Unit) = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = darkTheme) { GoldenSurface { content() } } }
        // The tolerance of the other text-heavy goldens (see HomeSkeletonGoldenTest).
        assertMatchesGolden(name, tolerance = 0.04)
    }
}
