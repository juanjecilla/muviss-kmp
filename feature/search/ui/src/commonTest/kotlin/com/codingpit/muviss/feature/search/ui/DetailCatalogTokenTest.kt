package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.progress.api.CatalogToken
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which catalog token Detail publishes a tick under (#1445). What publish does with it is TickAddingToLibraryCatalogTest's. */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailCatalogTokenTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val show = MediaId.tmdbTv("1399")
    private val episode1 = Episode(EpisodeId(show, 1, 1), 1, 1, "Winter Is Coming", airDateEpochDay = 10L)
    private val episode2 = Episode(EpisodeId(show, 1, 2), 1, 2, "The Kingsroad", airDateEpochDay = 11L)
    private val tvDetails = MediaDetails(
        summary = MediaSummary(show, "Game of Thrones"),
        seasons = listOf(Season(1, "Season 1", listOf(episode1, episode2))),
    )

    private fun viewModel(progress: FakeProgressApi, onRepo: (FakeDetailRepo) -> Unit): DetailViewModel {
        val repo = FakeDetailRepo(tvDetails).also(onRepo)
        val collection = FakeCollectionApi()
        return DetailViewModel(
            show,
            MediaDetailUseCase(repo),
            DetailPeers(collection, progress.over(collection), DetailRepoFakes().triageApi, FakeMutingApi()),
            WatchProvidersUseCase(repo),
            MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
            FakeClock(20L * 86_400_000L),
            ConnectivityMonitor.AlwaysOnline,
            flowOf(true),
        )
    }

    @Test
    fun a_tick_after_an_erase_publishes_under_the_token_taken_before_the_load() = runTest {
        val progress = FakeProgressApi()
        val gate = CompletableDeferred<Result<MediaDetails>>()
        val vm = viewModel(progress) { it.heldAnswers.add(gate) }
        // Delete all data finishes while the details are still loading.
        progress.erasures = 1L
        gate.complete(Result.success(tvDetails))
        advanceUntilIdle()

        vm.toggleEpisodeSeen(episode1.id)
        advanceUntilIdle()

        assertEquals(listOf<CatalogToken?>(CatalogToken(show, erasures = 0L, revision = 0L)), progress.tickedTokens)
    }

    @Test
    fun a_tick_after_a_catalog_refresh_publishes_under_the_token_of_the_details_on_screen() = runTest {
        val progress = FakeProgressApi()
        lateinit var repo: FakeDetailRepo
        val vm = viewModel(progress) { repo = it }
        advanceUntilIdle()

        // A background refresh stores a catalog, then a reload fails: the details on screen are still the old ones.
        progress.revision = 1L
        repo.detailsFailure = MetadataError.Offline()
        vm.load()
        advanceUntilIdle()
        vm.toggleEpisodeSeen(episode1.id)
        advanceUntilIdle()

        // A reload that succeeds replaces the details, and the token with them.
        repo.detailsFailure = null
        vm.load()
        advanceUntilIdle()
        vm.toggleEpisodeSeen(episode2.id)
        advanceUntilIdle()

        assertEquals(
            listOf<CatalogToken?>(CatalogToken(show, erasures = 0L, revision = 0L), CatalogToken(show, erasures = 0L, revision = 1L)),
            progress.tickedTokens,
        )
    }
}
