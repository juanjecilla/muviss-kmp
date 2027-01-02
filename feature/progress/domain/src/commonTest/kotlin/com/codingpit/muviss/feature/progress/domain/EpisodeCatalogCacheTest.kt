package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class FakeEpisodeCatalogSource : EpisodeCatalogSource {
    val fetchCount = mutableMapOf<MediaId, Int>()
    var seasonsById: Map<MediaId, List<Season>> = emptyMap()

    var failing: Boolean = false

    override suspend fun fetch(mediaId: MediaId): Result<List<Season>> {
        fetchCount[mediaId] = (fetchCount[mediaId] ?: 0) + 1
        return if (failing) Result.failure(IllegalStateException("offline")) else Result.success(seasonsById[mediaId].orEmpty())
    }
}

class EpisodeCatalogCacheTest {

    private val show1 = MediaId.tmdbTv("1")
    private val show2 = MediaId.tmdbTv("2")

    @Test
    fun a_batch_fetched_across_delete_all_data_stores_nothing_after_it() = runTest {
        // One batch of four, erased during each title's fetch in turn. The batch takes its erase count once, before
        // its first request (#1090), so a title asked after the erase is dropped with the rest, not written.
        val shows = (1..4).map { MediaId.tmdbTv("$it") }
        for (erasedDuring in shows) {
            val fence = DataEraseFence()
            val store = InMemoryEpisodeCatalogStore()
            val source = object : EpisodeCatalogSource {
                override suspend fun fetch(mediaId: MediaId): Result<List<Season>> {
                    if (mediaId == erasedDuring) fence.erase {}
                    return Result.success(listOf(Season(1, "Season 1", emptyList())))
                }
            }
            val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, fence)

            cache.loadMissing(shows)

            val kept = shows.takeWhile { it != erasedDuring }.toSet()
            assertEquals(kept, cache.catalogs.value.keys, "titles asked after Delete all data in the same batch are not shown (erase during $erasedDuring)")
            assertEquals(kept, store.load(shows).keys, "nor stored, where they would re-create the deleted rows (erase during $erasedDuring)")
        }
    }

    @Test
    fun a_season_the_refetch_could_not_get_keeps_its_stored_episodes() = runTest {
        val specials = season(show1, 0)
        val second = season(show1, 2)
        val store = InMemoryEpisodeCatalogStore(mapOf(show1 to listOf(specials, season(show1, 1), second)))
        val refetched = season(show1, 1, episodes = 2)
        val source = PartialCatalogSource(FetchedCatalog(listOf(refetched), unavailableSeasons = setOf(0, 2)))
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())

        cache.refresh(listOf(show1))

        val expected = listOf(specials, refetched, second)
        assertEquals(expected, store.stored[show1])
        assertEquals(expected, cache.catalogs.value[show1])
    }

    @Test
    fun a_season_a_complete_refetch_no_longer_has_is_dropped() = runTest {
        val store = InMemoryEpisodeCatalogStore(mapOf(show1 to listOf(season(show1, 1), season(show1, 2))))
        val source = PartialCatalogSource(FetchedCatalog(listOf(season(show1, 1))))
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())

        cache.refresh(listOf(show1))

        assertEquals(listOf(season(show1, 1)), store.stored[show1])
    }

    private fun season(show: MediaId, number: Int, episodes: Int = 1) = Season(
        number = number,
        name = "Season $number",
        episodes = (1..episodes).map { Episode(EpisodeId(show, number, it), number, it, "Episode $it") },
    )

    @Test
    fun loadMissing_fetches_only_ids_not_already_cached() = runTest {
        val source = FakeEpisodeCatalogSource()
        val store = InMemoryEpisodeCatalogStore()
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())

        cache.loadMissing(listOf(show1))
        cache.loadMissing(listOf(show1, show2))

        assertEquals(1, source.fetchCount[show1])
        assertEquals(1, source.fetchCount[show2])
    }

    @Test
    fun loadMissing_populates_the_catalogs_flow() = runTest {
        val source = FakeEpisodeCatalogSource()
        val store = InMemoryEpisodeCatalogStore()
        val seasons = listOf(Season(1, "Season 1", emptyList()))
        source.seasonsById = mapOf(show1 to seasons)
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())

        cache.loadMissing(listOf(show1))

        assertEquals(seasons, cache.catalogs.value[show1])
    }

    @Test
    fun refresh_refetches_every_currently_cached_id_by_default() = runTest {
        val source = FakeEpisodeCatalogSource()
        val store = InMemoryEpisodeCatalogStore()
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())
        cache.loadMissing(listOf(show1, show2))

        cache.refresh()

        assertEquals(2, source.fetchCount[show1])
        assertEquals(2, source.fetchCount[show2])
    }

    @Test
    fun refresh_with_explicit_ids_only_refetches_those() = runTest {
        val source = FakeEpisodeCatalogSource()
        val store = InMemoryEpisodeCatalogStore()
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())
        cache.loadMissing(listOf(show1, show2))

        cache.refresh(listOf(show1))

        assertEquals(2, source.fetchCount[show1])
        assertEquals(1, source.fetchCount[show2])
    }

    @Test
    fun loadMissing_reads_the_store_before_the_network() = runTest {
        val source = FakeEpisodeCatalogSource()
        val seasons = listOf(Season(1, "Season 1", emptyList()))
        val store = InMemoryEpisodeCatalogStore(mapOf(show1 to seasons))
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())

        cache.loadMissing(listOf(show1))

        assertEquals(seasons, cache.catalogs.value[show1])
        assertNull(source.fetchCount[show1])
    }

    @Test
    fun loadMissing_writes_through_what_it_had_to_fetch() = runTest {
        val source = FakeEpisodeCatalogSource()
        val seasons = listOf(Season(1, "Season 1", emptyList()))
        source.seasonsById = mapOf(show1 to seasons)
        val store = InMemoryEpisodeCatalogStore()
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())

        cache.loadMissing(listOf(show1))

        assertEquals(seasons, store.stored[show1])
    }

    @Test
    fun loadMissing_fetches_only_the_ids_the_store_could_not_answer() = runTest {
        val source = FakeEpisodeCatalogSource()
        val store = InMemoryEpisodeCatalogStore(mapOf(show1 to listOf(Season(1, "Season 1", emptyList()))))
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())

        cache.loadMissing(listOf(show1, show2))

        assertNull(source.fetchCount[show1])
        assertEquals(1, source.fetchCount[show2])
    }

    @Test
    fun refresh_overwrites_what_is_stored() = runTest {
        val source = FakeEpisodeCatalogSource()
        val stale = listOf(Season(1, "Season 1", emptyList()))
        val fresh = listOf(Season(1, "Season 1", emptyList()), Season(2, "Season 2", emptyList()))
        source.seasonsById = mapOf(show1 to fresh)
        val store = InMemoryEpisodeCatalogStore(mapOf(show1 to stale))
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())
        cache.loadMissing(listOf(show1))

        cache.refresh(listOf(show1))

        assertEquals(fresh, store.stored[show1])
        assertEquals(fresh, cache.catalogs.value[show1])
    }

    /**
     * A stale catalog names a real episode; an absent one names nothing. A
     * widget that went blank because the network was unavailable would be
     * worse than one naming yesterday's next episode.
     */
    @Test
    fun a_failed_refresh_leaves_the_stored_catalog_alone() = runTest {
        val source = FakeEpisodeCatalogSource()
        val stored = listOf(Season(1, "Season 1", emptyList()))
        val store = InMemoryEpisodeCatalogStore(mapOf(show1 to stored))
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())
        cache.loadMissing(listOf(show1))
        source.failing = true

        cache.refresh(listOf(show1))

        assertEquals(stored, store.stored[show1])
        assertEquals(stored, cache.catalogs.value[show1])
    }
}

class EpisodeCatalogCacheConcurrencyTest {

    @Test
    fun refreshing_a_100_show_library_never_exceeds_the_shared_concurrency() = runTest {
        var inFlight = 0
        var peak = 0
        val source = object : EpisodeCatalogSource {
            override suspend fun fetch(mediaId: MediaId): Result<List<Season>> {
                inFlight++
                peak = maxOf(peak, inFlight)
                kotlinx.coroutines.delay(50)
                inFlight--
                return Result.success(emptyList())
            }
        }
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), InMemoryEpisodeCatalogStore(), DataEraseFence())
        val shows = (1..100).map { MediaId.tmdbTv(it.toString()) }

        cache.refresh(shows)

        assertEquals(com.codingpit.muviss.core.common.concurrency.REFRESH_CONCURRENCY, peak)
        assertEquals(100, cache.catalogs.value.size)
    }

    @Test
    fun one_failing_show_does_not_lose_the_others() = runTest {
        val bad = MediaId.tmdbTv("2")
        val source = object : EpisodeCatalogSource {
            override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = if (mediaId == bad) Result.failure(IllegalStateException("offline")) else Result.success(emptyList())
        }
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), InMemoryEpisodeCatalogStore(), DataEraseFence())

        cache.refresh(listOf(MediaId.tmdbTv("1"), bad, MediaId.tmdbTv("3")))

        assertEquals(setOf(MediaId.tmdbTv("1"), MediaId.tmdbTv("3")), cache.catalogs.value.keys)
    }
}

private class PartialCatalogSource(private val catalog: FetchedCatalog) : EpisodeCatalogSource {
    override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = Result.success(catalog.seasons)
    override suspend fun fetchCatalog(mediaId: MediaId): Result<FetchedCatalog> = Result.success(catalog)
}

/**
 * A store whose next save commits and then reports the caller cancelled, which is what `withContext` does when the
 * caller is cancelled after its block has finished (the real store commits inside `withContext(io)`).
 */
private class CancelAfterCommitStore(private val inner: InMemoryEpisodeCatalogStore) : EpisodeCatalogStore by inner {
    var cancelNextSave = false

    override suspend fun save(mediaId: MediaId, seasons: List<Season>) {
        inner.save(mediaId, seasons)
        if (cancelNextSave) {
            cancelNextSave = false
            throw CancellationException("cancelled after the commit")
        }
    }
}

class EpisodeCatalogCacheCancellationTest {

    private val show1 = MediaId.tmdbTv("1")

    private fun season(number: Int, episodes: Int) = Season(
        number,
        "Season $number",
        (1..episodes).map { Episode(EpisodeId(show1, number, it), number, it, "Episode $it", airDateEpochDay = 1L) },
    )

    /** A refresh whose save commits and is then cancelled must still move the revision, so an older token stops being current. */
    @Test
    fun a_refresh_cancelled_after_its_commit_still_moves_the_revision() = runTest {
        val store = CancelAfterCommitStore(InMemoryEpisodeCatalogStore(mapOf(show1 to listOf(season(1, 2)))))
        val source = FakeEpisodeCatalogSource().apply { seasonsById = mapOf(show1 to listOf(season(1, 3))) }
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(source), store, DataEraseFence())
        val tokenBeforeRefresh = cache.token(show1)
        store.cancelNextSave = true

        try {
            cache.refresh(listOf(show1))
        } catch (_: CancellationException) {
            // The caller was cancelled after the commit; the refresh's write still happened.
        }
        cache.publish(show1, listOf(season(1, 2)), emptySet(), tokenBeforeRefresh)

        assertEquals(listOf(season(1, 3)), store.load(listOf(show1))[show1])
    }

    /** A publish whose save commits and is then cancelled must still move the revision. */
    @Test
    fun a_publish_cancelled_after_its_commit_still_moves_the_revision() = runTest {
        val store = CancelAfterCommitStore(InMemoryEpisodeCatalogStore(mapOf(show1 to listOf(season(1, 2)))))
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(FakeEpisodeCatalogSource()), store, DataEraseFence())
        val tokenBeforePublish = cache.token(show1)
        store.cancelNextSave = true

        try {
            cache.publish(show1, listOf(season(1, 3)), emptySet(), tokenBeforePublish)
        } catch (_: CancellationException) {
            // The caller was cancelled after the commit; the publish's write still happened.
        }
        cache.publish(show1, listOf(season(1, 2)), emptySet(), tokenBeforePublish)

        assertEquals(listOf(season(1, 3)), store.load(listOf(show1))[show1])
    }
}
