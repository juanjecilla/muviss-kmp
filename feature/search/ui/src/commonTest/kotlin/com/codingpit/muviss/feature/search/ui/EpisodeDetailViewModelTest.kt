@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.core.common.epochMsAtStartOfDay
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.search.domain.EpisodeDetailUseCase
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.WatchProviders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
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
import kotlin.test.assertTrue

internal class FakeEpisodeRepo(private val result: Result<EpisodeDetails>) : SearchRepository {
    override suspend fun search(query: String, page: Int) = Result.success(PagedResult(emptyList<MediaSummary>(), page, page))
    override suspend fun trending() = Result.success(emptyList<MediaSummary>())
    override suspend fun details(id: MediaId) = Result.success(MediaDetails(MediaSummary(id, "t")))
    override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean) = Result.success(PagedResult(emptyList<MediaSummary>(), page, page))
    override suspend fun genres(type: MediaType, fresh: Boolean) = Result.success(emptyList<Genre>())
    override suspend fun watchProviders(id: MediaId) = Result.success(WatchProviders())
    override suspend fun recommendations(id: MediaId, page: Int, fresh: Boolean) = Result.success(PagedResult(emptyList<MediaSummary>(), 1, 1))
    override suspend fun similar(id: MediaId, page: Int, fresh: Boolean) = Result.success(PagedResult(emptyList<MediaSummary>(), 1, 1))
    override suspend fun episodeDetails(episodeId: EpisodeId) = result
}

/**
 * Answers the show's `details`: the n-th request awaits the n-th of [answers], and every request past the last awaits
 * the last. The Episode Detail tests that add a show use it; a test may replace [answers] to change what comes next.
 */
private class FakeShowRepo(var answers: List<CompletableDeferred<Result<MediaDetails>>>) : SearchRepository by FakeEpisodeRepo(Result.failure(MetadataError.NotFound())) {
    private var requests = 0

    override suspend fun details(id: MediaId) = answers[minOf(requests++, answers.lastIndex)].await()

    /** Every later request gets [result]. */
    fun answerFromNowOn(result: Result<MediaDetails>) {
        answers = listOf(CompletableDeferred(result))
        requests = 0
    }
}

class EpisodeDetailViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val show = MediaId.tmdbTv("1399")
    private val gameOfThrones = MediaDetails(MediaSummary(show, "Game of Thrones"))
    private val episodeId = EpisodeId(show, 3, 9)
    private val details = EpisodeDetails(
        episodeId,
        "The Rains of Castamere",
        3,
        9,
        overview = "Robb visits the Twins.",
        // Aired long before any test clock, including the zones whose day is a little before the epoch.
        airDateEpochDay = -3650L,
    )

    private fun viewModel(
        result: Result<EpisodeDetails> = Result.success(details),
        progressApi: FakeProgressApi = FakeProgressApi(),
        clock: AppClock = UtcClock,
        library: FakeCollectionApi = FakeCollectionApi(),
        showAnswers: List<CompletableDeferred<Result<MediaDetails>>> = listOf(CompletableDeferred(Result.success(gameOfThrones))),
    ) = EpisodeDetailViewModel(
        episodeId,
        EpisodeDetailUseCase(FakeEpisodeRepo(result)),
        MediaDetailUseCase(FakeShowRepo(showAnswers)),
        progressApi.over(library),
        library,
        clock,
    )

    private object UtcClock : AppClock {
        override fun nowEpochMs(): Long = 0L
    }

    /** A zone whose offset is [offsetMs] at every instant. */
    private fun zone(offsetMs: Long) = object : AppClock {
        override fun nowEpochMs(): Long = 0L
        override fun utcOffsetMsAt(epochMs: Long): Long = offsetMs
    }

    private val hour = 3_600_000L

    /** The UTC instant at which the civil [day] is at [localHour] in a zone at [offsetMs]. */
    private fun atLocal(day: Triple<Int, Int, Int>, localHour: Long, offsetMs: Long): Long = epochMsAtStartOfDay(epochDayOfCivil(day.first, day.second, day.third)) + localHour * hour - offsetMs

    /** Records one viewing at [watchedAtMs] and returns the play days the screen shows for it. */
    private fun TestScope.playDayAfterWatchingAt(clock: AppClock, watchedAtMs: Long): List<Long> {
        val progressApi = FakeProgressApi().apply { now = watchedAtMs }
        val vm = viewModel(progressApi = progressApi, clock = clock)
        advanceUntilIdle()
        vm.recordRewatch()
        advanceUntilIdle()
        return vm.state.value.playDays
    }

    @Test
    fun it_loads_the_episode() = runTest {
        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(details, vm.state.value.details)
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun a_failure_surfaces_rather_than_showing_an_empty_page() = runTest {
        val vm = viewModel(result = Result.failure(MetadataError.NotFound()))
        advanceUntilIdle()

        assertEquals(MetadataError.NotFound().userMessage, vm.state.value.error.text())
    }

    @Test
    fun a_raw_exception_never_reaches_the_screen() = runTest {
        val vm = viewModel(result = Result.failure(IllegalStateException("Timeout for https://api.themoviedb.org/3/tv/1?api_key=SECRET")))
        advanceUntilIdle()

        assertEquals("Something went wrong", vm.state.value.error.text())
    }

    @Test
    fun it_shows_the_users_own_watch_history() = runTest {
        val progressApi = FakeProgressApi()
        val vm = viewModel(progressApi = progressApi)
        advanceUntilIdle()

        assertEquals(0, vm.state.value.playCount)
        assertFalse(vm.state.value.seen)

        vm.recordRewatch()
        vm.recordRewatch()
        advanceUntilIdle()

        assertEquals(2, vm.state.value.playCount)
        assertTrue(vm.state.value.seen)
    }

    @Test
    fun undoing_the_latest_viewing_keeps_the_ones_before_it() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        vm.recordRewatch()
        vm.recordRewatch()
        advanceUntilIdle()

        vm.undoLatestPlay()
        advanceUntilIdle()

        assertEquals(1, vm.state.value.playCount)
        assertTrue(vm.state.value.seen)
    }

    /**
     * ADR 0037 (owner decision, #1315): "Undo last" takes back the viewing only. A tick that added the show to the library
     * leaves it there, and so does one that restored a removed show.
     */
    @Test
    fun undo_last_after_a_tick_that_added_the_show_leaves_the_show_in_the_library() = runTest {
        val library = FakeCollectionApi()
        val vm = viewModel(library = library)
        advanceUntilIdle()
        vm.recordRewatch()
        advanceUntilIdle()
        assertEquals(listOf(show), library.added)

        vm.undoLatestPlay()
        advanceUntilIdle()

        assertTrue(library.removed.isEmpty(), "the show the tick added stays in the library")
        assertFalse(vm.state.value.seen, "the viewing is what Undo took back")
    }

    @Test
    fun undo_last_after_a_tick_that_restored_the_show_leaves_it_restored() = runTest {
        val library = FakeCollectionApi()
        library.remove(show)
        val vm = viewModel(library = library)
        advanceUntilIdle()
        val removals = library.removed.size
        vm.recordRewatch()
        advanceUntilIdle()
        assertEquals(listOf(show), library.restored)

        vm.undoLatestPlay()
        advanceUntilIdle()

        assertEquals(removals, library.removed.size, "Undo does not remove the show the tick restored")
        assertTrue(library.observeMembership(show).first() != null, "the restored show is still saved")
    }

    @Test
    fun clearing_the_history_forgets_every_viewing() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        vm.recordRewatch()
        vm.recordRewatch()
        vm.recordRewatch()
        advanceUntilIdle()

        vm.clearHistory()
        advanceUntilIdle()

        assertEquals(0, vm.state.value.playCount)
        assertFalse(vm.state.value.seen, "clearing history is what un-watching an episode outright means")
    }

    /**
     * 23:30 on 2 Nov at UTC-5 is 04:30 UTC on 3 Nov. The screen must say 2 Nov, the person's day, not the
     * UTC day the play was stored on (#756).
     */
    @Test
    fun a_late_evening_play_is_dated_by_the_persons_day_not_the_utc_day() = runTest {
        val clock = zone(-5 * hour)
        val watchedAt = atLocal(Triple(2026, 11, 2), localHour = 23, offsetMs = -5 * hour) + 30 * 60_000L

        assertEquals(listOf(epochDayOfCivil(2026, 11, 2)), playDayAfterWatchingAt(clock, watchedAt))
    }

    /** 00:10 on 3 Nov at UTC+2 is 22:10 UTC on 2 Nov: just past local midnight, still the earlier UTC day. */
    @Test
    fun a_play_just_after_local_midnight_is_the_new_day_even_though_utc_is_still_yesterday() = runTest {
        val clock = zone(2 * hour)
        val watchedAt = atLocal(Triple(2026, 11, 3), localHour = 0, offsetMs = 2 * hour) + 10 * 60_000L

        assertEquals(listOf(epochDayOfCivil(2026, 11, 3)), playDayAfterWatchingAt(clock, watchedAt))
    }

    /**
     * Berlin-like, with the change on 29 Mar 2026 at 01:00 UTC. Both plays are on the local day of the change.
     * The one at 00:30 is before the change (+1), the one at 23:30 is after it (+2). Each is read at its own
     * offset, so both land on 29 Mar and neither drifts to 28 or 30 Mar.
     */
    @Test
    fun plays_on_a_dst_change_day_are_dated_at_the_offset_in_force_at_each_play() = runTest {
        val dstChange = epochMsAtStartOfDay(epochDayOfCivil(2026, 3, 29)) + hour
        val berlin = object : AppClock {
            override fun nowEpochMs(): Long = 0L
            override fun utcOffsetMsAt(epochMs: Long): Long = if (epochMs < dstChange) hour else 2 * hour
        }
        val day = Triple(2026, 3, 29)
        val progressApi = FakeProgressApi()
        val vm = viewModel(progressApi = progressApi, clock = berlin)
        advanceUntilIdle()

        progressApi.now = atLocal(day, localHour = 0, offsetMs = hour) + 30 * 60_000L
        vm.recordRewatch()
        progressApi.now = atLocal(day, localHour = 23, offsetMs = 2 * hour)
        vm.recordRewatch()
        advanceUntilIdle()

        val expected = epochDayOfCivil(2026, 3, 29)
        assertEquals(listOf(expected, expected), vm.state.value.playDays)
    }

    @Test
    fun an_unaired_episode_offers_no_mark_watched() = runTest {
        val future = details.copy(airDateEpochDay = epochDayOfCivil(2999, 1, 1))
        val vm = viewModel(result = Result.success(future))
        advanceUntilIdle()

        assertFalse(vm.state.value.aired)
    }

    @Test
    fun an_episode_whose_load_failed_offers_no_tick_even_for_a_saved_show() = runTest {
        val library = FakeCollectionApi().holding(LibraryState.SAVED)
        val progress = FakeProgressApi()
        val vm = viewModel(result = Result.failure(MetadataError.NotFound()), progressApi = progress, library = library)
        advanceUntilIdle()

        assertFalse(vm.state.value.aired, "the air date was never read, so nothing is offered")
        vm.recordRewatch()
        advanceUntilIdle()

        assertEquals(0, vm.state.value.playCount, "a tick is not written for an episode whose air date is unknown")
    }

    @Test
    fun an_absent_show_whose_details_fail_offline_says_so() = runTest {
        val vm = viewModel(showAnswers = listOf(CompletableDeferred(Result.failure(MetadataError.Offline()))))
        advanceUntilIdle()

        assertEquals(false, vm.state.value.canLog)
        assertTrue(vm.state.value.libraryOffline)
        assertFalse(vm.state.value.libraryRefreshing)
    }

    @Test
    fun an_absent_show_whose_details_fail_for_another_reason_is_not_called_offline() = runTest {
        val vm = viewModel(showAnswers = listOf(CompletableDeferred(Result.failure(MetadataError.NotFound()))))
        advanceUntilIdle()

        assertEquals(false, vm.state.value.canLog)
        assertFalse(vm.state.value.libraryOffline, "only a missing connection is named as one")
        assertFalse(vm.state.value.libraryRefreshing)
    }

    @Test
    fun marking_an_unseen_episode_watched_is_one_first_viewing_that_adds_the_show() = runTest {
        val library = FakeCollectionApi()
        val progressApi = FakeProgressApi()
        val vm = viewModel(progressApi = progressApi, library = library)
        advanceUntilIdle()

        vm.recordRewatch()
        advanceUntilIdle()

        assertEquals(listOf(show), library.added, "the show is added, as Detail adds it")
        assertEquals(1, vm.state.value.playCount, "one first viewing, not a tick plus a second play")
        assertTrue(vm.state.value.seen)
    }

    @Test
    fun watching_again_after_the_show_was_removed_restores_it_and_records_one_viewing() = runTest {
        val library = FakeCollectionApi()
        val vm = viewModel(library = library)
        advanceUntilIdle()
        vm.recordRewatch()
        advanceUntilIdle()
        library.remove(show)

        vm.recordRewatch()
        advanceUntilIdle()

        assertEquals(2, vm.state.value.playCount)
        assertEquals(listOf(show), library.added, "the first viewing added the show")
        assertEquals(listOf(show), library.restored, "the second brought the removed row back rather than rebuilding it")
    }

    /** The show's details, as the test holds them: loaded, still loading, or failed. */
    private enum class ShowLoad { LOADED, PENDING, FAILED }

    private suspend fun FakeCollectionApi.holding(state: LibraryState) = apply {
        if (state != LibraryState.ABSENT) add(gameOfThrones)
        if (state == LibraryState.REMOVED) remove(show)
    }

    private data class LogRow(
        val library: LibraryState,
        val load: ShowLoad,
        val canLog: Boolean?,
        val plays: Int,
        val added: Int,
        val restored: Int,
    )

    /**
     * Every library state against every outcome of the show's details: what the screen offers, and what one tap writes.
     * Only an absent show depends on the details; while they load the tick is neither offered nor refused.
     */
    @Test
    fun logging_is_offered_only_once_a_tick_could_be_written() = runTest {
        val table = listOf(
            LogRow(LibraryState.SAVED, ShowLoad.LOADED, canLog = true, plays = 1, added = 0, restored = 0),
            LogRow(LibraryState.SAVED, ShowLoad.PENDING, canLog = true, plays = 1, added = 0, restored = 0),
            LogRow(LibraryState.SAVED, ShowLoad.FAILED, canLog = true, plays = 1, added = 0, restored = 0),
            LogRow(LibraryState.REMOVED, ShowLoad.LOADED, canLog = true, plays = 1, added = 0, restored = 1),
            LogRow(LibraryState.REMOVED, ShowLoad.PENDING, canLog = true, plays = 1, added = 0, restored = 1),
            LogRow(LibraryState.REMOVED, ShowLoad.FAILED, canLog = true, plays = 1, added = 0, restored = 1),
            LogRow(LibraryState.ABSENT, ShowLoad.LOADED, canLog = true, plays = 1, added = 1, restored = 0),
            LogRow(LibraryState.ABSENT, ShowLoad.PENDING, canLog = null, plays = 0, added = 0, restored = 0),
            LogRow(LibraryState.ABSENT, ShowLoad.FAILED, canLog = false, plays = 0, added = 0, restored = 0),
        )
        for (row in table) {
            val library = FakeCollectionApi().holding(row.library)
            val addedBefore = library.added.size
            val answer = when (row.load) {
                ShowLoad.LOADED -> CompletableDeferred(Result.success(gameOfThrones))
                ShowLoad.PENDING -> CompletableDeferred()
                ShowLoad.FAILED -> CompletableDeferred(Result.failure(MetadataError.Offline()))
            }
            val vm = viewModel(library = library, showAnswers = listOf(answer))
            advanceUntilIdle()

            assertEquals(row.canLog, vm.state.value.canLog, "$row: offered")
            vm.recordRewatch()
            advanceUntilIdle()

            assertEquals(row.plays, vm.state.value.playCount, "$row: viewings written")
            assertEquals(row.added, library.added.size - addedBefore, "$row: adds")
            assertEquals(row.restored, library.restored.size, "$row: restores")
            answer.complete(Result.failure(MetadataError.Offline()))
            advanceUntilIdle()
        }
    }

    /**
     * An older library read held on the show's details must not write its stale "absent" over a newer read of the saved
     * show: the refreshes run one at a time. The episode's load reads first and its details request hangs; any later
     * request fails at once, so without the ordering the membership refreshes would finish around the held one.
     */
    @Test
    fun a_stale_absent_read_cannot_take_logging_away_from_a_show_saved_meanwhile() = runTest {
        val library = FakeCollectionApi()
        val held = CompletableDeferred<Result<MediaDetails>>()
        val vm = viewModel(library = library, showAnswers = listOf(held, CompletableDeferred(Result.failure(MetadataError.Offline()))))
        advanceUntilIdle()
        assertTrue(vm.state.value.canLog != true, "the show is absent and its details are not there")

        library.add(gameOfThrones)
        advanceUntilIdle()
        held.complete(Result.failure(MetadataError.Offline()))
        advanceUntilIdle()

        assertEquals(true, vm.state.value.canLog)
    }

    /**
     * A second viewing tapped before the screen has seen the first one's write is still recorded: the tick reads the
     * stored viewings, not the screen's copy, so it is not taken for a first viewing that writes nothing.
     */
    @Test
    fun a_quick_second_viewing_is_recorded_even_before_the_screen_sees_the_first() = runTest {
        val progressApi = FakeProgressApi().apply { playsLive.value = false }
        val vm = viewModel(progressApi = progressApi)
        advanceUntilIdle()

        vm.recordRewatch()
        advanceUntilIdle()
        assertFalse(vm.state.value.seen, "the screen has not seen the first viewing yet")
        vm.recordRewatch()
        advanceUntilIdle()

        assertEquals(2, progressApi.observePlays(episodeId).first().size)
        progressApi.playsLive.value = true
        advanceUntilIdle()
        assertEquals(2, vm.state.value.playCount)
    }

    @Test
    fun an_absent_show_whose_details_fail_to_load_cannot_be_ticked() = runTest {
        val library = FakeCollectionApi()
        val vm = viewModel(library = library, showAnswers = listOf(CompletableDeferred(Result.failure(MetadataError.Offline()))))
        advanceUntilIdle()

        assertEquals(false, vm.state.value.canLog)
        vm.recordRewatch()
        advanceUntilIdle()

        assertEquals(0, vm.state.value.playCount, "a viewing for a title the library does not hold is never written")
        assertEquals(emptyList(), library.added)
    }

    @Test
    fun a_saved_show_can_be_ticked_even_when_its_details_are_offline() = runTest {
        val library = FakeCollectionApi()
        library.add(MediaDetails(MediaSummary(show, "Game of Thrones")))
        val vm = viewModel(library = library, showAnswers = listOf(CompletableDeferred(Result.failure(MetadataError.Offline()))))
        advanceUntilIdle()

        assertEquals(true, vm.state.value.canLog)
        vm.recordRewatch()
        advanceUntilIdle()

        assertEquals(1, vm.state.value.playCount)
    }

    @Test
    fun retrying_the_show_details_enables_the_tick_once_they_load() = runTest {
        val library = FakeCollectionApi()
        val shows = FakeShowRepo(listOf(CompletableDeferred(Result.failure(MetadataError.Offline()))))
        val progressApi = FakeProgressApi()
        val vm = EpisodeDetailViewModel(
            episodeId,
            EpisodeDetailUseCase(FakeEpisodeRepo(Result.success(details))),
            MediaDetailUseCase(shows),
            progressApi.over(library),
            library,
            UtcClock,
        )
        advanceUntilIdle()
        assertEquals(false, vm.state.value.canLog)

        shows.answerFromNowOn(Result.success(gameOfThrones))
        vm.retryLibrary()
        advanceUntilIdle()

        assertEquals(true, vm.state.value.canLog, "a retry that loads the show's details offers the tick again")
        vm.recordRewatch()
        advanceUntilIdle()
        assertEquals(1, vm.state.value.playCount)
    }
}
