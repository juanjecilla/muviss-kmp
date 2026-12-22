package com.codingpit.muviss.feature.progress.data

import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.feature.progress.api.CatalogToken
import com.codingpit.muviss.feature.progress.api.Completion
import com.codingpit.muviss.feature.progress.api.EpisodeOrdering
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogStore
import com.codingpit.muviss.feature.progress.domain.ObservePlayCountsUseCase
import com.codingpit.muviss.feature.progress.domain.ObservePlaysUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveRewatchCountsUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveRewatchTimestampsUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveSeenActivityEpochDaysUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveSeenEpisodesUseCase
import com.codingpit.muviss.feature.progress.domain.ProgressMutations
import com.codingpit.muviss.feature.progress.domain.ProgressTicks
import com.codingpit.muviss.feature.progress.domain.RefreshWatchNextCatalogsUseCase
import com.codingpit.muviss.feature.progress.domain.WatchNextUseCase
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.Flow

/** Bridges the progress feature's use cases to its public [ProgressApi]. */
@Suppress("LongParameterList") // one collaborator per ProgressApi concern; same reasoning as DefaultCollectionApi
internal class DefaultProgressApi(
    private val observeSeenEpisodes: ObserveSeenEpisodesUseCase,
    private val mutations: ProgressMutations,
    private val observeSeenActivityEpochDays: ObserveSeenActivityEpochDaysUseCase,
    private val playObservers: ProgressPlayObservers,
    private val watchNext: WatchNextUseCase,
    private val refreshWatchNextCatalogs: RefreshWatchNextCatalogsUseCase,
    private val catalogStore: EpisodeCatalogStore,
    private val ticks: ProgressTicks,
) : ProgressApi {

    override suspend fun storedSeasons(mediaId: MediaId): List<Season>? = catalogStore.load(listOf(mediaId))[mediaId]

    override fun observeSeenEpisodes(mediaId: MediaId): Flow<Set<EpisodeId>> = observeSeenEpisodes.invoke(mediaId)

    override fun observeWatchNext(): Flow<List<WatchNextItem>> = watchNext.invoke()

    override suspend fun refreshWatchNextCatalogs() = refreshWatchNextCatalogs.invoke()

    override fun observeSeenActivityEpochDays(): Flow<Set<Long>> = observeSeenActivityEpochDays.invoke()

    override suspend fun setEpisodeSeen(episodeId: EpisodeId, seen: Boolean) = mutations.toggleEpisodeSeen(episodeId, seen)

    override fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = playObservers.counts(mediaId)

    override fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = playObservers.plays(episodeId)

    override fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = playObservers.rewatchCounts(sinceEpochMs)

    override fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = playObservers.rewatchTimestamps(sinceEpochMs)

    override suspend fun recordPlay(episodeId: EpisodeId) = mutations.plays.recordPlay(episodeId)

    override suspend fun removeLatestPlay(episodeId: EpisodeId) = mutations.plays.removeLatestPlay(episodeId)

    override suspend fun clearPlays(episodeId: EpisodeId) = mutations.plays.clearPlays(episodeId)

    override suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long) = mutations.plays.recordFirstPlays(episodeIds, watchedAtEpochMs)

    override suspend fun removePlay(playId: String) = mutations.plays.removePlay(playId)

    override suspend fun markSeasonAiredSeen(season: Season, todayEpochDay: Long) = mutations.bulk.markSeasonAiredSeen(season, todayEpochDay)

    override suspend fun markShowAiredSeen(seasons: List<Season>, todayEpochDay: Long) = mutations.bulk.markShowAiredSeen(seasons, todayEpochDay)

    override suspend fun unmarkSeason(season: Season) = mutations.bulk.unmarkSeasons(listOf(season))

    override suspend fun unmarkShow(seasons: List<Season>) = mutations.bulk.unmarkSeasons(seasons)

    override suspend fun undoBulkMark(episodeIds: List<EpisodeId>) = mutations.bulk.undoBulkMark(episodeIds)

    override suspend fun markPreviousSeen(seasons: List<Season>, target: EpisodeId) = mutations.bulk.markPreviousSeen(seasons, target)

    override suspend fun markAllAiredSeen(seasons: List<Season>, todayEpochDay: Long) = mutations.bulk.markAllAiredSeen(seasons, todayEpochDay)

    override suspend fun clearProgress(mediaId: MediaId) = mutations.clearProgress(mediaId)

    override suspend fun setMovieWatched(mediaId: MediaId, watched: Boolean) = mutations.setMovieWatched(mediaId, watched)

    override val completions: Flow<Completion> get() = ticks.detector.completions

    override suspend fun tickEpisode(episodeId: EpisodeId, seen: Boolean) = ticks.tickEpisode(episodeId, seen)

    override suspend fun tickMovie(mediaId: MediaId, watched: Boolean) = ticks.tickMovie(mediaId, watched)

    override suspend fun tickAddingToLibrary(mediaId: MediaId, details: MediaDetails?, tick: LibraryTick, catalog: CatalogToken?) = ticks.addingToLibrary(mediaId, details, tick, catalog)

    override fun catalogToken(mediaId: MediaId): CatalogToken = ticks.addingToLibrary.catalogToken(mediaId)

    override suspend fun publishCatalog(mediaId: MediaId, seasons: List<Season>, unavailableSeasons: Set<Int>, token: CatalogToken) = ticks.addingToLibrary.publishCatalog(mediaId, seasons, unavailableSeasons, token)

    override suspend fun <T> inTransaction(block: suspend () -> T): T = ticks.repository.inTransaction(block)

    override suspend fun tickEpisode(episodeId: EpisodeId, seen: Boolean, displayed: List<Season>) = ticks.tickEpisode(episodeId, seen, EpisodeOrdering.airedBy(displayed, ticks.clock.todayEpochDay()))
}

/**
 * The play-history read paths, bundled so [DefaultProgressApi]'s constructor
 * stays inside detekt's `LongParameterList` budget — the same trick
 * [ProgressMutations] uses for the write half.
 */
internal class ProgressPlayObservers(
    private val observePlayCounts: ObservePlayCountsUseCase,
    private val observePlays: ObservePlaysUseCase,
    private val observeRewatchCounts: ObserveRewatchCountsUseCase,
    private val observeRewatchTimestamps: ObserveRewatchTimestampsUseCase,
) {
    fun counts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = observePlayCounts(mediaId)
    fun plays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = observePlays(episodeId)
    fun rewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = observeRewatchCounts(sinceEpochMs)
    fun rewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = observeRewatchTimestamps(sinceEpochMs)
}
