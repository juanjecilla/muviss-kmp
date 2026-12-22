package com.codingpit.muviss.feature.search.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.common.SystemClock
import com.codingpit.muviss.core.common.civilDateOf
import com.codingpit.muviss.core.common.localTodayEpochDay
import com.codingpit.muviss.core.common.platform.platformHasPullToRefresh
import com.codingpit.muviss.core.designsystem.component.CarouselHeader
import com.codingpit.muviss.core.designsystem.component.ChipSkeleton
import com.codingpit.muviss.core.designsystem.component.EmptyState
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.component.PosterCard
import com.codingpit.muviss.core.designsystem.component.PosterCardSkeleton
import com.codingpit.muviss.core.designsystem.component.PosterSkeleton
import com.codingpit.muviss.core.designsystem.component.SkeletonHost
import com.codingpit.muviss.core.designsystem.component.WhatsNextButton
import com.codingpit.muviss.core.designsystem.component.posterGridCells
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.resolve
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.search.domain.BuiltinShelf
import com.codingpit.muviss.feature.search.domain.Decade
import com.codingpit.muviss.feature.search.domain.FoundEntities
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.action_retry
import com.codingpit.muviss.feature.search.ui.generated.resources.back_to_discover
import com.codingpit.muviss.feature.search.ui.generated.resources.carousel_for_you
import com.codingpit.muviss.feature.search.ui.generated.resources.carousel_popular_movies
import com.codingpit.muviss.feature.search.ui.generated.resources.carousel_popular_tv
import com.codingpit.muviss.feature.search.ui.generated.resources.chips_title
import com.codingpit.muviss.feature.search.ui.generated.resources.discover_refresh
import com.codingpit.muviss.feature.search.ui.generated.resources.discover_refresh_failed
import com.codingpit.muviss.feature.search.ui.generated.resources.genre_empty_body
import com.codingpit.muviss.feature.search.ui.generated.resources.genre_empty_title
import com.codingpit.muviss.feature.search.ui.generated.resources.genres_movies
import com.codingpit.muviss.feature.search.ui.generated.resources.genres_tv
import com.codingpit.muviss.feature.search.ui.generated.resources.intro_dismiss
import com.codingpit.muviss.feature.search.ui.generated.resources.intro_find
import com.codingpit.muviss.feature.search.ui.generated.resources.intro_tick
import com.codingpit.muviss.feature.search.ui.generated.resources.intro_title
import com.codingpit.muviss.feature.search.ui.generated.resources.intro_triage
import com.codingpit.muviss.feature.search.ui.generated.resources.next_pick_entry
import com.codingpit.muviss.feature.search.ui.generated.resources.on_my_services
import com.codingpit.muviss.feature.search.ui.generated.resources.search_clear
import com.codingpit.muviss.feature.search.ui.generated.resources.search_empty_body
import com.codingpit.muviss.feature.search.ui.generated.resources.search_empty_title
import com.codingpit.muviss.feature.search.ui.generated.resources.search_placeholder
import com.codingpit.muviss.feature.search.ui.generated.resources.show_muted
import com.codingpit.muviss.feature.search.ui.generated.resources.triage_entry_body
import com.codingpit.muviss.feature.search.ui.generated.resources.triage_entry_title
import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.FilmSeries
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.jetbrains.compose.resources.stringResource
import kotlin.math.ceil

@Composable
fun SearchScreen(
    viewModel: SearchViewModel,
    onOpenDetail: (MediaId) -> Unit,
    onOpenTriage: () -> Unit,
    introVisible: Boolean = false,
    onIntroDismissed: () -> Unit = {},
    /** The way into the Pick Session (EPIC 51). Null draws no entry. */
    onOpenNextPick: (() -> Unit)? = null,
    /** Asks Discover to refresh from outside the screen: the desktop View menu's Ctrl/Cmd+R (#965). */
    refreshRequests: Flow<Unit> = emptyFlow(),
    /** Pull from the top of Discover refreshes it. Touch platforms only; elsewhere the keyboard does it (#965). */
    pullToRefresh: Boolean = platformHasPullToRefresh,
    /** Discover's rows in the Lineup's order (EPIC 54). */
    shelves: DiscoverShelfRows = DiscoverShelfRows(),
    /** Search by chips (EPIC 55). Null offers neither the Filters button nor anything but titles for typed text. */
    chips: ChipSearchViewModel? = null,
    onOpenSeries: (FilmSeries) -> Unit = {},
    onOpenStudio: (Company, MediaType) -> Unit = { _, _ -> },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val homeScroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    // Set by a pull and cleared once the refresh it started has landed, so the pull indicator is not shown for a
    // refresh that the app started itself (the first load, a reconnection).
    var pullRequested by remember { mutableStateOf(false) }

    val chipState = chips?.state?.collectAsStateWithLifecycle()?.value ?: ChipSearchUiState()
    // Until the typed search answers, the mode stays Discover: the chips keep their place rather than flash Discover.
    val chipsShown = chipState.open && state.mode == SearchMode.DISCOVER
    val decades = remember { Decade.upTo(civilDateOf(SystemClock().localTodayEpochDay()).year) }
    val onQueryChange = { query: String ->
        viewModel.onQueryChange(query)
        chips?.onQueryChange(query)
        Unit
    }

    // The Lineup's shelves refresh with the rest of Discover, and only where that does: nothing typed, nothing in flight,
    // and no chips in Discover's place.
    val refresh = refresh@{
        if (chips?.state?.value?.open == true) return@refresh
        val now = viewModel.state.value
        if (now.mode == SearchMode.DISCOVER && now.query.isBlank() && !now.refreshing) shelves.onRefresh()
        viewModel.refresh()
    }
    val retry = {
        if (viewModel.state.value.mode == SearchMode.DISCOVER) shelves.onRefresh()
        viewModel.retry()
    }

    LaunchedEffect(refreshRequests) { refreshRequests.collect { refresh() } }
    LaunchedEffect(state.refreshing) { if (!state.refreshing) pullRequested = false }
    // Without a pull there is no other gesture for a refresh, so the screen takes the keyboard for Ctrl/Cmd+R. It
    // asks for focus once, when it appears: a focus target that never had focus gets no key events at all.
    val keyboardRefresh = !pullToRefresh
    LaunchedEffect(keyboardRefresh) { if (keyboardRefresh) focus.requestFocus() }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = MuvissSpacing.l)
            .then(
                if (keyboardRefresh) {
                    Modifier.focusRequester(focus).focusable().onPreviewKeyEvent { event ->
                        if (isRefreshChord(event.type, event.key, event.isCtrlPressed, event.isMetaPressed)) {
                            refresh()
                            true
                        } else {
                            false
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        // The refresh control sits beside the pill, not in the scrolling page, so it stays put while Discover scrolls.
        // It is offered only where a refresh applies: Discover with nothing typed, since a reload there would cancel
        // a search that is still waiting to run.
        Row(
            Modifier.fillMaxWidth().padding(vertical = MuvissSpacing.m),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
        ) {
            SearchPill(
                query = state.query,
                onQueryChange = onQueryChange,
                modifier = Modifier.weight(1f),
            )
            if (state.mode == SearchMode.DISCOVER && state.query.isBlank() && !chipsShown) {
                RefreshButton(enabled = !state.refreshing, onClick = refresh)
                chips?.let {
                    IconButton(onClick = it::open, modifier = Modifier.testTag(FILTERS_BUTTON_TAG)) {
                        Icon(MuvissIcons.Filter, contentDescription = stringResource(Res.string.chips_title))
                    }
                }
            }
        }

        when {
            // Before Discover's own error: a Discover that failed must not hide what the chips found.
            chips != null && chipsShown -> ChipSearch(
                chipState,
                decades,
                ChipActions(
                    onChange = chips::change,
                    onType = chips::setType,
                    onClose = chips::close,
                    onOpenStudio = onOpenStudio,
                    titles = ChipTitleActions(chips::loadMore, chips::retry, onOpenDetail),
                ),
            )

            state.error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                ErrorState(state.error!!, retry)
            }

            // Home, loading or loaded, is one DiscoverBrowse call site: the local cards are real and the network
            // sections are skeletons under their real headers, so the page does not re-flow when the data lands
            // (#723). A second call site would give the loaded page a fresh scroll state and jump it to the top.
            // The pull wraps the page, not the header: the refresh control above it is the same action.
            state.mode == SearchMode.DISCOVER -> {
                val home: @Composable () -> Unit = {
                    val skeleton = state.discoverSkeleton || shelves.loading
                    SkeletonHost(animate = state.animateSkeleton && skeleton, modifier = Modifier.fillMaxSize(), announce = skeleton) {
                        DiscoverBrowse(
                            state,
                            onSelectGenre = viewModel::selectGenre,
                            onSelectServices = viewModel::selectServices,
                            onOpenDetail = onOpenDetail,
                            onOpenTriage = onOpenTriage,
                            intro = DiscoverIntro(introVisible, onIntroDismissed),
                            muted = MutedChip(state.hasMuted, state.showMuted, viewModel::onShowMutedToggled),
                            onOpenNextPick = onOpenNextPick,
                            scroll = homeScroll,
                            onRetry = retry,
                            shelves = shelves,
                        )
                    }
                }
                // A typed query has no pull: a reload would cancel the search waiting to run (see SearchViewModel.refresh).
                if (pullToRefresh && state.query.isBlank()) {
                    PullToRefreshBox(
                        isRefreshing = pullRequested && state.refreshing,
                        onRefresh = {
                            pullRequested = true
                            refresh()
                        },
                        modifier = Modifier.fillMaxSize(),
                    ) { home() }
                } else {
                    home()
                }
            }

            state.loading -> SkeletonHost(animate = state.animateSkeleton, modifier = Modifier.fillMaxSize()) { LoadingSkeletonGrid() }

            else -> when (state.mode) {
                // Drawn by the branch above.
                SearchMode.DISCOVER -> Unit

                SearchMode.GENRE_BROWSE, SearchMode.SERVICE_BROWSE -> GenreResults(
                    state,
                    onClear = viewModel::clearGenre,
                    onLoadMore = viewModel::loadMore,
                    onRetryPage = viewModel::retryNextPage,
                    onOpenDetail = onOpenDetail,
                )

                SearchMode.SEARCH_RESULTS -> SearchResults(
                    state,
                    onLoadMore = viewModel::loadMore,
                    onRetryPage = viewModel::retryNextPage,
                    onOpenDetail = onOpenDetail,
                    found = chipState.found,
                    foundActions = FoundActions(
                        onAdd = { add ->
                            chips?.change(chipState.chips.add())
                            // The text did its part; what shows now is the chips.
                            onQueryChange("")
                        },
                        onOpenSeries = onOpenSeries,
                    ),
                )
            }
        }
    }
}

/**
 * The raised search pill from the design doc — a custom Surface rather than
 * M3's `SearchBar` on purpose: that component is still churning in the
 * material3 alpha and brings a full-screen expanding overlay this screen
 * doesn't want (results render inline below the pill instead).
 */
@Composable
internal fun SearchPill(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
            modifier = Modifier.padding(horizontal = MuvissSpacing.l, vertical = MuvissSpacing.m),
        ) {
            Icon(
                MuvissIcons.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            val placeholder = stringResource(Res.string.search_placeholder)
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    // Drawn only; the field below carries it as its label.
                    Text(
                        placeholder,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    // A bare BasicTextField has no label: TalkBack announced
                    // only "Edit box" (EPIC 31b, #164).
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder },
                )
            }
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(24.dp)) {
                    Icon(
                        MuvissIcons.Close,
                        contentDescription = stringResource(Res.string.search_clear),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/**
 * The refresh control beside the search pill (#965). Disabled while Discover or For you is being fetched, so a tap
 * cannot start a second request; the view model refuses the same, for the pull and the keyboard.
 */
@Composable
private fun RefreshButton(enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag(DISCOVER_REFRESH_TAG)) {
        Icon(MuvissIcons.Refresh, contentDescription = stringResource(Res.string.discover_refresh))
    }
}

/** Test tag of the Discover refresh control (#965). */
internal const val DISCOVER_REFRESH_TAG = "discoverRefresh"

/** Ctrl or Cmd with R, pressed: the chord that refreshes Discover (#965). A function of its inputs, so the chord is unit-tested without a window. */
internal fun isRefreshChord(type: KeyEventType, key: Key, ctrl: Boolean, meta: Boolean): Boolean = type == KeyEventType.KeyDown && key == Key.R && (ctrl || meta)

/** Poster-shaped shimmer placeholders while a search or a genre loads. */
@Composable
private fun LoadingSkeletonGrid() {
    LazyVerticalGrid(
        columns = posterGridCells(),
        horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(12) { PosterSkeleton() }
    }
}

/** A genre row while its genres load: the real header over a row of chip shapes. */
@Composable
private fun GenreSection(title: String, genres: List<Genre>, loading: Boolean, onServices: (() -> Unit)? = null, onClick: (Genre) -> Unit) {
    when {
        genres.isNotEmpty() -> GenreChipRow(title, genres, onServices, onClick)

        loading -> Column {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = MuvissSpacing.s))
            Row(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
                repeat(GENRE_SKELETON_CHIPS) { ChipSkeleton() }
            }
        }
    }
}

/** A carousel Discover fills itself: the real one once it has titles, the skeleton row while it loads, nothing after an empty load. */
@Composable
private fun PopularSection(title: String, items: List<MediaSummary>, loading: Boolean, onOpenDetail: (MediaId) -> Unit) {
    when {
        items.isNotEmpty() -> MediaCarousel(title, items, onOpenDetail)
        loading -> CarouselSkeleton(title)
    }
}

/**
 * A carousel's header over as many poster placeholders as the width holds, at the same 110 dp as the
 * loaded [MediaCarousel], so the row takes the same space when the titles arrive.
 */
@Composable
private fun CarouselSkeleton(title: String) {
    Column {
        CarouselHeader(title, modifier = Modifier.padding(bottom = MuvissSpacing.s))
        CarouselSkeletonRow()
    }
}

/**
 * The placeholder cards of a carousel, as many as [carouselSkeletonCount] allows. The row is measured unbounded and
 * start-aligned, so the partly visible last card keeps its full 110 dp; the clip trims the part past the edge, as the
 * loaded `LazyRow` does. A bounded `Row` would hand that card only the width left over and shrink it.
 */
@Composable
internal fun CarouselSkeletonRow(modifier: Modifier = Modifier, cardModifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth().clipToBounds()) {
        val count = carouselSkeletonCount(maxWidth)
        Row(
            Modifier.wrapContentWidth(Alignment.Start, unbounded = true),
            horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
        ) {
            repeat(count) { PosterCardSkeleton(Modifier.width(POSTER_CARD_WIDTH).then(cardModifier)) }
        }
    }
}

/**
 * The placeholders a skeleton row draws in [width]: every card whose *start* falls inside it, the partly visible
 * one included, because the loaded `LazyRow` starts that card too. Card k starts at k * (card + gap), so the count
 * is the ceiling of width / (card + gap). At least one, so an empty width still shows the shape.
 */
internal fun carouselSkeletonCount(width: Dp): Int = ceil(width / (POSTER_CARD_WIDTH + MuvissSpacing.m)).toInt().coerceAtLeast(1)

private val POSTER_CARD_WIDTH = 110.dp
private const val GENRE_SKELETON_CHIPS = 5

/**
 * Home (Discover). Internal so its loading layout can be captured on its own (#723). Sections that are
 * still loading draw a skeleton under their real header; "For you" draws one only when the library has a
 * seed for it, because a row that never appears would shift everything below it.
 */
@Composable
internal fun DiscoverBrowse(
    state: SearchUiState,
    onSelectGenre: (Genre, MediaType) -> Unit,
    onOpenDetail: (MediaId) -> Unit,
    onOpenTriage: () -> Unit,
    /** "On my services" for one type (#1136). Offered only while the person has services (see [SearchUiState.servicesAvailable]). */
    onSelectServices: (MediaType) -> Unit = {},
    intro: DiscoverIntro = DiscoverIntro(),
    muted: MutedChip = MutedChip(),
    onOpenNextPick: (() -> Unit)? = null,
    // Held by the caller: the skeleton host's sweep is switched off when the load ends, and that recomposes
    // the page beneath it, so a scroll position kept here would be lost (#723).
    scroll: ScrollState = rememberScrollState(),
    onRetry: () -> Unit = {},
    shelves: DiscoverShelfRows = DiscoverShelfRows(),
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(bottom = MuvissSpacing.bottomContent),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xl),
    ) {
        // First run only (EPIC 30, #73): what the app is for, before anything else.
        if (intro.visible) DiscoverIntroCard(onDismiss = intro.onDismiss)
        // The stored copy is showing because the refresh failed and it is past its TTL (#724).
        if (state.discoverSaved) {
            Box(Modifier.padding(horizontal = MuvissSpacing.l)) {
                StaleBanner(UiText.Resource(Res.string.discover_refresh_failed), onRetry = onRetry, tag = DISCOVER_SAVED_BANNER_TAG)
            }
        }
        // Triage's main entry point (ADR 0010). It leads the browse because
        // an empty or thin library is exactly the state it exists to fix.
        TriageEntryCard(onOpenTriage)
        // The Pick Session (EPIC 51, #545): "What's next?" from Discover, beside the deck it is an alternative to.
        onOpenNextPick?.let { WhatsNextButton(stringResource(Res.string.next_pick_entry), onClick = it, modifier = Modifier.fillMaxWidth().testTag(NEXT_PICK_ENTRY_TAG)) }
        // Muted Genres (ADR 0031): Popular and For you leave them out; this brings them back for the session.
        if (muted.available) {
            FilterChip(selected = muted.shown, onClick = muted.onToggle, label = { Text(stringResource(Res.string.show_muted)) }, modifier = Modifier.testTag(SHOW_MUTED_CHIP_TAG))
        }
        // "On my services" (#1136) follows For you, and leads when the Lineup has no For you.
        val services: @Composable () -> Unit = { MediaCarousel(stringResource(Res.string.on_my_services), state.serviceShelf, onOpenDetail) }
        if (shelves.rows.none { it is DiscoverRow.Builtin && it.section == BuiltinShelf.FOR_YOU }) services()
        shelves.rows.forEach { row ->
            key(row.id) {
                when (row) {
                    is DiscoverRow.Titles -> TitlesRow(row, onSeeAll = { shelves.onSeeAll(row) }, onOpenDetail)

                    is DiscoverRow.Builtin -> {
                        BuiltinRow(row.section, state, onSelectGenre, onSelectServices, onOpenDetail)
                        if (row.section == BuiltinShelf.FOR_YOU) services()
                    }
                }
            }
        }
    }
}

/** Discover's rows, and what the person can do with them. Bundled so [DiscoverBrowse] stays under detekt's parameter budget. */
class DiscoverShelfRows(
    val rows: List<DiscoverRow> = DiscoverRow.BUILTIN,
    val onRefresh: () -> Unit = {},
    val onSeeAll: (DiscoverRow.Titles) -> Unit = {},
) {
    /** A shelf is still a placeholder, so the skeletons animate. */
    internal val loading: Boolean get() = rows.any { it is DiscoverRow.Titles && it.loading && it.items.isEmpty() }
}

/** A shelf of the Lineup: its titles, a placeholder while they load, or nothing when there are too few to show. */
@Composable
private fun TitlesRow(row: DiscoverRow.Titles, onSeeAll: () -> Unit, onOpenDetail: (MediaId) -> Unit) {
    if (row.items.isEmpty() && row.loading) CarouselSkeleton(row.title) else MediaCarousel(row.title, row.items, onOpenDetail, onSeeAll)
}

/** One of the sections Discover fills itself. A section with nothing to show draws nothing. */
@Composable
private fun BuiltinRow(
    section: BuiltinShelf,
    state: SearchUiState,
    onSelectGenre: (Genre, MediaType) -> Unit,
    onSelectServices: (MediaType) -> Unit,
    onOpenDetail: (MediaId) -> Unit,
) {
    val services: ((MediaType) -> Unit)? = onSelectServices.takeIf { state.servicesAvailable }
    when (section) {
        BuiltinShelf.FOR_YOU -> PopularSection(stringResource(Res.string.carousel_for_you), state.forYou, state.forYouSkeleton, onOpenDetail)
        BuiltinShelf.MOVIE_GENRES -> GenreSection(stringResource(Res.string.genres_movies), state.movieGenres, state.loading, onServices = services?.let { { it(MediaType.MOVIE) } }) { onSelectGenre(it, MediaType.MOVIE) }
        BuiltinShelf.TV_GENRES -> GenreSection(stringResource(Res.string.genres_tv), state.tvGenres, state.loading, onServices = services?.let { { it(MediaType.TV) } }) { onSelectGenre(it, MediaType.TV) }
        BuiltinShelf.POPULAR_MOVIES -> PopularSection(stringResource(Res.string.carousel_popular_movies), state.popularMovies, state.loading, onOpenDetail)
        BuiltinShelf.POPULAR_TV -> PopularSection(stringResource(Res.string.carousel_popular_tv), state.popularTv, state.loading, onOpenDetail)
    }
}

/** Test tag of the "On my services" chip in a genre row (#1136). */
internal const val SERVICES_CHIP_TAG = "servicesChip"
private const val SERVICES_CHIP_KEY = "servicesChip"

/** Test tag of the banner that says Discover is showing what was stored, because the refresh failed (#724). */
internal const val DISCOVER_SAVED_BANNER_TAG = "discoverSavedBanner"

/** The "show muted" chip: whether it is offered, whether it is on, and what tapping it does. */
internal class MutedChip(val available: Boolean = false, val shown: Boolean = false, val onToggle: () -> Unit = {})

/** Test tag of the chip that lifts muting for the session (ADR 0031). */
const val SHOW_MUTED_CHIP_TAG = "showMutedChip"

/** Whether the first-run intro shows, and what dismissing it does. Bundled so DiscoverBrowse stays under detekt's parameter budget. */
internal class DiscoverIntro(val visible: Boolean = false, val onDismiss: () -> Unit = {})

/**
 * The one-time Discover intro (EPIC 30, #73): the app's three moves, once, on
 * a fresh install. Three lines rather than a pager — the tabs are right
 * there, and a carousel is one more thing to swipe past.
 */
@Composable
private fun DiscoverIntroCard(onDismiss: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().testTag(DISCOVER_INTRO_TAG),
    ) {
        Column(Modifier.padding(MuvissSpacing.l), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            Text(stringResource(Res.string.intro_title), style = MaterialTheme.typography.titleMedium)
            IntroLine(MuvissIcons.Search, stringResource(Res.string.intro_find))
            IntroLine(MuvissIcons.WatchNext, stringResource(Res.string.intro_tick))
            IntroLine(MuvissIcons.CaughtUp, stringResource(Res.string.intro_triage))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(stringResource(Res.string.intro_dismiss)) }
            }
        }
    }
}

@Composable
private fun IntroLine(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = MuvissSpacing.m))
    }
}

internal const val DISCOVER_INTRO_TAG = "discover-intro"

/** The way into the triage deck. Not a bottom-bar tab — five is the ceiling. */
@Composable
private fun TriageEntryCard(onOpenTriage: () -> Unit) {
    Surface(
        onClick = onOpenTriage,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(MuvissSpacing.l),
        ) {
            Icon(MuvissIcons.CaughtUp, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Column(Modifier.weight(1f).padding(horizontal = MuvissSpacing.m)) {
                Text(
                    stringResource(Res.string.triage_entry_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    stringResource(Res.string.triage_entry_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Icon(MuvissIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
private fun GenreChipRow(title: String, genres: List<Genre>, onServices: (() -> Unit)?, onClick: (Genre) -> Unit) {
    if (genres.isEmpty()) return
    Column {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = MuvissSpacing.s),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            onServices?.let { open ->
                item(key = SERVICES_CHIP_KEY) {
                    SuggestionChip(
                        onClick = open,
                        label = { Text(stringResource(Res.string.on_my_services)) },
                        shape = CircleShape,
                        border = SuggestionChipDefaults.suggestionChipBorder(enabled = true, borderColor = MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.testTag(SERVICES_CHIP_TAG),
                    )
                }
            }
            items(genres, key = { it.id }) { genre ->
                SuggestionChip(
                    onClick = { onClick(genre) },
                    label = { Text(genre.name) },
                    shape = CircleShape,
                    border = SuggestionChipDefaults.suggestionChipBorder(
                        enabled = true,
                        borderColor = MaterialTheme.colorScheme.outlineVariant,
                    ),
                )
            }
        }
    }
}

@Composable
private fun MediaCarousel(title: String, items: List<MediaSummary>, onOpenDetail: (MediaId) -> Unit, onSeeAll: (() -> Unit)? = null) {
    if (items.isEmpty()) return
    Column {
        CarouselHeader(title, modifier = Modifier.padding(bottom = MuvissSpacing.s), onSeeAll = onSeeAll)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
            items(items, key = { it.id.toString() }) { item ->
                PosterCard(
                    title = item.title,
                    posterUrl = item.posterUrl,
                    onClick = { onOpenDetail(item.id) },
                    modifier = Modifier.width(110.dp),
                )
            }
        }
    }
}

@Composable
private fun GenreResults(
    state: SearchUiState,
    onClear: () -> Unit,
    onLoadMore: () -> Unit,
    onRetryPage: () -> Unit,
    onOpenDetail: (MediaId) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = MuvissSpacing.s),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                state.selectedGenre?.name ?: if (state.mode == SearchMode.SERVICE_BROWSE) stringResource(Res.string.on_my_services) else "",
                style = MaterialTheme.typography.titleMedium,
            )
            TextButton(onClick = onClear) { Text(stringResource(Res.string.back_to_discover)) }
        }
        if (state.genreResults.isEmpty()) {
            EmptyState(
                icon = MuvissIcons.SearchOff,
                title = stringResource(Res.string.genre_empty_title),
                body = stringResource(Res.string.genre_empty_body),
            )
        } else {
            PagedResultsGrid(state.genreResults, PageFooter(state.loadingMore, state.pageError, onRetryPage), onLoadMore, onOpenDetail)
        }
    }
}

@Composable
private fun SearchResults(
    state: SearchUiState,
    onLoadMore: () -> Unit,
    onRetryPage: () -> Unit,
    onOpenDetail: (MediaId) -> Unit,
    found: FoundEntities,
    foundActions: FoundActions,
) {
    if (state.results.isEmpty() && found.isEmpty) {
        EmptyState(
            icon = MuvissIcons.SearchOff,
            title = stringResource(Res.string.search_empty_title),
            body = stringResource(Res.string.search_empty_body),
        )
    } else {
        // There from the start, even with nothing in it: the grid holds on to its first item, so a header that
        // arrived after the titles would land out of sight above them.
        val entities: @Composable () -> Unit = { FoundEntitiesRows(found, foundActions) }
        PagedResultsGrid(state.results, PageFooter(state.loadingMore, state.pageError, onRetryPage), onLoadMore, onOpenDetail, header = entities)
    }
}

/** What sits below the results: the spinner of a page in flight, or why the last one failed (#1674). */
private class PageFooter(val loading: Boolean, val error: UiText?, val onRetry: () -> Unit)

/** Test tag of the message below the results when their next page failed (#1674). */
internal const val PAGE_ERROR_TAG = "pageError"

/** A results grid that asks [onLoadMore] for the next page once the user nears the end (infinite scroll). */
@Composable
private fun PagedResultsGrid(
    results: List<MediaSummary>,
    footer: PageFooter,
    onLoadMore: () -> Unit,
    onOpenDetail: (MediaId) -> Unit,
    /** Sits above the results and scrolls with them. */
    header: (@Composable () -> Unit)? = null,
) {
    val gridState = rememberLazyGridState()
    LaunchedEffect(gridState) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .collect { lastVisibleIndex ->
                val total = gridState.layoutInfo.totalItemsCount
                if (lastVisibleIndex != null && total > 0 && lastVisibleIndex >= total - LOAD_MORE_THRESHOLD) {
                    onLoadMore()
                }
            }
    }
    LazyVerticalGrid(
        state = gridState,
        columns = posterGridCells(),
        horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
        contentPadding = PaddingValues(bottom = MuvissSpacing.bottomContent),
        modifier = Modifier.fillMaxSize(),
    ) {
        header?.let { item(span = { GridItemSpan(maxLineSpan) }) { it() } }
        items(results, key = { it.id.toString() }) { item ->
            PosterCard(
                title = item.title,
                posterUrl = item.posterUrl,
                onClick = { onOpenDetail(item.id) },
            )
        }
        footer.error?.let { error ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth().testTag(PAGE_ERROR_TAG), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = footer.onRetry) { Text(stringResource(Res.string.action_retry)) }
                }
            }
        }
        if (footer.loading) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(vertical = MuvissSpacing.m), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
            }
        }
    }
}

private const val LOAD_MORE_THRESHOLD = 6
