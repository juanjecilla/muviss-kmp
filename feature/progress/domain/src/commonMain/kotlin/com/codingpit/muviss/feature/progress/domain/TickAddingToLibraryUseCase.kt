package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.crash.reportFailure
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.progress.api.CatalogToken
import com.codingpit.muviss.feature.progress.api.EpisodeOrdering
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.api.LibraryTickResult
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.Season

/** The writes a [LibraryTick] can turn into. */
class LibraryTickWrites(
    val toggle: ToggleEpisodeSeenUseCase,
    val movie: SetMovieWatchedUseCase,
    val bulk: ProgressBulkMutations,
    val recordPlay: RecordPlayUseCase,
    val clock: AppClock,
)

/**
 * Brings a title into the library, or back into it, and applies a tick as one transaction (ADR 0037).
 *
 * The library decides which of three things the transaction does, and it decides inside the transaction, so a
 * concurrent add or remove cannot slip between the decision and the write:
 * - **absent**: [MediaDetails] are saved as a new entry (`add`), which stamps it;
 * - **removed**: the soft-deleted row comes back as it was (`restore`), keeping its user fields, stamp and stored
 *   Snapshot. Rebuilding it from the details on screen would reset all three, and a stale catalog could carry fewer
 *   aired episodes than the person has seen (ADR 0037);
 * - **saved**: nothing is written to the entry.
 *
 * [CollectionApi] is resolved per call, for the construction cycle [WatchNextUseCase] describes. The membership and
 * status reads that decide the Completion run before the transaction: they are Flow-backed or need a suspension a
 * transaction cannot hold.
 */
class TickAddingToLibraryUseCase(
    private val repository: ProgressRepository,
    private val collectionApi: () -> CollectionApi,
    private val writes: LibraryTickWrites,
    private val detector: CompletionDetector,
    private val catalog: EpisodeCatalogCache,
) {
    /** The token a screen takes before its details load, to pass to [invoke] with those details. */
    fun catalogToken(mediaId: MediaId): CatalogToken = catalog.token(mediaId)

    /**
     * [details] is what the screen has loaded. It may be null only when the title is saved or removed, because the
     * library then already holds everything the tick needs. An absent title with null details is refused: returns null
     * and writes nothing (#1183), so the caller can say why nothing happened.
     *
     * [token] is the catalog token the screen took before it loaded [details] (see [catalogToken]). Without one, the
     * tick's publish only adds to the stored catalog: nothing says when the details were loaded, so they cannot replace.
     */
    suspend operator fun invoke(mediaId: MediaId, details: MediaDetails?, tick: LibraryTick, token: CatalogToken? = null): LibraryTickResult? {
        // The details must be the title being ticked: adding or ticking another title's ids would write the wrong show.
        require(details == null || details.summary.id == mediaId) { "the details are for ${details?.summary?.id}, not $mediaId" }
        // Before the first suspension: Delete all data may finish during the tick, and the catalog this tick publishes must
        // not be written back after it (see EpisodeCatalogCache.publish).
        val publication = token?.takeIf { it.mediaId == mediaId } ?: catalog.unknownLoad(mediaId)
        val library = collectionApi()
        // Accepted residual (#1184, ADR 0037): the pre-tick status the Completion detector reads is taken before the
        // transaction, because it wraps the write (CompletionDetector.around). A write from another path in that gap can
        // make one Completion misjudged. The write itself re-reads presence inside the transaction, so no data is wrong.
        val before = library.presence(mediaId).state
        if (before == LibraryState.ABSENT && details == null) return null
        // The catalog on screen can be newer than the stored one, so the tick raises the snapshot to it too (#1125).
        // Without details (Episode Detail, a saved or removed show that did not load), the stored catalog stands in.
        val seasons: List<Season> = details?.seasons ?: catalog.stored(mediaId)
        val shown = EpisodeOrdering.airedBy(seasons, writes.clock.todayEpochDay())
        var written = emptyList<EpisodeId>()
        var added = false
        val write: suspend () -> Unit = {
            val result = repository.inTransaction {
                // Read again inside the transaction: the answer decides the write, so it must be the one the write sees.
                added = when (library.presence(mediaId).state) {
                    LibraryState.ABSENT -> {
                        checkNotNull(details) { "$mediaId is not in the library and no details were given to add it" }
                        library.add(details)
                        true
                    }

                    LibraryState.REMOVED -> {
                        library.restore(mediaId)
                        true
                    }

                    LibraryState.SAVED -> false
                }
                apply(mediaId, tick, shown)
            }
            written = result
            // The catalog the screen displayed is what What's next reads too (ADR 0037): publish it once the tick has
            // committed, to the stored copy and the in-memory one. Only a TV title has episodes to publish.
            // The tick is committed by now, so a failed publish is reported and dropped: it must not discard the result
            // Detail's Undo is built from.
            if (details != null && mediaId.type == MediaType.TV) {
                // A season TMDB names as unavailable counts too: when every listed season 404s, the list is empty but the
                // delisted stored seasons still have to go. An empty list with nothing unavailable publishes nothing.
                if (details.seasons.isNotEmpty() || details.unavailableSeasons.isNotEmpty()) {
                    runCatching { catalog.publish(mediaId, details.seasons, details.unavailableSeasons, publication) }.reportFailure()
                }
            }
        }
        // Detection judges the title as incomplete before the tick: a title this write may add or restore has no
        // stored status, or none that counts. It cannot be decided from [before]: the write reads presence again, and a
        // removal can land between the two reads, so the restore would go unreported (#1314). Only a saved title with a
        // complete status is judged complete, and that never depends on presence.
        val adding = true
        when (tick) {
            is LibraryTick.Single -> detector.around(mediaId, true, { writes.toggle.leavesBehind(tick.episodeId, shown) }, adding, write)
            LibraryTick.Movie -> detector.around(mediaId, true, { writes.toggle.leavesBehind(EpisodeId.forMovie(mediaId)) }, adding, write)
            else -> write()
        }
        return LibraryTickResult(addedEntry = added, written = written)
    }

    private suspend fun apply(mediaId: MediaId, tick: LibraryTick, shown: List<EpisodeId>): List<EpisodeId> = when (tick) {
        is LibraryTick.Single -> listOf(tick.episodeId).also { writes.toggle(tick.episodeId, true, shown) }
        LibraryTick.Movie -> listOf(EpisodeId.forMovie(mediaId)).also { writes.movie(mediaId, true) }
        is LibraryTick.SeasonAired -> writes.bulk.markSeasonAiredSeen(tick.season, tick.todayEpochDay)
        is LibraryTick.ShowAired -> writes.bulk.markShowAiredSeen(tick.seasons, tick.todayEpochDay)
        is LibraryTick.UpTo -> writes.bulk.markPreviousSeen(tick.seasons, tick.target)
        is LibraryTick.Rewatch -> listOf(tick.episodeId).also { writes.recordPlay(tick.episodeId) }
        LibraryTick.Add -> emptyList()
    }
}
