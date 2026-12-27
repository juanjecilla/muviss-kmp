package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverShelves
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.error_generic
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MutedGenres
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

data class ShelfUiState(
    val title: String = "",
    val items: List<MediaSummary> = emptyList(),
    val loading: Boolean = true,
    /** The last page asked for failed. With [items] it shows below them; without, it is the whole screen. */
    val error: UiText? = null,
    val hasMore: Boolean = true,
)

/** "See all" of one Lineup shelf (EPIC 54): its titles, a page at a time. */
class ShelfViewModel(
    private val shelfId: String,
    private val shelves: DiscoverShelves,
    settings: SettingsApi,
) : ViewModel() {

    private val _state = MutableStateFlow(ShelfUiState())
    val state: StateFlow<ShelfUiState> = _state.asStateFlow()

    private var muted: MutedGenres? = null
    private var nextPage = 1
    private var pageJob: Job? = null

    init {
        // A muting change starts the grid again: what is loaded was filtered by the old one.
        settings.observeMuting()
            .map { it.effective }
            .distinctUntilChanged()
            .onEach {
                muted = it
                pageJob?.cancel()
                nextPage = 1
                _state.value = ShelfUiState(title = _state.value.title)
                loadPage()
            }
            .launchInReporting(viewModelScope)
    }

    /** The next page, as the grid nears its end. A failed one waits for [retry]: the grid keeps asking as it is scrolled. */
    fun loadMore() {
        val s = _state.value
        if (!s.loading && s.error == null && s.hasMore) loadPage()
    }

    fun retry() {
        if (!_state.value.loading) loadPage()
    }

    private fun loadPage() {
        val muted = muted ?: return
        _state.update { it.copy(loading = true, error = null) }
        pageJob = viewModelScope.launchReporting {
            // The shelf left the Lineup while its page was being opened: there is nothing to list.
            val shelf = shelves.shelf(shelfId) ?: return@launchReporting _state.update { it.copy(loading = false, hasMore = false) }
            _state.update { it.copy(title = shelf.title(shelves.language()).orEmpty()) }
            var asked = 0
            do {
                val before = _state.value.items.size
                val page = shelves.gridPage(shelf, nextPage, muted).getOrElse { e ->
                    return@launchReporting _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) }
                }
                nextPage++
                asked++
                _state.update { it.copy(items = (it.items + page.items).distinctBy(MediaSummary::id), hasMore = page.hasMore) }
                // A page with nothing new after muting would leave the grid still, with nothing to ask for the next one.
            } while (_state.value.items.size == before && page.hasMore && asked < DiscoverFeed.MAX_SHELF_PAGES)
            _state.update { it.copy(loading = false) }
        }
    }
}
