@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionMembership
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.LibraryPresence
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.feature.progress.api.CatalogToken
import com.codingpit.muviss.feature.progress.api.EpisodeOrdering
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.api.LibraryTickResult
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchProviders
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal class FakeDetailRepo(
    private val details: MediaDetails,
    private val watchProviders: Result<WatchProviders> = Result.success(WatchProviders()),
    private val recommendations: Result<PagedResult<MediaSummary>> = Result.success(PagedResult(emptyList(), 1, 1)),
    private val similar: Result<PagedResult<MediaSummary>> = Result.success(PagedResult(emptyList(), 1, 1)),
    var detailsFailure: Throwable? = null,
) : SearchRepository {
    override suspend fun search(query: String, page: Int) = Result.success(PagedResult(emptyList<MediaSummary>(), 1, 1))
    override suspend fun trending() = Result.success(emptyList<MediaSummary>())

    /** Answers held by the test, taken one per [details] call in call order, so two refreshes can overlap (#1256). Empty answers at once. */
    val heldAnswers = ArrayDeque<CompletableDeferred<Result<MediaDetails>>>()

    override suspend fun details(id: MediaId) = heldAnswers.removeFirstOrNull()?.await()
        ?: detailsFailure?.let { Result.failure<MediaDetails>(it) }
        ?: Result.success(details)
    override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean) = Result.success(PagedResult(emptyList<MediaSummary>(), 1, 1))
    override suspend fun genres(type: MediaType, fresh: Boolean) = Result.success(emptyList<Genre>())
    override suspend fun watchProviders(id: MediaId) = watchProviders
    override suspend fun recommendations(id: MediaId, page: Int, fresh: Boolean) = recommendations
    override suspend fun similar(id: MediaId, page: Int, fresh: Boolean) = similar
    override suspend fun episodeDetails(episodeId: EpisodeId) = Result.success(EpisodeDetails(episodeId, "Episode", episodeId.seasonNumber, episodeId.episodeNumber))
}

/** Bundles [FakeDetailRepo]'s independently-loaded-section fakes into one test-helper param, keeping [DetailViewModelTest.viewModel]'s parameter count under detekt's LongParameterList threshold. */
internal data class DetailRepoFakes(
    val triageApi: FakeTriageApi = FakeTriageApi(),
    val watchProviders: Result<WatchProviders> = Result.success(WatchProviders()),
    val recommendations: Result<PagedResult<MediaSummary>> = Result.success(PagedResult(emptyList(), 1, 1)),
    val similar: Result<PagedResult<MediaSummary>> = Result.success(PagedResult(emptyList(), 1, 1)),
    val detailsFailure: Throwable? = null,
    val connectivity: ConnectivityMonitor = ConnectivityMonitor.AlwaysOnline,
    /** Hands the test the repository, to change what it answers mid-test. */
    val onRepo: (FakeDetailRepo) -> Unit = {},
)

internal class FakeCollectionApi : CollectionApi {
    private val membership = MutableStateFlow<CollectionMembership?>(null)
    val added = mutableListOf<MediaId>()
    val removed = mutableListOf<MediaId>()
    val restored = mutableListOf<MediaId>()

    /** The library snapshot offline-first Detail renders first (EPIC 30, #73). */
    var saved: MediaDetails? = null

    /** Holds the next [savedDetails] read until the test completes it, once, so a later load can overtake it (#1256). */
    var holdNextSavedRead: CompletableDeferred<Unit>? = null

    override suspend fun savedDetails(mediaId: MediaId): MediaDetails? {
        holdNextSavedRead?.let { gate ->
            holdNextSavedRead = null
            gate.await()
        }
        return saved
    }

    /** The snapshot of a removed title, which offline Detail shows read-only (#1256). */
    var removedSnapshot: MediaDetails? = null

    /**
     * Runs after [removedDetails] has answered, as a remote restore can land while the screen is still reading the
     * removed copy (#1256): the answer already taken is the removed snapshot, and the library now says saved.
     */
    var onRemovedDetailsAnswered: (suspend () -> Unit)? = null

    override suspend fun removedDetails(mediaId: MediaId): MediaDetails? {
        val answer = removedSnapshot.takeIf { membership.value == null && mediaId in removed }
        onRemovedDetailsAnswered?.invoke()
        return answer
    }

    /** When set, the next membership collection fails before emitting, as a broken library read would. */
    var failNextMembershipObservation = false

    override fun observeMembership(mediaId: MediaId): Flow<CollectionMembership?> = flow {
        if (failNextMembershipObservation) {
            failNextMembershipObservation = false
            error("library read failed")
        }
        emitAll(membership)
    }

    /** Detail must never read the whole library for one title's status (#600); a call here is a regression. */
    override fun observeSummaries(): Flow<List<CollectionSummary>> = error("Detail reads one title's membership, never the whole library (#600)")

    /** Sets the derived status Detail sees on the title's own membership (EPIC 51, #545). */
    fun setStatus(mediaId: MediaId, status: WatchStatus) {
        membership.value = (membership.value ?: CollectionMembership(mediaId, favorite = false)).copy(status = status)
    }

    /** Each add's stamp and Snapshot, as the real `add` writes them; a restore leaves both as they were (ADR 0037). */
    val addedAt = mutableMapOf<MediaId, Long>()
    val snapshots = mutableMapOf<MediaId, MediaDetails>()
    private var stamps = 0L

    override suspend fun add(details: MediaDetails) {
        added += details.summary.id
        addedAt[details.summary.id] = ++stamps
        snapshots[details.summary.id] = details
        membership.value = CollectionMembership(details.summary.id, favorite = false)
    }

    /** The user fields each removed entry held, so a restore can bring them back as the real one does. */
    private val removedEntries = mutableMapOf<MediaId, CollectionMembership?>()

    override suspend fun remove(mediaId: MediaId) {
        removed += mediaId
        removedEntries[mediaId] = membership.value
        membership.value = null
    }

    override suspend fun presence(mediaId: MediaId): LibraryPresence = when {
        membership.value != null -> LibraryPresence(LibraryState.SAVED, addedAtEpochMs = addedAt[mediaId])
        mediaId in removed -> LibraryPresence(LibraryState.REMOVED, addedAtEpochMs = addedAt[mediaId])
        else -> LibraryPresence(LibraryState.ABSENT, addedAtEpochMs = null)
    }

    /** Un-deletes the entry with the user fields it held when removed (the real one keeps them and the stored Snapshot too). */
    override suspend fun restore(mediaId: MediaId) {
        restored += mediaId
        membership.value = removedEntries[mediaId] ?: CollectionMembership(mediaId, favorite = false)
    }

    /** When set, [setFavorite] waits here before it writes, so a test can hold an edit mid-IO. */
    var favoriteGate: CompletableDeferred<Unit>? = null

    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) {
        favoriteGate?.await()
        membership.value = membership.value?.copy(favorite = favorite)
    }

    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) {
        membership.value = membership.value?.copy(notificationsMuted = muted)
    }

    override suspend fun setRating(mediaId: MediaId, rating: Int?) {
        membership.value = membership.value?.copy(rating = rating)
    }

    override suspend fun setNote(mediaId: MediaId, note: String?) {
        membership.value = membership.value?.copy(note = note)
    }

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) {
        membership.value = membership.value?.copy(revisitWillingness = willing)
    }

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) {
        membership.value = membership.value?.copy(coWatchPinned = pinned)
    }

    override suspend fun refreshAndFindNewEpisodes(): List<NewEpisodesResult> = error("not used")
}

/**
 * Models rewatch history the way the real one does (ADR 0011): plays are the
 * record, `seen` follows from whether any remain. Tests that only care about
 * ticks can still read [seenIds].
 */
internal class FakeProgressApi : ProgressApi {
    private val plays = MutableStateFlow<Map<EpisodeId, List<Long>>>(emptyMap())
    val markedSeasons = mutableListOf<Season>()
    val unmarkedSeasons = mutableListOf<Season>()
    val markedShows = mutableListOf<List<Season>>()
    val markedPrevious = mutableListOf<EpisodeId>()
    val clearedEpisodes = mutableListOf<EpisodeId>()
    var now = 1_000L
    var writeFailure: Exception? = null

    val seenIds: Set<EpisodeId> get() = plays.value.filterValues { it.isNotEmpty() }.keys

    /** The stored episode catalog offline-first Detail renders first (EPIC 30, #73). */
    var stored: List<Season>? = null

    override suspend fun storedSeasons(mediaId: MediaId): List<Season>? = stored

    private fun addPlay(episodeId: EpisodeId) {
        plays.value = plays.value + (episodeId to (plays.value[episodeId].orEmpty() + now))
    }

    /** Holds back every seen-episodes emission until set, as a slow progress read does (#779). */
    val seenReady = MutableStateFlow(true)

    /**
     * What the screen's own collection sees, when it differs from the live state: the first collection (the view
     * model's, at construction) emits this and then stays quiet, while every later read — a write's fresh `first()`
     * — sees the live plays. Lets a test hold the UI's copy of "seen" behind a fresh read.
     */
    var firstCollectionSnapshot: Set<EpisodeId>? = null
    private var seenCollections = 0

    /** When set, the next seen-episodes collection fails before emitting, as a broken progress read would. */
    var failNextSeenObservation = false

    /** Collectors of the seen-episodes flow that are running now: a reload must replace one, never add a second. */
    var activeSeenCollectors = 0
        private set

    override fun observeSeenEpisodes(mediaId: MediaId): Flow<Set<EpisodeId>> = flow {
        if (failNextSeenObservation) {
            failNextSeenObservation = false
            error("progress read failed")
        }
        activeSeenCollectors++
        try {
            seenReady.first { it }
            val snapshot = if (seenCollections++ == 0) firstCollectionSnapshot else null
            if (snapshot != null) {
                emit(snapshot)
                awaitCancellation()
            }
            emitAll(plays.map { all -> all.filterValues { it.isNotEmpty() }.keys })
        } finally {
            activeSeenCollectors--
        }
    }

    // Watch-next (EPIC 22) — this fake's subject never asks for it.
    override fun observeWatchNext(): Flow<List<WatchNextItem>> = flowOf(emptyList())
    override suspend fun refreshWatchNextCatalogs() = Unit

    override fun observeSeenActivityEpochDays(): Flow<Set<Long>> = MutableStateFlow(emptySet())

    override fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = plays.map { all -> all.filterValues { it.isNotEmpty() }.mapValues { it.value.size } }

    /**
     * While false, a plays collection emits what is stored when it starts and then holds every later write back, as a
     * slow observer does: the screen's long-lived copy goes stale while a fresh `first()` still reads the truth.
     */
    val playsLive = MutableStateFlow(true)

    private fun playsOf(episodeId: EpisodeId, all: Map<EpisodeId, List<Long>>) = all[episodeId].orEmpty().sortedDescending().map { EpisodePlay(episodeId, it) }

    override fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = flow {
        emit(playsOf(episodeId, plays.value))
        playsLive.first { it }
        emitAll(plays.map { all -> playsOf(episodeId, all) })
    }

    override fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = flowOf(emptyMap())

    override fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = flowOf(emptyList())

    override suspend fun setEpisodeSeen(episodeId: EpisodeId, seen: Boolean) {
        writeFailure?.let { throw it }
        if (seen) {
            if (plays.value[episodeId].isNullOrEmpty()) addPlay(episodeId)
        } else {
            plays.value = plays.value - episodeId
        }
    }

    /** The catalog each on-screen tick carried, newest last. */
    val tickedWithCatalog = mutableListOf<List<Season>>()

    override suspend fun tickEpisode(episodeId: EpisodeId, seen: Boolean, displayed: List<Season>) {
        tickedWithCatalog += displayed
        setEpisodeSeen(episodeId, seen)
    }

    /** The library [tickAddingToLibrary] saves into; set by [over]. */
    private var library: CollectionApi? = null

    fun over(collection: CollectionApi): FakeProgressApi = apply { library = collection }

    /** Stand-ins for the Delete all data count and the title's catalog write count, which [catalogToken] reads. */
    var erasures = 0L
    var revision = 0L

    override fun catalogToken(mediaId: MediaId) = CatalogToken(mediaId, erasures, revision)

    /** The token each tick was published under, newest last. */
    val tickedTokens = mutableListOf<CatalogToken?>()

    override suspend fun tickAddingToLibrary(mediaId: MediaId, details: MediaDetails?, tick: LibraryTick, catalog: CatalogToken?): LibraryTickResult? {
        tickedTokens += catalog
        // As the real use case: an absent title is added from [details] (and refused, null, without them), a removed one
        // is restored, a saved one is left alone. No library wired: the tick writes as if the title were saved.
        val state = library?.presence(mediaId)?.state ?: LibraryState.SAVED
        if (state == LibraryState.ABSENT && details == null) return null
        when (state) {
            LibraryState.ABSENT -> checkNotNull(library).add(checkNotNull(details))
            LibraryState.REMOVED -> checkNotNull(library).restore(mediaId)
            LibraryState.SAVED -> Unit
        }
        val adding = state != LibraryState.SAVED
        val seasons = details?.seasons.orEmpty()
        val written = when (tick) {
            is LibraryTick.Single -> listOf(tick.episodeId).also { tickEpisode(tick.episodeId, true, seasons) }
            LibraryTick.Movie -> listOf(EpisodeId.forMovie(mediaId)).also { tickMovie(mediaId, true) }
            is LibraryTick.SeasonAired -> markSeasonAiredSeen(tick.season, tick.todayEpochDay)
            is LibraryTick.ShowAired -> markShowAiredSeen(tick.seasons, tick.todayEpochDay)
            is LibraryTick.UpTo -> markPreviousSeen(tick.seasons, tick.target)
            is LibraryTick.Rewatch -> listOf(tick.episodeId).also { recordPlay(tick.episodeId) }
            LibraryTick.Add -> emptyList()
        }
        return LibraryTickResult(adding, written)
    }

    override suspend fun recordPlay(episodeId: EpisodeId) = addPlay(episodeId)

    override suspend fun removeLatestPlay(episodeId: EpisodeId) {
        val remaining = plays.value[episodeId].orEmpty().dropLast(1)
        plays.value = if (remaining.isEmpty()) plays.value - episodeId else plays.value + (episodeId to remaining)
    }

    override suspend fun clearPlays(episodeId: EpisodeId) {
        clearedEpisodes += episodeId
        plays.value = plays.value - episodeId
    }

    override suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long) {
        episodeIds.filter { plays.value[it].isNullOrEmpty() }.forEach { addPlay(it) }
    }

    override suspend fun removePlay(playId: String) = error("not used")

    override suspend fun markSeasonAiredSeen(season: Season, todayEpochDay: Long): List<EpisodeId> {
        markedSeasons += season
        return airedUnseen(listOf(season), todayEpochDay).onEach { addPlay(it) }
    }

    override suspend fun markShowAiredSeen(seasons: List<Season>, todayEpochDay: Long): List<EpisodeId> {
        markedShows += seasons
        return airedUnseen(seasons, todayEpochDay).onEach { addPlay(it) }
    }

    private fun airedUnseen(seasons: List<Season>, todayEpochDay: Long): List<EpisodeId> = seasons
        .flatMap { it.episodes }
        .filter { episode ->
            val airDate = episode.airDateEpochDay
            airDate != null && airDate <= todayEpochDay && plays.value[episode.id].isNullOrEmpty()
        }
        .map { it.id }

    override suspend fun unmarkSeason(season: Season) {
        unmarkedSeasons += season
        season.episodes.forEach { removeLatestPlay(it.id) }
    }

    override suspend fun unmarkShow(seasons: List<Season>) {
        seasons.forEach { unmarkSeason(it) }
    }

    override suspend fun undoBulkMark(episodeIds: List<EpisodeId>) {
        episodeIds.forEach { removeLatestPlay(it) }
    }

    /**
     * Runs once, at the start of the next [markPreviousSeen] call, as a progress write from another view model does
     * between the caller's seen read and this write (#945). Lets a test tick what the caller still thought unseen.
     */
    var beforeNextMarkPreviousSeen: (suspend () -> Unit)? = null

    override suspend fun markPreviousSeen(seasons: List<Season>, target: EpisodeId): List<EpisodeId> {
        markedPrevious += target
        val race = beforeNextMarkPreviousSeen
        beforeNextMarkPreviousSeen = null
        race?.invoke()
        return EpisodeOrdering.upToInclusive(seasons, target).filter { it !in seenIds }.onEach { addPlay(it) }
    }

    override suspend fun markAllAiredSeen(seasons: List<Season>, todayEpochDay: Long) = Unit

    override suspend fun clearProgress(mediaId: MediaId) {
        plays.value = emptyMap()
    }

    override suspend fun setMovieWatched(mediaId: MediaId, watched: Boolean) = setEpisodeSeen(EpisodeId.forMovie(mediaId), watched)
}
