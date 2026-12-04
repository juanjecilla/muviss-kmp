package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.feature.settings.domain.ApplyImportUseCase
import com.codingpit.muviss.feature.settings.domain.BackupRestorer
import com.codingpit.muviss.feature.settings.domain.BackupSummary
import com.codingpit.muviss.feature.settings.domain.ExternalIdResolver
import com.codingpit.muviss.feature.settings.domain.ExternalTitleRef
import com.codingpit.muviss.feature.settings.domain.GenericCsvImportParser
import com.codingpit.muviss.feature.settings.domain.ImportActions
import com.codingpit.muviss.feature.settings.domain.ImportMediaDetailsSource
import com.codingpit.muviss.feature.settings.domain.PreviewImportUseCase
import com.codingpit.muviss.feature.settings.domain.RestoreResult
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

/**
 * The import view model's collaborators as fakes, shared by [ImportViewModelTest] and the Import screen's
 * back test. [importViewModelFor] builds the view model over them, so a test names only what it varies.
 */
internal fun importViewModelFor(clock: AppClock = FakeClock(0L), backups: BackupRestorer = FakeRestorer()): ImportViewModel {
    val actions = ImportActions(
        PreviewImportUseCase(listOf(GenericCsvImportParser()), FakeResolver()),
        ApplyImportUseCase(FakeDetailsSource(), FakeCollectionApi(), FakeProgressApi()),
        backups,
    )
    return ImportViewModel(actions, clock)
}

internal class FakeResolver : ExternalIdResolver {
    override suspend fun resolve(ref: ExternalTitleRef, type: MediaType?): MediaId? = ref.tmdbId?.let { MediaId.tmdbMovie(it) }
}

internal class FakeDetailsSource : ImportMediaDetailsSource {
    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> = Result.success(MediaDetails(summary = MediaSummary(mediaId, "Title")))
}

internal class FakeCollectionApi : CollectionApi {
    override fun observeMembership(mediaId: MediaId): Flow<CollectionMembership?> = MutableStateFlow(null)
    override fun observeSummaries(): Flow<List<CollectionSummary>> = MutableStateFlow(emptyList())
    override suspend fun add(details: MediaDetails) = Unit
    override suspend fun remove(mediaId: MediaId) = Unit
    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) = Unit
    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = Unit
    override suspend fun setRating(mediaId: MediaId, rating: Int?) = Unit
    override suspend fun setNote(mediaId: MediaId, note: String?) = Unit

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = error("not used")

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = error("not used")
    override suspend fun refreshAndFindNewEpisodes(): List<NewEpisodesResult> = emptyList()
}

internal class FakeProgressApi : ProgressApi {
    override fun observeSeenEpisodes(mediaId: MediaId): Flow<Set<EpisodeId>> = MutableStateFlow(emptySet())

    // Watch-next (EPIC 22) — this fake's subject never asks for it.
    override fun observeWatchNext(): Flow<List<WatchNextItem>> = flowOf(emptyList())
    override suspend fun refreshWatchNextCatalogs() = Unit

    override fun observeSeenActivityEpochDays(): Flow<Set<Long>> = MutableStateFlow(emptySet())
    override suspend fun setEpisodeSeen(episodeId: EpisodeId, seen: Boolean) = Unit
    override fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = flowOf(emptyMap())
    override fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = flowOf(emptyList())

    override fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = flowOf(emptyMap())

    override fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = flowOf(emptyList())
    override suspend fun recordPlay(episodeId: EpisodeId) = Unit
    override suspend fun removeLatestPlay(episodeId: EpisodeId) = Unit
    override suspend fun clearPlays(episodeId: EpisodeId) = Unit
    override suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long) = Unit
    override suspend fun removePlay(playId: String) = Unit
    override suspend fun markSeasonAiredSeen(season: Season, todayEpochDay: Long): List<EpisodeId> = emptyList()
    override suspend fun markShowAiredSeen(seasons: List<Season>, todayEpochDay: Long): List<EpisodeId> = emptyList()
    override suspend fun unmarkSeason(season: Season) = Unit
    override suspend fun unmarkShow(seasons: List<Season>) = Unit
    override suspend fun undoBulkMark(episodeIds: List<EpisodeId>) = Unit
    override suspend fun markPreviousSeen(seasons: List<Season>, target: EpisodeId) = emptyList<EpisodeId>()

    override suspend fun markAllAiredSeen(seasons: List<Season>, todayEpochDay: Long) = Unit

    override suspend fun clearProgress(mediaId: MediaId) = Unit
    override suspend fun setMovieWatched(mediaId: MediaId, watched: Boolean) = Unit
}

internal class FakeRestorer(private val exportedAtEpochMs: Long = 0L) : BackupRestorer {
    var restored: String? = null
        private set

    override suspend fun summarize(content: String) = BackupSummary(formatVersion = 2, exportedAtEpochMs = exportedAtEpochMs, titleCount = 3, episodeCount = 10, listCount = 1)

    override suspend fun restore(content: String): RestoreResult {
        restored = content
        return RestoreResult(restored = 14, kept = 0)
    }
}
