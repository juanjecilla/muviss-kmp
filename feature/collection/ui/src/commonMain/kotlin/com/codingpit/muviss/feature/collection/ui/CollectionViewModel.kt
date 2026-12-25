package com.codingpit.muviss.feature.collection.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.common.crash.reportFailure
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.collection.domain.CollectionEntry
import com.codingpit.muviss.feature.collection.domain.CollectionRefreshThrottle
import com.codingpit.muviss.feature.collection.domain.ObserveCollectionUseCase
import com.codingpit.muviss.feature.collection.domain.RefreshCollectionSnapshotsUseCase
import com.codingpit.muviss.feature.collection.domain.ToggleFavoriteUseCase
import com.codingpit.muviss.feature.collection.ui.generated.resources.Res
import com.codingpit.muviss.feature.collection.ui.generated.resources.error_generic
import com.codingpit.muviss.feature.collection.ui.generated.resources.refresh_failed
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/** The five ways the library can be sliced. [FAVORITES] is orthogonal to status (ADR 0005). */
enum class CollectionFilter {
    NOT_STARTED,
    WATCHING,
    WATCHED,
    FINISHED,
    FAVORITES,
}

/**
 * Movies, shows, or both. Orthogonal to [CollectionFilter]: a status slice and
 * a media-type slice are different questions, so they compose rather than
 * sharing one chip row.
 */
enum class CollectionTypeFilter {
    ALL,
    MOVIES,
    TV,
}

/** The three ways the (already-filtered) library can be ordered (EPIC 15). [RECENTLY_ADDED] is the default, matching the repository's natural order. */
enum class CollectionSort {
    RECENTLY_ADDED,
    RATING,
    TITLE,
}

data class CollectionUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val entries: List<CollectionEntry> = emptyList(),
    val filter: CollectionFilter = CollectionFilter.NOT_STARTED,
    val typeFilter: CollectionTypeFilter = CollectionTypeFilter.ALL,
    val sort: CollectionSort = CollectionSort.RECENTLY_ADDED,
    val error: UiText? = null,
    /** One-shot snackbar text — currently only "the refresh failed". Cleared by [CollectionViewModel.consumeMessage]. */
    val message: UiText? = null,
) {
    /** [entries] narrowed to the selected media type, sliced by the selected tab, then ordered by [sort]. Status always comes from [CollectionEntry.status] — never a stored column. */
    // Lazy, not a getter (EPIC 28, #70): the screen reads it several times per
    // frame, and each read used to filter and sort the whole library again.
    // A state is immutable, so computing it once per state is exact.
    val visibleEntries: List<CollectionEntry> by lazy { ofSelectedType.filter { it.matches(filter) }.sortedFor(sort) }

    /**
     * Chip count suffix ("Watching 12") for any filter, selected or not —
     * counted *within* the selected media type, so a chip can never claim more
     * titles than the grid under it is willing to show.
     */
    fun count(filter: CollectionFilter): Int = ofSelectedType.count { it.matches(filter) }

    private val ofSelectedType: List<CollectionEntry> by lazy { entries.filter { it.matches(typeFilter) } }
}

private fun CollectionEntry.matches(typeFilter: CollectionTypeFilter): Boolean = when (typeFilter) {
    CollectionTypeFilter.ALL -> true
    CollectionTypeFilter.MOVIES -> mediaType == MediaType.MOVIE
    CollectionTypeFilter.TV -> mediaType == MediaType.TV
}

private fun CollectionEntry.matches(filter: CollectionFilter): Boolean = when (filter) {
    CollectionFilter.FAVORITES -> favorite
    CollectionFilter.NOT_STARTED -> status == WatchStatus.NOT_STARTED
    CollectionFilter.WATCHING -> status == WatchStatus.WATCHING
    CollectionFilter.WATCHED -> status == WatchStatus.WATCHED
    CollectionFilter.FINISHED -> status == WatchStatus.FINISHED
}

/** Unrated entries always sort last under [CollectionSort.RATING], newest-first as the tiebreaker. */
private fun List<CollectionEntry>.sortedFor(sort: CollectionSort): List<CollectionEntry> = when (sort) {
    CollectionSort.RECENTLY_ADDED -> sortedByDescending { it.addedAtEpochMs }
    CollectionSort.RATING -> sortedWith(compareByDescending<CollectionEntry> { it.rating ?: -1 }.thenByDescending { it.addedAtEpochMs })
    CollectionSort.TITLE -> sortedBy { it.title.lowercase() }
}

/**
 * Drives the Collection screen: observes the saved library, slices it by
 * [CollectionFilter], and best-effort refreshes every saved title's snapshot
 * on screen entry.
 */
class CollectionViewModel(
    observeCollection: ObserveCollectionUseCase,
    private val toggleFavorite: ToggleFavoriteUseCase,
    private val refreshSnapshots: RefreshCollectionSnapshotsUseCase,
    private val refreshThrottle: CollectionRefreshThrottle,
) : ViewModel() {

    private val _state = MutableStateFlow(CollectionUiState())
    val state: StateFlow<CollectionUiState> = _state.asStateFlow()

    init {
        observeCollection()
            .catch { e -> _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } }
            .onEach { entries -> _state.update { it.copy(loading = false, entries = entries, error = null) } }
            .launchInReporting(viewModelScope)
        // Automatic, so it defers to the throttle; an explicit pull does not.
        if (refreshThrottle.claimAutomaticRefresh()) refresh(automatic = true)
    }

    fun selectFilter(filter: CollectionFilter) {
        _state.update { it.copy(filter = filter) }
    }

    fun selectTypeFilter(typeFilter: CollectionTypeFilter) {
        _state.update { it.copy(typeFilter = typeFilter) }
    }

    fun selectSort(sort: CollectionSort) {
        _state.update { it.copy(sort = sort) }
    }

    fun setFavorite(mediaId: MediaId, favorite: Boolean) {
        viewModelScope.launchReporting { toggleFavorite(mediaId, favorite) }
    }

    /**
     * Re-fetches every saved title's snapshot; also the pull-to-refresh
     * action, which is why the flag is cleared in a `finally` rather than
     * after the `runCatching` below: [reportFailure] rethrows a
     * `CancellationException` exactly like a bare `runCatching` would
     * swallow it, and any path that leaves `refreshing` true leaves the user
     * staring at a spinner that never stops.
     *
     * [automatic] additionally gates [CollectionUiState.refreshing] itself:
     * the automatic refresh walks the *whole* saved library over the network
     * on every fresh backstack entry (throttled, but still), and that can run
     * long. Showing the same spinner an explicit pull shows would leave it up
     * for as long as that takes and lock out a manual pull-to-refresh for the
     * whole time — the spinner is reserved for a refresh the user actually
     * asked for.
     *
     * [RefreshCollectionSnapshotsUseCase] returns the per-title fetch failures
     * (so one dead title doesn't abort the refresh). Those are routine: a pull
     * says so through [CollectionUiState.message] (#1675), the automatic refresh
     * stays quiet, and neither reports them. Whatever is thrown is unexpected
     * (a repository/DB failure, a bug), so it is always reported, not filtered
     * like the import-preview policy (#108).
     */
    fun refresh(automatic: Boolean = false) {
        if (!automatic) refreshThrottle.recordRefresh()
        viewModelScope.launchReporting {
            if (!automatic) _state.update { it.copy(refreshing = true) }
            try {
                val failure = runCatching { refreshSnapshots() }.reportFailure().fold(
                    onSuccess = { fetchFailures -> fetchFailures.firstOrNull()?.takeUnless { automatic } },
                    onFailure = { it },
                )
                failure?.let { e -> _state.update { it.copy(message = e.toUiText(UiText.Resource(Res.string.refresh_failed))) } }
            } finally {
                if (!automatic) _state.update { it.copy(refreshing = false) }
            }
        }
    }

    /** Acknowledges [CollectionUiState.message] once its snackbar has been shown. */
    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }
}
