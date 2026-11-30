package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.progress.api.EpisodeOrdering
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.api.LibraryTickResult
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId

/** The writes a [LibraryTick] can turn into. */
class LibraryTickWrites(
    val toggle: ToggleEpisodeSeenUseCase,
    val movie: SetMovieWatchedUseCase,
    val bulk: ProgressBulkMutations,
    val recordPlay: RecordPlayUseCase,
    val clock: AppClock,
)

/**
 * Adds an unsaved title and ticks it as one transaction (ADR 0037). [collectionApi] is resolved per call, for the
 * construction cycle [WatchNextUseCase] describes. The membership and status reads happen before the transaction:
 * they are Flow reads, which a transaction cannot hold.
 */
class TickAddingToLibraryUseCase(
    private val repository: ProgressRepository,
    private val collectionApi: () -> CollectionApi,
    private val writes: LibraryTickWrites,
    private val detector: CompletionDetector,
) {
    suspend operator fun invoke(details: MediaDetails, tick: LibraryTick): LibraryTickResult {
        val mediaId = details.summary.id
        val library = collectionApi()
        val adding = library.savedDetails(mediaId) == null
        // The catalog on screen can be newer than the stored one, so the tick raises the snapshot to it too (#1125).
        val shown = EpisodeOrdering.airedBy(details.seasons, writes.clock.todayEpochDay())
        var written = emptyList<EpisodeId>()
        val write: suspend () -> Unit = {
            written = repository.inTransaction {
                if (adding) library.add(details)
                apply(mediaId, tick, shown)
            }
        }
        when (tick) {
            is LibraryTick.Single -> detector.around(mediaId, true, { writes.toggle.leavesBehind(tick.episodeId, shown) }, adding, write)
            LibraryTick.Movie -> detector.around(mediaId, true, { writes.toggle.leavesBehind(EpisodeId.forMovie(mediaId)) }, adding, write)
            else -> write()
        }
        return LibraryTickResult(addedEntry = adding, written = written)
    }

    private suspend fun apply(mediaId: MediaId, tick: LibraryTick, shown: List<EpisodeId>): List<EpisodeId> = when (tick) {
        is LibraryTick.Single -> listOf(tick.episodeId).also { writes.toggle(tick.episodeId, true, shown) }
        LibraryTick.Movie -> listOf(EpisodeId.forMovie(mediaId)).also { writes.movie(mediaId, true) }
        is LibraryTick.SeasonAired -> writes.bulk.markSeasonAiredSeen(tick.season, tick.todayEpochDay)
        is LibraryTick.ShowAired -> writes.bulk.markShowAiredSeen(tick.seasons, tick.todayEpochDay)
        is LibraryTick.UpTo -> writes.bulk.markPreviousSeen(tick.seasons, tick.target)
        is LibraryTick.Rewatch -> listOf(tick.episodeId).also { writes.recordPlay(tick.episodeId) }
    }
}
