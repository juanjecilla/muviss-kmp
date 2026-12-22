package com.codingpit.muviss.feature.search.ui

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.feature.search.domain.Studio
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.TitleImage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * Registers the search + detail destinations into the app NavGraphBuilder. [refreshRequests] is how the desktop
 * View menu's Ctrl/Cmd+R reaches Discover (#965); the app shell owns the menu, so it passes the flow down.
 */
fun NavGraphBuilder.searchSection(
    navController: NavController,
    onOpenTriage: () -> Unit,
    onOpenNextPick: (anchor: MediaId?) -> Unit,
    /** The app's content language, read by the Detail and Person links on each composition (the app shell owns `MetadataLocale`). */
    linkLanguage: () -> String,
    refreshRequests: Flow<Unit> = emptyFlow(),
) {
    composable<SearchRoute> {
        val viewModel = koinViewModel<SearchViewModel>()
        val intro = koinViewModel<DiscoverIntroViewModel>()
        val introVisible by intro.visible.collectAsStateWithLifecycle()
        val shelves = koinViewModel<ShelvesViewModel>()
        val rows by shelves.rows.collectAsStateWithLifecycle()
        LifecycleEventEffect(Lifecycle.Event.ON_START) { shelves.onForeground() }
        SearchScreen(
            viewModel = viewModel,
            chips = koinViewModel<ChipSearchViewModel>(),
            onOpenSeries = { series -> navController.navigate(FilmSeriesRoute(series.id, series.name)) },
            onOpenStudio = { studio, type -> navController.navigate(StudioRoute(studio.id, type.name, isNetwork = false, studio.name)) },
            shelves = DiscoverShelfRows(
                rows = rows,
                onRefresh = shelves::refresh,
                onSeeAll = { row -> navController.navigate(row.seeAllRoute()) },
            ),
            introVisible = introVisible,
            onIntroDismissed = intro::dismiss,
            refreshRequests = refreshRequests,
            onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) },
            // Triage's route lives in a peer feature's :ui (ADR 0004), so the
            // app shell owns the navigation and passes it down.
            onOpenTriage = onOpenTriage,
            // The Pick Session (EPIC 51, #545) is in :feature:nextpick, which this module may not depend on.
            // Discover opens it with no anchor on purpose: no title here was just finished (#664).
            onOpenNextPick = { onOpenNextPick(null) },
        )
    }
    composable<DetailRoute> { entry ->
        val route = entry.toRoute<DetailRoute>()
        // A malformed id can arrive from outside the app (a hand-written `muviss://title/…` link, a stale
        // notification). Parsing it here used to throw inside composition, which aborts the whole app on
        // iOS (#863). Pop back instead, the same as any other dead end.
        val id = runCatching { MediaId.parse(route.mediaId) }.getOrNull()
        if (id == null) {
            LaunchedEffect(route.mediaId) { navController.popBackStack() }
            return@composable
        }
        val viewModel = koinViewModel<DetailViewModel> { parametersOf(id) }
        DetailScreen(
            viewModel,
            onBack = { navController.popBackStack() },
            // "More like this" (EPIC 16) pushes another DetailRoute on top of
            // this one — Navigation Compose supports recursive routes of the
            // same type natively, so tapping through several titles just
            // grows the back stack and Back unwinds it one title at a time.
            onOpenDetail = { newId -> navController.navigate(DetailRoute(newId.toString())) },
            onOpenEpisode = { episodeId -> navController.navigate(EpisodeDetailRoute(episodeId.toString())) },
            onOpenImage = { kind, url -> navController.openImageViewer(ImageViewerRoute(id.toString(), kind.name, url)) },
            onOpenPerson = { personId -> navController.navigate(PersonRoute(personId.toString())) },
            nudge = koinViewModel<NotificationNudgeViewModel> { parametersOf(id) },
            // A finished title's entry opens the session anchored on that title (#664).
            onOpenNextPick = onOpenNextPick,
            linkLanguage = linkLanguage(),
        )
    }
    composable<EpisodeDetailRoute> { entry ->
        val episodeId = EpisodeId.parse(entry.toRoute<EpisodeDetailRoute>().episodeId)
        val viewModel = koinViewModel<EpisodeDetailViewModel> { parametersOf(episodeId) }
        EpisodeDetailScreen(
            viewModel,
            onBack = { navController.popBackStack() },
            onOpenImage = { kind, url -> navController.openImageViewer(ImageViewerRoute(episodeId.show.toString(), kind.name, url, episodeId.toString())) },
            onOpenPerson = { personId -> navController.navigate(PersonRoute(personId.toString())) },
        )
    }
    composable<ImageViewerRoute> { entry ->
        val route = entry.toRoute<ImageViewerRoute>()
        val viewModel = koinViewModel<ImageViewerViewModel> {
            parametersOf(ImageViewerArgs(MediaId.parse(route.mediaId), route.episodeId?.let(EpisodeId::parse), ImageKind.valueOf(route.kind), TitleImage(route.seedUrl)))
        }
        ImageViewerScreen(viewModel, onClose = { navController.popBackStack() })
    }
    composable<ShelfRoute> { entry ->
        val shelfId = entry.toRoute<ShelfRoute>().shelfId
        ShelfScreen(
            koinViewModel<ShelfViewModel> { parametersOf(shelfId) },
            onBack = { navController.popBackStack() },
            onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) },
        )
    }
    composable<StudioRoute> { entry ->
        val route = entry.toRoute<StudioRoute>()
        val studio = Studio(route.id, MediaType.valueOf(route.mediaType), route.isNetwork)
        StudioScreen(
            koinViewModel<NamedTitlesViewModel> { parametersOf(studio.source, route.name) },
            isNetwork = route.isNetwork,
            onBack = { navController.popBackStack() },
            onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) },
        )
    }
    composable<FilmSeriesRoute> { entry ->
        val route = entry.toRoute<FilmSeriesRoute>()
        FilmSeriesScreen(
            koinViewModel<NamedTitlesViewModel> { parametersOf(ShelfSource.TmdbCollection(route.id), route.name) },
            onBack = { navController.popBackStack() },
            onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) },
        )
    }
    composable<PersonRoute> { entry ->
        val personId = PersonId.parse(entry.toRoute<PersonRoute>().personId)
        val viewModel = koinViewModel<PersonViewModel> { parametersOf(personId) }
        PersonScreen(
            viewModel,
            onBack = { navController.popBackStack() },
            // Same recursion as "More like this": a title opens Detail, a person on that opens another page, Back unwinds it.
            onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) },
            linkLanguage = linkLanguage(),
        )
    }
}

/** Where a shelf's "See all" goes: the person's page, the studio's, or the shelf's own. */
internal fun DiscoverRow.Titles.seeAllRoute(): Any = person?.let { PersonRoute(it.toString()) }
    ?: studio?.let { StudioRoute(it.id, it.type.name, it.isNetwork, title) }
    ?: ShelfRoute(id)

/**
 * Opens the Image Viewer for [route]. Single-top, so a second tap while a viewer is still being pushed does not stack a
 * second viewer, which Back would then show before reaching the title. A tap on a *different* artwork in that moment is
 * dropped too: the viewer that is on top stays on its first artwork.
 */
internal fun NavController.openImageViewer(route: ImageViewerRoute) {
    // launchSingleTop alone would swap the on-top viewer's arguments for the second artwork's, so a viewer that is
    // already on top is left as it is.
    if (currentBackStackEntry?.destination?.hasRoute<ImageViewerRoute>() == true) return
    navigate(route) { launchSingleTop = true }
}
