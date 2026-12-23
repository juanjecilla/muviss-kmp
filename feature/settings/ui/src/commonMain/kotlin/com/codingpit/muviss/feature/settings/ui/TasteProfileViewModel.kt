package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.feature.settings.domain.LoadGenresUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.TasteCatalog
import com.codingpit.muviss.feature.settings.domain.TasteRules
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/** One chip in the editor: the [item], whether it is liked, and whether it is a Muted Genre, which cannot be liked. */
data class TasteOption(
    val item: TasteItem,
    val liked: Boolean,
    val muted: Boolean,
    /**
     * A liked genre TMDB's list did not supply (offline), so [item]'s label is whatever was stored when it was
     * liked, often English (#1900). The screen shows its own localized name for a known genre instead.
     */
    val labelFromStore: Boolean = false,
)

data class TasteProfileUiState(
    /** What is stored on this device (liked items, muted genres) has not been read yet. It never waits on the network. */
    val loading: Boolean = true,
    /** TMDB's genre lists are still being asked for; everything else is already usable (#1900). */
    val genresLoading: Boolean = true,
    val movieGenres: List<TasteOption> = emptyList(),
    val tvGenres: List<TasteOption> = emptyList(),
    /** TMDB's genre lists could not be fetched (offline). The fixed options still work; genres appear once a connection does. */
    val genresFailed: Boolean = false,
    val formats: List<TasteOption> = emptyList(),
    val services: List<TasteOption> = emptyList(),
    val languages: List<TasteOption> = emptyList(),
    val companies: List<TasteOption> = emptyList(),
)

/**
 * Drives the Taste Profile editor (EPIC 51, #402). The options are fixed except genres, which
 * TMDB supplies; what is liked and what is muted are both read live, so a genre muted in another
 * part of Settings shows as disabled here without a reload.
 */
class TasteProfileViewModel(
    private val api: TasteProfileApi,
    private val observeSettings: ObserveSettingsUseCase,
    private val loadGenres: LoadGenresUseCase,
) : ViewModel() {

    private val _state = MutableStateFlow(TasteProfileUiState())
    val state: StateFlow<TasteProfileUiState> = _state.asStateFlow()

    private var liked: Set<String> = emptySet()
    private var likedItems: List<TasteItem> = emptyList()
    private var muted: Set<GenreKey> = emptySet()
    private var movieCatalog: List<Genre> = emptyList()
    private var tvCatalog: List<Genre> = emptyList()
    private var genresFailed = false
    private var catalogLoaded = false
    private var likedRead = false
    private var mutedRead = false

    init {
        api.observe()
            .onEach { items ->
                liked = items.mapTo(linkedSetOf()) { it.id }
                likedItems = items
                likedRead = true
                publish()
            }
            .catch {
                likedRead = true
                publish()
            }
            .launchInReporting(viewModelScope)
        observeSettings()
            .map { settings -> settings.mutedGenres.mapTo(linkedSetOf()) { it.key } }
            .onEach { keys ->
                muted = keys
                mutedRead = true
                publish()
            }
            .catch {
                mutedRead = true
                publish()
            }
            .launchInReporting(viewModelScope)
        viewModelScope.launchReporting { loadCatalog() }
    }

    /** Liking or unliking one chip. A muted genre is disabled in the UI, so the refusal is only ever a race, and it is ignored. */
    fun onToggle(option: TasteOption) {
        viewModelScope.launchReporting { api.setLiked(option.item, liked = !option.liked) }
    }

    /** Asks TMDB for the genres again, after a failed load: the offline line promises they appear once online. */
    fun retryGenres() {
        viewModelScope.launchReporting { loadCatalog() }
    }

    private suspend fun loadCatalog() {
        val movies = loadGenres(MediaType.MOVIE)
        val tv = loadGenres(MediaType.TV)
        movieCatalog = movies.getOrDefault(emptyList())
        tvCatalog = tv.getOrDefault(emptyList())
        genresFailed = movies.isFailure || tv.isFailure
        catalogLoaded = true
        publish()
    }

    private fun publish() {
        _state.update {
            TasteProfileUiState(
                loading = !(likedRead && mutedRead),
                genresLoading = !catalogLoaded,
                movieGenres = genreOptions(MediaType.MOVIE, movieCatalog),
                tvGenres = genreOptions(MediaType.TV, tvCatalog),
                genresFailed = genresFailed,
                formats = fixedOptions(TasteCatalog.formats),
                services = fixedOptions(TasteCatalog.services),
                languages = fixedOptions(TasteCatalog.languages),
                companies = fixedOptions(TasteCatalog.companies),
            )
        }
    }

    /**
     * TMDB's genres for [type], plus any liked genre it did not return. Offline the catalogue is
     * empty, and a liked genre must still show (with its stored label) so it can be unliked.
     */
    private fun genreOptions(type: MediaType, catalog: List<Genre>): List<TasteOption> {
        val offered = catalog.map { TasteRules.genreItem(type, it.id, it.name) }
        val offeredIds = offered.mapTo(hashSetOf()) { it.id }
        val savedOnly = likedItems.filter { TasteRules.genreKeyOf(it)?.type == type && it.id !in offeredIds }
        return offered.map { option(it) } + savedOnly.map { option(it, labelFromStore = true) }
    }

    private fun fixedOptions(items: List<TasteItem>): List<TasteOption> = items.map { option(it) }

    private fun option(item: TasteItem, labelFromStore: Boolean = false): TasteOption {
        val isMuted = item.kind == TasteKind.GENRE && TasteRules.genreKeyOf(item)?.let { it in muted } == true
        return TasteOption(item = item, liked = item.id in liked, muted = isMuted, labelFromStore = labelFromStore)
    }
}
