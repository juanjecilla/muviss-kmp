@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.triage.data

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.collection.data.SqlDelightCollectionRepository
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.data.SqlDelightEpisodeCatalogStore
import com.codingpit.muviss.feature.progress.data.SqlDelightProgressRepository
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogCache
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogSource
import com.codingpit.muviss.feature.progress.domain.FetchEpisodeCatalogUseCase
import com.codingpit.muviss.feature.triage.api.TriageVerdict
import com.codingpit.muviss.feature.triage.domain.DeckCursor
import com.codingpit.muviss.feature.triage.domain.DeckFilter
import com.codingpit.muviss.feature.triage.domain.DeckLoader
import com.codingpit.muviss.feature.triage.domain.DeckSource
import com.codingpit.muviss.feature.triage.domain.LoadDeckUseCase
import com.codingpit.muviss.feature.triage.domain.RecordDecisionUseCase
import com.codingpit.muviss.feature.triage.domain.TriageSnoozeRepository
import com.codingpit.muviss.feature.triage.domain.UndoDecisionUseCase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The whole flow, at the data layer, over one shared in-memory database:
 * a verdict → a decision row → a collection snapshot → episode ticks → the
 * *derived* `WatchStatus` the Library and Progress screens read.
 *
 * Modelled on collection's own `ProgressCollectionStatusIntegrationTest`, and
 * for the same reason: the promise triage makes ("caught up" really means
 * caught up) only holds if three slices agree, and nothing that mocks one of
 * them can prove it.
 */
class TriageCollectionProgressIntegrationTest {

    private lateinit var database: MuvissDatabase
    private lateinit var triageRepository: SqlDelightTriageDecisionRepository
    private lateinit var snoozeRepository: TriageSnoozeRepository
    private lateinit var deckClock: AppClock
    private lateinit var collectionApi: RealCollectionApi
    private lateinit var progressApi: RealProgressApi
    private lateinit var detailsSource: CountingDetailsSource
    private lateinit var record: RecordDecisionUseCase

    private val ongoing = showDetails(id = "1399", airedCount = 40, unairedCount = 10, productionStatus = ProductionStatus.RETURNING)
    private val ended = showDetails(id = "1396", airedCount = 40, productionStatus = ProductionStatus.ENDED)
    private val withSpecial = showDetails(id = "1400", airedCount = 5, includeUndatedSpecial = true)
    private val film = movieDetails()

    @BeforeTest
    fun setUp() {
        database = inMemoryDatabase()

        val dispatchers = ImmediateDispatchers(UnconfinedTestDispatcher())
        val clock = FakeClock(NOW_EPOCH_MS)

        val progressRepository = SqlDelightProgressRepository(database.episodeProgressQueries, database.episodePlayQueries, dispatchers, clock, NoOpWidgetRefresher)
        progressApi = RealProgressApi(progressRepository)
        collectionApi = RealCollectionApi(
            SqlDelightCollectionRepository(database.collectionEntryQueries, dispatchers, clock),
        )
        triageRepository = SqlDelightTriageDecisionRepository(database.triageDecisionQueries, dispatchers, clock)
        snoozeRepository = SqlDelightTriageSnoozeRepository(database.triageSnoozeQueries, dispatchers, clock)
        deckClock = clock
        detailsSource = CountingDetailsSource(
            listOf(ongoing, ended, withSpecial, film).associateBy { it.id },
        )
        record = RecordDecisionUseCase(triageRepository, collectionApi, progressApi, detailsSource, clock)
    }

    private companion object {
        const val ONE_DAY_MS = 86_400_000L
    }

    private suspend fun statusOf(details: MediaDetails): WatchStatus? = collectionApi.observeSummaries().first().firstOrNull { it.mediaId == details.id }?.status

    @Test
    fun `caught up on an ended show ticks every aired episode and derives Finished`() = runTest {
        record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        assertEquals(1, database.triageDecisionQueries.selectAll().executeAsList().size)
        assertEquals(1, database.collectionEntryQueries.selectAll().executeAsList().size)
        assertEquals(40, database.episodeProgressQueries.selectForMedia(ended.id.toString()).executeAsList().count { it.seen })
        assertEquals(WatchStatus.FINISHED, statusOf(ended))
    }

    @Test
    fun `caught up on an ongoing show derives Watched, not Finished`() = runTest {
        record(ongoing.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        // Exactly the 40 aired episodes — never the 10 that haven't aired.
        assertEquals(40, database.episodeProgressQueries.selectForMedia(ongoing.id.toString()).executeAsList().count { it.seen })
        assertEquals(WatchStatus.WATCHED, statusOf(ongoing))
    }

    @Test
    fun `caught up never ticks an undated special, so status derivation cannot blow up`() = runTest {
        // The regression this guards: WatchProgress requires seen <= aired and
        // throws otherwise, so ticking a special with no air date would make
        // reading the library's own status crash.
        record(withSpecial.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        val ticked = database.episodeProgressQueries.selectForMedia(withSpecial.id.toString()).executeAsList()
        assertEquals(5, ticked.count { it.seen })
        assertTrue(ticked.none { it.seasonNumber == 0L && it.seen })
        assertEquals(WatchStatus.WATCHED, statusOf(withSpecial))
    }

    // #1446: the catalog reaches the store, not only the ticks. Without it the seen count cannot include the special (#1273).
    @Test
    fun `caught up on a show with a counted special stores the catalog it fetched`() = runTest {
        val id = MediaId.tmdbTv("1401")
        val special = Episode(EpisodeId(id, 0, 1), 0, 1, "Behind the scenes", airDateEpochDay = TODAY_EPOCH_DAY - 1)
        val details = showDetails(id = "1401", airedCount = 3).let { it.copy(seasons = listOf(Season(0, "Specials", listOf(special))) + it.seasons) }
        val dispatchers = ImmediateDispatchers(UnconfinedTestDispatcher(testScheduler))
        val clock = FakeClock(NOW_EPOCH_MS)
        val store = SqlDelightEpisodeCatalogStore(database.episodeQueries, dispatchers, clock)
        val noFetch = object : EpisodeCatalogSource {
            override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = error("a verdict publishes what it already fetched")
        }
        val catalog = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(noFetch), store, DataEraseFence())
        val progress = RealProgressApi(
            SqlDelightProgressRepository(database.episodeProgressQueries, database.episodePlayQueries, dispatchers, clock, NoOpWidgetRefresher),
            catalog,
        )
        val verdict = RecordDecisionUseCase(triageRepository, collectionApi, progress, CountingDetailsSource(mapOf(id to details)), clock, countSpecials = flowOf(true))

        verdict(details.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        assertTrue(database.episodeProgressQueries.selectForMedia(id.toString()).executeAsList().single { it.episodeId == special.id.toString() }.seen)
        assertEquals(details.seasons, store.load(listOf(id))[id])
    }

    // #1781: a season that answered 404 when the verdict fetched keeps its stored episodes (ADR 0015); the rest is replaced.
    @Test
    fun `caught up keeps the stored episodes of a season the source could not serve`() = runTest {
        val id = MediaId.tmdbTv("1402")
        fun season(number: Int) = Season(number, "S$number", listOf(Episode(EpisodeId(id, number, 1), number, 1, "S${number}E1", airDateEpochDay = TODAY_EPOCH_DAY - 1)))
        val details = showDetails(id = "1402", airedCount = 3).copy(unavailableSeasons = setOf(2))
        val dispatchers = ImmediateDispatchers(UnconfinedTestDispatcher(testScheduler))
        val clock = FakeClock(NOW_EPOCH_MS)
        val store = SqlDelightEpisodeCatalogStore(database.episodeQueries, dispatchers, clock)
        store.save(id, listOf(season(1), season(2), season(3)))
        val noFetch = object : EpisodeCatalogSource {
            override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = error("a verdict publishes what it already fetched")
        }
        val catalog = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(noFetch), store, DataEraseFence())
        val progress = RealProgressApi(
            SqlDelightProgressRepository(database.episodeProgressQueries, database.episodePlayQueries, dispatchers, clock, NoOpWidgetRefresher),
            catalog,
        )
        val verdict = RecordDecisionUseCase(triageRepository, collectionApi, progress, CountingDetailsSource(mapOf(id to details)), clock, countSpecials = flowOf(true))

        verdict(details.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        val expected = details.seasons + season(2)
        assertEquals(expected, store.load(listOf(id))[id], "S1 replaced, S2 kept through its 404, S3 dropped")
        assertEquals(expected, catalog.catalogs.value[id])
    }

    // #1781: the library counts a season that answered 404 from the stored catalog, so the ticks must cover it too.
    @Test
    fun `caught up ticks the stored aired episodes of a season the source could not serve`() = runTest {
        val id = MediaId.tmdbTv("1403")
        val details = showDetails(id = "1403", airedCount = 3, productionStatus = ProductionStatus.RETURNING).copy(unavailableSeasons = setOf(2))
        val verdict = verdictOverStoredSeason(id, details, UnconfinedTestDispatcher(testScheduler))

        verdict(details.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        assertEquals(WatchStatus.WATCHED, statusOf(details))
        val seen = seenIds(id)
        assertTrue(EpisodeId(id, 2, 1).toString() in seen, "the stored aired episode is ticked")
        assertTrue(EpisodeId(id, 2, 2).toString() !in seen, "the stored unaired episode is not")
        assertEquals(4, seen.size)
    }

    // #1781: with season 1 out, the first aired episode is the stored S1E1, not the first of the season that did load.
    @Test
    fun `watching ticks the stored first episode when the source could not serve season 1`() = runTest {
        val id = MediaId.tmdbTv("1404")
        val served = Season(2, "S2", listOf(Episode(EpisodeId(id, 2, 1), 2, 1, "S2E1", airDateEpochDay = TODAY_EPOCH_DAY - 1)))
        val details = showDetails(id = "1404", airedCount = 1).copy(seasons = listOf(served), unavailableSeasons = setOf(1))
        val verdict = verdictOverStoredSeason(id, details, UnconfinedTestDispatcher(testScheduler), number = 1)

        verdict(details.summary, TriageVerdict.WATCHING).getOrThrow()

        assertEquals(listOf(EpisodeId(id, 1, 1).toString()), seenIds(id))
        assertEquals(WatchStatus.WATCHING, statusOf(details))
    }

    private fun seenIds(id: MediaId): List<String> = database.episodeProgressQueries.selectForMedia(id.toString()).executeAsList().filter { it.seen }.map { it.episodeId }

    /** The verdict over a real stored catalog that holds season [number]: one aired episode and one unaired. */
    private suspend fun verdictOverStoredSeason(id: MediaId, details: MediaDetails, dispatcher: TestDispatcher, number: Int = 2): RecordDecisionUseCase {
        val dispatchers = ImmediateDispatchers(dispatcher)
        val clock = FakeClock(NOW_EPOCH_MS)
        val store = SqlDelightEpisodeCatalogStore(database.episodeQueries, dispatchers, clock)
        fun episode(n: Int, airDate: Long) = Episode(EpisodeId(id, number, n), number, n, "S${number}E$n", airDateEpochDay = airDate)
        store.save(id, listOf(Season(number, "S$number", listOf(episode(1, TODAY_EPOCH_DAY - 1), episode(2, TODAY_EPOCH_DAY + 7)))))
        val noFetch = object : EpisodeCatalogSource {
            override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = error("a verdict publishes what it already fetched")
        }
        val progress = RealProgressApi(
            SqlDelightProgressRepository(database.episodeProgressQueries, database.episodePlayQueries, dispatchers, clock, NoOpWidgetRefresher),
            EpisodeCatalogCache(FetchEpisodeCatalogUseCase(noFetch), store, DataEraseFence()),
        )
        return RecordDecisionUseCase(triageRepository, collectionApi, progress, CountingDetailsSource(mapOf(id to details)), clock)
    }

    @Test
    fun `watching ticks one episode and derives Watching`() = runTest {
        record(ongoing.summary, TriageVerdict.WATCHING).getOrThrow()

        assertEquals(1, database.episodeProgressQueries.selectForMedia(ongoing.id.toString()).executeAsList().count { it.seen })
        assertEquals(WatchStatus.WATCHING, statusOf(ongoing))
    }

    @Test
    fun `later saves the title unticked and derives NotStarted`() = runTest {
        record(ongoing.summary, TriageVerdict.LATER).getOrThrow()

        assertEquals(0, database.episodeProgressQueries.selectForMedia(ongoing.id.toString()).executeAsList().count { it.seen })
        assertEquals(WatchStatus.NOT_STARTED, statusOf(ongoing))
    }

    @Test
    fun `undo of a watching verdict on a listed title takes back only its viewing and keeps a later rewatch`() = runTest {
        // The title is listed before the verdict, so undo must not remove the entry; only the viewing is the verdict's.
        collectionApi.add(ongoing)
        record(ongoing.summary, TriageVerdict.WATCHING).getOrThrow()
        val episode = EpisodeId(ongoing.id, seasonNumber = 1, episodeNumber = 1)
        val verdictViewing = EpisodePlay.idOf(episode, NOW_EPOCH_MS)
        // The person rewatches the same episode a day later, from Detail, through the real rewatch path.
        val rewatchAt = NOW_EPOCH_MS + ONE_DAY_MS
        (deckClock as FakeClock).epochMs = rewatchAt
        progressApi.recordPlay(episode)

        UndoDecisionUseCase(triageRepository, collectionApi, progressApi)(ongoing.id, TriageVerdict.WATCHING)

        // Live viewings are the rewatch alone (selectForEpisode filters deleted rows).
        assertEquals(listOf(rewatchAt), database.episodePlayQueries.selectForEpisode(episode.toString()).executeAsList().map { it.watchedAtEpochMs })
        // The verdict's viewing is tombstoned, not hard-deleted, so the removal syncs.
        assertTrue(database.episodePlayQueries.selectById(verdictViewing).executeAsOne().deleted)
        // The episode keeps its seen flag because the rewatch is still a viewing of it.
        assertTrue(database.episodeProgressQueries.selectForMedia(ongoing.id.toString()).executeAsList().single { it.episodeId == episode.toString() }.seen)
        assertTrue(database.collectionEntryQueries.selectById(ongoing.id.toString()).executeAsOne().deleted.not(), "the listed title stays")
    }

    @Test
    fun `caught up on a movie derives Watched via the synthetic movie tick`() = runTest {
        record(film.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        assertEquals(WatchStatus.WATCHED, statusOf(film))
    }

    @Test
    fun `skip records a decision and puts nothing in the collection`() = runTest {
        record(ended.summary, TriageVerdict.SKIP).getOrThrow()

        assertEquals(1, database.triageDecisionQueries.selectAll().executeAsList().size)
        assertEquals(emptyList(), database.collectionEntryQueries.selectAll().executeAsList())
        assertEquals(0, detailsSource.fetchCalls)
    }

    @Test
    fun `a decision survives removing the title from the collection`() = runTest {
        record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        collectionApi.remove(ended.id)

        // The point of ADR 0010: tidying the library does not put a title back
        // into the deck. The decision outlives the collection entry.
        assertEquals(setOf(ended.id), triageRepository.observeDecidedIds().first())
        assertNull(statusOf(ended))
    }

    @Test
    fun `undo reverses the save and the ticks so the title is deck-eligible again`() = runTest {
        record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow()

        UndoDecisionUseCase(triageRepository, collectionApi, progressApi)(ended.id, TriageVerdict.CAUGHT_UP)

        assertEquals(emptySet(), triageRepository.observeDecidedIds().first())
        assertNull(statusOf(ended))
        // Ticks are cleared, not left behind marking a show nobody watched.
        assertEquals(0, database.episodeProgressQueries.selectForMedia(ended.id.toString()).executeAsList().count { it.seen })
    }

    @Test
    fun `an entry added while the deck was open keeps its ticks through undo`() = runTest {
        // Added from Detail after the card was shown, with an episode ticked there.
        collectionApi.add(ongoing)
        progressApi.setEpisodeSeen(EpisodeId(ongoing.id, 1, 1), seen = true)

        record(ongoing.summary, TriageVerdict.WATCHING).getOrThrow()
        UndoDecisionUseCase(triageRepository, collectionApi, progressApi)(ongoing.id, TriageVerdict.WATCHING)

        // The person's entry and their own tick are not the verdict's to take back.
        assertTrue(statusOf(ongoing) != null)
        val seen = database.episodeProgressQueries.selectForMedia(ongoing.id.toString()).executeAsList()
            .filter { it.seen }
            .map { it.episodeId }
        assertTrue(EpisodeId(ongoing.id, 1, 1).toString() in seen, "the person's own tick must survive undo")
    }

    @Test
    fun `the deck excludes both decided titles and pre-existing collection members`() = runTest {
        // A title saved from search long before triage existed: no decision
        // row, but it must never be offered.
        collectionApi.add(film)
        record(ended.summary, TriageVerdict.SKIP).getOrThrow()

        val source = FixedDeckSource(listOf(film.summary, ended.summary, ongoing.summary))
        val loadDeck = LoadDeckUseCase(DeckLoader(source), triageRepository, snoozeRepository, collectionApi, deckClock)

        val batch = loadDeck(DeckFilter(type = MediaType.TV), DeckCursor()).getOrThrow()

        assertEquals(listOf(ongoing.id), batch.cards.map { it.id })
    }

    @Test
    fun `a restored skip comes back around in the deck`() = runTest {
        record(ended.summary, TriageVerdict.SKIP).getOrThrow()
        triageRepository.restore(ended.id)

        val loadDeck = LoadDeckUseCase(DeckLoader(FixedDeckSource(listOf(ended.summary))), triageRepository, snoozeRepository, collectionApi, deckClock)

        assertEquals(listOf(ended.id), loadDeck(DeckFilter(type = MediaType.TV), DeckCursor()).getOrThrow().cards.map { it.id })
    }

    @Test
    fun `a failed commit still blocks the title from reappearing`() = runTest {
        val offline = CountingDetailsSource(emptyMap())
        val recordOffline = RecordDecisionUseCase(triageRepository, collectionApi, progressApi, offline, FakeClock(NOW_EPOCH_MS))

        assertTrue(recordOffline(ongoing.summary, TriageVerdict.LATER).isFailure)

        assertEquals(setOf(ongoing.id), triageRepository.observeDecidedIds().first())
        assertEquals(listOf(ongoing.id), triageRepository.unresolved().map { it.mediaId })
        assertEquals(emptyList(), database.collectionEntryQueries.selectAll().executeAsList())
    }
}

/** Hands back one page of whatever it was given, for both media types. */
private class FixedDeckSource(private val items: List<MediaSummary>) : DeckSource {
    override suspend fun page(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>): Result<PagedResult<MediaSummary>> = Result.success(PagedResult(items.filter { it.type == type }, page = 1, totalPages = 1))

    override suspend fun genres(type: MediaType): Result<List<Genre>> = Result.success(emptyList())
}
