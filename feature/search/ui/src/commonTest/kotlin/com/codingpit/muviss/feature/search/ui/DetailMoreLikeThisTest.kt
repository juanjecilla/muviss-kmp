@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.WatchProvider
import com.codingpit.muviss.models.WatchProviders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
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

class DetailMoreLikeThisTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val mediaId = MediaId.tmdbMovie("603")

    private fun viewModel(repoFakes: DetailRepoFakes): DetailViewModel {
        val repo = FakeDetailRepo(MediaDetails(MediaSummary(mediaId, "The Matrix")), similar = repoFakes.similar, recommendations = repoFakes.recommendations)
            .also(repoFakes.onRepo)
        val collectionApi = FakeCollectionApi()
        return DetailViewModel(
            mediaId,
            MediaDetailUseCase(repo),
            DetailPeers(collectionApi, FakeProgressApi().over(collectionApi), repoFakes.triageApi, FakeMutingApi()),
            WatchProvidersUseCase(repo),
            MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
            FakeClock(0L),
            repoFakes.connectivity,
            flowOf(true),
        )
    }

    @Test
    fun an_older_loads_late_more_like_this_answer_never_replaces_the_newer_row() = runTest {
        val older = CompletableDeferred<Result<PagedResult<MediaSummary>>>()
        val recommended = MediaSummary(MediaId.tmdbMovie("99"), "Recommended")
        lateinit var repo: FakeDetailRepo
        val vm = viewModel(
            repoFakes = DetailRepoFakes(
                recommendations = Result.success(PagedResult(listOf(recommended), 1, 1)),
                onRepo = {
                    repo = it
                    it.heldRecommendations.add(older)
                },
            ),
        )
        advanceUntilIdle()
        vm.load()
        advanceUntilIdle()
        assertEquals(listOf(recommended), vm.state.value.moreLikeThis)

        // Recommendations fail and Similar answers with nothing: the older load's answer is an empty row.
        older.complete(Result.failure(RuntimeException("offline")))
        advanceUntilIdle()

        assertEquals(listOf(recommended), vm.state.value.moreLikeThis)
    }

    @Test
    fun a_failed_reload_keeps_the_more_like_this_row() = runTest {
        val recommended = MediaSummary(MediaId.tmdbMovie("99"), "Recommended")
        lateinit var repo: FakeDetailRepo
        val vm = viewModel(
            repoFakes = DetailRepoFakes(
                recommendations = Result.success(PagedResult(listOf(recommended), 1, 1)),
                similar = Result.failure(RuntimeException("offline")),
                onRepo = { repo = it },
            ),
        )
        advanceUntilIdle()
        repo.heldRecommendations.add(CompletableDeferred(Result.failure(RuntimeException("offline"))))
        vm.load()
        advanceUntilIdle()

        assertEquals(listOf(recommended), vm.state.value.moreLikeThis)
    }
}
