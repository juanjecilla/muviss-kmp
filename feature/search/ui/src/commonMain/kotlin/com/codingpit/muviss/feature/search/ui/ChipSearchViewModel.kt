package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.connectivity.reconnections
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.search.domain.ChipSearchUseCase
import com.codingpit.muviss.feature.search.domain.FoundEntities
import com.codingpit.muviss.feature.search.domain.GenresUseCase
import com.codingpit.muviss.feature.search.domain.SearchChips
import com.codingpit.muviss.feature.search.domain.SearchEntitiesUseCase
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.error_generic
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

data class ChipSearchUiState(
    /** The chips and their titles take Discover's place while nothing is typed. */
    val open: Boolean = false,
    val chips: SearchChips = SearchChips(),
    /** What the typed text names besides titles. */
    val found: FoundEntities = FoundEntities(),
    /** The genres to offer, per type. Empty until they have loaded, and then there is no genre chip. */
    val genres: Map<MediaType, List<Genre>> = emptyMap(),
    /** The Taste Profile has a service, so "On my services" is offered. */
    val servicesOffered: Boolean = false,
    val results: ShelfUiState = ShelfUiState(),
)

/**
 * Search by chips (EPIC 55): what typed text names besides titles, the chips made of it, and the titles they list. Apart
 * from [SearchViewModel], which keeps the typed search and Discover: the two are separate modes, and neither's failure
 * shows in the other.
 *
 * Typing does not touch the chips, so a second person or keyword can be looked up and added.
 */
class ChipSearchViewModel(
    private val findEntities: SearchEntitiesUseCase,
    private val chipSearch: ChipSearchUseCase,
    private val loadGenres: GenresUseCase,
    settings: SettingsApi,
    tasteItems: Flow<List<TasteItem>>,
    connectivity: ConnectivityMonitor,
) : ViewModel() {

    private val _state = MutableStateFlow(ChipSearchUiState())
    val state: StateFlow<ChipSearchUiState> = _state.asStateFlow()

    private var query = ""
    private var services: Set<Int> = emptySet()

    /** What typed search leaves out. Null until Settings answers: nothing is listed unmuted and then replaced. */
    private var muted: MutedGenres? = null
    private var nextPage = 1

    private var lookupJob: Job? = null
    private var genresJob: Job? = null

    /** The titles' request in flight. A change of chips cancels it, so a late answer never lands under the wrong chips. */
    private var pageJob: Job? = null

    init {
        settings.observeMuting()
            .map { it.forSearch }
            .distinctUntilChanged()
            .onEach {
                muted = it
                if (_state.value.open) restart()
            }
            .launchInReporting(viewModelScope)
        tasteItems
            .map(TasteChoices::serviceIds)
            .distinctUntilChanged()
            .onEach { ids ->
                services = ids
                val wasOn = _state.value.chips.onMyServices
                _state.update { it.copy(servicesOffered = ids.isNotEmpty(), chips = it.chips.copy(onMyServices = wasOn && ids.isNotEmpty())) }
                if (wasOn && _state.value.open) restart()
            }
            .launchInReporting(viewModelScope)
        connectivity.reconnections()
            .onEach {
                val s = _state.value
                if (s.open && s.results.error != null) retry()
                if (s.open && s.genres.size < MediaType.entries.size) refreshGenres()
                if (s.found.isEmpty) onQueryChange(query)
            }
            .launchInReporting(viewModelScope)
    }

    /** Looks up what [query] names, once the typing pauses. The last answer stays until the next one, or until the text is too short. */
    fun onQueryChange(query: String) {
        this.query = query
        lookupJob?.cancel()
        if (query.trim().length < SearchEntitiesUseCase.MIN_LENGTH) {
            _state.update { it.copy(found = FoundEntities()) }
            return
        }
        lookupJob = viewModelScope.launchReporting {
            delay(DEBOUNCE_MS)
            val found = findEntities(query)
            _state.update { it.copy(found = found) }
        }
    }

    /** The Filters button: starts from the fixed chips alone, with the most popular films. */
    fun open() = change(_state.value.chips)

    /** Back to Discover. The chips go with it. */
    fun close() {
        pageJob?.cancel()
        _state.update { it.copy(open = false, chips = SearchChips(), results = ShelfUiState()) }
    }

    /** Lists the titles for [chips] from the first page. Opens the chips when they were not. */
    fun change(chips: SearchChips) {
        val before = _state.value
        if (before.open && before.chips == chips) return
        _state.update { it.copy(open = true, chips = chips) }
        if (!before.open) refreshGenres()
        restart()
    }

    fun setType(type: MediaType) {
        val offered = _state.value.genres[type]
        change(_state.value.chips.over(type, offered))
        // Its list failed, or is still on the way: the chosen genres wait for it.
        if (offered == null) refreshGenres()
    }

    /** The next page, as the grid nears its end. A failed one waits for [retry]: the grid keeps asking as it is scrolled. */
    fun loadMore() {
        val results = _state.value.results
        if (!results.loading && results.error == null && results.hasMore) loadPage()
    }

    fun retry() {
        if (!_state.value.results.loading) loadPage()
    }

    private fun refreshGenres() {
        genresJob?.cancel()
        genresJob = viewModelScope.launchReporting {
            MediaType.entries.forEach { type -> loadGenres(type).onSuccess { genres -> offer(type, genres) } }
        }
    }

    /** Takes in [type]'s list. Genres chosen over the other type that it lacks go, and the titles are asked for again. */
    private fun offer(type: MediaType, genres: List<Genre>) {
        val before = _state.value.chips
        val chips = if (before.type == type) before.offering(genres) else before
        val dropped = chips.genres.size < before.genres.size
        _state.update { it.copy(genres = it.genres + (type to genres), chips = if (dropped) chips else it.chips) }
        if (dropped && _state.value.open) restart()
    }

    private fun restart() {
        pageJob?.cancel()
        nextPage = 1
        _state.update { it.copy(results = ShelfUiState()) }
        loadPage()
    }

    private fun loadPage() {
        // The first muting starts the list itself (see init).
        val muted = muted ?: return
        val plan = _state.value.chips.plan(services, muted)
        _state.update { it.copy(results = it.results.copy(loading = true, error = null)) }
        pageJob = viewModelScope.launchReporting {
            val shown = _state.value.results.items.mapTo(mutableSetOf(), MediaSummary::id)
            val answer = chipSearch(plan, nextPage, shown)
            _state.update { s ->
                val results = answer.fold(
                    onSuccess = { page -> s.results.copy(items = s.results.items + page.items, hasMore = page.hasMore) },
                    onFailure = { e -> s.results.copy(error = e.toUiText(UiText.Resource(Res.string.error_generic))) },
                )
                s.copy(results = results.copy(loading = false))
            }
            if (answer.isSuccess) nextPage++
        }
    }

    private companion object {
        const val DEBOUNCE_MS = 300L
    }
}
