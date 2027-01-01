@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The season controls of a removed show shown read-only from its snapshot (#1256). The read-only copy takes no
 * progress, so its controls must not look live: the whole-show button and each episode's seen toggle are disabled,
 * while the episode row itself still opens the episode. "Nothing has aired yet" is for a show with nothing aired,
 * not for a read-only one that has.
 *
 * The test JVM runs in en-US (CLAUDE.md), so the labels are asserted as their English text.
 */
class DetailRemovedShowControlsTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun removed_show_with_aired_episodes_disables_its_whole_show_and_episode_toggles_but_keeps_the_row_open() = runComposeUiTest {
        var opened: EpisodeId? = null
        setContent { RemovedShowUnderTest(airedShow()) { opened = it } }
        waitForIdle()

        onNodeWithTag(DETAIL_LIST_TAG).performScrollToKey("seasonsHeader")
        onNodeWithTag(MARK_SHOW_TAG).assertIsNotEnabled()
        onAllNodesWithText(NOTHING_AIRED_REASON).assertCountEquals(0)
        onNodeWithContentDescription("Mark Premiere", substring = true).assertIsNotEnabled()

        onNodeWithText("Premiere").performClick()
        waitForIdle()
        assertTrue(opened == EpisodeId(removedShow, 1, 1), "the row must still open the episode")
    }

    @Test
    fun removed_show_with_nothing_aired_keeps_its_reason() = runComposeUiTest {
        setContent { RemovedShowUnderTest(notAiredShow()) {} }
        waitForIdle()

        onNodeWithTag(DETAIL_LIST_TAG).performScrollToKey("seasonsHeader")
        onNodeWithTag(MARK_SHOW_TAG).assertIsNotEnabled()
        onNodeWithText(NOTHING_AIRED_REASON).assertIsDisplayed()
    }
}

private const val NOTHING_AIRED_REASON = "Nothing has aired yet"

/** Epoch day 20_000 is "today". */
private const val TODAY_EPOCH_DAY = 20_000L

private val removedShow = MediaId.tmdbTv("5151")

private fun showWith(vararg episodes: Episode) = MediaDetails(
    summary = MediaSummary(id = removedShow, title = "Removed Show", year = 2024, overview = "A show.", rating = 7.0),
    genres = listOf("Drama"),
    seasons = listOf(Season(1, "Season 1", episodes.toList())),
)

/** The first episode aired a while ago and is unseen, so a live show would have one to mark. */
private fun airedShow() = showWith(
    Episode(EpisodeId(removedShow, 1, 1), 1, 1, "Premiere", airDateEpochDay = TODAY_EPOCH_DAY - 30),
    Episode(EpisodeId(removedShow, 1, 2), 1, 2, "Second", airDateEpochDay = TODAY_EPOCH_DAY + 7),
)

/** Every episode premieres after today: nothing has aired. */
private fun notAiredShow() = showWith(
    Episode(EpisodeId(removedShow, 1, 1), 1, 1, "Premiere", airDateEpochDay = TODAY_EPOCH_DAY + 30),
)

@androidx.compose.runtime.Composable
private fun RemovedShowUnderTest(details: MediaDetails, onOpenEpisode: (EpisodeId) -> Unit) {
    val collection = FakeCollectionApi().apply { removedSnapshot = details }
    runBlocking {
        collection.add(details)
        collection.remove(removedShow)
    }
    // Offline: the network cannot answer, so the title is the removed snapshot, read-only. Its episodes come from the
    // stored catalog (the removed copy reads seasons from progress), which is where the aired/unaired rows are.
    val progress = FakeProgressApi().over(collection).apply { stored = details.seasons }
    val repoFakes = DetailRepoFakes(detailsFailure = MetadataError.Offline())
    val repo = FakeDetailRepo(details, repoFakes.watchProviders, repoFakes.recommendations, repoFakes.similar, repoFakes.detailsFailure)
    val viewModel = DetailViewModel(
        removedShow,
        MediaDetailUseCase(repo),
        DetailPeers(collection, progress, repoFakes.triageApi, FakeMutingApi()),
        WatchProvidersUseCase(repo),
        MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
        FakeClock(TODAY_EPOCH_DAY * 86_400_000L),
        ConnectivityMonitor.AlwaysOnline,
        flowOf(true),
    )
    MuvissTheme(darkTheme = false) {
        GoldenSurface {
            DetailScreen(viewModel = viewModel, onBack = {}, onOpenDetail = {}, onOpenEpisode = onOpenEpisode)
        }
    }
}
