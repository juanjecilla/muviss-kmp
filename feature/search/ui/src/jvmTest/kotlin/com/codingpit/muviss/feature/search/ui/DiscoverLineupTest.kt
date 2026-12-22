@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.core.testing.assertMatchesGolden
import com.codingpit.muviss.feature.search.domain.BuiltinShelf
import com.codingpit.muviss.feature.search.domain.Studio
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** EPIC 54 on screen: Discover's rows in the Lineup's order, and "See all". */
class DiscoverLineupTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val films = (1..8).map { film(it) }
    private val state = SearchUiState(forYou = films, serviceShelf = films, movieGenres = listOf(Genre("35", "Comedy")), popularTv = films)
    private val rows = listOf(
        DiscoverRow.Titles("christmas", "Christmas films", films, loading = false),
        DiscoverRow.Builtin("for-you", BuiltinShelf.FOR_YOU),
        DiscoverRow.Titles("empty", "Too few titles", loading = false),
        DiscoverRow.Titles("varda", "Agnès Varda", films, loading = false, person = PersonId.tmdb("6817")),
        DiscoverRow.Builtin("movie-genres", BuiltinShelf.MOVIE_GENRES),
    )

    @Composable
    private fun Discover(rows: List<DiscoverRow>, onSeeAll: (DiscoverRow.Titles) -> Unit = {}) = DiscoverBrowse(
        state,
        onSelectGenre = { _, _ -> },
        onOpenDetail = {},
        onOpenTriage = {},
        shelves = DiscoverShelfRows(rows, onSeeAll = onSeeAll),
    )

    @Test
    fun rows_are_drawn_in_order_and_a_shelf_with_no_titles_is_not_there() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Discover(rows) } }

        val tops = listOf("Christmas films", "For you", "On my services", "Agnès Varda", "Movie genres").map { onNodeWithText(it).getUnclippedBoundsInRoot().top }
        assertEquals(tops.sorted(), tops)
        onNodeWithText("Too few titles").assertDoesNotExist()
        // Not in this Lineup, though Discover has titles for it.
        onNodeWithText("Popular TV", substring = true).assertDoesNotExist()
    }

    @Test
    fun see_all_says_which_shelf_it_belongs_to() = runComposeUiTest {
        val opened = mutableListOf<String>()
        setContent { MuvissTheme(darkTheme = false) { Discover(rows, onSeeAll = { opened += it.id }) } }

        onAllNodesWithText("See all", substring = true).onFirst().performScrollTo().performClick()

        assertEquals(listOf("christmas"), opened)
    }

    @Test
    fun my_services_leads_when_the_lineup_has_no_for_you() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Discover(rows.take(1)) } }

        assertTrue(onNodeWithText("On my services").getUnclippedBoundsInRoot().top < onNodeWithText("Christmas films").getUnclippedBoundsInRoot().top)
    }

    @Test
    fun a_shelfs_page_asks_for_more_as_it_is_scrolled() = runComposeUiTest {
        val rig = ShelvesRig()
        rig.repository.answer = { page -> Result.success(PagedResult<MediaSummary>((page * 100..page * 100 + 19).map { film(it) }, page, 3)) }
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = ShelfViewModel("classics", rig.shelves, rig.settings)
        setContent { MuvissTheme(darkTheme = false) { ShelfScreen(viewModel, onBack = {}, onOpenDetail = {}) } }
        onNodeWithText("classics title").assertIsDisplayed()

        onNodeWithTag(SHELF_GRID_TAG).performScrollToIndex(19)
        waitForIdle()

        assertTrue(rig.repository.asked >= 2, "asked for ${rig.repository.asked} pages")
    }

    @Test
    fun a_studios_page_says_what_it_lists() = runComposeUiTest {
        val viewModel = NamedTitlesViewModel(Studio(41077, MediaType.MOVIE, isNetwork = false).source, "A24", ShelvesRig().repository)
        setContent { MuvissTheme(darkTheme = false) { StudioScreen(viewModel, isNetwork = false, onBack = {}, onOpenDetail = {}) } }

        onNodeWithText("A24").assertIsDisplayed()
        onNodeWithText("list this company as a producer", substring = true).assertIsDisplayed()
    }

    @Test
    fun a_studios_note_scrolls_away_with_its_titles() = runComposeUiTest {
        val rig = ShelvesRig()
        rig.repository.answer = { page -> Result.success(PagedResult<MediaSummary>((page * 100..page * 100 + 19).map { film(it) }, page, 3)) }
        val viewModel = NamedTitlesViewModel(Studio(41077, MediaType.MOVIE, isNetwork = false).source, "A24", rig.repository)
        setContent { MuvissTheme(darkTheme = false) { StudioScreen(viewModel, isNetwork = false, onBack = {}, onOpenDetail = {}) } }

        onNodeWithText("list this company as a producer", substring = true).assertIsDisplayed()
        onNodeWithTag(SHELF_GRID_TAG).performScrollToIndex(15)
        waitForIdle()

        onNodeWithText("list this company as a producer", substring = true).assertDoesNotExist()
    }

    @Test
    fun an_empty_shelf_does_not_tell_the_user_to_try_another_genre() = runComposeUiTest {
        val rig = ShelvesRig()
        rig.repository.answer = { _ -> Result.success(PagedResult<MediaSummary>(emptyList(), 1, 1)) }
        rig.lineups.fetched = listOf(rig.shelf("classics"))
        val viewModel = ShelfViewModel("classics", rig.shelves, rig.settings)
        setContent { MuvissTheme(darkTheme = false) { ShelfScreen(viewModel, onBack = {}, onOpenDetail = {}) } }

        onNodeWithText("Nothing on this shelf").assertIsDisplayed()
        onNodeWithText("Try another genre.").assertDoesNotExist()
    }

    @Test
    fun an_empty_studio_page_does_not_tell_the_user_to_try_another_genre() = runComposeUiTest {
        val rig = ShelvesRig()
        rig.repository.answer = { _ -> Result.success(PagedResult<MediaSummary>(emptyList(), 1, 1)) }
        val viewModel = NamedTitlesViewModel(Studio(41077, MediaType.MOVIE, isNetwork = false).source, "A24", rig.repository)
        setContent { MuvissTheme(darkTheme = false) { StudioScreen(viewModel, isNetwork = false, onBack = {}, onOpenDetail = {}) } }

        onNodeWithText("Nothing is listed for it yet.").assertIsDisplayed()
        onNodeWithText("Try another genre.").assertDoesNotExist()
    }

    @Test
    fun discover_with_a_lineup() = golden("discover-lineup", darkTheme = false)

    @Test
    fun discover_with_a_lineup_dark() = golden("discover-lineup-dark", darkTheme = true)

    private fun golden(name: String, darkTheme: Boolean) = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = darkTheme) { GoldenSurface { Discover(rows) } } }
        // The tolerance of the Home goldens that carry text (see HomeSkeletonGoldenTest).
        assertMatchesGolden(name, tolerance = 0.04)
    }
}
