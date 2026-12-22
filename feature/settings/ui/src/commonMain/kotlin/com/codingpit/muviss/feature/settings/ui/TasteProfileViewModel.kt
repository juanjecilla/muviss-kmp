package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.settings.api.TasteChoices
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    /** The region's curated services (the fixed per-region list, #1285), plus any service the person saved that it does not list. */
    val services: List<TasteOption> = emptyList(),
    /** TMDB's full live catalogue minus what [services] already offers: storefronts and channels included (#1286). Behind "More services". */
    val moreServices: List<TasteOption> = emptyList(),
    /** Whether the person opened [moreServices]. */
    val moreServicesOpen: Boolean = false,
    val languages: List<TasteOption> = emptyList(),
    val companies: List<TasteOption> = emptyList(),
)

/**
 * Drives the Taste Profile editor (EPIC 51, #402). Genres and services come from TMDB (services per
 * region, #585) and fall back to fixed lists offline; what is liked and what is muted are both read
 * live, so a genre muted in another part of Settings shows as disabled here without a reload.
 */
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

    /** TMDB's live catalogue for the region, or null while unknown or unavailable. Offered only behind "More services" (#1286). */
    private var serviceCatalog: List<TasteItem>? = null
    private var moreServicesOpen = false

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
                loadServiceCatalog(next)
            }
            .launchInReporting(viewModelScope)
        viewModelScope.launchReporting { loadCatalog() }
    }

    /** Liking or unliking one chip. A muted genre is disabled in the UI, so the refusal is only ever a race, and it is ignored. */
    fun onToggle(option: TasteOption) {
        viewModelScope.launchReporting {
            if (option.liked && option.item.kind == TasteKind.SERVICE) {
                // Unliking a service unlikes the saved row it stands for too, so the chip really goes off (#1305).
                likedEquivalents(option.item).forEach { api.setLiked(it, liked = false) }
            } else {
                api.setLiked(option.item, liked = !option.liked)
            }
        }
    }

    /** Shows TMDB's full catalogue, storefronts and channels included, behind the "More services" action (#1286). */
    fun onMoreServices() {
        moreServicesOpen = true
        publish()
    }

    /** Asks TMDB for the genres again, after a failed load: the offline line promises they appear once online. */
    fun retryGenres() {
        viewModelScope.launchReporting { loadCatalog() }
    }

    /** The services TMDB lists for [region]. A failure keeps the fixed list. Regions load one at a time, as the flow emits them. */
    private suspend fun loadServiceCatalog(region: String) {
        serviceCatalog = loadServices(region).getOrNull()
        publish()
    }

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
                moreServices = moreServiceOptions(),
                moreServicesOpen = moreServicesOpen,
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
     * The curated list for the region (#1285), offered first, plus any liked service it does not list. A service the
     * person saved (for example one from another region's list) must still show, so it can be unliked; dropping it
     * would silently lose a choice. The live catalogue is never mixed in here (#1286).
     */
    private fun serviceOptions(): List<TasteOption> {
        val curated = TasteCatalog.servicesFor(region)
        val curatedValues = curated.mapTo(hashSetOf()) { it.value }
        // A saved service the curated list already shows under another id (Amazon 9 for 119 in Spain) is not a second row (#1305).
        val savedOnly = likedItems.filter { it.kind == TasteKind.SERVICE && equivalentServices(it).none { value -> value in curatedValues } }
        return (curated + savedOnly).map { option(it) }
    }

    /** The provider ids that are the same service as [item], as TMDB lists it across regions (#1297). */
    private fun equivalentServices(item: TasteItem): Set<String> = item.value.toIntOrNull()
        ?.let { id -> TasteChoices.sameService(id).mapTo(hashSetOf()) { it.toString() } }
        ?: setOf(item.value)

    /** The liked service rows that stand for [item]: the item itself and any saved equivalent (#1305). */
    private fun likedEquivalents(item: TasteItem): List<TasteItem> {
        val wanted = equivalentServices(item)
        return likedItems.filter { it.kind == TasteKind.SERVICE && it.value in wanted }
    }

    /**
     * TMDB's live catalogue minus what [serviceOptions] already shows, so a service appears once. Empty until the
     * catalogue loads, and empty offline, when the action has nothing to open.
     */
    private fun moreServiceOptions(): List<TasteOption> {
        val shown = serviceOptions().mapTo(hashSetOf()) { it.item.id }
        return serviceCatalog.orEmpty().filter { it.id !in shown }.map { option(it) }
    }

    private fun option(item: TasteItem): TasteOption {
        val isMuted = item.kind == TasteKind.GENRE && TasteRules.genreKeyOf(item)?.let { it in muted } == true
        // A service is liked when it, or the saved equivalent it stands for, is liked (#1305).
        val isLiked = item.id in liked || (item.kind == TasteKind.SERVICE && likedEquivalents(item).isNotEmpty())
        return TasteOption(item = item, liked = isLiked, muted = isMuted)
    }
}
