package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.concurrency.mapBounded
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Each show's season/episode catalog, shared by every caller that needs one —
 * watch-next, the Upcoming agenda (EPIC 14) and the home-screen widgets
 * (EPIC 22) are simply different views over the same "what episodes does this
 * show have" data, so a show fetched for one is not fetched again for another.
 *
 * Read-through as of EPIC 22: [loadMissing] consults [store] before it
 * consults the network, and anything fetched is written back. Until then this
 * was memory-only and cold on every launch, which meant "next unseen episode"
 * could not be computed without a network round trip — fine for a screen the
 * user just opened, impossible for a widget refreshing with no app running.
 * See ADR 0015.
 *
 * The in-memory [catalogs] flow stays in front of the store rather than being
 * replaced by one: it is what makes a catalog arriving mid-session push
 * itself into an already-composed screen, and it keeps repeat reads off the
 * database entirely.
 */
class EpisodeCatalogCache(
    private val fetchEpisodeCatalog: FetchEpisodeCatalogUseCase,
    private val store: EpisodeCatalogStore,
    // Shared with Delete all data (#1056): a fetch that lands after the erase must not re-create the deleted rows.
    private val erasures: DataEraseFence,
) {

    private val _catalogs = MutableStateFlow<Map<MediaId, List<Season>>>(emptyMap())
    val catalogs: StateFlow<Map<MediaId, List<Season>>> = _catalogs

    /**
     * Makes every id in [mediaIds] available in [catalogs], cheapest source
     * first: already in memory, then stored locally, then fetched. Ids
     * already cached are left untouched.
     */
    suspend fun loadMissing(mediaIds: List<MediaId>) {
        val absent = mediaIds.filterNot { _catalogs.value.containsKey(it) }
        if (absent.isEmpty()) return

        val stored = store.load(absent)
        if (stored.isNotEmpty()) _catalogs.update { it + stored }

        fetchAndStore(absent.filterNot { stored.containsKey(it) })
    }

    /**
     * Re-fetches [mediaIds] (every currently cached id by default) and writes
     * the result back — the pull-to-refresh action, and what the background
     * refresh calls so a widget keeps naming the right episode after new ones
     * air.
     *
     * Returns the fetches that failed, empty when every title refreshed. A
     * failure still never costs a stored catalog (see [fetchAndStore]); the
     * list exists so a pull-to-refresh can say it did not work instead of
     * stopping its spinner as if it had (EPIC 30, #73).
     */
    suspend fun refresh(mediaIds: List<MediaId> = _catalogs.value.keys.toList()): List<Throwable> = fetchAndStore(mediaIds)

    /**
     * The stored catalog of [mediaId], empty when nothing is stored. A tick without a catalog on screen falls back to it
     * (#1125), so it reads the store rather than what might be cached here.
     */
    suspend fun stored(mediaId: MediaId): List<Season> = store.load(listOf(mediaId))[mediaId].orEmpty()

    /** The erase count a publish of a catalog displayed now is requested under. Take it before the displaying write suspends. */
    fun publishRequest(): DataEraseFence.Batch = erasures.batch()

    /**
     * Publishes [seasons] as [mediaId]'s catalog, to the stored copy and to [catalogs] in one step (ADR 0037). A catalog
     * a screen displayed reaches What's next too, so a show What's next already loaded does not keep the older one.
     * Guarded like a fetch: a publish that lands after Delete all data is dropped. [requestedAt] is the count taken
     * before the write that displayed [seasons] began (see [publishRequest]): taking it here, after that write has
     * suspended, would let an erase that ran in between pass the guard with the old catalog.
     *
     * A publish only adds: every stored episode stays as stored, and only the seasons and episodes [seasons] has that
     * the store lacks are added to it. A screen can hold its catalog for as long as it stays open, so a refresh may
     * have stored a newer one since it loaded; replacing that would drop the episodes it added and What's next would
     * name none of them. Changes to an episode already stored wait for the next fetch, which replaces the catalog
     * whole. The read and the save run in one fence write, which every catalog write takes, so no fetch lands between.
     */
    suspend fun publish(mediaId: MediaId, seasons: List<Season>, requestedAt: DataEraseFence.Batch) {
        requestedAt.guardedFetch { seasons }.write {
            val merged = addMissing(stored(mediaId), seasons)
            store.save(mediaId, merged)
            _catalogs.update { it + (mediaId to merged) }
        }
    }

    /** [stored] plus the seasons and episodes of [shown] it lacks, in show order. Never changes or drops a stored one. */
    private fun addMissing(stored: List<Season>, shown: List<Season>): List<Season> {
        val storedByNumber = stored.associateBy { it.number }
        val merged = shown.map { season ->
            val kept = storedByNumber[season.number] ?: return@map season
            val storedIds = kept.episodes.mapTo(HashSet()) { it.id }
            kept.copy(episodes = (kept.episodes + season.episodes.filterNot { it.id in storedIds }).sortedBy { it.episodeNumber })
        }
        val shownNumbers = shown.mapTo(HashSet()) { it.number }
        return (merged + stored.filterNot { it.number in shownNumbers }).sortedBy { it.number }
    }

    /**
     * [fetched] replaces the stored catalog wholesale, except that a season the source could not serve keeps its
     * stored episodes (ADR 0015). Runs inside the fence write, so no other catalog write lands between read and save.
     */
    private suspend fun keepingUnavailable(mediaId: MediaId, fetched: FetchedCatalog): List<Season> {
        if (fetched.unavailableSeasons.isEmpty()) return fetched.seasons
        val kept = stored(mediaId).filter { it.number in fetched.unavailableSeasons }
        return (fetched.seasons + kept).sortedBy { it.number }
    }

    /**
     * Titles are fetched a few at a time (`REFRESH_CONCURRENCY`), as the library
     * refresh does, rather than one after another.
     *
     * A failed fetch leaves both the store and [catalogs] as they were: a
     * stale catalog names a real episode, an absent one names nothing, so
     * losing what is stored because the network was unavailable is strictly
     * worse than keeping it.
     */
    private suspend fun fetchAndStore(mediaIds: List<MediaId>): List<Throwable> {
        // Taken once, before the first title is asked: every answer in this batch is written against it (#1056, #1090).
        val batch = erasures.batch()
        return mediaIds.mapBounded { id ->
            val fetched = batch.guardedFetch { fetchEpisodeCatalog(id) }
            fetched.value.onSuccess { catalog ->
                fetched.write {
                    val seasons = keepingUnavailable(id, catalog)
                    store.save(id, seasons)
                    _catalogs.update { it + (id to seasons) }
                }
            }.exceptionOrNull()
        }.filterNotNull()
    }
}
