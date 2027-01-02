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

    /**
     * #1409: a tick whose details were loaded after the last catalog write replaces the stored catalog, so an episode the
     * store has undated shows its air date, and What's next stops treating it as unaired.
     */
    @Test
    fun a_tick_with_details_loaded_after_the_last_catalog_write_corrects_a_stored_episode() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val rig = Rig(library, NoNetwork)
        val undated = episode(1).copy(airDateEpochDay = null)
        rig.store.save(show, listOf(Season(1, "S1", listOf(undated, episode(2)))))
        val token = rig.tick.catalogToken(show)

        rig.tick(show, details(listOf(season(2))), LibraryTick.Single(EpisodeId(show, 1, 2)), token)

        assertEquals(listOf(season(2)), rig.store.load(listOf(show))[show], "the dated episode replaces the undated one stored before the screen loaded")
        assertEquals(listOf(season(2)), rig.cache.catalogs.value[show])
    }

    /** #1409: a catalog a refresh stored after the screen loaded is not replaced by the older one on screen. */
    @Test
    fun a_tick_with_details_loaded_before_a_refresh_keeps_every_episode_the_refresh_stored() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val refreshed = object : EpisodeCatalogSource {
            override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = Result.success(listOf(season(3)))
        }
        val rig = Rig(library, refreshed)
        val token = rig.tick.catalogToken(show)
        rig.cache.refresh(listOf(show))

        rig.tick(show, details(listOf(season(2))), LibraryTick.Single(EpisodeId(show, 1, 2)), token)

        assertEquals(listOf(season(3)), rig.store.load(listOf(show))[show], "E3, stored by the refresh, survives the older catalog on screen")
        assertEquals(listOf(season(3)), rig.cache.catalogs.value[show])
    }

    /** #1408: details loaded before Delete all data must not publish a catalog after it, even when the tick starts after. */
    @Test
    fun a_tick_with_details_loaded_before_delete_all_data_publishes_nothing_after_it() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val erasures = DataEraseFence()
        val rig = Rig(library, NoNetwork, erasures = erasures)
        val token = rig.tick.catalogToken(show)
        erasures.erase { }

        rig.tick(show, details(listOf(season(3))), LibraryTick.Single(EpisodeId(show, 1, 2)), token)

        assertNull(rig.store.load(listOf(show))[show], "the erase's rows stay absent: the catalog was loaded before the erase")
        assertNull(rig.cache.catalogs.value[show])
    }

    /**
     * #1781: the replace under a current token keeps the stored episodes of a season that answered 404 when the screen
     * loaded (ADR 0015). It is still a replace: a stored episode is corrected, and a season the show no longer lists goes.
     */
    @Test
    fun a_tick_that_replaces_the_catalog_keeps_a_season_the_source_could_not_serve() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val rig = Rig(library, NoNetwork)
        val undated = episode(1).copy(airDateEpochDay = null)
        val unavailable = otherSeason(2)
        rig.store.save(show, listOf(Season(1, "S1", listOf(undated, episode(2))), unavailable, otherSeason(3)))
        val token = rig.tick.catalogToken(show)

        rig.tick(show, details(listOf(season(2))).copy(unavailableSeasons = setOf(2)), LibraryTick.Single(EpisodeId(show, 1, 2)), token)

        val expected = listOf(season(2), unavailable)
        assertEquals(expected, rig.store.load(listOf(show))[show], "S1 corrected, S2 kept through its 404, S3 dropped")
        assertEquals(expected, rig.cache.catalogs.value[show])
    }

    /** Details filled from the stored catalog list a season as shown and as unavailable; it is published once, as shown. */
    @Test
    fun a_season_both_shown_and_unavailable_is_published_once() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val rig = Rig(library, NoNetwork)
        rig.store.save(show, listOf(season(2), otherSeason(2)))
        val token = rig.tick.catalogToken(show)
        val shown = listOf(season(2), otherSeason(2))

        rig.tick(show, details(shown).copy(unavailableSeasons = setOf(2)), LibraryTick.Single(EpisodeId(show, 1, 2)), token)

        assertEquals(shown, rig.cache.catalogs.value[show])
        assertEquals(shown, rig.store.load(listOf(show))[show])
    }

    /**
     * #1426 review: TMDB lists only S1 and answers 404 for it, so the load succeeds with no seasons and S1 unavailable.
     * The tick still publishes: S2, delisted since the store was written, goes, and S1 keeps its stored copy through its 404.
     */
    @Test
    fun a_tick_whose_every_listed_season_is_unavailable_still_drops_a_delisted_season() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val rig = Rig(library, NoNetwork)
        val storedS1 = season(2)
        rig.store.save(show, listOf(storedS1, otherSeason(2)))
        val token = rig.tick.catalogToken(show)

        rig.tick(show, details(emptyList()).copy(unavailableSeasons = setOf(1)), LibraryTick.Single(EpisodeId(show, 1, 2)), token)

        assertEquals(listOf(storedS1), rig.store.load(listOf(show))[show], "S2 is delisted and goes; S1 keeps its stored copy through its 404")
        assertEquals(listOf(storedS1), rig.cache.catalogs.value[show])
    }

    /**
     * #1426 review: an empty season list with nothing unavailable is what a failed stored-catalog read looks like. It must
     * not publish under a current token, which would replace the stored catalog with nothing.
     */
    @Test
    fun a_tick_that_lists_no_season_and_names_none_unavailable_publishes_nothing() = runTest {
        val library = StubLibrary(LibraryState.SAVED)
        val rig = Rig(library, NoNetwork)
        val stored = listOf(season(2), otherSeason(2))
        rig.store.save(show, stored)
        val token = rig.tick.catalogToken(show)

        rig.tick(show, details(emptyList()), LibraryTick.Single(EpisodeId(show, 1, 2)), token)

        assertEquals(stored, rig.store.load(listOf(show))[show], "the stored catalog stands when the details carry no seasons at all")
    }

    private fun otherSeason(number: Int) = Season(number, "S$number", listOf(Episode(EpisodeId(show, number, 1), number, 1, "S${number}E1", airDateEpochDay = today - 2)))
}
