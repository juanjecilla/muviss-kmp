package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.error_generic
import com.codingpit.muviss.models.MediaSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The titles of something the person opened by name, a page at a time: a studio, a network (#1139) or a film series (#1133). Muted Genres do not apply, as on a Filmography's page
 * (ADR 0031). Nothing is stored, so the page needs a connection.
 */
class NamedTitlesViewModel(
    private val source: ShelfSource,
    name: String,
    private val repository: SearchRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(ShelfUiState(title = name, loading = false))
    val state: StateFlow<ShelfUiState> = _state.asStateFlow()

    private var nextPage = 1

    init {
        loadPage()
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
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launchReporting {
            val page = repository.shelf(source, nextPage).getOrElse { e ->
                return@launchReporting _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) }
            }
            nextPage++
            _state.update { it.copy(items = (it.items + page.items).distinctBy(MediaSummary::id), hasMore = page.hasMore, loading = false) }
        }
    }
}
