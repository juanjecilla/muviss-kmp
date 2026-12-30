package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.feature.settings.domain.LoadGenresUseCase
import com.codingpit.muviss.feature.settings.domain.LoadServiceCatalogUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.SupportedLocales
import com.codingpit.muviss.feature.settings.domain.TasteCatalog
import com.codingpit.muviss.feature.settings.domain.TasteRules
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/** One chip in the editor: the [item], whether it is liked, and whether it is a Muted Genre, which cannot be liked. */
data class TasteOption(val item: TasteItem, val liked: Boolean, val muted: Boolean)

data class TasteProfileUiState(
    val loading: Boolean = true,
    val movieGenres: List<TasteOption> = emptyList(),
    val tvGenres: List<TasteOption> = emptyList(),
    /** TMDB's genre lists could not be fetched (offline). The fixed options still work; genres appear once a connection does. */
    val genresFailed: Boolean = false,
    val formats: List<TasteOption> = emptyList(),
    /** The region's services from TMDB (#585), or the fixed list when TMDB could not supply one. */
    val services: List<TasteOption> = emptyList(),
    val languages: List<TasteOption> = emptyList(),
    val companies: List<TasteOption> = emptyList(),
)

/**
 * Drives the Taste Profile editor (EPIC 51, #402). Genres and services come from TMDB (services per
 * region, #585) and fall back to fixed lists offline; what is liked and what is muted are both read
 * live, so a genre muted in another part of Settings shows as disabled here without a reload.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TasteProfileViewModel(
    private val api: TasteProfileApi,
    private val observeSettings: ObserveSettingsUseCase,
    private val loadGenres: LoadGenresUseCase,
    private val loadServices: LoadServiceCatalogUseCase,
) : ViewModel() {

    private val _state = MutableStateFlow(TasteProfileUiState())
    val state: StateFlow<TasteProfileUiState> = _state.asStateFlow()

    private var liked: Set<String> = emptySet()
    private var likedItems: List<TasteItem> = emptyList()
    private var muted: Set<GenreKey> = emptySet()
    private var movieCatalog: List<Genre> = emptyList()
    private var tvCatalog: List<Genre> = emptyList()
    private var genresFailed = false
    private var loaded = false

    /**
     * The region's services, or null when TMDB could not supply them (then the fixed list is offered). Only
     * meaningful while [servicesLoading] is false: while a region's list is in flight nothing is offered from it.
     */
    private var serviceCatalog: List<TasteItem>? = null
    private var servicesLoading = true

    /** The region the editor is for; picks the fixed list offered when TMDB could not supply one (#1285). */
    private var region: String = SupportedLocales.DEFAULT_REGION

    init {
        api.observe()
            .onEach { items ->
                liked = items.mapTo(linkedSetOf()) { it.id }
                likedItems = items
                publish()
            }
            .catch { publish() }
            .launchInReporting(viewModelScope)
        observeSettings()
            .map { settings -> settings.mutedGenres.mapTo(linkedSetOf()) { it.key } }
            .onEach { keys ->
                muted = keys
                publish()
            }
            .launchInReporting(viewModelScope)
        observeSettings()
            .map { it.region }
            .distinctUntilChanged()
            .onEach { next ->
                region = next
                servicesLoading = true
                serviceCatalog = null
                publish()
            }
            // mapLatest cancels the load for a region the person has already left, so its answer never publishes.
            .mapLatest { region -> serviceListFor(region) }
            .onEach { catalog ->
                serviceCatalog = catalog
                servicesLoading = false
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

    /** The services TMDB lists for [region], or null when it could not: the fixed list is offered then. */
    private suspend fun serviceListFor(region: String): List<TasteItem>? = loadServices(region).getOrNull()

    private suspend fun loadCatalog() {
        val movies = loadGenres(MediaType.MOVIE)
        val tv = loadGenres(MediaType.TV)
        movieCatalog = movies.getOrDefault(emptyList())
        tvCatalog = tv.getOrDefault(emptyList())
        genresFailed = movies.isFailure || tv.isFailure
        loaded = true
        publish()
    }

    private fun publish() {
        _state.update {
            TasteProfileUiState(
                loading = !loaded,
                movieGenres = genreOptions(MediaType.MOVIE, movieCatalog),
                tvGenres = genreOptions(MediaType.TV, tvCatalog),
                genresFailed = genresFailed,
                formats = fixedOptions(TasteCatalog.formats),
                services = serviceOptions(),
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
        return (offered + savedOnly).map { item -> option(item) }
    }

    private fun fixedOptions(items: List<TasteItem>): List<TasteOption> = items.map { option(it) }

    /**
     * The region's services, plus any liked service it did not list. A service the person saved
     * (for example one TMDB lists for another region, or one from the fixed list) must still show,
     * so it can be unliked; dropping it would silently lose a choice.
     */
    private fun serviceOptions(): List<TasteOption> {
        // Nothing is offered from a region's list until it has arrived: the fixed list or the previous region's
        // would otherwise be selectable for a region TMDB may not sell through.
        val offered = when {
            servicesLoading -> emptyList()
            else -> serviceCatalog ?: TasteCatalog.servicesFor(region)
        }
        val offeredIds = offered.mapTo(hashSetOf()) { it.id }
        val savedOnly = likedItems.filter { it.kind == TasteKind.SERVICE && it.id !in offeredIds }
        return (offered + savedOnly).map { option(it) }
    }

    private fun option(item: TasteItem): TasteOption {
        val isMuted = item.kind == TasteKind.GENRE && TasteRules.genreKeyOf(item)?.let { it in muted } == true
        return TasteOption(item = item, liked = item.id in liked, muted = isMuted)
    }
}
