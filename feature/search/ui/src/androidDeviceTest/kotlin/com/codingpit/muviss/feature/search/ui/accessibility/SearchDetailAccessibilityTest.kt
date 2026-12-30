package com.codingpit.muviss.feature.search.ui.accessibility

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.test.waitUntil
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.NoDiscoverCache
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.feature.search.ui.DetailPeers
import com.codingpit.muviss.feature.search.ui.DetailScreen
import com.codingpit.muviss.feature.search.ui.DetailViewModel
import com.codingpit.muviss.feature.search.ui.FakeCollectionApi
import com.codingpit.muviss.feature.search.ui.FakeDetailRepo
import com.codingpit.muviss.feature.search.ui.FakeMutingApi
import com.codingpit.muviss.feature.search.ui.FakeProgressApi
import com.codingpit.muviss.feature.search.ui.FakeRepo
import com.codingpit.muviss.feature.search.ui.FakeSearchCollectionApi
import com.codingpit.muviss.feature.search.ui.FakeTriageApi
import com.codingpit.muviss.feature.search.ui.SearchScreen
import com.codingpit.muviss.feature.search.ui.SearchViewModel
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/**
 * Accessibility Test Framework over the two screens a reader meets first: Search (Discover)
 * and Detail. ATF checks what is actually composed here: a control with no speakable label,
 * a touch target that is too small, text that is too faint. Lint cannot see any of that.
 *
 * Runs on an emulator or device only (`connectedAndroidDeviceTest`, the `a11y-emulator` CI
 * lane). The assertions are the absence of ATF findings, so nothing matches on localized text.
 */
class SearchDetailAccessibilityTest {

    @get:Rule
    val compose = createComposeRule()

    private companion object {
        /** A movie genre name from TMDB (not localized copy), so matching it by text is stable across locales. */
        const val DISCOVER_GENRE_NAME = "Action"
    }

    @Before
    fun setUp() {
        compose.enableAccessibilityChecks()
    }

    @Test
    fun searchScreenPassesAccessibilityChecks() {
        val viewModel = searchViewModel(discoverFixture())
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                SearchScreen(viewModel = viewModel, onOpenDetail = {}, onOpenTriage = {})
            }
        }
        compose.waitForIdle()
        // Discover loads asynchronously: wait for a genre chip so the check covers the genre rows
        // and the popular carousels, not just the search field.
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(DISCOVER_GENRE_NAME).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(DISCOVER_GENRE_NAME).assertIsDisplayed()
        assertSomethingToCheck()
        compose.onRoot().tryPerformAccessibilityChecks()
    }

    @Test
    fun detailScreenPassesAccessibilityChecks() {
        val viewModel = detailViewModel()
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                DetailScreen(viewModel = viewModel, onBack = {}, onOpenDetail = {}, onOpenEpisode = {})
            }
        }
        compose.waitForIdle()
        assertSomethingToCheck()
        compose.onRoot().tryPerformAccessibilityChecks()
    }

    /** A check over a screen with no clickable node would pass for the wrong reason. */
    private fun assertSomethingToCheck() {
        assertTrue(compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isNotEmpty(), "the screen has no clickable node to check")
    }

    /** Representative Discover content: a genre per type and one popular title per type. */
    private fun discoverFixture() = FakeRepo(
        movieGenresResult = Result.success(listOf(Genre("28", DISCOVER_GENRE_NAME))),
        tvGenresResult = Result.success(listOf(Genre("18", "Drama"))),
        discoverResult = { type, page, _ ->
            val id = if (type == MediaType.TV) MediaId.tmdbTv("9001") else MediaId.tmdbMovie("9000")
            Result.success(PagedResult(listOf(MediaSummary(id = id, title = "Popular ${type.name}", year = 2024)), page, page))
        },
    )

    private fun searchViewModel(repo: FakeRepo = FakeRepo()) = SearchViewModel(
        SearchMediaUseCase(repo),
        DiscoverMediaUseCase(repo),
        RecommendationsUseCase(repo),
        FakeSearchCollectionApi(),
        FakeTriageApi(),
        FakeMutingApi(),
        DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
        ConnectivityMonitor.AlwaysOnline,
    )

    private fun detailViewModel(): DetailViewModel {
        val show = MediaId.tmdbTv("4242")
        val details = MediaDetails(
            summary = MediaSummary(id = show, title = "Accessibility Show", year = 2024, overview = "A show.", rating = 7.0),
            genres = listOf("Drama"),
            runtimeMinutes = 45,
            productionStatus = ProductionStatus.RETURNING,
            seasons = listOf(
                Season(
                    number = 1,
                    name = "Season 1",
                    episodes = (1..3).map { number ->
                        Episode(
                            id = EpisodeId(show, 1, number),
                            seasonNumber = 1,
                            episodeNumber = number,
                            name = "Episode $number",
                            airDateEpochDay = 19_000L + number,
                            runtimeMinutes = 45,
                        )
                    },
                ),
            ),
        )
        val repo = FakeDetailRepo(details = details)
        val collection = FakeCollectionApi().apply { runBlocking { add(details) } }
        return DetailViewModel(
            show,
            MediaDetailUseCase(repo),
            DetailPeers(collection, FakeProgressApi().over(collection), FakeTriageApi(), FakeMutingApi()),
            WatchProvidersUseCase(repo),
            MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
            FakeClock(epochMs = 20_000L * 86_400_000L),
        )
    }
}
