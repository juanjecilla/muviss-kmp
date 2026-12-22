@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.progress.ui

import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogSource
import com.codingpit.muviss.feature.progress.domain.EpisodeProgress
import com.codingpit.muviss.feature.progress.domain.ProgressRepository
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal class FakeCollectionApi(summaries: List<CollectionSummary>, var failure: Throwable? = null) : CollectionApi {
    val flow = MutableStateFlow(summaries)
    override fun observeMembership(mediaId: MediaId): Flow<CollectionMembership?> = error("not used")
    override fun observeSummaries(): Flow<List<CollectionSummary>> = failure?.let { flow { throw it } } ?: flow
    override suspend fun add(details: MediaDetails) = error("not used")
    override suspend fun remove(mediaId: MediaId) = error("not used")
    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) = error("not used")
    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = error("not used")
    override suspend fun setRating(mediaId: MediaId, rating: Int?) = error("not used")
    override suspend fun setNote(mediaId: MediaId, note: String?) = error("not used")

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = error("not used")

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = error("not used")
    override suspend fun refreshAndFindNewEpisodes(): List<NewEpisodesResult> = error("not used")
}

internal class FakeProgressRepository : ProgressRepository {
    private val seenByMedia = mutableMapOf<MediaId, MutableStateFlow<Set<EpisodeId>>>()
    val tickedEpisodes = mutableListOf<Pair<EpisodeId, Boolean>>()
    var writeFailure: Exception? = null

    // Stands in for the newest Play per title: each tick is "later" than the last.
    private val lastWatched = MutableStateFlow<Map<MediaId, Long>>(emptyMap())
    private var playClock = 0L

    private fun flowFor(mediaId: MediaId) = seenByMedia.getOrPut(mediaId) { MutableStateFlow(emptySet()) }

    override fun observeForMedia(mediaId: MediaId): Flow<List<EpisodeProgress>> = flowFor(mediaId)
        .map { seen -> seen.map { EpisodeProgress(it, seen = true, updatedAtEpochMs = 0L) } }

    override fun observeSeenCount(mediaId: MediaId): Flow<Int> = flowFor(mediaId).map { it.size }

    override fun observeSeenActivityEpochDays(): Flow<Set<Long>> = error("not used")

    override suspend fun setSeen(episodeId: EpisodeId, seen: Boolean, aired: Set<EpisodeId>?) {
        writeFailure?.let { throw it }
        tickedEpisodes += episodeId to seen
        lastWatched.value = if (seen) lastWatched.value + (episodeId.show to ++playClock) else lastWatched.value - episodeId.show
        val flow = flowFor(episodeId.show)
        flow.value = if (seen) flow.value + episodeId else flow.value - episodeId
    }

    override suspend fun setSeenBulk(episodeIds: List<EpisodeId>, seen: Boolean, aired: Set<EpisodeId>?) {
        episodeIds.forEach { setSeen(it, seen) }
    }

    override suspend fun clearForMedia(mediaId: MediaId) {
        flowFor(mediaId).value = emptySet()
    }

    override fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = flowFor(mediaId).map { seen -> seen.associateWith { 1 } }

    override fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = flowFor(episodeId.show).map { seen ->
        if (episodeId in seen) listOf(EpisodePlay(episodeId, 0L)) else emptyList()
    }

    override fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = flowOf(emptyMap())

    override fun observeLastWatchedAt(): Flow<Map<MediaId, Long>> = lastWatched

    override fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = flowOf(emptyList())

    override suspend fun recordPlay(episodeId: EpisodeId, aired: Set<EpisodeId>?) = setSeen(episodeId, true)

    override suspend fun recordPlaysForUnseen(episodeIds: List<EpisodeId>, aired: Set<EpisodeId>?): List<EpisodeId> {
        val unseen = episodeIds.filterNot { it in flowFor(it.show).value }
        unseen.forEach { setSeen(it, true) }
        return unseen
    }

    override suspend fun removeLatestPlay(episodeId: EpisodeId) = setSeen(episodeId, false)

    override suspend fun removeLatestPlays(episodeIds: List<EpisodeId>) {
        episodeIds.filter { it in flowFor(it.show).value }.forEach { setSeen(it, false) }
    }

    override suspend fun clearPlays(episodeId: EpisodeId) = setSeen(episodeId, false)

    override suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long, aired: Set<EpisodeId>?) = episodeIds.forEach { setSeen(it, true) }

    override suspend fun removePlay(playId: String) = error("not used")
}

internal class FakeEpisodeCatalogSource(private val bySeasons: Map<MediaId, List<Season>>) : EpisodeCatalogSource {
    val refetched = mutableListOf<MediaId>()

    /** Makes every fetch fail, like a pull-to-refresh with no connection (#73). */
    var failure: Throwable? = null

    override suspend fun fetch(mediaId: MediaId): Result<List<Season>> {
        refetched += mediaId
        failure?.let { return Result.failure(it) }
        return Result.success(bySeasons[mediaId].orEmpty())
    }
}
