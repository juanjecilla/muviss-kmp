@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.ProductionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The icon row of a removed title shown read-only from its snapshot (#1256, #1275): the Lists button is hidden
 * until Add restores the title, and a live title keeps it.
 */
class DetailRemovedSnapshotLayoutTest {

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

    private fun viewModel(collection: FakeCollectionApi, offline: Boolean): DetailViewModel {
        val repoFakes = DetailRepoFakes(detailsFailure = if (offline) MetadataError.Offline() else null)
        val repo = FakeDetailRepo(snapshot, repoFakes.watchProviders, repoFakes.recommendations, repoFakes.similar, repoFakes.detailsFailure)
        return DetailViewModel(
            movie,
            MediaDetailUseCase(repo),
            DetailPeers(collection, FakeProgressApi().over(collection), repoFakes.triageApi, FakeMutingApi()),
            WatchProvidersUseCase(repo),
            MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
            FakeClock(20L * 86_400_000L),
            ConnectivityMonitor.AlwaysOnline,
            flowOf(true),
        )
    }

    @Test
    fun a_read_only_removed_title_hides_the_lists_button() = runComposeUiTest {
        val collection = FakeCollectionApi().apply { removedSnapshot = snapshot }
        runBlocking {
            collection.add(snapshot)
            collection.remove(movie)
        }
        val vm = viewModel(collection, offline = true)
        setContent {
            MuvissTheme(darkTheme = false) {
                GoldenSurface(width = 900.dp, height = 700.dp) {
                    DetailScreen(viewModel = vm, onBack = {}, onOpenDetail = {}, onOpenEpisode = {})
                }
            }
        }
        waitForIdle()

        check(vm.state.value.readOnly) { "fixture: the title must be read-only" }
        onAllNodesWithTag(ADD_TO_LIST_TAG).assertCountEquals(0)
    }

    @Test
    fun a_live_title_keeps_the_lists_button() = runComposeUiTest {
        val collection = FakeCollectionApi().apply { saved = snapshot }
        runBlocking { collection.add(snapshot) }
        val vm = viewModel(collection, offline = false)
        setContent {
            MuvissTheme(darkTheme = false) {
                GoldenSurface(width = 900.dp, height = 700.dp) {
                    DetailScreen(viewModel = vm, onBack = {}, onOpenDetail = {}, onOpenEpisode = {})
                }
            }
        }
        waitForIdle()

        onAllNodesWithTag(ADD_TO_LIST_TAG).assertCountEquals(1)
    }
}
