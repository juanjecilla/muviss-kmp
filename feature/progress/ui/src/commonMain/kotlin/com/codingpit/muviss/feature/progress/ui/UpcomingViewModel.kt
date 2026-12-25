@file:OptIn(ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.progress.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.common.crash.reportFailure
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogCache
import com.codingpit.muviss.feature.progress.domain.UpcomingBucket
import com.codingpit.muviss.feature.progress.domain.UpcomingDate
import com.codingpit.muviss.feature.progress.domain.UpcomingEpisodesCalculator
import com.codingpit.muviss.feature.progress.domain.UpcomingGroup
import com.codingpit.muviss.feature.progress.domain.UpcomingShow
import com.codingpit.muviss.feature.progress.domain.upcomingDate
import com.codingpit.muviss.feature.progress.ui.generated.resources.Res
import com.codingpit.muviss.feature.progress.ui.generated.resources.error_generic
import com.codingpit.muviss.feature.progress.ui.generated.resources.refresh_failed
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/** One Upcoming agenda row: a future episode plus when it airs, which the screen words in the user's language. */
data class UpcomingRow(
    val mediaId: MediaId,
    val title: String,
    val posterUrl: String?,
    val episode: Episode,
    val date: UpcomingDate,
)

/** One agenda section, e.g. "Today", already sorted rows. */
data class UpcomingUiGroup(
    val bucket: UpcomingBucket,
    val rows: List<UpcomingRow>,
)

data class UpcomingUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    /** One-shot snackbar text, e.g. a refresh that failed; cleared by `consumeMessage()`. */
    val message: UiText? = null,
    val groups: List<UpcomingUiGroup> = emptyList(),
    val error: UiText? = null,
    /** Whether the library has *any* saved title — distinguishes the "empty library" empty state from "nothing upcoming". */
    val hasLibraryEntries: Boolean = false,
)

/**
 * Drives the Progress tab's Upcoming segment (EPIC 14): every future-dated
 * episode across the whole library's TV shows — regardless of watch status,
 * unlike watch-next, which only tracks currently-Watching shows — grouped
 * into Today / This week / Later by [UpcomingEpisodesCalculator]. Shares
 * [catalogCache] with [ProgressViewModel] so a show's episode catalog is
 * fetched once no matter which segment the user opens first.
 */
class UpcomingViewModel(
    private val collectionApi: CollectionApi,
    private val catalogCache: EpisodeCatalogCache,
    private val clock: AppClock,
) : ViewModel() {

    private val _state = MutableStateFlow(UpcomingUiState())
    val state: StateFlow<UpcomingUiState> = _state.asStateFlow()

    private var observation: Job? = null

    /** The library's shows as last observed, whether or not their catalog loaded. */
    private var showIds: List<MediaId> = emptyList()

    init {
        observe()
    }

    private fun observe() {
        observation?.cancel()
        observation = collectionApi.observeSummaries()
            .onEach { all -> _state.update { it.copy(hasLibraryEntries = all.isNotEmpty()) } }
            .map { all -> all.filter { it.mediaId.type == MediaType.TV } }
            .onEach { shows ->
                showIds = shows.map { it.mediaId }
                loadMissingCatalogs(showIds)
            }
            .flatMapLatest { shows -> upcomingGroups(shows) }
            .catch { e -> _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } }
            .onEach { groups -> _state.update { it.copy(loading = false, groups = groups, error = null) } }
            .launchInReporting(viewModelScope)
    }

    /**
     * Re-fetches every cached show's episode catalog, and that of every show in
     * the library: one whose first fetch failed has none cached (#1672). The
     * pull-to-refresh action. The flag clears in a `finally` (a path that leaves it true is a
     * spinner that never stops), and a refresh that could not fetch says so
     * through [UpcomingUiState.message] instead of finishing silently (#73).
     */
    fun refresh() {
        viewModelScope.launchReporting {
            _state.update { it.copy(refreshing = true) }
            try {
                val failures = runCatching { catalogCache.refresh((catalogCache.catalogs.value.keys + showIds).toList()) }.reportFailure().getOrElse { listOf(it) }
                failures.firstOrNull()?.let { e -> _state.update { it.copy(message = e.toUiText(UiText.Resource(Res.string.refresh_failed))) } }
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
        }
    }

    /** Acknowledges [UpcomingUiState.message] once its snackbar has been shown. */
    fun consumeMessage() = _state.update { it.copy(message = null) }

    /**
     * The error state's Retry: subscribes again, then refreshes. Refreshing
     * alone (what Retry used to call) never restarted a pipeline that had
     * already failed, so Retry did nothing.
     */
    fun retry() {
        _state.update { it.copy(loading = true, error = null) }
        observe()
        refresh()
    }

    private fun upcomingGroups(shows: List<CollectionSummary>): Flow<List<UpcomingUiGroup>> = catalogCache.catalogs.map { catalogMap ->
        val today = clock.todayEpochDay()
        val upcomingShows = shows.map { UpcomingShow(it.mediaId, it.title, it.posterUrl, catalogMap[it.mediaId].orEmpty()) }
        UpcomingEpisodesCalculator.group(upcomingShows, today).map { group -> group.toUiGroup(today) }
    }

    private fun UpcomingGroup.toUiGroup(todayEpochDay: Long) = UpcomingUiGroup(
        bucket = bucket,
        rows = episodes.map { ep ->
            UpcomingRow(ep.mediaId, ep.title, ep.posterUrl, ep.episode, upcomingDate(ep.airDateEpochDay, todayEpochDay))
        },
    )

    private fun loadMissingCatalogs(mediaIds: List<MediaId>) {
        viewModelScope.launchReporting { catalogCache.loadMissing(mediaIds) }
    }
}
