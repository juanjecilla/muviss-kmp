@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.progress.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.LibraryPresence
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.domain.CompletionDetector
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogCache
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogSource
import com.codingpit.muviss.feature.progress.domain.FetchEpisodeCatalogUseCase
import com.codingpit.muviss.feature.progress.domain.LibraryTickWrites
import com.codingpit.muviss.feature.progress.domain.MarkAllAiredSeenUseCase
import com.codingpit.muviss.feature.progress.domain.MarkPreviousSeenUseCase
import com.codingpit.muviss.feature.progress.domain.MarkSeasonAiredSeenUseCase
import com.codingpit.muviss.feature.progress.domain.MarkShowAiredSeenUseCase
import com.codingpit.muviss.feature.progress.domain.ProgressBulkMutations
import com.codingpit.muviss.feature.progress.domain.RecordPlayUseCase
import com.codingpit.muviss.feature.progress.domain.SetMovieWatchedUseCase
import com.codingpit.muviss.feature.progress.domain.TickAddingToLibraryUseCase
import com.codingpit.muviss.feature.progress.domain.TitleStatusSource
import com.codingpit.muviss.feature.progress.domain.ToggleEpisodeSeenUseCase
import com.codingpit.muviss.feature.progress.domain.UndoBulkMarkUseCase
import com.codingpit.muviss.feature.progress.domain.UnmarkSeasonsUseCase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TIMEOUT_MS = 5_000L

private class TickImmediate(d: CoroutineDispatcher) : AppDispatchers {
    override val default = d
    override val io = d
}

/** A library that holds one state for the title and records what the tick did to it. */
private class StubLibrary(var state: LibraryState, private val removedJustAfterRead: Boolean = false) : CollectionApi {
    val added = mutableListOf<MediaId>()
    var restores = 0

    /** Answers the state it held when asked; with [removedJustAfterRead], a removal lands right after this answer (#1314). */
    override suspend fun presence(mediaId: MediaId): LibraryPresence {
        val answer = state
        if (removedJustAfterRead && state == LibraryState.SAVED) state = LibraryState.REMOVED
        return LibraryPresence(answer, null)
    }

    override suspend fun add(details: MediaDetails) {
        added += details.summary.id
        state = LibraryState.SAVED
    }

    override suspend fun restore(mediaId: MediaId) {
        restores++
        state = LibraryState.SAVED
    }

    override fun observeMembership(mediaId: MediaId): kotlinx.coroutines.flow.Flow<CollectionMembership?> = error("not used")
    override fun observeSummaries(): kotlinx.coroutines.flow.Flow<List<CollectionSummary>> = error("not used")
    override suspend fun remove(mediaId: MediaId) = error("not used")
    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) = error("not used")
    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = error("not used")
    override suspend fun setRating(mediaId: MediaId, rating: Int?) = error("not used")
    override suspend fun setNote(mediaId: MediaId, note: String?) = error("not used")
    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = error("not used")
    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = error("not used")
    override suspend fun refreshAndFindNewEpisodes(): List<NewEpisodesResult> = error("not used")
}

/**
 * The tick Detail makes on a show (ADR 0037, #1212): what the screen displayed is published to the catalog What's next
 * reads, and an absent title without details is refused (#1183). Over the real repository and the real cache.
 */
class TickAddingToLibraryCatalogTest {

    private val show = MediaId.tmdbTv("1399")
    private val today = 20_000L
    private val clock = FakeClock(today * 86_400_000L)

    private fun episode(number: Int) = Episode(EpisodeId(show, 1, number), 1, number, "E$number", airDateEpochDay = today - 30 + number)
    private fun season(count: Int) = Season(1, "S1", (1..count).map(::episode))
    private fun details(seasons: List<Season>) = MediaDetails(MediaSummary(show, "Show"), seasons = seasons)

    private class Rig(clock: FakeClock, library: StubLibrary, source: EpisodeCatalogSource, status: ((MediaId) -> WatchStatus?)? = null) {
        val database = inMemoryDatabase()
        val repository = SqlDelightProgressRepository(
            database.episodeProgressQueries,
            database.episodePlayQueries,
            TickImmediate(UnconfinedTestDispatcher()),
            clock,
            NoOpWidgetRefresher,
        )
        val store = SqlDelightEpisodeCatalogStore(database.episodeQueries, TickImmediate(UnconfinedTestDispatcher()), clock)
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())
        val detector = CompletionDetector(TitleStatusSource { id -> status?.invoke(id) })
        val tick = TickAddingToLibraryUseCase(
            repository,
            { library },
            LibraryTickWrites(
                toggle = ToggleEpisodeSeenUseCase(repository),
                movie = SetMovieWatchedUseCase(repository),
                bulk = ProgressBulkMutations(
                    MarkSeasonAiredSeenUseCase(repository),
                    MarkShowAiredSeenUseCase(repository),
                    UnmarkSeasonsUseCase(repository),
                    UndoBulkMarkUseCase(repository),
                    MarkPreviousSeenUseCase(repository, clock),
                    MarkAllAiredSeenUseCase(repository),
                ),
                recordPlay = RecordPlayUseCase(repository),
                clock = clock,
            ),
            detector,
            cache,
        )
    }

    private object NoNetwork : EpisodeCatalogSource {
        override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = Result.failure(IllegalStateException("no network in this test"))
    }

    @Test
    fun a_tick_publishes_the_displayed_catalog_to_what_is_next() = runTest {
        val library = StubLibrary(LibraryState.ABSENT)
        val rig = Rig(clock, library, NoNetwork)
        // What's next loaded the show's older catalog first: two episodes.
        rig.store.save(show, listOf(season(2)))
        rig.cache.loadMissing(listOf(show))
        assertEquals(listOf(season(2)), rig.cache.catalogs.value[show])

        // Detail displays three episodes; the tick is on the last of the older two.
        val result = rig.tick(show, details(listOf(season(3))), LibraryTick.Single(EpisodeId(show, 1, 2)))

        assertTrue(checkNotNull(result).addedEntry)
        assertEquals(listOf(season(3)), rig.cache.catalogs.value[show], "What's next reads the catalog the tick displayed")
        assertEquals(listOf(season(3)), rig.store.load(listOf(show))[show], "and so does a cold start")
    }

    @Test
    fun an_absent_title_without_details_is_refused_and_writes_nothing() = runTest {
        val library = StubLibrary(LibraryState.ABSENT)
        val rig = Rig(clock, library, NoNetwork)

        val result = rig.tick(show, null, LibraryTick.Single(EpisodeId(show, 1, 1)))

        assertNull(result)
        assertTrue(library.added.isEmpty())
        assertEquals(0, library.restores)
    }

    /**
     * #1314: the library answers SAVED to the tick's first read, and the removal lands right after it. The status
     * read then sees a removed title (no status), and the transaction restores it. The restore completes the show,
     * so the tick must report it, not judge the title as complete-before because the first read said saved.
     */
    @Test
    fun a_tick_that_restores_a_title_removed_mid_tick_still_reports_completion() = runTest {
        val library = StubLibrary(LibraryState.SAVED, removedJustAfterRead = true)
        val one = Season(1, "S1", listOf(episode(1)))
        // Watched as soon as the one aired episode is seen, through the same status derivation the library uses.
        // A removed title has no status; once the tick has restored and written, the one episode is seen.
        val status = { _: MediaId ->
            if (library.state == LibraryState.REMOVED) {
                null
            } else if (library.restores > 0) {
                WatchStatus.FINISHED
            } else {
                WatchStatus.WATCHING
            }
        }
        val rig = Rig(clock, library, NoNetwork, status)
        val completion = async(start = CoroutineStart.UNDISPATCHED) { rig.detector.completions.first() }

        rig.tick(show, details(listOf(one)), LibraryTick.Single(EpisodeId(show, 1, 1)))

        assertEquals(1, library.restores)
        // Bounded: a Completion that never comes fails here, not after the runner's own minute.
        assertEquals(show, withTimeout(TIMEOUT_MS) { completion.await() }.mediaId)
    }

    @Test
    fun the_add_button_adds_or_restores_without_ticking() = runTest {
        val library = StubLibrary(LibraryState.REMOVED)
        val rig = Rig(clock, library, NoNetwork)

        val result = checkNotNull(rig.tick(show, null, LibraryTick.Add))

        assertTrue(result.addedEntry)
        assertTrue(result.written.isEmpty())
        assertEquals(1, library.restores)
        assertTrue(library.added.isEmpty())
    }
}
