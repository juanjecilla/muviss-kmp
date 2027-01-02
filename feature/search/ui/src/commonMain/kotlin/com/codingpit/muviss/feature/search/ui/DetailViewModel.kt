package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.connectivity.reconnections
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.progress.api.CatalogToken
import com.codingpit.muviss.feature.progress.api.EpisodeOrdering
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.api.LibraryTickResult
import com.codingpit.muviss.feature.progress.api.NextEpisodes
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.error_generic
import com.codingpit.muviss.feature.search.ui.generated.resources.movie_marked_watched
import com.codingpit.muviss.feature.search.ui.generated.resources.refresh_failed
import com.codingpit.muviss.feature.search.ui.generated.resources.removed_from_library
import com.codingpit.muviss.feature.search.ui.generated.resources.removed_offline
import com.codingpit.muviss.feature.search.ui.generated.resources.tick_caught_up
import com.codingpit.muviss.feature.search.ui.generated.resources.tick_needs_details
import com.codingpit.muviss.feature.search.ui.generated.resources.tick_next_seen
import com.codingpit.muviss.feature.search.ui.generated.resources.undo_caught_up_through
import com.codingpit.muviss.feature.search.ui.generated.resources.undo_season_seen
import com.codingpit.muviss.feature.search.ui.generated.resources.undo_show_seen
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.triage.api.TriageApi
import com.codingpit.muviss.feature.triage.api.TriageVerdict
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchProviders
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class DetailUiState(
    val loading: Boolean = true,
    val details: MediaDetails? = null,
    /**
     * The episode catalog as it stood before [details] loaded (#1408, #1409). A tick publishes its catalog under this
     * token, so a catalog written or an erase run after the load cannot be overwritten by [details]. Null until loaded.
     */
    val catalogToken: CatalogToken? = null,
    val error: UiText? = null,
    /**
     * Set when [details] is the saved copy and the refresh from TMDB failed —
     * e.g. offline. The screen keeps showing the saved title with a banner and
     * Retry, instead of an error page for something already on the device
     * (EPIC 30, #73).
     */
    val staleNotice: UiText? = null,
    val saved: Boolean = false,
    /**
     * Set when [details] is the snapshot of a title the person removed (#1256), shown because the network could not
     * answer. Cleared by a network answer, or by the title being saved again (Add).
     */
    val removedSnapshot: Boolean = false,
    /** Whether the library has reported this title's membership at least once; until then [saved] is only a guess (#779). */
    val membershipLoaded: Boolean = false,
    /** Whether progress has reported this title's seen episodes at least once; until then [seenEpisodes] is empty, not "nothing seen" (#779). */
    val progressLoaded: Boolean = false,
    val favorite: Boolean = false,
    /** Per-show new-episode notification opt-out (EPIC 5); only meaningful while [saved] is true. */
    val notificationsMuted: Boolean = false,
    /** Personal 1-10 rating, or null for unrated (EPIC 15); only meaningful while [saved] is true. */
    val rating: Int? = null,
    /** Personal free-text note, or null for none (EPIC 15); only meaningful while [saved] is true. */
    val note: String? = null,
    /**
     * Whether the user would watch this again with someone (EPIC 41, ADR 0022).
     * Null means they have never answered, which is not the same as "no": an
     * unanswered title follows the co-watch default, an answered one does not.
     */
    val revisitWillingness: Boolean? = null,
    /** Seen episode ids (movies use the single id from [EpisodeId.forMovie]) — drives checkmarks, season bars, and the movie toggle. */
    val seenEpisodes: Set<EpisodeId> = emptySet(),
    /**
     * Whether the per-device "Count specials toward progress" setting is on (#938, ADR 0037). Off by default; while off,
     * an unseen aired special leaves the primary action on "Caught up" rather than "Special unseen".
     */
    val specialsCounted: Boolean = false,
    /** Null while loading; an empty [WatchProviders] once loaded means "hide the section" — no failure surfaced, it's a nice-to-have. */
    val watchProviders: WatchProviders? = null,
    /** "More like this" row (EPIC 16): recommendations, falling back to similar titles when TMDB has no recommendations for this title. Empty hides the row. */
    val moreLikeThis: List<MediaSummary> = emptyList(),
    /** True when this title was skipped during triage (ADR 0010) — the only way back once the undo snackbar has gone. */
    val skipped: Boolean = false,
    /** The day a pending Snooze brings this title back (EPIC 42), or null if it has none. */
    val snoozedUntilEpochDay: Long? = null,
    /** How many times each episode has been watched (ADR 0011); absent means never. */
    val playCounts: Map<EpisodeId, Int> = emptyMap(),
    /** The title's derived [WatchStatus] (ADR 0005), or null when it is not in the library. Read from the library, never stored. */
    val watchStatus: WatchStatus? = null,
    /** Set right after a bulk mark, so its snackbar can take back exactly those ticks. */
    val pendingUndo: BulkMarkUndo? = null,
    /** Whether a tick plays its motion: the master switch AND the tick switch (EPIC 52). Haptics ignore it. */
    val animateTicks: Boolean = true,
    /** Set by the tick that leaves nothing aired unseen, so the screen can burst once; cleared by `consumeCelebration()`. */
    val celebration: Celebration? = null,
    /** Why a write did nothing, shown once and cleared by `consumeNotice()` (#1183). */
    val notice: UiText? = null,
) {
    /** A removed title shown from its snapshot (#1256): no progress or library write is offered until Add restores it. */
    val readOnly: Boolean get() = removedSnapshot && !saved

    fun isSeen(episodeId: EpisodeId): Boolean = episodeId in seenEpisodes

    /**
     * Watched or Finished: the two statuses a Completion leads to, and the only ones Detail offers
     * "What's next?" on (EPIC 51, #545). Derived from [watchStatus], never stored.
     */
    val completed: Boolean get() = watchStatus == WatchStatus.WATCHED || watchStatus == WatchStatus.FINISHED

    /** Viewings recorded for [episodeId]; 0 for an episode never watched. */
    fun playCountOf(episodeId: EpisodeId): Int = playCounts[episodeId] ?: 0

    fun seenCountIn(season: Season): Int = season.episodes.count { it.id in seenEpisodes }

    val movieWatched: Boolean
        get() = details?.let { EpisodeId.forMovie(it.id) in seenEpisodes } ?: false

    /** How many times the movie has been watched, for the "watched 3x" line under its toggle. */
    val moviePlayCount: Int
        get() = details?.let { playCountOf(EpisodeId.forMovie(it.id)) } ?: 0
}

/**
 * What a bulk "mark seen" just wrote, so its snackbar can undo precisely that
 * and nothing else.
 *
 * The ids matter: a season mark skips episodes already seen, so undoing by
 * re-deriving "everything in the season" would strip viewings the action never
 * added.
 */
data class BulkMarkUndo(
    val episodeIds: List<EpisodeId>,
    val message: UiText,
    /** The tick that offered this undo also put the title in the library (ADR 0037): Undo takes the entry back out. */
    val createdEntry: Boolean = false,
    /** This is the undo of a removal from the library (#721): Undo brings the entry back as it was. */
    val removedFromLibrary: Boolean = false,
    /**
     * Names this offer across the copies an ownership release makes of it (#1212). Undo acts on the offer still pending
     * with the same id, so a tap queued behind an edit still takes back what it was offered for.
     */
    val id: Int = 0,
)

/**
 * Loads a title's detail and mirrors its library membership and watch
 * progress through [CollectionApi] and [ProgressApi] — the collection and
 * progress features' public contracts, never their domain/data/ui — so this
 * feature can offer add/remove, favorite, and episode-tracking controls
 * without depending on how either is implemented.
 */
@Suppress("LongParameterList") // the seventh is the connectivity signal (#249), defaulted so tests can leave it out
class DetailViewModel(
    private val mediaId: MediaId,
    private val loadDetail: MediaDetailUseCase,
    private val peers: DetailPeers,
    private val loadWatchProviders: WatchProvidersUseCase,
    private val loadMoreLikeThis: MoreLikeThisUseCase,
    private val clock: AppClock,
    connectivity: ConnectivityMonitor = ConnectivityMonitor.AlwaysOnline,
    animateTicks: Flow<Boolean> = flowOf(true),
    /** The per-device "Count specials toward progress" setting (#938); the primary action reads it. Off by default. */
    countSpecials: Flow<Boolean> = flowOf(false),
) : ViewModel() {

    private val collectionApi: CollectionApi get() = peers.collection
    private val progressApi: ProgressApi get() = peers.progress
    private val triageApi: TriageApi get() = peers.triage

    private val _state = MutableStateFlow(DetailUiState())
    val state: StateFlow<DetailUiState> = _state.asStateFlow()

    /** Serializes the check-then-add of [addIfAbsent], so only one concurrent caller can claim the entry. */
    private val membershipLock = Mutex()

    /**
     * Serializes every tap that writes progress and then publishes an Undo. Two taps overlap while the first is
     * suspended on IO; the tap that created the library entry can publish its Undo last, and Undo would then
     * remove the entry while the other episode stays seen. The fresh seen-read sits inside the lock too, so a
     * double tap on one episode cannot pass the guard twice. Always taken before [membershipLock], never after.
     */
    private val writeLock = Mutex()

    /**
     * Runs [block] as a reporting coroutine, one write at a time (see [writeLock]). A read-only snapshot of a removed
     * title (#1256) takes no write, except the Undo that [allowedWhenReadOnly] names: an Undo the person already holds
     * must still be able to take its entry back.
     */
    private fun launchWrite(allowedWhenReadOnly: Boolean = false, block: suspend () -> Unit) {
        viewModelScope.launchReporting {
            writeLock.withLock {
                if (!allowedWhenReadOnly && _state.value.readOnly) return@withLock
                block()
            }
        }
    }

    /** A reconnection came while nothing was failing yet; see the init block. */
    private var reconnectedBeforeFailure = false

    /** The library's read of this title (membership, status, user fields). Replaces any earlier collector, so there is never more than one. */
    private var membershipObservation: Job? = null

    /** The seen episodes of this title. Replaces any earlier collector; [DetailUiState.progressLoaded] stays false until one emits. */
    private var progressObservation: Job? = null

    // Declared above init on purpose: init runs load(), which starts both collectors synchronously when the
    // reads are immediate, and a property initializer declared after init would run afterwards and reset the
    // Job it just stored, leaving that collector uncancellable (#1296).

    /** "Today" for aired-vs-unaired decisions in the season list. */
    val todayEpochDay: Long get() = clock.todayEpochDay()

    /**
     * What the primary button does for [state] (ADR 0037). The next episode comes from progress's shared query over
     * the seasons this screen holds, so the button and the Progress tab use one ordering (#779).
     */
    internal fun primaryAction(state: DetailUiState): PrimaryAction {
        val seasons = state.details?.seasons.orEmpty()
        val next = if (seasons.isEmpty()) NextEpisodes.NONE else progressApi.nextEpisodes(seasons, state.seenEpisodes, todayEpochDay)
        return primaryActionFor(state, next)
    }

    /**
     * The notice the latest refresh left, or null while no refresh is failing. It is kept whatever the screen shows, so
     * the notice over a copy can be recomputed when membership changes (see [withNotice]) (#1256). Declared before [init]:
     * the first load can fail synchronously there, and a later initializer would reset the value it stored.
     */
    private var refreshNotice: UiText? = null

    /**
     * Numbers each [load], so only the latest one started may write what a refresh decides (the copy, the removed
     * snapshot, [refreshNotice], the error page). Refreshes overlap: Retry stays enabled over a copy, and a reconnection
     * reloads while a request is in flight. An earlier load that answers after a later one started, in either order, is
     * dropped, so no stale answer or failure lands on top of the latest one (#1256). Declared before [init] for the
     * reason [refreshNotice] is.
     */
    private var loadGeneration = 0

    /**
     * The notice a state shows, derived from the state itself rather than accumulated: the removal notice while a
     * removed snapshot is on screen, else the latest refresh failure over a copy, else none. Every write that changes
     * the copy or membership runs through here, so no write can leave a notice from an earlier state (#1256).
     */
    private fun DetailUiState.withNotice(): DetailUiState = copy(
        staleNotice = when {
            removedSnapshot -> UiText.Resource(Res.string.removed_offline)
            details != null -> refreshNotice
            else -> null
        },
    )

    init {
        load()
        animateTicks
            .onEach { animate -> _state.update { it.copy(animateTicks = animate) } }
            .launchInReporting(viewModelScope)
        countSpecials
            .onEach { counted -> _state.update { it.copy(specialsCounted = counted) } }
            .launchInReporting(viewModelScope)
        triageApi.observeDecision(mediaId)
            .onEach { decision -> _state.update { it.copy(skipped = decision?.verdict == TriageVerdict.SKIP) } }
            .launchInReporting(viewModelScope)
        // A Snooze and a decision are mutually exclusive by construction, so
        // the two banners can never both show (ADR 0023).
        triageApi.observeSnooze(mediaId)
            .onEach { snooze -> _state.update { it.copy(snoozedUntilEpochDay = snooze?.dueAtEpochDay) } }
            .launchInReporting(viewModelScope)
        progressApi.observePlayCounts(mediaId)
            .onEach { counts -> _state.update { it.copy(playCounts = counts) } }
            .launchInReporting(viewModelScope)
        // Back online with an error page or a stale notice up: fetch again (#249).
        connectivity.reconnections()
            .onEach { if (_state.value.error != null || _state.value.staleNotice != null) load() else reconnectedBeforeFailure = true }
            .launchInReporting(viewModelScope)
        // A reconnection can land while a request is still in flight and fail
        // after it: remembered, it buys that failure one retry, no more (#249).
        _state.map { it.error != null || it.staleNotice != null }
            .distinctUntilChanged()
            .filter { showing -> showing && reconnectedBeforeFailure }
            .onEach {
                reconnectedBeforeFailure = false
                load()
            }
            .launchInReporting(viewModelScope)
    }

    /**
     * Offline-first (EPIC 30, #73): a saved title renders from the library
     * snapshot and the stored episode catalog at once, then the network answer
     * replaces it. A failed refresh over saved data is a [DetailUiState.staleNotice],
     * not an error — only a title with nothing on the device shows the error page.
     */
    fun load() {
        val generation = ++loadGeneration
        viewModelScope.launchReporting {
            refreshNotice = null
            // Taken before anything below suspends: the details this load brings are only as new as the catalog at this point.
            val token = progressApi.catalogToken(mediaId)
            if (_state.value.details == null) {
                val local = savedCopy()
                if (generation != loadGeneration) return@launchReporting
                _state.update {
                    it.copy(loading = local == null, details = local, catalogToken = token, error = null).withNotice()
                }
            } else {
                _state.update { it.copy(error = null).withNotice() }
            }
            // The library and progress observers are restarted after the clearing above, never before it: a read
            // that fails before its first emission sets the error page, and that must not be wiped by this reload.
            // Without a restart, a read that failed before reporting leaves its button loading for good.
            observeMembership()
            observeProgress()
            val answer = loadDetail(mediaId)
            if (generation != loadGeneration) return@launchReporting
            answer.fold(
                onSuccess = { d ->
                    refreshNotice = null
                    _state.update {
                        it.copy(loading = false, details = d, catalogToken = token, removedSnapshot = false).withNotice()
                    }
                },
                onFailure = { e ->
                    // A removed title has no saved copy, so it would fall through to the error page. Its snapshot is
                    // on the device: show it read-only instead, and say so (#1256). Every failure is recorded, not only
                    // the first, so a Retry that fails differently is the notice a later Add shows.
                    val removed = if (_state.value.details == null) removedCopy() else null
                    if (generation != loadGeneration) return@launchReporting
                    refreshNotice = e.toUiText(UiText.Resource(Res.string.refresh_failed))
                    _state.update {
                        // Decided from the current membership: a restore that landed while the copy was read is saved, so
                        // it comes up as a saved title over its copy, never as a removed one.
                        when {
                            removed != null -> it.copy(loading = false, details = removed, removedSnapshot = !it.saved)
                            it.removedSnapshot -> it.copy(loading = false)
                            it.details != null -> it.copy(loading = false)
                            else -> it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic)))
                        }.withNotice()
                    }
                },
            )
        }
        loadWhereToWatch()
        loadMoreLikeThisRow()
    }

    private fun observeMembership() {
        membershipObservation?.cancel()
        var reportedThisRun = false
        membershipObservation = collectionApi.observeMembership(mediaId)
            .onEach { membership ->
                reportedThisRun = true
                _state.update {
                    it.copy(
                        membershipLoaded = true,
                        saved = membership != null,
                        // Saved again (Add): the snapshot is the library's now, and a later removal must not inherit it.
                        removedSnapshot = it.removedSnapshot && membership == null,
                        favorite = membership?.favorite ?: false,
                        notificationsMuted = membership?.notificationsMuted ?: false,
                        rating = membership?.rating,
                        note = membership?.note,
                        revisitWillingness = membership?.revisitWillingness,
                        // Derived by the library for this one title (ADR 0005), in the same read as membership.
                        // Null for a title not in the library, so only a saved, completed title offers "What's next?".
                        watchStatus = membership?.status,
                    ).withNotice()
                }
            }
            .catch { e ->
                failedBeforeReporting(e, reportedThisRun)
                throw e
            }
            .launchInReporting(viewModelScope)
    }

    private fun observeProgress() {
        progressObservation?.cancel()
        var reportedThisRun = false
        progressObservation = progressApi.observeSeenEpisodes(mediaId)
            .onEach { seen ->
                reportedThisRun = true
                _state.update { it.copy(seenEpisodes = seen, progressLoaded = true) }
            }
            .catch { e ->
                failedBeforeReporting(e, reportedThisRun)
                throw e
            }
            .launchInReporting(viewModelScope)
    }

    /**
     * A read that dies before it has reported leaves its button on Loading for good, with nothing to retry from. So
     * it shows the error page instead, and Retry re-subscribes through [load]. Once this read has reported, a later
     * failure keeps the last answer: that is stale, not broken. [reported] is per subscription, not per title: a
     * restarted read that fails before its own first emission must not hide behind the previous subscription's answer.
     */
    private fun failedBeforeReporting(e: Throwable, reported: Boolean) {
        if (reported) return
        _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) }
    }

    /** The snapshot of a removed title plus its stored catalog (#1256), or null when it is not removed. */
    private suspend fun removedCopy(): MediaDetails? {
        val removed = runCatching { collectionApi.removedDetails(mediaId) }.getOrNull() ?: return null
        val seasons = if (mediaId.type == MediaType.TV) runCatching { progressApi.storedSeasons(mediaId) }.getOrNull().orEmpty() else emptyList()
        return removed.copy(seasons = seasons)
    }

    /** The library snapshot plus the stored episode catalog, or null for a title that is not saved. */
    private suspend fun savedCopy(): MediaDetails? {
        val saved = runCatching { collectionApi.savedDetails(mediaId) }.getOrNull() ?: return null
        val seasons = if (mediaId.type == MediaType.TV) runCatching { progressApi.storedSeasons(mediaId) }.getOrNull().orEmpty() else emptyList()
        return saved.copy(seasons = seasons)
    }

    /**
     * Loaded independently of [load]: a provider outage here shouldn't block
     * showing the title's details, so failure just leaves the section hidden
     * rather than surfacing an error.
     */
    private fun loadWhereToWatch() {
        viewModelScope.launchReporting {
            loadWatchProviders(mediaId).onSuccess { providers ->
                _state.update { it.copy(watchProviders = providers) }
            }
        }
    }

    /**
     * Loaded independently of [load], same as [loadWhereToWatch]: "More like
     * this" is a nice-to-have, so a failure just leaves the row hidden rather
     * than surfacing an error. [MoreLikeThisUseCase] owns the
     * recommendations-with-similar-fallback choice.
     */
    private fun loadMoreLikeThisRow() {
        viewModelScope.launchReporting {
            // Suggestions follow Muted Genres like the other suggestion surfaces (ADR 0031), the session
            // chip included. The title being viewed was opened on purpose and is never filtered.
            val muted = peers.settings.observeMuting().first().effective
            val items = loadMoreLikeThis(mediaId).getOrNull()?.items.orEmpty().filterNot(muted::hides)
            _state.update { it.copy(moreLikeThis = items) }
        }
    }

    /** Clears a SKIP so the title can come back around in the deck. */
    fun unskip() {
        viewModelScope.launchReporting { triageApi.restore(mediaId) }
    }

    /** Drops a pending Snooze so the title is deck-eligible again now (EPIC 42). */
    fun unsnooze() {
        viewModelScope.launchReporting { triageApi.unsnooze(mediaId) }
    }

    /** Adds the loaded title to the library, or removes it if already saved. */
    fun toggleSaved() {
        viewModelScope.launchReporting {
            if (_state.value.saved) collectionApi.remove(mediaId) else addIfAbsent()
        }
    }

    /** Acknowledges [DetailUiState.notice] once it has been shown. */
    fun consumeNotice() = _state.update { it.copy(notice = null) }

    /**
     * Runs [block] as a write that releases the Undo's entry afterwards (ADR 0037): a favorite, rating, note, mute,
     * revisit answer or list edit made after a tick is one a removal Undo must not take back (#1212). Serialized with the
     * ticks, so an edit cannot land between a tick's write and the Undo it publishes and be lost.
     */
    private fun launchEdit(block: suspend () -> Unit) = launchWrite {
        block()
        releaseEntry()
    }

    /**
     * Runs a list write from the Add to list dialog as an edit (#1212): the write and the release that follows it are one
     * step under [writeLock], so an Undo tapped while the write is in flight waits for both and keeps the entry. A write
     * that fails releases nothing.
     */
    fun editLists(write: suspend () -> Unit) = launchEdit(write)

    /**
     * Removes the title from the library and offers an Undo that brings the entry back exactly as it was
     * (#721): favorite, rating, note, add date and list membership survive, because nothing is rebuilt.
     */
    fun removeFromLibrary() {
        // Under writeLock with the tick and the Undo it publishes: an in-flight tick must finish first, so the
        // removal's Undo is the one left pending. Published outside the lock, the tick could replace it last.
        launchWrite {
            collectionApi.remove(mediaId)
            _state.update {
                it.copy(pendingUndo = BulkMarkUndo(emptyList(), UiText.Resource(Res.string.removed_from_library), removedFromLibrary = true, id = ++undoOffers))
            }
        }
    }

    /**
     * Applies [tick], bringing the title into the library first when it is absent, or back when it was removed, in one
     * transaction (ADR 0037). The loaded details may be null: a saved or removed title has what the tick needs in its
     * row, so a removed title restores offline (#1183). An absent title without details is refused, and says so.
     */
    private suspend fun tickAdding(tick: LibraryTick): LibraryTickResult? = membershipLock.withLock {
        val result = progressApi.tickAddingToLibrary(mediaId, _state.value.details, tick, _state.value.catalogToken)
        if (result == null) _state.update { it.copy(notice = UiText.Resource(Res.string.tick_needs_details)) }
        result
    }

    /**
     * Puts the loaded title in the library before a tick saves progress for it (ADR 0037): a tick the user
     * makes on an unsaved title must not leave progress the library cannot show. Returns true when this call
     * created or restored the entry, so the Undo that follows can take it back. Never changes a title already saved.
     *
     * Goes through the same add-or-restore as a tick, under [membershipLock]: the check and the write both suspend,
     * so two taps in a row could otherwise both see "absent" and both claim the entry.
     */
    private suspend fun addIfAbsent(): Boolean = tickAdding(LibraryTick.Add)?.addedEntry ?: false

    /** Adds the loaded title to the library without ever removing it: the Add button's action, safe to tap twice. */
    fun addToLibrary() {
        viewModelScope.launchReporting { addIfAbsent() }
    }

    /**
     * A progress write landed after an undo was offered, so that undo no longer owns the library entry (#721):
     * taking the entry back would remove what the later write depends on. The ticks it can take back stay.
     */
    private fun releaseEntry() {
        _state.update { s ->
            s.copy(pendingUndo = s.pendingUndo?.copy(createdEntry = false, removedFromLibrary = false)?.takeIf { it.episodeIds.isNotEmpty() })
        }
    }

    /**
     * [releaseEntry] plus: [episodeId] is no longer something Undo may take back. A rewatch or a play removal writes
     * the newest viewing, so an Undo that still listed the episode would delete that write instead of the tick it
     * was offered for (#753 review). Dropped from the list, and cleared when nothing is left.
     */
    private fun releaseUndoFor(episodeId: EpisodeId) {
        _state.update { s ->
            s.copy(
                pendingUndo = s.pendingUndo
                    ?.let { undo -> undo.copy(createdEntry = false, removedFromLibrary = false, episodeIds = undo.episodeIds - episodeId) }
                    ?.takeIf { it.episodeIds.isNotEmpty() },
            )
        }
    }

    fun toggleFavorite() {
        launchEdit { collectionApi.setFavorite(mediaId, !_state.value.favorite) }
    }

    /** Mutes/un-mutes this show's new-episode notifications (EPIC 5), independent of the global Settings toggle. */
    fun toggleNotificationsMuted() {
        launchEdit { collectionApi.setNotificationsMuted(mediaId, !_state.value.notificationsMuted) }
    }

    /** Sets the personal rating (1-10), or clears it (EPIC 15) if [rating] is the one already set — tapping the same star twice un-rates. */
    fun setRating(rating: Int) {
        val next = if (_state.value.rating == rating) null else rating
        launchEdit { collectionApi.setRating(mediaId, next) }
    }

    /** Explicitly clears the personal rating (EPIC 15). */
    fun clearRating() {
        launchEdit { collectionApi.setRating(mediaId, null) }
    }

    /** Persists the personal note (EPIC 15); collection's `:api` normalizes a blank note to null. */
    fun setNote(note: String) {
        launchEdit { collectionApi.setNote(mediaId, note) }
    }

    /**
     * Records whether this is one the user would watch again with someone
     * (EPIC 41). Cycles yes → no → unanswered, because "never asked" is a real
     * third state and losing it would silently answer for every other title.
     */
    fun cycleRevisitWillingness() {
        val next = when (_state.value.revisitWillingness) {
            null -> true
            true -> false
            false -> null
        }
        launchEdit { collectionApi.setRevisitWillingness(mediaId, next) }
    }

    /** Numbers each [Celebration], so a second one with the same label still restarts the burst. */
    private var celebrations = 0

    /** Numbers each [BulkMarkUndo] offer, see [BulkMarkUndo.id]. */
    private var undoOffers = 0

    /**
     * Ticks a single episode's checkmark, and offers the same Undo a primary tick does (#751: a checkmark tap used
     * to offer none, so an unsaved title it added could only be removed by hand). The tick that leaves nothing aired
     * unseen also raises [DetailUiState.celebration] (when tick motion is on), decided before the write from what was
     * on screen at the tap, and raised only once the write has succeeded.
     *
     * Reads progress fresh before writing, as [tickNext] does: the screen's copy can still be loading, and an episode
     * already seen must not be ticked again or offered for Undo, because Undo would delete a viewing this tap never made.
     */
    fun toggleEpisodeSeen(episodeId: EpisodeId) {
        val current = _state.value
        val details = current.details
        val caughtUp = details
            ?.takeIf { current.animateTicks && it.completesAiredWith(episodeId, current.seenEpisodes, clock.todayEpochDay()) }
            ?.let { UiText.Resource(Res.string.tick_caught_up, it.summary.title) }
        launchWrite {
            if (episodeId in progressApi.observeSeenEpisodes(mediaId).first()) return@launchWrite
            val created = tickAdding(LibraryTick.Single(episodeId))?.addedEntry ?: return@launchWrite
            if (caughtUp != null) _state.update { it.copy(celebration = Celebration(caughtUp, ++celebrations)) }
            offerUndo(
                listOf(episodeId),
                UiText.Resource(Res.string.tick_next_seen, episodeId.seasonNumber, episodeId.episodeNumber),
                createdEntry = created,
            )
        }
    }

    /**
     * The primary action's tick for a show (#721): ticks [episode], the next aired one, and offers an Undo.
     * It adds the title first when it is not saved, so the Undo can take that entry back again.
     *
     * Reads progress fresh before writing: the screen's copy may not have loaded yet, and an episode already
     * seen must not be ticked again or offered for Undo, because Undo would delete a viewing this tap never made.
     */
    fun tickNext(episode: EpisodeId) {
        val current = _state.value
        val details = current.details
        val caughtUp = details
            ?.takeIf { current.animateTicks && it.completesAiredWith(episode, current.seenEpisodes, clock.todayEpochDay()) }
            ?.let { UiText.Resource(Res.string.tick_caught_up, it.summary.title) }
        launchWrite {
            if (episode in progressApi.observeSeenEpisodes(mediaId).first()) return@launchWrite
            val created = tickAdding(LibraryTick.Single(episode))?.addedEntry ?: return@launchWrite
            if (caughtUp != null) _state.update { it.copy(celebration = Celebration(caughtUp, ++celebrations)) }
            offerUndo(listOf(episode), UiText.Resource(Res.string.tick_next_seen, episode.seasonNumber, episode.episodeNumber), createdEntry = created)
        }
    }

    /** The primary action's tick for a movie that is not watched yet (#721). Offers an Undo unless it was already watched. */
    fun markMovieWatched() {
        launchWrite {
            // Before any write: a TV id would be rejected by the tick (#777), but only after the entry was added (#787).
            if (mediaId.type != MediaType.MOVIE) return@launchWrite
            val id = EpisodeId.forMovie(mediaId)
            if (id in progressApi.observeSeenEpisodes(mediaId).first()) return@launchWrite
            val created = tickAdding(LibraryTick.Movie)?.addedEntry ?: return@launchWrite
            offerUndo(listOf(id), UiText.Resource(Res.string.movie_marked_watched), createdEntry = created)
        }
    }

    /** Acknowledges [DetailUiState.celebration] once its burst has played. */
    fun consumeCelebration() = _state.update { it.copy(celebration = null) }

    /**
     * Marks every *aired* episode of [season] as seen and parks an undo.
     *
     * Aired-only is the rule the whole feature hangs on: ticking unaired
     * episodes makes seen exceed aired, which `WatchProgress` forbids and the
     * library screen would then throw on. See `ProgressApi.markSeasonAiredSeen`.
     */
    fun markSeasonSeen(season: Season) {
        launchWrite {
            if (airedUnseen(listOf(season)).isEmpty()) return@launchWrite
            val result = tickAdding(LibraryTick.SeasonAired(season, clock.todayEpochDay())) ?: return@launchWrite
            offerUndo(result.written, UiText.Resource(Res.string.undo_season_seen, season.name), createdEntry = result.addedEntry)
        }
    }

    /** Reverses [markSeasonSeen]: drops the newest viewing of each seen episode in [season]. */
    fun unmarkSeason(season: Season) {
        launchWrite {
            progressApi.unmarkSeason(season)
            _state.update { it.copy(pendingUndo = null) }
        }
    }

    /** The "mark whole show seen" action; the caller confirms first. */
    fun markShowSeen() {
        val seasons = _state.value.details?.seasons ?: return
        launchWrite {
            if (airedUnseen(seasons).isEmpty()) return@launchWrite
            val result = tickAdding(LibraryTick.ShowAired(seasons, clock.todayEpochDay())) ?: return@launchWrite
            offerUndo(result.written, UiText.Resource(Res.string.undo_show_seen), createdEntry = result.addedEntry)
        }
    }

    /** Reverses [markShowSeen] across every season. */
    fun unmarkShow() {
        val seasons = _state.value.details?.seasons ?: return
        launchWrite {
            progressApi.unmarkShow(seasons)
            _state.update { it.copy(pendingUndo = null) }
        }
    }

    /**
     * Takes back what the last action wrote: exactly the ticks it made, the entry it created (a tick on an
     * unsaved title), or the removal it made. Nothing else is touched.
     */
    fun undoBulkMark(shown: BulkMarkUndo) {
        // Bound to the Undo the person tapped, not whatever is pending once the lock is free: a write queued ahead
        // of this tap may have replaced it, and undoing that one would reverse an action this tap never saw.
        launchWrite(allowedWhenReadOnly = true) {
            // The offer still pending, read under the lock: an edit that released its entry copied it, so its flags and
            // ids are the latest. Matched by id, so a copy of the tapped offer still counts as the same one.
            val pending = _state.value.pendingUndo ?: return@launchWrite
            if (pending.id != shown.id) return@launchWrite
            if (pending.episodeIds.isNotEmpty()) progressApi.undoBulkMark(pending.episodeIds)
            if (pending.removedFromLibrary) collectionApi.restore(mediaId)
            if (pending.createdEntry) collectionApi.remove(mediaId)
            _state.update { it.copy(pendingUndo = null) }
        }
    }

    /**
     * Acknowledges the undo snackbar without undoing anything. Clears only [shown], and only while it is still the
     * pending Undo: a snackbar that timed out after a newer Undo was offered must not clear that one.
     */
    fun dismissUndo(shown: BulkMarkUndo) {
        _state.update { if (it.pendingUndo?.id == shown.id) it.copy(pendingUndo = null) else it }
    }

    /** "I watched this again": records another viewing, leaving earlier ones intact. */
    fun recordRewatch(episodeId: EpisodeId) {
        launchWrite {
            tickAdding(LibraryTick.Rewatch(episodeId)) ?: return@launchWrite
            releaseUndoFor(episodeId)
        }
    }

    /** "I ticked that by mistake": drops the newest viewing only. */
    fun undoLatestPlay(episodeId: EpisodeId) {
        launchWrite {
            progressApi.removeLatestPlay(episodeId)
            releaseUndoFor(episodeId)
        }
    }

    /** Forgets an episode's entire watch history — the explicit, destructive one. */
    fun clearEpisodeHistory(episodeId: EpisodeId) {
        launchWrite {
            progressApi.clearPlays(episodeId)
            releaseEntry()
        }
    }

    /**
     * The aired, unseen episodes of [seasons]: the only set a bulk mark may write (ADR 0037). Read fresh, and checked
     * before the library is touched, so an empty set adds no entry and offers no Undo: a show nothing has aired for
     * would otherwise be saved by a button that does nothing.
     */
    private suspend fun airedUnseen(seasons: List<Season>): List<EpisodeId> {
        val seen = progressApi.observeSeenEpisodes(mediaId).first()
        return EpisodeOrdering.airedBy(seasons, clock.todayEpochDay()).filterNot { it in seen }
    }

    /**
     * A bulk mark that ticked nothing has no Undo of its own, so it offers none. Nothing ticked after its seen read
     * means another progress write landed in between, so the Undo already on screen no longer owns the library entry
     * (#721): it keeps its own ticks, and taking the entry back would remove what that write depends on.
     */
    private fun offerUndo(written: List<EpisodeId>, message: UiText, createdEntry: Boolean = false) {
        if (written.isEmpty()) return releaseEntry()
        _state.update { it.copy(pendingUndo = BulkMarkUndo(written, message, createdEntry = createdEntry, id = ++undoOffers)) }
    }

    /**
     * "I'm caught up through here": marks every *aired* episode at or before [episodeId] as seen, and adds the
     * title first when it is not saved (ADR 0037). `markPreviousSeen` walks a contiguous prefix, so it would
     * also tick an unaired episode positioned before the target and break `WatchProgress`'s invariant; the
     * seasons are therefore filtered to aired episodes before it runs. An unaired target does nothing.
     */
    fun markPreviousSeen(episodeId: EpisodeId) {
        val seasons = _state.value.details?.seasons ?: return
        launchWrite {
            val today = clock.todayEpochDay()
            val aired = seasons.map { season -> season.copy(episodes = season.episodes.filter { EpisodeOrdering.hasAired(it, today) }) }
            if (aired.none { season -> season.episodes.any { it.id == episodeId } }) return@launchWrite
            // Already seen through here: nothing would be ticked, so the title is not saved for it (ADR 0037).
            val seen = progressApi.observeSeenEpisodes(mediaId).first()
            if (EpisodeOrdering.upToInclusive(aired, episodeId).all { it in seen }) return@launchWrite
            val result = tickAdding(LibraryTick.UpTo(aired, episodeId)) ?: return@launchWrite
            // Nothing ticked here releases the Undo already on screen's library entry (see offerUndo).
            offerUndo(result.written, UiText.Resource(Res.string.undo_caught_up_through, episodeId.seasonNumber, episodeId.episodeNumber), createdEntry = result.addedEntry)
        }
    }
}

/**
 * The peer features Detail reads through, bundled so this screen's ViewModel
 * constructor stays inside detekt's `LongParameterList` budget — the same
 * trick collection's `CollectionToggles` uses. Each is still a peer's `:api`
 * and nothing more (ADR 0004).
 */
class DetailPeers(
    val collection: CollectionApi,
    val progress: ProgressApi,
    val triage: TriageApi,
    val settings: SettingsApi,
)

/**
 * Whether ticking [episodeId] would leave every aired episode of this show
 * seen: it is unseen, it has aired, and it is the only aired one still unseen.
 * Unaired and undated episodes never count, the same rule the bulk marks use.
 */
internal fun MediaDetails.completesAiredWith(episodeId: EpisodeId, seen: Set<EpisodeId>, todayEpochDay: Long): Boolean {
    val aired = seasons.flatMap { it.episodes }.filter { episode -> episode.airDateEpochDay?.let { it <= todayEpochDay } == true }
    val unseen = aired.filter { it.id !in seen }
    return unseen.size == 1 && unseen.single().id == episodeId
}

/** One burst for a tick that caught the user up; [token] is unique per tick, so the screen keys the burst by it. */
data class Celebration(val label: UiText, val token: Int)
