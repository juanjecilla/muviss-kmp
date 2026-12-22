@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.progress.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.LibraryPresence
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.domain.CatalogAiredCoverage
import com.codingpit.muviss.feature.progress.domain.CompletionDetector
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogCache
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogSource
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogStore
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
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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

    /** A catalog store whose writes fail, as a full disk or a locked database would. Reads still answer. */
    private class SaveFailsStore(private val inner: EpisodeCatalogStore) : EpisodeCatalogStore {
        override suspend fun load(mediaIds: List<MediaId>): Map<MediaId, List<Season>> = inner.load(mediaIds)
        override suspend fun save(mediaId: MediaId, seasons: List<Season>) = error("catalog write failed")
    }

    /** Inner, so it reads the test's [clock]: one parameter fewer than detekt's LongParameterList allows. */
    private inner class Rig(
        library: StubLibrary,
        source: EpisodeCatalogSource,
        saveFails: Boolean = false,
        erasures: DataEraseFence = DataEraseFence(),
        refresher: WidgetRefresher = NoOpWidgetRefresher,
        status: ((MediaId) -> WatchStatus?)? = null,
    ) {
        val database = inMemoryDatabase()
        val repository = SqlDelightProgressRepository(
            database.episodeProgressQueries,
            database.episodePlayQueries,
            TickImmediate(UnconfinedTestDispatcher()),
            clock,
            refresher,
        )
        val store = SqlDelightEpisodeCatalogStore(database.episodeQueries, TickImmediate(UnconfinedTestDispatcher()), clock)
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), if (saveFails) SaveFailsStore(store) else store, erasures)
        val recordPlay = RecordPlayUseCase(repository, CatalogAiredCoverage(store, clock))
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
                recordPlay = recordPlay,
                clock = clock,
            ),
            detector,
            cache,
        )
    }

    private object NoNetwork : EpisodeCatalogSource {
        override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = Result.failure(IllegalStateException("no network in this test"))
    }

    private suspend fun Rig.playsOf(episodeId: EpisodeId) = repository.observePlays(episodeId).first().size

    /** E1 aired yesterday, E2 airs tomorrow, E3 has no date. */
    private val mixed = Season(
        1,
        "S1",
        listOf(episode(1).copy(airDateEpochDay = today - 1), episode(2).copy(airDateEpochDay = today + 1), episode(3).copy(airDateEpochDay = null)),
    )

    private fun id(number: Int) = EpisodeId(show, 1, number)

    @Test
    fun a_play_of_an_episode_the_catalog_says_has_not_aired_is_refused() = runTest {
        val rig = Rig(StubLibrary(LibraryState.SAVED), NoNetwork)
        rig.store.save(show, listOf(mixed))

        rig.recordPlay(id(2))
        rig.recordPlay(id(3))

        assertEquals(0, rig.playsOf(id(2)), "a future episode")
        assertEquals(0, rig.playsOf(id(3)), "an undated episode")
        assertTrue(rig.repository.observeForMedia(show).first().none { it.seen })
    }

    @Test
    fun a_play_the_catalog_cannot_judge_is_written() = runTest {
        val rig = Rig(StubLibrary(LibraryState.SAVED), NoNetwork)
        val movie = EpisodeId.forMovie(MediaId.tmdbMovie("603"))

        rig.recordPlay(id(2)) // Nothing stored: the catalog is a cache.
        rig.recordPlay(movie)
        rig.store.save(show, listOf(mixed))
        rig.recordPlay(id(1)) // Aired.
        rig.recordPlay(id(9)) // Not in the stored catalog.

        assertEquals(listOf(1, 1, 1, 1), listOf(id(2), movie, id(1), id(9)).map { rig.playsOf(it) })
    }

    @Test
    fun a_rewatch_of_an_unaired_episode_reports_nothing_written() = runTest {
        val rig = Rig(StubLibrary(LibraryState.SAVED), NoNetwork)
        rig.store.save(show, listOf(mixed))

        val result = rig.tick(show, details(listOf(mixed)), LibraryTick.Rewatch(id(2)))

        assertEquals(emptyList(), checkNotNull(result).written)
        assertEquals(0, rig.playsOf(id(2)))
    }

    @Test
    fun a_refused_rewatch_neither_adds_nor_restores_the_title() = runTest {
        for (state in listOf(LibraryState.ABSENT, LibraryState.REMOVED)) {
            val library = StubLibrary(state)
            val rig = Rig(library, NoNetwork)
            rig.store.save(show, listOf(mixed))

            val result = checkNotNull(rig.tick(show, details(listOf(mixed)), LibraryTick.Rewatch(id(2))))

            assertTrue(library.added.isEmpty(), "$state: added")
            assertEquals(0, library.restores, "$state: restored")
            assertEquals(state, library.state)
            assertTrue(!result.addedEntry, "$state: reported as added")
            assertEquals(emptyList(), result.written)
            assertEquals(0, rig.playsOf(id(2)))
        }
    }

    @Test
    fun a_rewatch_that_is_written_still_adds_or_restores_the_title() = runTest {
        val absent = StubLibrary(LibraryState.ABSENT)
        val adding = Rig(absent, NoNetwork)
        adding.store.save(show, listOf(mixed))

        val added = checkNotNull(adding.tick(show, details(listOf(mixed)), LibraryTick.Rewatch(id(1))))

        assertTrue(added.addedEntry)
        assertEquals(listOf(show), absent.added)
        assertEquals(listOf(id(1)), added.written)

        // Already watched, so the stored date that says unaired does not refuse it.
        val removed = StubLibrary(LibraryState.REMOVED)
        val restoring = Rig(removed, NoNetwork)
        restoring.recordPlay(id(3))
        restoring.store.save(show, listOf(mixed))
        clock.advanceBy(1)

        val restored = checkNotNull(restoring.tick(show, null, LibraryTick.Rewatch(id(3))))

        assertTrue(restored.addedEntry)
        assertEquals(1, removed.restores)
        assertEquals(2, restoring.playsOf(id(3)))
    }

    @Test
    fun a_rewatch_the_screen_shows_as_aired_beats_an_older_stored_date() = runTest {
        val rig = Rig(StubLibrary(LibraryState.SAVED), NoNetwork)
        rig.store.save(show, listOf(mixed))

        val result = rig.tick(show, details(listOf(season(3))), LibraryTick.Rewatch(id(3)))

        assertEquals(listOf(id(3)), checkNotNull(result).written)
        assertEquals(1, rig.playsOf(id(3)))
    }

    /** The catalog is a cache, so it can lack an episode the screen shows with a future date or none (#1805). */
    @Test
    fun a_rewatch_the_screen_shows_as_unaired_is_refused_when_nothing_is_stored() = runTest {
        for (state in LibraryState.entries) {
            for (number in listOf(2, 3)) {
                val library = StubLibrary(state)
                val rig = Rig(library, NoNetwork)

                val result = checkNotNull(rig.tick(show, details(listOf(mixed)), LibraryTick.Rewatch(id(number))))

                assertEquals(emptyList(), result.written, "$state: E$number")
                assertEquals(0, rig.playsOf(id(number)), "$state: E$number")
                assertEquals(state, library.state, "$state: E$number")
            }
        }
    }

    @Test
    fun a_rewatch_neither_the_screen_nor_the_catalog_lists_is_written() = runTest {
        val rig = Rig(StubLibrary(LibraryState.SAVED), NoNetwork)

        val result = rig.tick(show, details(listOf(mixed)), LibraryTick.Rewatch(id(9)))

        assertEquals(listOf(id(9)), checkNotNull(result).written)
    }

    @Test
    fun a_rewatch_of_a_watched_episode_the_screen_shows_as_unaired_is_written() = runTest {
        val rig = Rig(StubLibrary(LibraryState.SAVED), NoNetwork)
        rig.recordPlay(id(3))
        clock.advanceBy(1)

        val result = rig.tick(show, details(listOf(mixed)), LibraryTick.Rewatch(id(3)))

        assertEquals(listOf(id(3)), checkNotNull(result).written)
        assertEquals(2, rig.playsOf(id(3)))
    }

    /** Episode Detail sends no show details for a saved show, so a stored date older than the screen's is all there is. */
    @Test
    fun a_rewatch_of_an_episode_already_watched_is_written_whatever_the_stored_date() = runTest {
        val rig = Rig(StubLibrary(LibraryState.SAVED), NoNetwork)
        rig.recordPlay(id(3))
        rig.store.save(show, listOf(mixed))
        clock.advanceBy(1)

        val result = rig.tick(show, null, LibraryTick.Rewatch(id(3)))

        assertEquals(listOf(id(3)), checkNotNull(result).written)
        assertEquals(2, rig.playsOf(id(3)))
    }

    @Test
    fun a_tick_publishes_the_displayed_catalog_to_what_is_next() = runTest {
        val library = StubLibrary(LibraryState.ABSENT)
        val rig = Rig(library, NoNetwork)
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
    fun a_tick_keeps_the_episodes_a_refresh_stored_after_the_screen_loaded() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val rig = Rig(library, NoNetwork)
        // Detail loaded two episodes; a background refresh then stored three.
        rig.store.save(show, listOf(season(3)))
        rig.cache.loadMissing(listOf(show))

        rig.tick(show, details(listOf(season(2))), LibraryTick.Single(EpisodeId(show, 1, 2)))

        assertEquals(listOf(season(3)), rig.store.load(listOf(show))[show], "the older catalog on screen does not drop E3")
        assertEquals(listOf(season(3)), rig.cache.catalogs.value[show], "What's next still reads E3")
    }

    @Test
    fun a_tick_adds_what_the_screen_shows_and_keeps_every_stored_episode_as_stored() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val rig = Rig(library, NoNetwork)
        val storedE2 = episode(2).copy(name = "Stored", airDateEpochDay = today - 1)
        rig.store.save(show, listOf(Season(1, "S1", listOf(episode(1), storedE2))))
        // On screen: an older copy of E2, a new E3, and a season the store does not have yet.
        val shown = listOf(
            season(3),
            Season(2, "S2", listOf(Episode(EpisodeId(show, 2, 1), 2, 1, "S2E1", airDateEpochDay = today - 2))),
        )

        rig.tick(show, details(shown), LibraryTick.Single(EpisodeId(show, 1, 1)))

        val expected = listOf(Season(1, "S1", listOf(episode(1), storedE2, episode(3))), shown[1])
        assertEquals(expected, rig.store.load(listOf(show))[show])
        assertEquals(expected, rig.cache.catalogs.value[show])
    }

    @Test
    fun a_failed_catalog_publish_does_not_discard_the_committed_tick() = runTest {
        val library = StubLibrary(LibraryState.ABSENT)
        val rig = Rig(library, NoNetwork, saveFails = true)
        val tick = EpisodeId(show, 1, 2)

        val result = checkNotNull(rig.tick(show, details(listOf(season(3))), LibraryTick.Single(tick))) { "the committed tick still returns its result" }

        assertTrue(result.addedEntry, "the entry the tick created is reported, so Detail can offer its Undo")
        assertEquals(listOf(tick), result.written)
        assertEquals(listOf(show), library.added)
        assertEquals(setOf(tick), rig.repository.observeForMedia(show).first().filter { it.seen }.map { it.episodeId }.toSet(), "the tick is committed")
    }

    @Test
    fun an_erase_between_the_tick_commit_and_its_publish_does_not_recreate_the_catalog() = runTest {
        val library = StubLibrary(LibraryState.ABSENT)
        val erasures = DataEraseFence()
        // The widget refresh runs after the commit and before the publish, so Delete all data can land in that gap.
        val rig = Rig(library, NoNetwork, erasures = erasures, refresher = WidgetRefresher { erasures.erase { } })

        val result = checkNotNull(rig.tick(show, details(listOf(season(3))), LibraryTick.Single(EpisodeId(show, 1, 2)))) { "the tick committed" }

        assertEquals(listOf(EpisodeId(show, 1, 2)), result.written, "the tick itself committed before the erase")
        assertNull(rig.store.load(listOf(show))[show], "the erase's catalog is not written back once the erase has run")
        assertNull(rig.cache.catalogs.value[show], "and it is not published to the in-memory catalog either")
    }

    @Test
    fun an_absent_title_without_details_is_refused_and_writes_nothing() = runTest {
        val library = StubLibrary(LibraryState.ABSENT)
        val rig = Rig(library, NoNetwork)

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
        val rig = Rig(library, NoNetwork, status = status)
        val completion = async(start = CoroutineStart.UNDISPATCHED) { rig.detector.completions.first() }

        rig.tick(show, details(listOf(one)), LibraryTick.Single(EpisodeId(show, 1, 1)))

        assertEquals(1, library.restores)
        // Bounded: a Completion that never comes fails here, not after the runner's own minute.
        assertEquals(show, withTimeout(TIMEOUT_MS) { completion.await() }.mediaId)
    }

    @Test
    fun the_add_button_adds_or_restores_without_ticking() = runTest {
        val library = StubLibrary(LibraryState.REMOVED)
        val rig = Rig(library, NoNetwork)

        val result = checkNotNull(rig.tick(show, null, LibraryTick.Add))

        assertTrue(result.addedEntry)
        assertTrue(result.written.isEmpty())
        assertEquals(1, library.restores)
        assertTrue(library.added.isEmpty())
    }
}
