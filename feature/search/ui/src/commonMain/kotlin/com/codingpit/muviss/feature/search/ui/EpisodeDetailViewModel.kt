package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.common.localEpochDayOf
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.progress.api.CatalogToken
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.search.domain.EpisodeDetailUseCase
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.error_generic
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MetadataError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class EpisodeDetailUiState(
    val loading: Boolean = true,
    val details: EpisodeDetails? = null,
    val error: UiText? = null,
    /** Every recorded viewing, newest first (ADR 0011). Empty means never watched. */
    val plays: List<EpisodePlay> = emptyList(),
    /** [plays] as the person's local epoch day, in the same order, for the date text (#756). */
    val playDays: List<Long> = emptyList(),
    /**
     * False until the episode has loaded and aired: "Mark watched" is not offered for an episode that has not aired (ADR 0037).
     * It starts false, so a tick cannot be offered for an episode whose air date is not known yet.
     */
    val aired: Boolean = false,
    /**
     * Whether a tick can be written (ADR 0037). True for a saved or removed show, and for an absent one whose details
     * have loaded; false for an absent show whose details could not load, since a tick could not add it. Null while
     * that is unknown: the library has not been read yet, or an absent show's details are still loading. Only true
     * offers the tick.
     */
    val canLog: Boolean? = null,
    /** True while the show's details are being loaded for the library check, so Retry is not tapped again meanwhile. */
    val libraryRefreshing: Boolean = false,
    /** True when the last show-details load failed for lack of a connection; any other failure is not an offline one. */
    val libraryOffline: Boolean = false,
) {
    val playCount: Int get() = plays.size
    val seen: Boolean get() = plays.isNotEmpty()
}

/**
 * One episode's page: the source's own detail, plus the user's watch history
 * of it.
 *
 * The history comes from [ProgressApi] rather than the metadata source — it is
 * the one thing on this screen that belongs to the user rather than to TMDB,
 * and it is why this screen can offer "clear watch history", the deliberate,
 * destructive counterpart to the detail screen's "I ticked it by mistake".
 */
class EpisodeDetailViewModel(
    private val episodeId: EpisodeId,
    private val loadEpisode: EpisodeDetailUseCase,
    private val loadShow: MediaDetailUseCase,
    private val progressApi: ProgressApi,
    private val collectionApi: CollectionApi,
    private val clock: AppClock,
) : ViewModel() {

    private val _state = MutableStateFlow(EpisodeDetailUiState())
    val state: StateFlow<EpisodeDetailUiState> = _state.asStateFlow()

    /** The show's details, when they have loaded. Needed only to add a show that is not in the library (ADR 0037). */
    private var showDetails: MediaDetails? = null

    /** The catalog token taken before [showDetails] loaded, so a tick publishes under it (#1408, #1409). */
    private var showDetailsToken: CatalogToken? = null

    /** Serializes the ticks, so a double tap cannot write two first plays or add the show twice (as Detail does). */
    private val writeLock = Mutex()

    /**
     * Serializes [refreshLibrary]: the membership collector, [load] and a tick each run one, and an older one suspended
     * on the show's details must not write its stale answer over a newer one's. Taken inside [writeLock], never around it.
     */
    private val refreshLock = Mutex()

    init {
        load()
        progressApi.observePlays(episodeId)
            .onEach { plays ->
                _state.update { it.copy(plays = plays, playDays = plays.map { play -> clock.localEpochDayOf(play.watchedAtEpochMs) }) }
            }
            .launchInReporting(viewModelScope)
        collectionApi.observeMembership(episodeId.show)
            .onEach { refreshLibrary() }
            .launchInReporting(viewModelScope)
    }

    fun load() {
        viewModelScope.launchReporting {
            _state.update { it.copy(loading = true, error = null) }
            loadEpisode(episodeId).fold(
                onSuccess = { d ->
                    _state.update { it.copy(loading = false, details = d, aired = d.airDateEpochDay?.let { day -> day <= clock.todayEpochDay() } == true) }
                    refreshLibrary()
                },
                onFailure = { e -> _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } },
            )
        }
    }

    /**
     * Reads whether the show is in the library. A show that is not in it needs its details to be added by a tick, so
     * they are loaded now; when they cannot be, the tick is not offered (ADR 0037). A saved or removed show needs none.
     */
    private suspend fun refreshLibrary() = refreshLock.withLock {
        val state = collectionApi.presence(episodeId.show).state
        var failure: Throwable? = null
        if (state == LibraryState.ABSENT && showDetails == null) {
            // Taken before the load suspends (see CatalogToken).
            val token = progressApi.catalogToken(episodeId.show)
            _state.update { it.copy(libraryRefreshing = true) }
            try {
                loadShow(episodeId.show).fold(
                    onSuccess = {
                        showDetails = it
                        showDetailsToken = token
                    },
                    onFailure = { failure = it },
                )
            } finally {
                _state.update { it.copy(libraryRefreshing = false) }
            }
        }
        _state.update {
            it.copy(
                canLog = state != LibraryState.ABSENT || showDetails != null,
                libraryOffline = failure is MetadataError.Offline,
            )
        }
    }

    /**
     * "Mark watched" on an episode not yet seen is the first viewing, one tick that also marks it seen (the same use case
     * as the Detail row); "Watched again" records another viewing. Either adds a show that is not in the library first,
     * in one transaction (ADR 0037).
     */
    fun recordRewatch() {
        viewModelScope.launchReporting {
            writeLock.withLock {
                val current = _state.value
                if (!current.aired || current.canLog != true) return@withLock
                // Read now, not from the state: an absent show without details cannot be added, whatever the state says.
                if (showDetails == null && collectionApi.presence(episodeId.show).state == LibraryState.ABSENT) return@withLock
                // The stored viewings, not the state's: the observer may not have seen the previous tick's write yet, and
                // choosing Single for an episode already seen would record no viewing at all.
                val seen = progressApi.observePlays(episodeId).first().isNotEmpty()
                val tick = if (seen) LibraryTick.Rewatch(episodeId) else LibraryTick.Single(episodeId)
                progressApi.tickAddingToLibrary(episodeId.show, showDetails, tick, showDetailsToken)
                refreshLibrary()
            }
        }
    }

    /** Asks again for the show's details, after a failed load left the tick disabled (ADR 0037). */
    fun retryLibrary() {
        viewModelScope.launchReporting { refreshLibrary() }
    }

    /** Drops the most recent viewing only — the same "that tick was a mistake" as the detail screen. */
    fun undoLatestPlay() {
        viewModelScope.launchReporting { progressApi.removeLatestPlay(episodeId) }
    }

    /** Forgets every viewing. The destructive one, reachable only from here. */
    fun clearHistory() {
        viewModelScope.launchReporting { progressApi.clearPlays(episodeId) }
    }
}
