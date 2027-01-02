package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.concurrency.mapBounded
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.feature.progress.api.CatalogToken
import com.codingpit.muviss.feature.progress.api.UNKNOWN_REVISION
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

    /** How many catalog writes each title has had in this process; a [CatalogToken] is current while its count holds. */
    private val revisions = MutableStateFlow<Map<MediaId, Long>>(emptyMap())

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

    /**
     * The token a screen takes before its details load (see [CatalogToken]). Taken before the load suspends, so a catalog
     * written or an erase run while the details load makes the token stale.
     */
    fun token(mediaId: MediaId): CatalogToken = CatalogToken(mediaId, erasures.request(), revisionOf(mediaId))

    /**
     * A token for details whose load time is unknown. No catalog write has that revision, so a publish under it only adds
     * (see [publish]), and the erase count is the one taken now.
     */
    fun unknownLoad(mediaId: MediaId): CatalogToken = CatalogToken(mediaId, erasures.request(), UNKNOWN_REVISION)

    /**
     * Publishes [seasons] as [mediaId]'s catalog, to the stored copy and to [catalogs] in one step (ADR 0037). A catalog
     * a screen displayed reaches What's next too, so a show What's next already loaded does not keep the older one.
     * [token] is taken before the screen's details loaded (see [token]); the publish is dropped if Delete all data has
     * run since, and the check runs under the fence lock, so an erase cannot interleave with it.
     *
     * While [token] is current, nothing has been written to the title's catalog since the screen loaded, so [seasons]
     * is the newest answer there is and replaces the stored catalog. That is how an episode stored undated, or
     * one TMDB has since removed, is corrected (#1409). Once any catalog write has happened since the load, a publish
     * only adds: every stored episode stays as stored, and only the seasons and episodes [seasons] has that the store
     * lacks are added. A refresh may have stored a newer catalog while the screen was open, and replacing that with
     * the older one would drop the episodes it added. The read and the save run in one fence write, which every catalog
     * write takes, so no fetch lands between.
     *
     * [unavailableSeasons] are the seasons the source could not serve when [seasons] loaded: a replace keeps their stored
     * episodes, as a refetch does (ADR 0015, #1781). It has no default, so no caller can forget it and drop them.
     */
    suspend fun publish(mediaId: MediaId, seasons: List<Season>, unavailableSeasons: Set<Int>, token: CatalogToken) {
        erasures.write(token.erasures) {
            val current = revisionOf(mediaId) == token.revision
            val merged = if (current) keepingUnavailable(mediaId, FetchedCatalog(seasons, unavailableSeasons)) else addMissing(stored(mediaId), seasons)
            // The revision moves even when the save is cancelled after it committed: the store may already hold
            // [merged], and a token taken before this write must stop being current (a later publish then only adds).
            try {
                store.save(mediaId, merged)
                _catalogs.update { it + (mediaId to merged) }
            } finally {
                bumpRevision(mediaId)
            }
        }
    }

    private fun revisionOf(mediaId: MediaId): Long = revisions.value[mediaId] ?: 0L

    private fun bumpRevision(mediaId: MediaId) = revisions.update { it + (mediaId to (it[mediaId] ?: 0L) + 1) }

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
     * stored episodes (ADR 0015). A season [fetched] does have is taken from it, even if it is also named unavailable:
     * details filled from the stored catalog list it in both. Runs inside the fence write, so no other catalog write
     * lands between read and save.
     */
    private suspend fun keepingUnavailable(mediaId: MediaId, fetched: FetchedCatalog): List<Season> {
        if (fetched.unavailableSeasons.isEmpty()) return fetched.seasons
        val missing = fetched.unavailableSeasons - fetched.seasons.mapTo(HashSet()) { it.number }
        val kept = stored(mediaId).filter { it.number in missing }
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
                    // Same as [publish]: the revision moves even if the save was cancelled after it committed.
                    try {
                        store.save(id, seasons)
                        _catalogs.update { it + (id to seasons) }
                    } finally {
                        bumpRevision(id)
                    }
                }
            }.exceptionOrNull()
        }.filterNotNull()
    }
}
