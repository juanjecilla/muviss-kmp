@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.ui

import com.codingpit.muviss.feature.collection.domain.CollectionEntry
import com.codingpit.muviss.feature.collection.domain.CollectionRepository
import com.codingpit.muviss.feature.collection.domain.MediaSnapshotSource
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal fun entry(
    id: MediaId,
    favorite: Boolean = false,
    seenEpisodes: Int = 0,
    airedEpisodes: Int = 1,
    productionStatus: ProductionStatus = ProductionStatus.RELEASED,
) = CollectionEntry(
    mediaId = id,
    title = id.toString(),
    posterUrl = null,
    releaseYear = null,
    productionStatus = productionStatus,
    totalEpisodes = airedEpisodes,
    airedEpisodes = airedEpisodes,
    favorite = favorite,
    addedAtEpochMs = 0L,
    seenEpisodes = seenEpisodes,
)

internal class FakeCollectionRepository(entries: List<CollectionEntry>, private val failure: Throwable? = null) : CollectionRepository {
    private val flow = MutableStateFlow(entries)
    val setFavoriteCalls = mutableListOf<Pair<MediaId, Boolean>>()

    override fun observeAll(): Flow<List<CollectionEntry>> = failure?.let { kotlinx.coroutines.flow.flow { throw it } } ?: flow
    override fun observeEntry(mediaId: MediaId): Flow<CollectionEntry?> = error("not used")
    override suspend fun upsertSnapshot(details: MediaDetails) = error("not used")
    override suspend fun refreshSnapshot(details: MediaDetails) {
        // The refresh path writes here; the tests only care that it doesn't blow up.
    }
    override suspend fun remove(mediaId: MediaId) = error("not used")
    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) {
        setFavoriteCalls += mediaId to favorite
    }

    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = error("not used")
    override suspend fun setRating(mediaId: MediaId, rating: Int?) = error("not used")
    override suspend fun setNote(mediaId: MediaId, note: String?) = error("not used")

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = error("not used")

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = error("not used")
}

internal class NoopSnapshotSource : MediaSnapshotSource {
    var fetches = 0
        private set

    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> {
        fetches++
        return Result.success(MediaDetails(MediaSummary(mediaId, "x")))
    }
}
