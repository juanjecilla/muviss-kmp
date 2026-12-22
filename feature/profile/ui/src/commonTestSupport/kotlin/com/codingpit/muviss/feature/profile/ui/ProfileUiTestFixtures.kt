@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.profile.ui

import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.profile.domain.AccountChangeChoice
import com.codingpit.muviss.feature.profile.domain.AutomaticSyncMode
import com.codingpit.muviss.feature.profile.domain.LocalProfile
import com.codingpit.muviss.feature.profile.domain.ProfileRepository
import com.codingpit.muviss.feature.profile.domain.SignInFailure
import com.codingpit.muviss.feature.profile.domain.SyncAccountState
import com.codingpit.muviss.feature.profile.domain.SyncOutcomeSummary
import com.codingpit.muviss.feature.profile.domain.SyncProvider
import com.codingpit.muviss.feature.profile.domain.SyncRepository
import com.codingpit.muviss.feature.profile.domain.SyncStatus
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

internal class FakeProfileRepository(initial: LocalProfile = LocalProfile.DEFAULT) : ProfileRepository {
    val flow = MutableStateFlow(initial)
    var failure: Throwable? = null

    override fun observeProfile(): Flow<LocalProfile> = failure?.let { kotlinx.coroutines.flow.flow { throw it } } ?: flow

    override suspend fun setDisplayName(displayName: String) {
        flow.value = flow.value.copy(displayName = displayName)
    }

    override suspend fun setAvatar(avatarId: String) {
        flow.value = flow.value.copy(avatarId = avatarId)
    }
}

internal class FakeCollectionApi : CollectionApi {
    val summaries = MutableStateFlow<List<CollectionSummary>>(emptyList())

    override fun observeMembership(mediaId: MediaId): Flow<CollectionMembership?> = error("not used")
    override fun observeSummaries(): Flow<List<CollectionSummary>> = summaries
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

internal class FakeProgressApi : ProgressApi {
    val activityDays = MutableStateFlow<Set<Long>>(emptySet())
    val rewatchCounts = MutableStateFlow<Map<MediaId, Int>>(emptyMap())
    val rewatchTimestamps = MutableStateFlow<List<Long>>(emptyList())

    override fun observeSeenEpisodes(mediaId: MediaId): Flow<Set<EpisodeId>> = error("not used")

    // Watch-next (EPIC 22) — this fake's subject never asks for it.
    override fun observeWatchNext(): Flow<List<WatchNextItem>> = flowOf(emptyList())
    override suspend fun refreshWatchNextCatalogs() = Unit

    override fun observeSeenActivityEpochDays(): Flow<Set<Long>> = activityDays
    override suspend fun setEpisodeSeen(episodeId: EpisodeId, seen: Boolean) = error("not used")
    override fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = flowOf(emptyMap())
    override fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = flowOf(emptyList())
    override fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = rewatchCounts
    override fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = rewatchTimestamps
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
    override suspend fun markPreviousSeen(seasons: List<Season>, target: EpisodeId) = error("not used")

    override suspend fun markAllAiredSeen(seasons: List<Season>, todayEpochDay: Long) = error("not used")

    override suspend fun clearProgress(mediaId: MediaId) = error("not used")
    override suspend fun setMovieWatched(mediaId: MediaId, watched: Boolean) = error("not used")
}

internal class FakeSyncRepository(
    override val isAvailable: Boolean = true,
    initialAccount: SyncAccountState = SyncAccountState.SignedOut,
    override val isBackgroundAvailable: Boolean = true,
    override val automaticSyncMode: AutomaticSyncMode = AutomaticSyncMode.InBackground,
) : SyncRepository {
    val automaticSync = MutableStateFlow(false)
    val status = MutableStateFlow(SyncStatus())
    var resyncCalls = 0
    var resyncResult: SyncOutcomeSummary = SyncOutcomeSummary.Success(2_000L)

    val account = MutableStateFlow(initialAccount)
    val lastSyncedAt = MutableStateFlow<Long?>(null)
    var requestedProvider: SyncProvider? = null
    var completedCode: String? = null
    var beginSignInResult: Result<String> = Result.success(AUTHORIZE_URL)
    var completeSignInResult: Result<Unit> = Result.success(Unit)
    var syncNowResult: SyncOutcomeSummary = SyncOutcomeSummary.Success(1_000L)
    var signOutCalled = false
    val signInFailure = MutableStateFlow<SignInFailure?>(null)
    var failureShownCount = 0

    override fun observeAccount(): Flow<SyncAccountState> = account

    override fun observeLastSyncedAt(): Flow<Long?> = lastSyncedAt

    override fun observeAutomaticSync(): Flow<Boolean> = automaticSync

    override suspend fun setAutomaticSync(enabled: Boolean) {
        automaticSync.value = enabled
    }

    override fun observeSyncStatus(): Flow<SyncStatus> = status

    override suspend fun resyncEverything(): SyncOutcomeSummary {
        resyncCalls++
        return resyncResult
    }

    override suspend fun beginSignIn(provider: SyncProvider): Result<String> {
        requestedProvider = provider
        return beginSignInResult
    }

    override suspend fun completeSignIn(authCode: String): Result<Unit> {
        completedCode = authCode
        if (completeSignInResult.isSuccess) account.value = SyncAccountState.SignedIn("person@example.com")
        return completeSignInResult
    }

    override fun observeSignInFailure(): Flow<SignInFailure?> = signInFailure

    override fun signInFailureShown() {
        failureShownCount++
        signInFailure.value = null
    }

    override suspend fun signOut() {
        signOutCalled = true
        account.value = SyncAccountState.SignedOut
    }

    override suspend fun syncNow(): SyncOutcomeSummary = syncNowResult

    val resolutions = mutableListOf<AccountChangeChoice>()
    var resolveResult: SyncOutcomeSummary = SyncOutcomeSummary.Success(3_000L)

    /** Answering clears the mismatch, as the engine does by adopting the signed-in account. */
    override suspend fun resolveAccountChange(choice: AccountChangeChoice): SyncOutcomeSummary {
        resolutions += choice
        if (resolveResult is SyncOutcomeSummary.Success) status.value = status.value.copy(accountChanged = false)
        return resolveResult
    }

    companion object {
        const val AUTHORIZE_URL = "https://project.supabase.co/auth/v1/authorize?provider=github"
    }
}
