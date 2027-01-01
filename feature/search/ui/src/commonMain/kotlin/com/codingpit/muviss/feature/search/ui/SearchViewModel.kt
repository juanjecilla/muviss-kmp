@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.connectivity.reconnections
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.toUiText
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.ForYouSeeding
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.DiscoverRun
import com.codingpit.muviss.feature.search.domain.DiscoverSnapshot
import com.codingpit.muviss.feature.search.domain.ForYouAnswer
import com.codingpit.muviss.feature.search.domain.GenresUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.search.domain.TasteForYou
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.error_generic
import com.codingpit.muviss.feature.settings.api.GenreMuting
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.feature.triage.api.TriageApi
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job

/** Which content [SearchUiState] is currently showing below the search field. */
enum class SearchMode {
    /** Blank query, no genre picked: genre chip rows + "Popular now" carousels. */
    DISCOVER,

    /** Blank query, a genre chip tapped: a paged grid for that genre. */
    GENRE_BROWSE,

    /** Non-blank query: a paged grid of search results. */
    SEARCH_RESULTS,

    /** Blank query, "On my services" tapped for one type: a paged grid of that type on the person's services (#1136). */
    SERVICE_BROWSE,
}

data class SearchUiState(
    val query: String = "",
    val mode: SearchMode = SearchMode.DISCOVER,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: UiText? = null,
    // SEARCH_RESULTS
    val results: List<MediaSummary> = emptyList(),
    val resultsPage: Int = 1,
    val resultsTotalPages: Int = 1,
    // DISCOVER
    val movieGenres: List<Genre> = emptyList(),
    val tvGenres: List<Genre> = emptyList(),
    val popularMovies: List<MediaSummary> = emptyList(),
    val popularTv: List<MediaSummary> = emptyList(),
    /** "For you" section (EPIC 16), seeded from library favorites/top-rated titles; empty hides the section (see [ForYouSeeding]). */
    val forYou: List<MediaSummary> = emptyList(),
    /** "On my services" shelf (#1136): titles on the person's services, movies then shows. Empty hides it. */
    val serviceShelf: List<MediaSummary> = emptyList(),
    /** The person has at least one service in the Taste Profile, so the "On my services" chip and shelf are offered. */
    val servicesAvailable: Boolean = false,
    // GENRE_BROWSE
    val selectedGenre: Genre? = null,
    val selectedGenreType: MediaType? = null,
    val genreResults: List<MediaSummary> = emptyList(),
    val genrePage: Int = 1,
    val genreTotalPages: Int = 1,
    /** The "show muted" chip is on: muted genres are back in Discover for this session (ADR 0031). */
    val showMuted: Boolean = false,
    /** Something is muted in Settings, so the chip has something to toggle. */
    val hasMuted: Boolean = false,
    /** The library has a title to seed "For you" from, so its skeleton row belongs in the loading Home (#723). */
    val hasForYouSeeds: Boolean = false,
    /** The "For you" request is in flight. Its own flag: Discover can finish first and clear [loading] while it still waits. */
    val forYouLoading: Boolean = false,
    /** A Discover load is in flight: the first one (skeleton) or a refresh. Counted by [SearchViewModel] (#965). */
    val discoverBusy: Boolean = false,
    /** A For you request is in flight, forced or not. Its own flag: a settled stored copy clears [forYouLoading] first (#965). */
    val forYouRequesting: Boolean = false,
    /** The skeleton's sweep runs (the in-app animations switch, #394). False draws a flat fill. */
    val animateSkeleton: Boolean = true,
    /**
     * A saved copy's refresh failed, and the person is told: the stored Discover copy is past its TTL (#724), or
     * the person asked for the refresh and it failed even inside the TTL (#974), or a forced For you request failed.
     * The screen says so, with a retry, instead of passing an old copy off as current.
     */
    val discoverSaved: Boolean = false,
    /**
     * A page of the open browse has answered since its results were last cleared. Without it, an empty [genreResults]
     * could be an answer or a first page that never arrived (cancelled offline, or invalidated), and only an answer may
     * say that nothing is there.
     */
    val browseAnswered: Boolean = false,
    /** The device has a network, as the connectivity monitor last said. Starts false, like the ViewModel's own mark. */
    val online: Boolean = false,
) {
    val canLoadMoreResults: Boolean get() = resultsPage < resultsTotalPages
    val canLoadMoreGenreResults: Boolean get() = genrePage < genreTotalPages

    private val browseSettledEmpty: Boolean
        get() = (mode == SearchMode.GENRE_BROWSE || mode == SearchMode.SERVICE_BROWSE) && genreResults.isEmpty() && !loading && error == null

    /** A browse page answered and nothing in it is shown: the "no titles" message. Never for a page that did not answer. */
    val showsBrowseEmpty: Boolean get() = browseSettledEmpty && browseAnswered

    /** An "On my services" browse whose first page never answered, and the device is offline: say so instead (#1136). */
    val showsBrowseOffline: Boolean get() = browseSettledEmpty && !browseAnswered && !online && mode == SearchMode.SERVICE_BROWSE

    /** The "For you" row is a placeholder: its titles have not arrived and the library has seeds to fetch them from. */
    val forYouSkeleton: Boolean get() = forYou.isEmpty() && hasForYouSeeds && forYouLoading

    /** Home has anything still loading, so its skeletons animate. Once nothing is, the sweep stops. */
    val discoverSkeleton: Boolean get() = loading || forYouSkeleton

    /** Discover or For you is being fetched: the refresh control is off until it lands, so a second request cannot start (#965). */
    val refreshing: Boolean get() = discoverBusy || forYouRequesting
}

/** What the "For you" flow reads on each change: the library, the titles skipped or snoozed, the muted genres and the liked genres (#406). */
private data class ForYouInputs(
    val library: List<CollectionSummary>,
    val decidedIds: Set<MediaId>,
    val muted: MutedGenres,
    val liked: List<GenreKey>,
    /** The Discover Retry counter: a Retry asks again even when nothing else changed, so it is part of the inputs. */
    val again: Int,
)

/**
 * One list a For you run publishes. A [settled] one ends the row's placeholder ([SearchUiState.forYouLoading]); a
 * pending one replaces the titles on screen, empty or not, and leaves the placeholder as it was (#406).
 */
private class ForYouEmission(val items: List<MediaSummary>, val settled: Boolean)

/** A Taste Profile that is never filled: the default when none is given, so a test or a build without one has no taste picks. */
private object NoTasteProfile : TasteProfileApi {
    override fun observe(): Flow<List<TasteItem>> = flowOf(emptyList())
    override suspend fun setLiked(item: TasteItem, liked: Boolean): Boolean = false
}

/**
 * Drives the search screen: a debounced, paged query; a discover browse
 * (genre chips + popularity carousels, plus a "For you" section seeded from
 * the library — EPIC 16) shown while the query is blank; and a paged genre
 * drill-down when a chip is tapped. Progress is not touched here — this
 * feature is read-only discovery.
 */
@Suppress("LongParameterList") // the seventh is the connectivity signal (#249), defaulted so tests can leave it out
class SearchViewModel(
    private val searchMedia: SearchMediaUseCase,
    private val discoverMedia: DiscoverMediaUseCase,
    private val recommendationsUseCase: RecommendationsUseCase,
    private val collectionApi: CollectionApi,
    private val triageApi: TriageApi,
    private val settings: SettingsApi,
    private val discoverFeed: DiscoverFeed,
    connectivity: ConnectivityMonitor = ConnectivityMonitor.AlwaysOnline,
    animateSkeleton: Flow<Boolean> = flowOf(true),
    /** The Taste Profile's items; its services narrow "On my services" (#1136). */
    tasteItems: Flow<List<TasteItem>> = flowOf(emptyList()),
    /** The Taste Profile (#406): its liked genres add taste picks to "For you" when the library has few seeds. */
    taste: TasteProfileApi = NoTasteProfile,
) : ViewModel() {

    /** The liked genres as Muted Genre keys: the only part of the profile "For you" reads. Re-emits on every change. */
    private val likedGenres: Flow<List<GenreKey>> = taste.observe()
        .map { items -> items.filter { it.kind == TasteKind.GENRE }.mapNotNull { TasteForYou.genreKeyOf(it.value) } }
        .distinctUntilChanged()

    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    /**
     * The `loadMore` request in flight, cancelled whenever a paged list starts again from page 1 (see [restartPaging]).
     * Left running, a query changed from A to B and back to A would append the first A's page 2 to the second A's
     * page 1, whose titles it was never filtered against; and its late reply would clear `loadingMore` under a newer
     * page request, letting the same page be asked for twice.
     */
    private var pageJob: Job? = null

    /** A reconnection came while nothing was failing yet; see the init block. */
    private var reconnectedBeforeFailure = false

    /**
     * Discover loads in flight. Counted rather than flagged: a load cancelled by a newer one ends late, and a plain
     * flag it cleared on the way out would clear the newer load's mark too (#965).
     */
    private var discoverLoads = 0

    /**
     * The Discover load the person's Retry arrived during (#980). The load is not restarted: its single TMDB request is
     * the one that answers, and its outcome follows the user-initiated rule, as if it had been the person's own load.
     * Held by identity, so only that load can take it: a load cancelled before its refresh never hands it to a later one.
     */
    private var userAskedDuringLoad: Job? = null

    /** The most recently started Discover load, the one a Retry arriving now would land on (see [userAskedDuringLoad]). */
    private var discoverJob: Job? = null

    /** For you requests in flight, forced or not (see [forYouFlow]). Counted for the same reason as [discoverLoads]. */
    private var forYouRequests = 0

    /** Bumped to ask For you again now: a reconnection while a seed is still owed, or Discover's Retry (#924). */
    private val forYouAgain = MutableStateFlow(0)

    /** Discover's Retries so far, and how many of them a For you run has answered. A run asks every seed while they differ (#924). */
    private var forYouRetries = 0
    private var forYouRetriesAnswered = 0

    /** Retries answered by the taste picks, settled only after they return (#974): a cancelled run leaves its Retry for the next. */
    private var tasteRetriesAnswered = 0

    /** The seeds whose last For you request failed. Owed until they answer, whatever the age of their copy (#924). */
    private var forYouOwed: Set<MediaId> = emptySet()

    /**
     * The liked genres whose last taste request failed. Like [forYouOwed] they are owed until they answer, whatever the
     * age of their stored page, so a failed Refresh inside the TTL is still asked again; and they earn a silent retry on
     * reconnection, with no banner: the picks are an addition, and offline they must not look like an error (#406).
     */
    private var forYouTasteOwed: Set<GenreKey> = emptySet()

    /**
     * The liked genres the current inputs ask for ([TasteForYou.genresToAsk]). A genre's debt outlives a run that skips
     * it (the seed budget left no room), but only an eligible genre's debt earns a reconnection retry (#406).
     */
    private var tasteEligible: Set<GenreKey> = emptySet()

    /** A seed or eligible genre is still owed, so a reconnection asks For you again (#924, #406). */
    private fun forYouOwes(): Boolean = forYouOwed.any { it in lastForYouSeeds } || forYouTasteOwed.any { it in tasteEligible }

    /**
     * Discover's last refresh failed where the person must be told: it was past its TTL, or the person asked for it,
     * even inside the TTL (#974). Its own mark, so a For you run never clears a Discover failure, or the other way round.
     */
    private var discoverBanner = false

    /** The last forced For you request failed, and no automatic run has answered since (#974). */
    private var forYouBanner = false

    /** The saved-copy banner: Discover's mark or For you's, whichever is set (#974). */
    private fun publishedBanner(): Boolean = discoverBanner || forYouBanner

    private fun publishBanner() = _state.update { it.copy(discoverSaved = publishedBanner()) }

    /** Reconnections so far. A For you run compares the count at its start and its end (#924). */
    private var reconnections = 0

    /** The seed set the row on screen was built for; a change clears the row (see the combine's onEach). */
    private var lastForYouSeeds: List<MediaId> = emptyList()

    /** What Settings and the session chip say right now. Read by every load below. */
    private var muting = GenreMuting()

    /** The TMDB provider ids of the person's services in the Taste Profile (#1136). Empty: no chip, no shelf. */
    private var services: Set<Int> = emptySet()

    /** The first muting has arrived. The shelf waits for it, so it is never loaded unmuted (see [reloadServiceShelf]). */
    private var mutingKnown = false

    /**
     * The watch-provider region services results are asked in (#1136); null until Settings reports it, and nothing
     * services-related is requested before then. Every services request passes it explicitly rather than letting the
     * repository read the shared locale, which Settings updates on its own collector: a reload reacting to a region
     * change could otherwise run before that update and ask in the old region.
     */
    private var region: String? = null

    /** The region the open service browse's pages were asked in. A later page in another region is dropped, never appended. */
    private var browseRegion: String? = null

    /**
     * The device has a network (#249). Offline there is no "On my services": no chip, no shelf, no request (#1136). Starts
     * false, so neither the chip nor the shelf appears before the monitor's first answer.
     */
    private var online = false

    /**
     * "On my services" is offered: the person has services, the device is online, and the first muting and region have
     * arrived. The chip and a browse wait for both, so a browse is never started unmuted or in a guessed region.
     */
    private fun servicesOffered(): Boolean = services.isNotEmpty() && online && mutingKnown && region != null

    /** The shelf's request in flight; a newer one cancels it, so a late answer never replaces a newer shelf. */
    private var shelfJob: Job? = null

    /**
     * A muting change that Discover has not been re-fetched under. It is owed a network refresh, and it is paid off
     * only by a refresh that succeeds, so a cancelled or failed one leaves it pending for the next reload.
     */
    private var discoverStale = false

    /** Bumped by every muting change, so a refresh that began before one never clears the newer mark. */
    private var staleMarks = 0

    init {
        // The first Discover waits for the first muting, so it is never loaded unmuted and then replaced.
        // A later change reloads whichever mode is showing.
        var firstMuting = true
        settings.observeMuting()
            .onEach { next ->
                val changed = muting.effective != next.effective || muting.forSearch != next.forSearch
                muting = next
                mutingKnown = true
                _state.update { it.copy(showMuted = next.showMuted, hasMuted = next.hasMuted, servicesAvailable = servicesOffered()) }
                if (firstMuting) {
                    // A query typed before the first muting keeps its debounce; returnToDiscover loads Discover when it is cleared.
                    if (!searchPending()) loadDiscover()
                    reloadServiceShelf()
                } else if (changed) {
                    onMutingChanged()
                    reloadServiceShelf()
                }
                firstMuting = false
            }
            .launchInReporting(viewModelScope)
        // "On my services" (#1136): the chip and the shelf follow the Taste Profile's services, whenever they change.
        tasteItems
            .map(TasteChoices::serviceIds)
            .distinctUntilChanged()
            .onEach { ids ->
                services = ids
                invalidateServiceResults()
            }
            .launchInReporting(viewModelScope)
        // The region the services are asked in. A change makes every services title on screen another region's: the
        // shelf and an open browse are invalidated exactly as a services change invalidates them. The first region is
        // not a change; it only lets the waiting shelf load.
        settings.observeWatchRegion()
            .distinctUntilChanged()
            .onEach { next ->
                val changed = region != null && region != next
                region = next
                if (changed) {
                    invalidateServiceResults()
                } else {
                    _state.update { it.copy(servicesAvailable = servicesOffered()) }
                    reloadServiceShelf()
                }
            }
            .launchInReporting(viewModelScope)
        // Independent of loadDiscover's one-shot load: the library can change
        // any time (a favorite toggled, a new top-rated title added), so this
        // stays subscribed and re-derives "For you" reactively, same pattern
        // as progress:ui's UpcomingViewModel reacting to collectionApi.
        // Skipped titles are excluded alongside saved ones, and snoozed ones
        // with them (EPIC 42): "ask me later" is about the title, not about the
        // deck, so recommending it here an hour later contradicts what the user
        // just said. See ForYouSeeding.mergeAndExclude for why only this
        // surface filters any of them.
        combine(
            collectionApi.observeSummaries(),
            triageApi.observeDecidedIds(),
            triageApi.observeSnoozedIds(),
            settings.observeMuting().map { it.effective }.distinctUntilChanged(),
            // The liked genres (#406) ride with the forYouAgain trigger: combine takes five flows, and both only re-run the section.
            combine(likedGenres, forYouAgain) { liked, again -> liked to again },
        ) { library, decided, snoozed, muted, (liked, again) ->
            // The liked genres only matter while the library is thin: with enough seeds a liked-only change must not restart
            // the run, which would re-ask the seeds (#406).
            val picksCanMatter = ForYouSeeding.selectSeeds(library).size < TasteForYou.MIN_SEEDS
            ForYouInputs(library, decided + snoozed, muted, if (picksCanMatter) liked else emptyList(), again)
        }
            // Equal inputs (a liked change that cannot affect the list) do not restart the run. The Retry counter is an input, so a Retry still does.
            .distinctUntilChanged()
            // The flag is set here, before flatMapLatest starts the request, and cleared only by its emission. A
            // cancelled request (a newer library) never clears it, so the skeleton stays up until the live one answers.
            .onEach { inputs ->
                val seeds = ForYouSeeding.selectSeeds(inputs.library)
                // A profile with too few seeds has taste picks to wait for, so the row is a placeholder too (#406).
                val tasteGenres = TasteForYou.genresToAsk(seeds.size, inputs.liked)
                tasteEligible = tasteGenres.toSet()
                val seeded = seeds.isNotEmpty() || tasteGenres.isNotEmpty()
                // A different seed set must not keep the previous set's titles on screen while its own copy or
                // request is pending (#785). The same set (a mute or an unrelated library change) keeps them.
                val changed = seeds != lastForYouSeeds
                lastForYouSeeds = seeds
                _state.update { it.copy(hasForYouSeeds = seeded, forYouLoading = seeded, forYou = if (changed) emptyList() else it.forYou) }
            }
            .flatMapLatest { inputs -> forYouFlow(inputs) }
            .onEach { e -> _state.update { it.copy(forYou = e.items, forYouLoading = if (e.settled) false else it.forYouLoading) } }
            .launchInReporting(viewModelScope)
        animateSkeleton
            .onEach { animate -> _state.update { it.copy(animateSkeleton = animate) } }
            .launchInReporting(viewModelScope)
        // "On my services" is online only (#1136): the chip is offered and the shelf loaded while the device is online.
        // Every change of connectivity refreshes the shelf, so a connection that comes back fills it even when Discover
        // shows no failure. The ViewModel's own reconnection below does not need to do it again.
        connectivity.isOnline
            .distinctUntilChanged()
            .onEach { isOnline ->
                online = isOnline
                _state.update { it.copy(servicesAvailable = servicesOffered(), online = isOnline) }
                reloadServiceShelf()
                // An open browse was left as it was while offline. It loads again now, on the current muting. A typed query
                // still inside its debounce is not reloaded: reload() would cancel that pending search and nothing would run it.
                if (isOnline && _state.value.mode == SearchMode.SERVICE_BROWSE) reload()
            }
            .launchInReporting(viewModelScope)
        // A failure shown while offline retries itself when the connection
        // comes back, rather than waiting for a tap on Retry (#249).
        connectivity.reconnections()
            .onEach {
                reconnections++
                // An open services browse is reloaded by the connectivity collector above on every reconnection; a second
                // reload here would ask its first page twice. Its failure still gets the one remembered retry.
                val browseReloaded = _state.value.mode == SearchMode.SERVICE_BROWSE && !searchPending()
                if (showsFailure() && !browseReloaded) reload() else reconnectedBeforeFailure = true
                // A seed still owed (its request failed) is asked again now, whatever its copy's age (#924).
                if (forYouOwes()) forYouAgain.update { it + 1 }
            }
            .launchInReporting(viewModelScope)
        // A reconnection can land while a request is still in flight and fail
        // after it: remembered, it buys that failure one retry, no more (#249).
        _state.map { showsFailure() }
            .distinctUntilChanged()
            .filter { showing -> showing && reconnectedBeforeFailure }
            .onEach {
                reconnectedBeforeFailure = false
                reload()
            }
            .launchInReporting(viewModelScope)
    }

    /**
     * A failure the person can see and a reconnection can fix: the error screen, or a saved Discover copy whose
     * refresh failed (#724). The copy counts only while Discover itself is showing: a typed query has its own
     * pending search, and a retry would cancel it. Both retry on reconnection, so a copy is not stale until a tap.
     * A pending search hides the failure too ([searchPending]): the reconnection is then remembered, not spent.
     */
    private fun showsFailure(): Boolean {
        val s = _state.value
        if (searchPending(s)) return false
        val discoverShowing = s.mode == SearchMode.DISCOVER && s.query.isBlank()
        return s.error != null || (discoverShowing && s.discoverSaved)
    }

    /**
     * The services results on screen came from inputs that no longer hold: the services or the region changed (#1136).
     * The shelf is cleared rather than shown while the new one loads, and an open browse restarts from its first page on
     * the new inputs. A typed query still inside its debounce keeps its pending search: the browse under it is only
     * invalidated, because restarting it would cancel that search. No services left, or offline, means no browse.
     */
    private fun invalidateServiceResults() {
        _state.update { it.copy(servicesAvailable = servicesOffered(), serviceShelf = emptyList()) }
        val browsing = _state.value
        if (browsing.mode == SearchMode.SERVICE_BROWSE) {
            val type = browsing.selectedGenreType
            when {
                // selectServices and clearGenre both cancel the debounce that will run the typed search (and drop the
                // query). The old browse is still invalidated, so its titles cannot outlive the inputs they came from.
                searchPending(browsing) -> {
                    restartPaging()
                    browseRegion = null
                    _state.update { it.copy(genreResults = emptyList(), genrePage = 1, genreTotalPages = 1, browseAnswered = false) }
                }

                type == null || !servicesOffered() -> clearGenre()

                else -> {
                    _state.update { it.copy(genreResults = emptyList(), genrePage = 1, genreTotalPages = 1, browseAnswered = false) }
                    selectServices(type)
                }
            }
        }
        reloadServiceShelf()
    }

    /**
     * One definition for every automatic restart (a reconnection, a muting change, a service change, the browse's own
     * retry): a typed query has been entered and no search has run yet, because the debounce is still waiting. Discover
     * or a browse is showing underneath it, and each restart cancels the job that would run that search. SEARCH_RESULTS
     * is not pending: its own reload re-runs the same query at once, so it is never blocked. It is only true while a
     * debounce really is scheduled: everything that cancels one outside SEARCH_RESULTS either runs the search (a Retry)
     * or drops the query with it (Back, a genre or services browse), so no query is left that nothing will answer.
     */
    private fun searchPending(s: SearchUiState = _state.value): Boolean = s.query.isNotBlank() && s.mode != SearchMode.SEARCH_RESULTS

    fun onQueryChange(query: String) {
        _state.update { it.copy(query = query) }
        loadJob?.cancel()
        restartPaging()
        if (query.isBlank()) {
            returnToDiscover()
            return
        }
        loadJob = viewModelScope.launchReporting {
            delay(DEBOUNCE_MS)
            runSearch(query, page = 1)
        }
    }

    /** The chip: lifts muting for this session, or puts it back. Reloads through [SettingsApi.observeMuting]. */
    fun onShowMutedToggled() = settings.setShowMutedThisSession(!_state.value.showMuted)

    /** What a [type] browse leaves out: every muted genre except the one the user picked. */
    private fun mutedFor(type: MediaType, genreId: String?): MutedGenres = muting.effective.without(type, genreId)

    /** Switches to [SearchMode.GENRE_BROWSE] and loads its first page. */
    fun selectGenre(genre: Genre, type: MediaType) {
        loadJob?.cancel()
        restartPaging()
        loadJob = viewModelScope.launchReporting {
            _state.update {
                it.copy(
                    mode = SearchMode.GENRE_BROWSE,
                    // A browse opened under a typed query whose debounce has not fired drops it: the debounce was cancelled above.
                    query = "",
                    selectedGenre = genre,
                    selectedGenreType = type,
                    loading = true,
                    error = null,
                )
            }
            val muted = mutedFor(type, genre.id)
            discoverMedia(type, page = 1, genreId = genre.id, excludedGenreIds = muted.forType(type)).fold(
                onSuccess = { page ->
                    _state.update {
                        it.copy(loading = false, genreResults = page.items.filterNot(muted::hides), genrePage = page.page, genreTotalPages = page.totalPages, browseAnswered = true)
                    }
                },
                onFailure = { e -> _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } },
            )
        }
    }

    /** "On my services" for one [type] (#1136): switches to [SearchMode.SERVICE_BROWSE] and loads its first page. */
    fun selectServices(type: MediaType) {
        val ids = services
        if (!online && _state.value.mode == SearchMode.SERVICE_BROWSE) {
            // Offline, an open browse keeps its titles, but titles the current muting hides must leave it. A pending request
            // is cancelled: its answer would use the muting it started with. Reconnection loads the browse again. A first page
            // that had not answered leaves nothing to keep: the screen says it is offline (showsBrowseOffline), not "no titles".
            val muted = muting.effective.without(type, null)
            loadJob?.cancel()
            restartPaging()
            _state.update { it.copy(loading = false, genreResults = it.genreResults.filterNot(muted::hides)) }
            return
        }
        // Services, a network, the first muting and the region: without all four there is no browse to start.
        if (!servicesOffered()) return
        val askIn = region ?: return
        loadJob?.cancel()
        restartPaging()
        browseRegion = askIn
        loadJob = viewModelScope.launchReporting {
            val muted = muting.effective.without(type, null)
            // Results already on screen are re-filtered now, so a muting change that the refresh then fails to answer cannot leave them.
            _state.update {
                it.copy(
                    mode = SearchMode.SERVICE_BROWSE,
                    // As in selectGenre: the typed query's debounce was cancelled above, so the query goes with it.
                    query = "",
                    selectedGenre = null,
                    selectedGenreType = type,
                    loading = true,
                    error = null,
                    genreResults = it.genreResults.filterNot(muted::hides),
                )
            }
            discoverMedia.onServices(type, page = 1, services = ids, excludedGenreIds = muted.forType(type), region = askIn).fold(
                onSuccess = { page ->
                    _state.update {
                        it.copy(loading = false, genreResults = page.items.filterNot(muted::hides), genrePage = page.page, genreTotalPages = page.totalPages, browseAnswered = true)
                    }
                },
                onFailure = { e -> _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } },
            )
        }
    }

    /**
     * Loads the "On my services" shelf on Discover: the first page of movies, then of shows, on the person's services.
     * Online only and not stored: offline it is empty and nothing is requested. Asked in the current [region]; a region
     * change clears it and asks again (see [invalidateServiceResults]). A failed request leaves the shelf empty without an error: the
     * shelf is an extra row, and the rest of Discover already says what is wrong. [fresh] is an explicit refresh's
     * request for a current answer, past the HTTP cache (as Discover's own shelves are); any other load stays cached.
     */
    private fun reloadServiceShelf(fresh: Boolean = false) {
        val ids = services
        shelfJob?.cancel()
        if (ids.isEmpty() || !online) {
            _state.update { it.copy(serviceShelf = emptyList()) }
            return
        }
        // Like every Discover load, the shelf waits for the first muting and region; their collectors call this again then.
        val askIn = region
        if (!mutingKnown || askIn == null) return
        val mutedNow = muting.effective
        // The shelf on screen is re-filtered for the new muting now, so a failed refresh cannot keep a title it now excludes.
        _state.update { it.copy(serviceShelf = it.serviceShelf.filterNot(mutedNow::hides)) }
        shelfJob = viewModelScope.launchReporting {
            val results = listOf(MediaType.MOVIE, MediaType.TV).map { type ->
                discoverMedia.onServices(type, page = 1, services = ids, excludedGenreIds = mutedNow.forType(type), fresh = fresh, region = askIn)
            }
            // A failed refresh leaves no shelf rather than the old one: a title from the previous filters must not show as current.
            val shelf = if (results.any { it.isFailure }) {
                emptyList()
            } else {
                results.flatMap { it.getOrThrow().items.filterNot(mutedNow::hides).take(SERVICE_SHELF_PER_TYPE) }
            }
            _state.update { it.copy(serviceShelf = shelf) }
        }
    }

    /**
     * Back from a [SearchMode.GENRE_BROWSE] or [SearchMode.SERVICE_BROWSE] to the discover carousels. A query typed in
     * the browse whose debounce has not fired yet is dropped with it: this cancels that debounce, so keeping the text
     * would leave a query that no search will ever answer (see [searchPending]).
     */
    fun clearGenre() {
        loadJob?.cancel()
        restartPaging()
        browseRegion = null
        returnToDiscover()
    }

    /**
     * The one way back to Discover, for a cleared query and for Back alike. Whatever was loading (a browse's first page,
     * a cold Discover load, a search) has just been cancelled, and nothing else clears `loading`, so Discover would keep
     * its skeleton up. Discover with no content (a cold load cancelled or failed, also by a browse opened during it) is
     * started again here: the error is cleared, so leaving it would show no shelves, no error and no Retry. Otherwise
     * nothing reloads it unless it is stale.
     */
    private fun returnToDiscover() {
        val s = _state.value
        val discoverNeverLoaded = s.movieGenres.isEmpty() && s.tvGenres.isEmpty() &&
            s.popularMovies.isEmpty() && s.popularTv.isEmpty()
        _state.update {
            it.copy(
                mode = SearchMode.DISCOVER,
                query = "",
                error = null,
                selectedGenre = null,
                selectedGenreType = null,
                genreResults = emptyList(),
                genrePage = 1,
                genreTotalPages = 1,
                browseAnswered = false,
                loading = false,
            )
        }
        when {
            discoverStale -> reloadDiscoverIfStale()

            // The first Discover waits for the first muting (see the muting collector), so it is not started before it.
            discoverNeverLoaded && mutingKnown -> loadDiscover()
        }
    }

    /** Loads the next page for whichever paged mode is active; a no-op in [SearchMode.DISCOVER]. */
    fun loadMore() {
        val s = _state.value
        if (s.loadingMore) return
        when (s.mode) {
            SearchMode.SEARCH_RESULTS -> if (s.canLoadMoreResults) pageJob = viewModelScope.launchReporting { runSearch(s.query, s.resultsPage + 1) }
            SearchMode.GENRE_BROWSE -> if (s.canLoadMoreGenreResults) loadMoreGenreResults(s)
            SearchMode.SERVICE_BROWSE -> if (s.canLoadMoreGenreResults) loadMoreServiceResults(s)
            SearchMode.DISCOVER -> Unit
        }
    }

    /**
     * The person's Retry: the error screen and the saved-copy banner. On Discover it also asks TMDB for every For you
     * seed, not only the due ones (#924). A reconnection or a muting change reloads without that: neither is a request
     * for a fresh answer, and a mute change must cost no request.
     */
    fun retry() {
        val s = _state.value
        // A Retry still on screen while a typed query waits on its debounce runs that search now: reloading what is
        // underneath would cancel the debounce and leave the query unanswered.
        if (searchPending(s)) {
            loadJob?.cancel()
            loadJob = viewModelScope.launchReporting { runSearch(s.query, page = 1) }
            return
        }
        if (s.mode == SearchMode.DISCOVER) {
            // A Discover load in flight is not restarted: a second request would cancel the first and ask TMDB twice
            // (#965). The Retry is recorded instead, and that load's outcome follows the person's request (#980).
            // An error on screen means Discover itself is idle, but For you may still be loading, so Discover's
            // part is retried then.
            if (discoverLoads > 0) userAskedDuringLoad = discoverJob
            if (s.error == null && s.refreshing) return
            if (!s.forYouRequesting) {
                forYouRetries++
                forYouAgain.update { it + 1 }
            }
            if (discoverLoads == 0) reload(userInitiated = true)
            return
        }
        reload(userInitiated = true)
    }

    /**
     * The person asks for a fresh Discover and For you: the refresh control, pull-to-refresh, Ctrl/Cmd+R (#965).
     * Only on Discover with a blank query. A typed query still inside its debounce is still mode DISCOVER, and a
     * reload there would cancel the search that is waiting to run. Refused while either request is in flight.
     */
    fun refresh() {
        val s = _state.value
        if (s.mode != SearchMode.DISCOVER || s.query.isNotBlank() || s.refreshing) return
        retry()
    }

    private fun publishInFlight() = _state.update { it.copy(discoverBusy = discoverLoads > 0, forYouRequesting = forYouRequests > 0) }

    /**
     * Reloads whatever is showing from the network, as [retry] does for Discover's own shelves. [userInitiated] is true
     * only for the person's own Retry or Refresh; a reconnection, a muting change or a second attempt is automatic and
     * keeps the silent rule inside the TTL (#974).
     */
    private fun reload(userInitiated: Boolean = false) {
        val s = _state.value
        // Backstop for every automatic caller: a typed query still waiting on its debounce is not cancelled by a restart.
        if (!userInitiated && searchPending(s)) return
        when (s.mode) {
            // An explicit retry asks the network even when the stored copy is still fresh (#724).
            SearchMode.DISCOVER -> {
                loadDiscover(forced = true, userInitiated = userInitiated)
                // The shelf is the one Discover part that is never stored, so a reconnection or a Retry refills it (#1136).
                // Only the person's own Retry or Refresh asks TMDB for a current shelf; a reconnection stays cached.
                reloadServiceShelf(fresh = userInitiated)
            }

            SearchMode.SEARCH_RESULTS -> {
                loadJob?.cancel()
                loadJob = viewModelScope.launchReporting { runSearch(s.query, page = 1) }
            }

            SearchMode.GENRE_BROWSE -> {
                val genre = s.selectedGenre
                val type = s.selectedGenreType
                if (genre != null && type != null) selectGenre(genre, type)
            }

            SearchMode.SERVICE_BROWSE -> s.selectedGenreType?.let { selectServices(it) }
        }
    }

    /**
     * A muting change reloads whatever is showing. The one exception is a typed query still inside its
     * debounce: [mode] is still DISCOVER, but [retry] would cancel that pending search and nothing would
     * ever run it. Left alone it reads the new muting when it fires; Discover is marked stale for when
     * the query is cleared.
     */
    private fun onMutingChanged() {
        val s = _state.value
        if (s.mode != SearchMode.DISCOVER || searchPending(s)) {
            discoverStale = true
            staleMarks++
        }
        reload()
    }

    private fun reloadDiscoverIfStale() {
        if (discoverStale) loadDiscover(forced = true)
    }

    /**
     * Shows what Discover has stored, then refreshes from TMDB only when a part is missing or past its TTL, or
     * when [forced] (#724). Stored titles are raw, so the muted genres are applied here, every time: a mute
     * change re-filters the same copy. Only a refresh that fails with nothing stored to show is an error.
     */
    private fun loadDiscover(forced: Boolean = false, userInitiated: Boolean = false) {
        // A second load must not race the first: both read `muting` mid-flight, and whichever finishes
        // last wins, which could be the one that saw the older muting.
        loadJob?.cancel()
        val marks = staleMarks
        loadJob = viewModelScope.launchReporting {
            discoverLoads++
            publishInFlight()
            try {
                loadDiscoverNow(forced, userInitiated, marks, coroutineContext.job)
            } finally {
                discoverLoads--
                publishInFlight()
            }
        }
        discoverJob = loadJob
    }

    private suspend fun loadDiscoverNow(forced: Boolean, userInitiated: Boolean, marks: Int, owner: Job) {
        // Everything the load reads or writes by its language, erase count and start time is captured first (#965).
        val run = discoverFeed.startRun()
        val mutedMovies = mutedFor(MediaType.MOVIE, null)
        val mutedTv = mutedFor(MediaType.TV, null)
        val snapshot = discoverFeed.snapshot(run, mutedMovies, mutedTv)
        // A stored copy is on screen at once, so the skeleton never shows over it (#723, #724).
        if (snapshot.isEmpty) {
            _state.update { it.copy(loading = true, error = null) }
        } else {
            _state.update { showing(it, snapshot, mutedMovies, mutedTv).copy(loading = false, error = null, discoverSaved = publishedBanner()) }
        }
        // A fresh copy answers without the network, so it does not pay off a muting mark: that needs a refresh.
        if (!forced && !discoverFeed.needsRefresh(snapshot, run)) {
            takeUserAskedDuringLoad(owner)
            return
        }

        val refresh = discoverFeed.refresh(run, mutedMovies, mutedTv)
        // A Retry that arrived while this load waited on TMDB counts as the person's own request (#980). It is taken
        // before the combine, so an explicit refresh still clears it.
        val askedDuringLoad = takeUserAskedDuringLoad(owner)
        val askedByPerson = userInitiated || askedDuringLoad
        // Nothing stored and a section failed: the error state, as Discover always showed. With a copy on
        // screen, a failed section keeps its copy and the screen says so when that copy is past its TTL, or when
        // the person asked for the refresh: they are told it failed even inside the TTL (#974).
        if (snapshot.isEmpty) refresh.firstFailure?.let { return fail(it) }
        val merged = refresh.mergedInto(snapshot)
        // The mark is written only here, once a refresh has answered: a held or cancelled one leaves it as it was. A refresh
        // that answers in full clears it. One that fails says so when the person asked or the copy is past its TTL; an
        // automatic failure inside the TTL keeps whatever the person was already told (#974).
        if (!refresh.anyFailed) {
            discoverBanner = false
        } else if (askedByPerson || discoverFeed.isPastTtl(merged, run)) {
            discoverBanner = true
        }
        _state.update {
            showing(it, merged, mutedMovies, mutedTv).copy(
                loading = false,
                error = null,
                discoverSaved = publishedBanner(),
            )
        }
        if (!refresh.anyFailed) settleStale(marks)
    }

    /**
     * Reads and clears [userAskedDuringLoad]. Only [owner], the load the Retry arrived during, sees it as asked. Any
     * other load clears it without taking it, so a Retry whose load was cancelled never reaches a later automatic one.
     */
    private fun takeUserAskedDuringLoad(owner: Job): Boolean {
        val asked = userAskedDuringLoad === owner
        userAskedDuringLoad = null
        return asked
    }

    /** Pays off the muting marks that were in force when a refresh began, unless a newer one arrived meanwhile. */
    private fun settleStale(marks: Int) {
        if (staleMarks == marks) discoverStale = false
    }

    /** [snapshot] as the Discover shelves show it: the stored titles minus what is muted for this session. */
    private fun showing(state: SearchUiState, snapshot: DiscoverSnapshot, mutedMovies: MutedGenres, mutedTv: MutedGenres): SearchUiState = state.copy(
        movieGenres = snapshot.movieGenres?.value ?: state.movieGenres,
        tvGenres = snapshot.tvGenres?.value ?: state.tvGenres,
        popularMovies = snapshot.popularMovies?.let { discoverFeed.visible(it.items, mutedMovies) } ?: state.popularMovies,
        popularTv = snapshot.popularTv?.let { discoverFeed.visible(it.items, mutedTv) } ?: state.popularTv,
    )

    private fun loadMoreGenreResults(current: SearchUiState) {
        val genre = current.selectedGenre ?: return
        val type = current.selectedGenreType ?: return
        pageJob = viewModelScope.launchReporting {
            _state.update { it.copy(loadingMore = true) }
            val muted = mutedFor(type, genre.id)
            val shown = current.genreResults.idSet()
            discoverMedia(type, current.genrePage + 1, genre.id, muted.forType(type), shown = shown).fold(
                onSuccess = { page ->
                    _state.update {
                        it.copy(
                            loadingMore = false,
                            genreResults = it.genreResults + page.items.filterNot(muted::hides),
                            genrePage = page.page,
                            genreTotalPages = page.totalPages,
                        )
                    }
                },
                onFailure = { e -> _state.update { it.copy(loadingMore = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } },
            )
        }
    }

    private fun loadMoreServiceResults(current: SearchUiState) {
        val type = current.selectedGenreType ?: return
        val ids = services
        // The next page is asked in the region the browse's first page was. A browse whose region has gone (a region
        // change restarts it) has no next page here, so a page from two regions is never assembled.
        val askIn = browseRegion
        // Offline there is no next page to ask for: the browse keeps what it shows (#1136).
        if (ids.isEmpty() || !online) return
        if (askIn == null || askIn != region) return
        pageJob = viewModelScope.launchReporting {
            _state.update { it.copy(loadingMore = true) }
            val muted = muting.effective.without(type, null)
            val shown = current.genreResults.idSet()
            discoverMedia.onServices(type, current.genrePage + 1, services = ids, excludedGenreIds = muted.forType(type), shown = shown, region = askIn).fold(
                onSuccess = { page ->
                    _state.update {
                        // The region changed while this page was asked for: it belongs to a browse no longer on screen.
                        if (browseRegion != askIn) return@update it.copy(loadingMore = false)
                        it.copy(
                            loadingMore = false,
                            genreResults = it.genreResults + page.items.filterNot(muted::hides),
                            genrePage = page.page,
                            genreTotalPages = page.totalPages,
                        )
                    }
                },
                onFailure = { e -> _state.update { it.copy(loadingMore = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } },
            )
        }
    }

    private suspend fun runSearch(query: String, page: Int) {
        if (page == 1) {
            restartPaging()
            _state.update { it.copy(mode = SearchMode.SEARCH_RESULTS, loading = true, error = null) }
        } else {
            _state.update { it.copy(loadingMore = true) }
        }
        val shown = if (page == 1) emptySet() else _state.value.results.idSet()
        searchMedia(query, page, shown = shown).fold(
            onSuccess = { result ->
                _state.update {
                    // A later page for a query the user has since replaced is stale: appending it would mix two
                    // searches, and could repeat a title the new results already show.
                    if (page > 1 && it.query != query) return@update it.copy(loadingMore = false)
                    // Typed search is only muted when the user opted in (ADR 0031): looking a show up by name is
                    // an explicit act, unlike a feed that picked it for them.
                    val found = result.items.filterNot(muting.forSearch::hides)
                    val items = if (page == 1) found else it.results + found
                    it.copy(
                        loading = false,
                        loadingMore = false,
                        mode = SearchMode.SEARCH_RESULTS,
                        results = items,
                        resultsPage = result.page,
                        resultsTotalPages = result.totalPages,
                    )
                }
            },
            onFailure = { e -> _state.update { it.copy(loading = false, loadingMore = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) } },
        )
    }

    /** Cancels the page request in flight, which so never lands, and hands `loadingMore` back to the next one. */
    private fun restartPaging() {
        pageJob?.cancel()
        pageJob = null
        _state.update { it.copy(loadingMore = false) }
    }

    private fun fail(e: Throwable) {
        _state.update { it.copy(loading = false, error = e.toUiText(UiText.Resource(Res.string.error_generic))) }
    }

    /** The ids on screen, handed to the paged use cases so a repeated title is dropped before it reaches the list. */
    private fun List<MediaSummary>.idSet(): Set<MediaId> = mapTo(mutableSetOf()) { it.id }

    /**
     * Seeds recommendations from [library]'s favorites/top-rated titles via
     * [ForYouSeeding.selectSeeds], and merges each seed's answer with
     * [ForYouSeeding.mergeAndExclude]. Emits an empty list — which hides the
     * section — when the library carries no signal yet, same "no error, just
     * hidden" treatment as [DetailViewModel]'s watch-providers and more-like-this
     * rows.
     *
     * The answers are stored for the seed set (#785): the stored copy is shown
     * first, then the refresh, which asks TMDB only for the seeds whose answer is
     * missing or past its TTL. The library and the decided titles are applied at
     * every emission, so a title saved, skipped or snoozed meanwhile never returns
     * from the copy, and a mute change re-filters the same stored answers.
     */
    private fun forYouFlow(inputs: ForYouInputs): Flow<ForYouEmission> = flow {
        forYouRequests++
        publishInFlight()
        try {
            emitForYou(inputs)
        } finally {
            forYouRequests--
            publishInFlight()
        }
    }

    /**
     * One For you run (#406, #785, #924, #974). What it publishes, in order, by case. *Pending* replaces the titles on
     * screen, empty or not, and keeps the placeholder; *settled* ends it. Every list is filtered against the library, the
     * decided titles and the muted genres when it is published, so an excluded title never survives a pending emission.
     *
     * | Seeds | Genres to ask | 1. copy on hand                                    | 2. seeds answered | 3. genres answered |
     * |-------|---------------|----------------------------------------------------|-------------------|--------------------|
     * | 0     | none          | -                                                  | -                 | settled `[]`       |
     * | 0     | some          | pending: the stored genre pages, any age, or `[]`  | -                 | settled            |
     * | 1+    | none          | settled, when a seed copy exists                   | pending           | settled            |
     * | 1+    | some          | pending, when a seed copy or a genre page exists   | pending           | settled            |
     *
     * A seedless run always publishes its step 1, empty or not. A seeded run with no copy at all publishes nothing at step
     * 1: a new seed set was already cleared by the inputs' `onEach`, and the same set keeps its titles until an answer
     * lands. A cancelled run (newer inputs) publishes nothing more.
     *
     * The debts. A seed debt is written only once its requests have returned, so a cancelled run leaves it alone. A taste
     * debt gains each genre as its request fails (#406), so a cancelled run keeps the failures it had already seen; it
     * loses a genre only when a run over that genre completes:
     *
     * | Debt               | After a run over its seeds or genres                    | A run with none | Earns a reconnection retry while |
     * |--------------------|---------------------------------------------------------|-----------------|----------------------------------|
     * | [forYouOwed]       | `(owed - seeds) + failed` on return; a Retry asks all   | unchanged       | owed and a current seed          |
     * | [forYouTasteOwed]  | `+ genre` as each fails; `- genre` as each succeeds; `(owed - genres) + failed` on return | unchanged | owed and in [tasteEligible] |
     *
     * A key the seed budget skips keeps its debt, so when it comes back it is asked whatever its copy's age; and a key no
     * longer eligible never earns a run, so a library with [TasteForYou.MIN_SEEDS] seeds gains no extra request.
     */
    private suspend fun FlowCollector<ForYouEmission>.emitForYou(inputs: ForYouInputs) {
        val library = inputs.library
        val decidedIds = inputs.decidedIds
        val muted = inputs.muted
        val liked = inputs.liked
        val seeds = ForYouSeeding.selectSeeds(library)
        // Taste picks fill the room the library leaves under TasteForYou.MIN_SEEDS (#406). With enough seeds, or no liked genre, none are asked.
        val picksToAsk = TasteForYou.genresToAsk(seeds.size, liked)
        val excluded = library.mapTo(mutableSetOf()) { it.mediaId } + decidedIds
        fun shown(answers: List<ForYouAnswer>, picks: List<MediaSummary>): List<MediaSummary> = ForYouSeeding.mergeAndExclude(answers.map { it.items } + listOf(picks), excluded).filterNot(muted::hides)

        // Everything the run reads before it suspends: the Retry it answers, and the reconnections so far. The seeds and the
        // taste picks each settle their own Retry: a seed answer must not be held back by a slow taste request, and a
        // cancelled run keeps the Retry its taste request had not yet answered (#974).
        val retries = forYouRetries
        val forced = retries > forYouRetriesAnswered
        val tasteForced = retries > tasteRetriesAnswered
        val reconnectsAtStart = reconnections

        if (seeds.isEmpty()) {
            // No seed to ask about: the library's own answers are none, so only the taste picks (if any) can show. No
            // seed request means no failure to report, so the banner is cleared as it was for an empty library. A seed
            // debt is left as it is: nothing answered it (see the table).
            forYouRetriesAnswered = retries
            forYouBanner = false
            publishBanner()
            if (picksToAsk.isEmpty()) {
                tasteRetriesAnswered = retries
                emit(ForYouEmission(emptyList(), settled = true))
                return
            }
            // The stored taste pages show first; the fresh ones replace them when their requests settle.
            val run = discoverFeed.startRun()
            emit(ForYouEmission(shown(emptyList(), discoverFeed.storedTastePicks(run, picksToAsk)), settled = false))
            emitTastePicks(TasteAsk(run, picksToAsk, muted, tasteForced, retries, reconnectsAtStart)) { picks -> shown(emptyList(), picks) }
            return
        }

        val mustAsk = if (forced) seeds.toSet() else forYouOwed.intersect(seeds.toSet())
        val run = discoverFeed.startForYou(seeds, mustAsk)
        val stored = discoverFeed.forYouStored(run)
        val cachedPicks = discoverFeed.storedTastePicks(run.run, picksToAsk)
        // The copy on hand shows at once: the saved answers, and the saved taste pages whether or not a recommendation copy
        // exists. It ends the placeholder only when no taste request is to come (#965); otherwise an empty copy would.
        if (stored != null || cachedPicks.isNotEmpty()) emit(ForYouEmission(shown(stored.orEmpty(), cachedPicks), settled = picksToAsk.isEmpty()))
        val refresh = discoverFeed.refreshForYou(run, stored) { seed -> recommendationsUseCase(seed, fresh = true) }
        // Settled when the seed answers return, so a held or cancelled run leaves the seed marks alone. A cancelled run keeps
        // the seeds it owes, so the next one still asks for them; a seed this run did not include keeps its debt.
        forYouRetriesAnswered = retries
        forYouOwed = (forYouOwed - seeds.toSet()) + refresh.failed
        // Written only once the run has answered, so a held or cancelled run leaves the mark alone (#974). A forced request
        // says so when it failed, even inside the TTL. An automatic failure keeps what the person was told; a request that
        // answers in full clears the mark, and a run that asked nothing changes nothing.
        forYouBanner = when {
            refresh.failed.isNotEmpty() -> forced || forYouBanner
            refresh.asked.isNotEmpty() -> false
            else -> forYouBanner
        }
        publishBanner()
        // The library's answers are ready now, beside the stored taste pages already on screen; the fresh taste picks
        // replace those when their requests settle (#406).
        emit(ForYouEmission(shown(refresh.answers, cachedPicks), settled = false))
        emitTastePicks(TasteAsk(run.run, picksToAsk, muted, tasteForced, retries, reconnectsAtStart)) { picks -> shown(refresh.answers, picks) }
    }

    /** What one For you run asks of the taste picks (#406), and what it read when it started: its Retry and the reconnections. */
    private class TasteAsk(
        val run: DiscoverRun,
        val genres: List<GenreKey>,
        val muted: MutedGenres,
        val forced: Boolean,
        val retries: Int,
        val reconnectsAtStart: Int,
    )

    /**
     * Asks for the taste picks and emits the settled list, the same way whether or not the library has seeds (#406). A
     * genre still owed by an earlier failure is asked whatever its page's age, and each settles its own mark only once
     * the requests return, so a cancelled run keeps them; a genre this run did not ask keeps its debt. A failure is owed as
     * soon as its request fails, so a run cancelled by a later genre's request still leaves it owed, and a genre's debt is
     * cleared as soon as its own request answers, so a cancelled run never asks again for a genre it already has. A reconnection
     * that landed while a request was in flight found it still failing: the run asks once more, as Discover does (#249, #924).
     */
    private suspend fun FlowCollector<ForYouEmission>.emitTastePicks(ask: TasteAsk, shown: (List<MediaSummary>) -> List<MediaSummary>) {
        val asked = ask.genres.toSet()
        val taste = discoverFeed.tastePicks(
            ask.run,
            ask.genres,
            ask.muted,
            ask.forced,
            mustAsk = forYouTasteOwed.intersect(asked),
            onFailure = { genre -> forYouTasteOwed = forYouTasteOwed + genre },
            onSuccess = { genre -> forYouTasteOwed = forYouTasteOwed - genre },
        )
        tasteRetriesAnswered = ask.retries
        forYouTasteOwed = (forYouTasteOwed - asked) + taste.failed
        emit(ForYouEmission(shown(taste.picks), settled = true))
        if (forYouOwes() && reconnections != ask.reconnectsAtStart) forYouAgain.update { it + 1 }
    }

    private companion object {
        const val DEBOUNCE_MS = 300L

        /** How many titles the "On my services" shelf takes from each of movies and shows (#1136). */
        const val SERVICE_SHELF_PER_TYPE = 10
    }
}
