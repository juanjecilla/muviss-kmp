@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.search.domain.DiscoverCache
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.ForYouAnswer
import com.codingpit.muviss.feature.search.domain.NoDiscoverCache
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.Saved
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.CompletableDeferred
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

    // The For you run's states while a taste request is pending (#406, round 2): a held request, a reconnection while
    // it is held, a failed Refresh inside the TTL, and a stored page during a seeded refresh.

    /**
     * A taste scenario: [answer] decides each genre request in turn (1-based), and [hold], while set, holds every one.
     * It is given to the constructor because the first run starts there.
     */
    @Suppress("LongParameterList") // Each argument is one knob a scenario turns; most keep their default.
    private inner class TasteScenario(
        library: List<CollectionSummary>,
        var hold: CompletableDeferred<Unit>? = null,
        val clock: FakeClock = FakeClock(epochMs = 0L),
        val cache: TasteMemoryCache = TasteMemoryCache(),
        /** The first genre request the [hold] applies to (1-based): earlier requests answer at once. */
        var holdFrom: Int = 1,
        recommendation: (MediaId) -> Result<PagedResult<MediaSummary>> = { id -> Result.success(PagedResult(listOf(title("rec-${id.external}")), 1, 1)) },
        val taste: FakeTasteProfile = likes("movie:28"),
        answer: (Int) -> Result<PagedResult<MediaSummary>>,
    ) {
        val online = MutableStateFlow(true)
        val collection = FakeSearchCollectionApi(library)
        private val repo = FakeRepo(
            discoverResult = { _, page, genreId ->
                if (genreId == null) {
                    Result.success(PagedResult(emptyList(), page, page))
                } else {
                    genreRequests += genreId
                    answer(genreRequests.size)
                }
            },
            recommendationsResult = { id -> recommendation(id) },
            discoverGate = { _, genreId -> if (genreId != null && genreRequests.size + 1 >= holdFrom) hold?.await() },
        )
        val vm = SearchViewModel(
            SearchMediaUseCase(repo),
            DiscoverMediaUseCase(repo),
            RecommendationsUseCase(repo),
            collection,
            FakeTriageApi(),
            FakeMutingApi(),
            DiscoverFeed(repo, cache, clock),
            object : ConnectivityMonitor {
                override val isOnline = online
            },
            taste = taste,
        )

        fun reconnect() {
            online.value = false
            online.value = true
        }
    }

    private fun page(vararg ids: String) = Result.success(PagedResult(ids.map { title(it) }, 1, 1))

    @Test
    fun a_held_taste_request_with_no_seed_and_no_copy_keeps_the_placeholder_until_it_settles() = runTest {
        val gate = CompletableDeferred<Unit>()
        val scenario = TasteScenario(emptyList(), gate) { Result.failure(MetadataError.Offline()) }
        val vm = scenario.vm
        advanceUntilIdle()

        assertTrue(vm.state.value.forYouSkeleton, "the row is a placeholder while its only request is pending")

        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse(vm.state.value.forYouSkeleton, "the settled run ends the placeholder, empty or not")
        assertEquals(emptyList(), vm.state.value.forYou)
    }

    @Test
    fun a_reconnection_while_a_seedless_taste_request_is_held_retries_it_once_when_it_fails() = runTest {
        val gate = CompletableDeferred<Unit>()
        val scenario = TasteScenario(emptyList(), gate) { n -> if (n == 1) Result.failure(MetadataError.Offline()) else page("taste-28") }
        advanceUntilIdle()
        assertEquals(emptyList(), genreRequests, "the first request is held")

        scenario.reconnect()
        scenario.hold = null
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("28", "28"), genreRequests, "the failure after the reconnection is asked once more")
        assertEquals(listOf("taste-28"), scenario.vm.state.value.forYou.map { it.id.external })
        assertFalse(scenario.vm.state.value.discoverSaved, "a silent retry shows no banner")
    }

    @Test
    fun a_failed_refresh_inside_the_ttl_is_asked_again_on_reconnection() = runTest {
        val scenario = TasteScenario(emptyList()) { n ->
            when (n) {
                1 -> page("taste-old")
                2 -> Result.failure(MetadataError.Offline())
                else -> page("taste-new")
            }
        }
        val vm = scenario.vm
        advanceUntilIdle()
        assertEquals(listOf("taste-old"), vm.state.value.forYou.map { it.id.external })

        scenario.clock.advanceTo(DiscoverFeed.TTL_MS / 6)
        vm.refresh()
        advanceUntilIdle()
        assertEquals(2, genreRequests.size, "the Refresh asks the genre inside the TTL")
        assertEquals(listOf("taste-old"), vm.state.value.forYou.map { it.id.external }, "the failed Refresh keeps the stored page")

        scenario.reconnect()
        advanceUntilIdle()

        assertEquals(3, genreRequests.size, "the reconnection asks the failed genre, whatever its copy's age")
        assertEquals(listOf("taste-new"), vm.state.value.forYou.map { it.id.external })
    }

    @Test
    fun a_stored_taste_page_stays_on_screen_while_a_seeded_refresh_asks_for_a_fresh_one() = runTest {
        val gate = CompletableDeferred<Unit>()
        val cache = TasteMemoryCache()
        cache.saveTasteGenre(GenreKey(MediaType.MOVIE, "28"), PagedResult(listOf(title("taste-stored")), 1, 1), 0L, cache.language())
        val scenario = TasteScenario(listOf(favorite("1")), gate, FakeClock(epochMs = DiscoverFeed.TTL_MS + 1), cache) { page("taste-fresh") }
        val vm = scenario.vm
        advanceUntilIdle()

        assertEquals(listOf("rec-1", "taste-stored"), vm.state.value.forYou.map { it.id.external }, "the stored page is not dropped while the fresh one is pending")

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("rec-1", "taste-fresh"), vm.state.value.forYou.map { it.id.external })
    }

    @Test
    fun a_failed_seed_with_no_copy_keeps_the_placeholder_while_the_taste_request_is_held() = runTest {
        val gate = CompletableDeferred<Unit>()
        val scenario = TasteScenario(listOf(favorite("1")), gate, recommendation = { Result.failure(MetadataError.Offline()) }) { page("taste-28") }
        val vm = scenario.vm
        advanceUntilIdle()

        assertTrue(vm.state.value.forYouSkeleton, "an empty list mid-run does not end the placeholder")

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("taste-28"), vm.state.value.forYou.map { it.id.external })
    }

    // The For you run as a table (#406, round 3): each row walks one sequence of inputs, holds and answers, and checks
    // after every step what the row shows, whether it is a placeholder, and how many genre requests were made. The
    // emission and debt rules it walks are the tables in SearchViewModel.emitForYou's KDoc.

    /** One step of a row: [act] on the scenario, then the expected titles, placeholder and genre-request count (null: unchecked). */
    private class Step(
        val label: String,
        val ids: List<String>? = null,
        val skeleton: Boolean? = null,
        val genreRequests: Int? = null,
        val act: TasteScenario.() -> Unit = {},
    )

    /**
     * How a row starts: the library, the liked genres, the clock, and whether the genre requests are held at first, from
     * the [holdFrom]th one on (1-based).
     */
    private class Start(
        val library: List<CollectionSummary>,
        val liked: List<String> = listOf("movie:28"),
        val clockMs: Long = 0L,
        val held: Boolean = false,
        val holdFrom: Int = 1,
    )

    /** A row: how the scenario starts, then its steps, the first of which checks the state right after the first run. */
    private class Row(
        val name: String,
        val start: Start,
        val prepare: suspend TasteMemoryCache.() -> Unit = {},
        val answer: (Int) -> Result<PagedResult<MediaSummary>>,
        val steps: List<Step>,
    )

    private fun notSeed(id: String) = favorite(id).copy(favorite = false)

    private val movie28 = GenreKey(MediaType.MOVIE, "28")

    private fun rows(): List<Row> = listOf(
        Row(
            name = "seedless: a cached title saved while its genre request is held leaves at once",
            start = Start(emptyList(), clockMs = DiscoverFeed.TTL_MS + 1, held = true),
            prepare = { saveTasteGenre(movie28, PagedResult(listOf(title("a")), 1, 1), 0L, language()) },
            answer = { page("a", "c") },
            steps = listOf(
                Step("the stale stored page shows while its request is held", ids = listOf("a"), skeleton = false),
                Step("a is saved (not a seed): pending, empty, still a placeholder", ids = emptyList(), skeleton = true) { collection.library.value = listOf(notSeed("a")) },
                Step("the request settles", ids = listOf("c"), skeleton = false) { release() },
            ),
        ),
        Row(
            name = "one seed whose fresh stored answer is empty keeps the placeholder while the genre is asked",
            start = Start(listOf(favorite("1")), held = true),
            prepare = { saveForYou(listOf(MediaId.tmdbMovie("1")), listOf(ForYouAnswer(MediaId.tmdbMovie("1"), emptyList(), 0L)), language()) },
            answer = { page("taste-28") },
            steps = listOf(
                Step("the empty stored answer is pending, not settled", ids = emptyList(), skeleton = true, genreRequests = 0),
                Step("the genre answers", ids = listOf("taste-28"), skeleton = false, genreRequests = 1) { release() },
            ),
        ),
        Row(
            name = "one seed, nothing stored, no genre liked: the settled answer ends the placeholder",
            start = Start(listOf(favorite("1")), liked = emptyList()),
            answer = { page("never") },
            steps = listOf(Step("settled", ids = listOf("rec-1"), skeleton = false, genreRequests = 0)),
        ),
        Row(
            name = "seedless with nothing liked settles empty and asks nothing",
            start = Start(emptyList(), liked = emptyList()),
            answer = { page("never") },
            steps = listOf(Step("settled empty", ids = emptyList(), skeleton = false, genreRequests = 0)),
        ),
        Row(
            name = "a failed genre skipped by the seed budget stays owed and earns no run until it is eligible again",
            start = Start(listOf(favorite("1"), favorite("2")), clockMs = DiscoverFeed.TTL_MS / 6),
            prepare = { saveTasteGenre(movie28, PagedResult(listOf(title("taste-old")), 1, 1), 0L, language()) },
            answer = { n -> if (n == 1) Result.failure(MetadataError.Offline()) else page("taste-new") },
            steps = listOf(
                Step("the fresh stored page is used, no request", ids = listOf("rec-1", "rec-2", "taste-old"), genreRequests = 0),
                Step("a failed Refresh keeps the stored page and owes the genre", ids = listOf("rec-1", "rec-2", "taste-old"), genreRequests = 1) { vm.refresh() },
                Step("a third seed leaves no room for the genre", ids = listOf("rec-1", "rec-2", "rec-3"), genreRequests = 1) {
                    collection.library.value = listOf(favorite("1"), favorite("2"), favorite("3"))
                },
                Step("a reconnection asks nothing: the genre is not eligible", ids = listOf("rec-1", "rec-2", "rec-3"), genreRequests = 1) { reconnect() },
                Step("back to two seeds, the owed genre is asked whatever its page's age", ids = listOf("rec-1", "rec-2", "taste-new"), genreRequests = 2) {
                    collection.library.value = listOf(favorite("1"), favorite("2"))
                },
            ),
        ),
        Row(
            name = "a genre that fails in a run cancelled by a later genre's pending request is still owed to the replacement",
            // Genre 28 has no copy and fails; genre 35 is held, so the run is still pending when the failure is recorded.
            start = Start(emptyList(), liked = listOf("movie:28", "movie:35"), held = true, holdFrom = 2),
            answer = { n -> if (n == 1) Result.failure(MetadataError.Offline()) else page("taste-28") },
            steps = listOf(
                Step("28 failed, 35 pending: nothing shows yet", ids = emptyList(), skeleton = true, genreRequests = 1),
                // A fresh copy of 28 appears, then 35 is dropped: the replacement would skip 28 unless its failure was kept.
                Step("the replacement keeps 28 owed and asks it, whatever its copy's age", ids = listOf("taste-28"), genreRequests = 2) {
                    hold = null
                    cache.putTaste(movie28, PagedResult(listOf(title("taste-fresh")), 1, 1), 0L)
                    taste.state.value = listOf(TasteItem(TasteKind.GENRE, "movie:28", "movie:28"))
                },
            ),
        ),
        Row(
            name = "a genre that answers in a run cancelled by a later genre's pending request is not asked again by the replacement",
            // Both genres fail first. On reconnection 28 answers (request 3) and 35 is held (request 4, not counted until it answers).
            start = Start(emptyList(), liked = listOf("movie:28", "movie:35"), held = true, holdFrom = 4),
            answer = { n -> if (n <= 2) Result.failure(MetadataError.Offline()) else page("taste-28") },
            steps = listOf(
                Step("28 and 35 fail: the row settles empty", ids = emptyList(), skeleton = false, genreRequests = 2),
                Step("the reconnection: 28 answers, 35 is pending, nothing shows yet", ids = emptyList(), skeleton = true, genreRequests = 3) { reconnect() },
                // 35 is dropped while held: the replacement shows 28's fresh copy and must not ask for 28 again.
                Step("the replacement reads 28's stored page and asks nothing", ids = listOf("taste-28"), skeleton = false, genreRequests = 3) {
                    hold = null
                    taste.state.value = listOf(TasteItem(TasteKind.GENRE, "movie:28", "movie:28"))
                },
            ),
        ),
        Row(
            name = "a failed genre request is retried on reconnection, once it answers no reconnection asks again",
            start = Start(emptyList()),
            answer = { n -> if (n == 1) Result.failure(MetadataError.Offline()) else page("taste-28") },
            steps = listOf(
                Step("the failure settles the row empty", ids = emptyList(), skeleton = false, genreRequests = 1),
                Step("the reconnection pays the debt", ids = listOf("taste-28"), genreRequests = 2) { reconnect() },
                Step("nothing is owed now", ids = listOf("taste-28"), genreRequests = 2) { reconnect() },
            ),
        ),
    )

    private fun TasteScenario.release() {
        val gate = hold
        hold = null
        gate?.complete(Unit)
    }

    @Test
    fun the_for_you_run_table_holds_step_by_step() = runTest {
        for (row in rows()) {
            genreRequests.clear()
            val cache = TasteMemoryCache().apply { row.prepare(this) }
            val scenario = TasteScenario(
                library = row.start.library,
                hold = if (row.start.held) CompletableDeferred() else null,
                holdFrom = row.start.holdFrom,
                clock = FakeClock(epochMs = row.start.clockMs),
                cache = cache,
                taste = likes(*row.start.liked.toTypedArray()),
                answer = row.answer,
            )
            for (step in row.steps) {
                step.act(scenario)
                advanceUntilIdle()
                val state = scenario.vm.state.value
                val at = "${row.name} / ${step.label}"
                step.ids?.let { assertEquals(it, state.forYou.map { t -> t.id.external }, at) }
                step.skeleton?.let { assertEquals(it, state.forYouSkeleton, at) }
                step.genreRequests?.let { assertEquals(it, genreRequests.size, at) }
                assertFalse(state.discoverSaved, "$at: a taste request never raises the banner")
            }
        }
    }
}

/** An in-memory [DiscoverCache] with the taste pages (#406), keyed by language like the real one. */
private class TasteMemoryCache : DiscoverCache {
    private val genres = mutableMapOf<Pair<MediaType, String>, Saved<List<Genre>>>()
    private val pages = mutableMapOf<Triple<MediaType, Int, String>, Saved<PagedResult<MediaSummary>>>()
    private val tastes = mutableMapOf<Pair<GenreKey, String>, Saved<PagedResult<MediaSummary>>>()
    private val forYou = mutableMapOf<Pair<List<MediaId>, String>, List<ForYouAnswer>>()

    override fun language(): String = "en-US"

    override suspend fun genres(type: MediaType, language: String): Saved<List<Genre>>? = genres[type to language]
    override suspend fun saveGenres(type: MediaType, genres: List<Genre>, fetchedAtEpochMs: Long, language: String) {
        this.genres[type to language] = Saved(genres, fetchedAtEpochMs)
    }
    override suspend fun popular(type: MediaType, page: Int, language: String): Saved<PagedResult<MediaSummary>>? = pages[Triple(type, page, language)]
    override suspend fun savePopular(type: MediaType, page: Int, result: PagedResult<MediaSummary>, fetchedAtEpochMs: Long, language: String) {
        pages[Triple(type, page, language)] = Saved(result, fetchedAtEpochMs)
    }
    override suspend fun tasteGenre(genre: GenreKey, language: String): Saved<PagedResult<MediaSummary>>? = tastes[genre to language]
    override suspend fun saveTasteGenre(genre: GenreKey, result: PagedResult<MediaSummary>, fetchedAtEpochMs: Long, language: String) {
        tastes[genre to language] = Saved(result, fetchedAtEpochMs)
    }

    /** Saves a taste page between two runs, where a table step cannot suspend to call [saveTasteGenre]. */
    fun putTaste(genre: GenreKey, result: PagedResult<MediaSummary>, fetchedAtEpochMs: Long) {
        tastes[genre to language()] = Saved(result, fetchedAtEpochMs)
    }
    override suspend fun forYou(seeds: List<MediaId>, language: String): List<ForYouAnswer>? = forYou[seeds to language]
    override suspend fun saveForYou(seeds: List<MediaId>, answers: List<ForYouAnswer>, language: String) {
        forYou[seeds to language] = answers
    }
}

/** A profile whose liked items the test sets; a like is recorded but nothing else is asked of it. */
private class FakeTasteProfile(items: List<TasteItem>) : TasteProfileApi {
    val state = MutableStateFlow(items)
    override fun observe(): Flow<List<TasteItem>> = state
    override suspend fun setLiked(item: TasteItem, liked: Boolean): Boolean = true
}
