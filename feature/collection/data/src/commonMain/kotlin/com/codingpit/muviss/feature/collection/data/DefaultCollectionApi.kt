package com.codingpit.muviss.feature.collection.data

import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.LibraryPresence
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.collection.domain.AddToCollectionUseCase
import com.codingpit.muviss.feature.collection.domain.CollectionRepository
import com.codingpit.muviss.feature.collection.domain.CollectionToggles
import com.codingpit.muviss.feature.collection.domain.MembershipState
import com.codingpit.muviss.feature.collection.domain.ObserveCollectionEntryUseCase
import com.codingpit.muviss.feature.collection.domain.ObserveCollectionUseCase
import com.codingpit.muviss.feature.collection.domain.RefreshAndFindNewEpisodesUseCase
import com.codingpit.muviss.feature.collection.domain.RefreshTitlesUseCase
import com.codingpit.muviss.feature.collection.domain.RemoveFromCollectionUseCase
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Bridges the collection feature's use cases to its public [CollectionApi]. */
@Suppress("LongParameterList") // one use case per CollectionApi member; splitting this adapter would only move the count, not reduce it
internal class DefaultCollectionApi(
    private val observeEntry: ObserveCollectionEntryUseCase,
    private val observeCollection: ObserveCollectionUseCase,
    private val addToCollection: AddToCollectionUseCase,
    private val removeFromCollection: RemoveFromCollectionUseCase,
    private val toggles: CollectionToggles,
    private val refreshAndFindNewEpisodesUseCase: RefreshAndFindNewEpisodesUseCase,
    private val refreshTitlesUseCase: RefreshTitlesUseCase,
    private val repository: CollectionRepository,
) : CollectionApi {

    override fun observeMembership(mediaId: MediaId): Flow<CollectionMembership?> = observeEntry(mediaId)
        .map { entry -> entry?.let { CollectionMembership(it.mediaId, it.favorite, it.notificationsMuted, it.rating, it.note, it.revisitWillingness, it.coWatchPinned, it.status) } }

    override suspend fun savedDetails(mediaId: MediaId): MediaDetails? = observeEntry(mediaId).first()?.let { entry ->
        MediaDetails(
            summary = MediaSummary(
                id = entry.mediaId,
                title = entry.title,
                year = entry.releaseYear,
                posterUrl = entry.posterUrl,
                genreIds = entry.genreIds,
            ),
            genres = entry.genres,
            runtimeMinutes = entry.runtimeMinutes,
            productionStatus = entry.productionStatus,
        )
    }

    override fun observeSummaries(): Flow<List<CollectionSummary>> = observeCollection()
        .map { entries ->
            entries.map {
                CollectionSummary(
                    mediaId = it.mediaId,
                    title = it.title,
                    posterUrl = it.posterUrl,
                    status = it.status,
                    genres = it.genres,
                    genreIds = it.genreIds,
                    runtimeMinutes = it.runtimeMinutes,
                    seenEpisodes = it.seenEpisodes,
                    notificationsMuted = it.notificationsMuted,
                    rating = it.rating,
                    favorite = it.favorite,
                    addedAtEpochMs = it.addedAtEpochMs,
                    revisitWillingness = it.revisitWillingness,
                    coWatchPinned = it.coWatchPinned,
                )
            }
        }

    override suspend fun add(details: MediaDetails) = addToCollection(details)

    override suspend fun remove(mediaId: MediaId) = removeFromCollection(mediaId)

    override suspend fun restore(mediaId: MediaId) = repository.restore(mediaId)

    override suspend fun removeIfAddedAt(mediaId: MediaId, addedAtEpochMs: Long): Boolean = repository.removeIfAddedAt(mediaId, addedAtEpochMs)

    override suspend fun removedDetails(mediaId: MediaId): MediaDetails? = repository.removedDetails(mediaId)

    override suspend fun presence(mediaId: MediaId): LibraryPresence = repository.presence(mediaId).let { p ->
        LibraryPresence(
            state = when (p.state) {
                MembershipState.SAVED -> LibraryState.SAVED
                MembershipState.REMOVED -> LibraryState.REMOVED
                MembershipState.ABSENT -> LibraryState.ABSENT
            },
            addedAtEpochMs = p.addedAtEpochMs,
        )
    }

    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) = toggles.setFavorite(mediaId, favorite)

    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = toggles.setNotificationsMuted(mediaId, muted)

    override suspend fun setRating(mediaId: MediaId, rating: Int?) = toggles.setRating(mediaId, rating)

    override suspend fun setNote(mediaId: MediaId, note: String?) = toggles.setNote(mediaId, note)

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = toggles.setRevisitWillingness(mediaId, willing)

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = toggles.setCoWatchPinned(mediaId, pinned)

    override suspend fun refreshAndFindNewEpisodes(): List<NewEpisodesResult> = refreshAndFindNewEpisodesUseCase()
        .map { NewEpisodesResult(it.mediaId, it.title, it.newEpisodeCount, it.latestEpisodeLabel) }

    override suspend fun refreshTitles(mediaIds: Set<MediaId>) = refreshTitlesUseCase(mediaIds)
}
