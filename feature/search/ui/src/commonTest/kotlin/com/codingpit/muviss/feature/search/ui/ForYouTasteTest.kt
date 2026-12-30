@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.NoDiscoverCache
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
 * #406: the Taste Profile adds picks to "For you" only where the library is thin. With enough seeds the list and its
 * requests are the same as with no profile; with fewer, the picks follow the library's answers; Muted Genres and
 * the library still filter them.
 */
class ForYouTasteTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** Genre ids asked of TMDB by the taste picks (the popular shelves ask with no genre). */
    private val genreRequests = mutableListOf<String>()

    /** Seeds asked of TMDB for a recommendation, in order. */
    private val recommendedSeeds = mutableListOf<String>()

    private fun title(id: String, vararg genres: String) = MediaSummary(MediaId.tmdbMovie(id), id, genreIds = genres.toList())

    private fun viewModel(
        repo: FakeRepo,
        library: List<CollectionSummary>,
        taste: TasteProfileApi = FakeTasteProfile(emptyList()),
        muting: FakeMutingApi = FakeMutingApi(),
    ) = SearchViewModel(
        SearchMediaUseCase(repo),
        DiscoverMediaUseCase(repo),
        RecommendationsUseCase(repo),
        FakeSearchCollectionApi(library),
        FakeTriageApi(),
        muting,
        DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
        ConnectivityMonitor.AlwaysOnline,
        taste = taste,
    )

    /** Each seed is recommended one title named after it, so the order of the answers is visible. */
    private fun repoWith(
        taste: Map<String, List<MediaSummary>> = emptyMap(),
        tasteFails: Boolean = false,
    ) = FakeRepo(
        discoverResult = { _, page, genreId ->
            if (genreId == null) {
                Result.success(PagedResult(emptyList(), page, page))
            } else {
                genreRequests += genreId
                if (tasteFails) Result.failure(MetadataError.Offline()) else Result.success(PagedResult(taste[genreId].orEmpty(), 1, 1))
            }
        },
        recommendationsResult = { id ->
            recommendedSeeds += id.external
            Result.success(PagedResult(listOf(title("rec-${id.external}")), 1, 1))
        },
    )

    private fun favorite(id: String) = CollectionSummary(
        MediaId.tmdbMovie(id),
        id,
        posterUrl = null,
        status = WatchStatus.NOT_STARTED,
        favorite = true,
        rating = null,
        addedAtEpochMs = 0L,
    )

    private fun likes(vararg values: String) = FakeTasteProfile(values.map { TasteItem(TasteKind.GENRE, it, it) })

    @Test
    fun a_library_with_enough_seeds_shows_the_same_list_and_asks_for_no_taste_pick_with_a_profile() = runTest {
        val library = listOf(favorite("1"), favorite("2"), favorite("3"))
        val taste = mapOf("28" to listOf(title("taste-28")))

        val without = viewModel(repoWith(taste), library)
        advanceUntilIdle()
        val withoutProfile = without.state.value.forYou
        genreRequests.clear()

        val with = viewModel(repoWith(taste), library, likes("movie:28"))
        advanceUntilIdle()

        assertEquals(listOf("rec-1", "rec-2", "rec-3"), withoutProfile.map { it.id.external })
        assertEquals(withoutProfile, with.state.value.forYou)
        assertEquals(emptyList(), genreRequests, "a library with three seeds asks no taste pick")
    }

    @Test
    fun a_thin_library_gets_taste_picks_after_its_own_answers() = runTest {
        val vm = viewModel(
            repoWith(taste = mapOf("28" to listOf(title("taste-28")))),
            listOf(favorite("1")),
            likes("movie:28"),
        )
        advanceUntilIdle()

        assertEquals(listOf("rec-1", "taste-28"), vm.state.value.forYou.map { it.id.external })
        assertEquals(listOf("28"), genreRequests)
    }

    @Test
    fun a_profile_with_no_library_seed_shows_the_taste_picks_alone() = runTest {
        val vm = viewModel(repoWith(taste = mapOf("28" to listOf(title("taste-28")))), emptyList(), likes("movie:28"))
        advanceUntilIdle()

        assertEquals(listOf("taste-28"), vm.state.value.forYou.map { it.id.external })
        assertTrue(vm.state.value.hasForYouSeeds, "the row is a placeholder while its picks load")
        assertFalse(vm.state.value.forYouSkeleton)
    }

    @Test
    fun a_profile_that_likes_no_genre_adds_nothing_and_asks_nothing() = runTest {
        val vm = viewModel(repoWith(), emptyList(), FakeTasteProfile(listOf(TasteItem(TasteKind.FORMAT, "MOVIE", "MOVIE"))))
        advanceUntilIdle()

        assertEquals(emptyList(), vm.state.value.forYou)
        assertFalse(vm.state.value.hasForYouSeeds)
        assertEquals(emptyList(), genreRequests)
    }

    @Test
    fun taste_picks_drop_a_muted_title_and_a_title_already_in_the_library() = runTest {
        val muted = title("muted", "99")
        val saved = title("saved")
        val kept = title("kept", "28")
        val vm = viewModel(
            repoWith(taste = mapOf("28" to listOf(muted, saved, kept))),
            listOf(favorite("1"), CollectionSummary(saved.id, "saved", posterUrl = null, status = WatchStatus.NOT_STARTED, favorite = false, rating = null, addedAtEpochMs = 0L)),
            likes("movie:28"),
            FakeMutingApi(configured = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "99")))),
        )
        advanceUntilIdle()

        assertEquals(listOf("rec-1", "kept"), vm.state.value.forYou.map { it.id.external })
    }

    @Test
    fun a_failed_taste_request_shows_no_error_and_keeps_the_library_answers() = runTest {
        val vm = viewModel(repoWith(tasteFails = true), listOf(favorite("1")), likes("movie:28"))
        advanceUntilIdle()

        assertEquals(listOf("rec-1"), vm.state.value.forYou.map { it.id.external })
        assertNull(vm.state.value.error)
        assertFalse(vm.state.value.discoverSaved)
    }

    @Test
    fun a_liked_change_with_three_seeds_asks_nothing_again() = runTest {
        val library = listOf(favorite("1"), favorite("2"), favorite("3"))
        val profile = likes()
        val vm = viewModel(repoWith(taste = mapOf("28" to listOf(title("taste-28")))), library, profile)
        advanceUntilIdle()
        val before = vm.state.value.forYou
        recommendedSeeds.clear()
        genreRequests.clear()

        profile.state.value = likes("movie:28").state.value
        advanceUntilIdle()

        assertEquals(emptyList(), recommendedSeeds, "a liked-only change re-asks no seed")
        assertEquals(emptyList(), genreRequests, "and asks no taste pick with three seeds")
        assertEquals(before, vm.state.value.forYou)
    }

    @Test
    fun a_failed_taste_request_is_asked_again_on_reconnection_without_a_banner() = runTest {
        var tasteUp = false
        val online = MutableStateFlow(true)
        val repo = FakeRepo(
            discoverResult = { _, page, genreId ->
                if (genreId == null) {
                    Result.success(PagedResult(emptyList(), page, page))
                } else {
                    genreRequests += genreId
                    if (tasteUp) Result.success(PagedResult(listOf(title("taste-28")), 1, 1)) else Result.failure(MetadataError.Offline())
                }
            },
        )
        val vm = SearchViewModel(
            SearchMediaUseCase(repo),
            DiscoverMediaUseCase(repo),
            RecommendationsUseCase(repo),
            FakeSearchCollectionApi(emptyList()),
            FakeTriageApi(),
            FakeMutingApi(),
            DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
            object : ConnectivityMonitor {
                override val isOnline = online
            },
            taste = likes("movie:28"),
        )
        advanceUntilIdle()
        assertEquals(emptyList(), vm.state.value.forYou)
        assertFalse(vm.state.value.discoverSaved)

        tasteUp = true
        online.value = false
        online.value = true
        advanceUntilIdle()

        assertEquals(listOf("taste-28"), vm.state.value.forYou.map { it.id.external })
        assertFalse(vm.state.value.discoverSaved, "a silent retry shows no banner")
        assertNull(vm.state.value.error)
    }
}

/** A profile whose liked items the test sets; a like is recorded but nothing else is asked of it. */
private class FakeTasteProfile(items: List<TasteItem>) : TasteProfileApi {
    val state = MutableStateFlow(items)
    override fun observe(): Flow<List<TasteItem>> = state
    override suspend fun setLiked(item: TasteItem, liked: Boolean): Boolean = true
}
