package com.codingpit.muviss.feature.search.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.codingpit.muviss.core.designsystem.component.CarouselHeader
import com.codingpit.muviss.core.designsystem.component.CelebrationBurst
import com.codingpit.muviss.core.designsystem.component.EpisodeRow
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.component.PosterCard
import com.codingpit.muviss.core.designsystem.component.PosterImage
import com.codingpit.muviss.core.designsystem.component.PosterSize
import com.codingpit.muviss.core.designsystem.component.RatingRow
import com.codingpit.muviss.core.designsystem.component.WhatsNextButton
import com.codingpit.muviss.core.designsystem.component.measureSnackbarHeight
import com.codingpit.muviss.core.designsystem.component.rememberSnackbarClearance
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.layout.MuvissModalBottomSheet
import com.codingpit.muviss.core.designsystem.layout.extendIntoSideInsets
import com.codingpit.muviss.core.designsystem.layout.extendIntoTopInset
import com.codingpit.muviss.core.designsystem.layout.immersiveSideInsets
import com.codingpit.muviss.core.designsystem.layout.immersiveTopPadding
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.text.dateText
import com.codingpit.muviss.core.designsystem.text.resolve
import com.codingpit.muviss.core.designsystem.text.resolveAsync
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.progress.api.EpisodeOrdering
import com.codingpit.muviss.feature.search.domain.ExternalLinks
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.a11y_collapsed
import com.codingpit.muviss.feature.search.ui.generated.resources.a11y_expanded
import com.codingpit.muviss.feature.search.ui.generated.resources.action_back
import com.codingpit.muviss.feature.search.ui.generated.resources.action_cancel
import com.codingpit.muviss.feature.search.ui.generated.resources.action_retry
import com.codingpit.muviss.feature.search.ui.generated.resources.action_save
import com.codingpit.muviss.feature.search.ui.generated.resources.action_undo
import com.codingpit.muviss.feature.search.ui.generated.resources.add_to_library
import com.codingpit.muviss.feature.search.ui.generated.resources.add_to_list
import com.codingpit.muviss.feature.search.ui.generated.resources.already_watched_once
import com.codingpit.muviss.feature.search.ui.generated.resources.already_watched_times
import com.codingpit.muviss.feature.search.ui.generated.resources.already_watched_title
import com.codingpit.muviss.feature.search.ui.generated.resources.catch_up
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_code
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_not_aired
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_watched_times
import com.codingpit.muviss.feature.search.ui.generated.resources.favorite_add
import com.codingpit.muviss.feature.search.ui.generated.resources.favorite_remove
import com.codingpit.muviss.feature.search.ui.generated.resources.justwatch_attribution
import com.codingpit.muviss.feature.search.ui.generated.resources.mark_seen
import com.codingpit.muviss.feature.search.ui.generated.resources.mark_show_seen
import com.codingpit.muviss.feature.search.ui.generated.resources.mark_show_seen_body
import com.codingpit.muviss.feature.search.ui.generated.resources.mark_show_seen_none_aired
import com.codingpit.muviss.feature.search.ui.generated.resources.mark_show_seen_question
import com.codingpit.muviss.feature.search.ui.generated.resources.more_like_this
import com.codingpit.muviss.feature.search.ui.generated.resources.movie_mark_watched
import com.codingpit.muviss.feature.search.ui.generated.resources.movie_watched
import com.codingpit.muviss.feature.search.ui.generated.resources.movie_watched_times
import com.codingpit.muviss.feature.search.ui.generated.resources.next_pick_entry
import com.codingpit.muviss.feature.search.ui.generated.resources.note_add
import com.codingpit.muviss.feature.search.ui.generated.resources.note_placeholder
import com.codingpit.muviss.feature.search.ui.generated.resources.note_title
import com.codingpit.muviss.feature.search.ui.generated.resources.notifications_mute
import com.codingpit.muviss.feature.search.ui.generated.resources.notifications_unmute
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_caught_up
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_finished
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_loading
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_mark_next
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_mark_next_a11y
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_next_up
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_not_aired
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_premieres
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_special_unseen
import com.codingpit.muviss.feature.search.ui.generated.resources.primary_special_unseen_a11y
import com.codingpit.muviss.feature.search.ui.generated.resources.providers_buy
import com.codingpit.muviss.feature.search.ui.generated.resources.providers_rent
import com.codingpit.muviss.feature.search.ui.generated.resources.providers_stream
import com.codingpit.muviss.feature.search.ui.generated.resources.remove_from_library
import com.codingpit.muviss.feature.search.ui.generated.resources.season_aired_progress
import com.codingpit.muviss.feature.search.ui.generated.resources.seasons_header
import com.codingpit.muviss.feature.search.ui.generated.resources.skipped_banner
import com.codingpit.muviss.feature.search.ui.generated.resources.snoozed_until
import com.codingpit.muviss.feature.search.ui.generated.resources.specials_unseen
import com.codingpit.muviss.feature.search.ui.generated.resources.stale_notice
import com.codingpit.muviss.feature.search.ui.generated.resources.tick_mistake
import com.codingpit.muviss.feature.search.ui.generated.resources.tmdb_score
import com.codingpit.muviss.feature.search.ui.generated.resources.type_movie
import com.codingpit.muviss.feature.search.ui.generated.resources.type_tv
import com.codingpit.muviss.feature.search.ui.generated.resources.unsnooze
import com.codingpit.muviss.feature.search.ui.generated.resources.watched_again
import com.codingpit.muviss.feature.search.ui.generated.resources.where_to_watch
import com.codingpit.muviss.feature.search.ui.generated.resources.your_rating
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchProvider
import com.codingpit.muviss.models.WatchProviders
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/** Width at which Detail switches to the two-pane expanded layout. */
private val EXPANDED_BREAKPOINT = 840.dp

@Composable
fun DetailScreen(
    viewModel: DetailViewModel,
    onBack: () -> Unit,
    onOpenDetail: (MediaId) -> Unit,
    onOpenEpisode: (EpisodeId) -> Unit = {},
    /** Opens the Image Viewer on a backdrop or poster; the url is the one tapped (see [ImageViewerRoute]). */
    onOpenImage: (ImageKind, String) -> Unit = { _, _ -> },
    /** A cast or crew card opens this person; null leaves the cards plain (most tests). */
    onOpenPerson: ((PersonId) -> Unit)? = null,
    // Null where there is nothing to offer (most tests): Detail works without it.
    nudge: NotificationNudgeViewModel? = null,
    /** "What's next?" (EPIC 51, #545), offered only on a Watched or Finished title. Null draws nothing. */
    onOpenNextPick: ((MediaId) -> Unit)? = null,
    /** The app's content language (`MetadataLocale`), which the Wikipedia link opens in. Tests leave the default. */
    linkLanguage: String = DEFAULT_LINK_LANGUAGE,
    // Raw, because ScreenInsets already consumed the inset for this subtree; see immersiveTopPadding. A parameter because
    // Skiko reports zero insets: tests pass a synthetic band.
    topInset: Dp = immersiveTopPadding(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showAddToList by remember { mutableStateOf(false) }
    var editingNote by remember { mutableStateOf(false) }
    var showCredits by rememberSaveable { mutableStateOf(false) }
    var tickedEpisode by remember { mutableStateOf<EpisodeId?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    // The snackbar's measured height, so the list's end clears a wrapped message too.
    val snackbarClearance = rememberSnackbarClearance()

    // A bulk mark parks its undo in state; this turns it into the snackbar and
    // clears it once acted on, so it can't reappear on the next recomposition.
    LaunchedEffect(state.pendingUndo) {
        val undo = state.pendingUndo ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(undo.message.resolveAsync(), actionLabel = getString(Res.string.action_undo), duration = SnackbarDuration.Short)
        if (result == SnackbarResult.ActionPerformed) viewModel.undoBulkMark(undo) else viewModel.dismissUndo(undo)
    }

    // A write that did nothing says why (#1183). Shown without an action: there is nothing to undo.
    LaunchedEffect(state.notice) {
        val notice = state.notice ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(notice.resolveAsync(), duration = SnackbarDuration.Short)
        viewModel.consumeNotice()
    }

    // The screen extends up into the band ScreenInsets padded, in every state, so its placement never changes
    // during a navigation transition. Only the details branch has artwork under the status bar, and its artwork
    // reports itself (trackImmersiveArtwork); loading and error report nothing, so they keep the theme's icons.
    val artwork = remember { ImmersiveArtwork() }
    CompositionLocalProvider(LocalImmersiveArtwork provides artwork) {
        Box(Modifier.fillMaxSize().extendIntoTopInset(topInset)) {
            when {
                state.loading -> CircularProgressIndicator(
                    Modifier.align(Alignment.Center).padding(top = topInset).padding(MuvissSpacing.xl),
                )

                state.error != null -> ErrorState(
                    message = state.error!!,
                    onRetry = viewModel::load,
                    modifier = Modifier.align(Alignment.Center).padding(top = topInset),
                )

                state.details != null -> BoxWithConstraints {
                    val callbacks = DetailCallbacks(
                        navigation = DetailNavigation(onOpenDetail, onOpenEpisode, onOpenImage),
                        onAddToList = { showAddToList = true },
                        onEditNote = { editingNote = true },
                        credits = CreditsCallbacks(onSeeAll = { showCredits = true }, onOpenPerson = onOpenPerson),
                        onTapSeenEpisode = { tickedEpisode = it },
                        notificationNudge = nudge?.let { vm -> { title -> NotificationNudge(vm, title) } },
                    )
                    // At least the usual allowance, so the end does not jump when a one-line
                    // snackbar appears; more when a long title or a large font wraps it.
                    val bottomPadding = snackbarClearance.bottomPadding
                    if (maxWidth >= EXPANDED_BREAKPOINT) {
                        DetailExpanded(state, viewModel, callbacks, bottomPadding, onOpenNextPick, linkLanguage, topInset)
                    } else {
                        DetailCompact(state, viewModel, callbacks, bottomPadding, onOpenNextPick, linkLanguage, topInset)
                    }
                }
            }

            // Over the list, under the back button: the one dark band and the light icons while the hero covers the bar.
            ImmersiveStatusBar(artwork, topInset, Modifier.align(Alignment.TopCenter))

            // Floating back button over the hero, per the mockups.
            BackButton(onBack, topInset = topInset)

            // The tick that catches the user up on the whole show. A season only gets the
            // checkbox pulse: ticks that finish one are visible in the list they are made in.
            state.celebration?.let { celebration ->
                key(celebration.token) {
                    CelebrationBurst(label = celebration.label.resolve(), onFinished = viewModel::consumeCelebration)
                }
            }

            // Detail is a scrolling Box rather than a Scaffold, so it hosts its
            // own snackbar for the bulk-mark undo.
            SnackbarHost(
                snackbarHostState,
                Modifier
                    .align(Alignment.BottomCenter)
                    .measureSnackbarHeight(snackbarClearance)
                    .testTag(DETAIL_SNACKBAR_TAG),
            )
        }
    }

    tickedEpisode?.let { episodeId ->
        WatchedAgainDialog(
            playCount = state.playCountOf(episodeId),
            onWatchedAgain = {
                viewModel.recordRewatch(episodeId)
                tickedEpisode = null
            },
            onMistake = {
                viewModel.undoLatestPlay(episodeId)
                tickedEpisode = null
            },
            onDismiss = { tickedEpisode = null },
        )
    }

    if (editingNote) {
        NoteEditorSheet(
            initial = state.note.orEmpty(),
            onSave = {
                viewModel.setNote(it)
                editingNote = false
            },
            onDismiss = { editingNote = false },
        )
    }

    val creditsDetails = state.details
    if (showCredits && creditsDetails != null && creditsDetails.hasCredits()) {
        CreditsSheet(
            creditsDetails,
            onDismiss = { showCredits = false },
            // Close the list first: coming back to the title should not land on an open sheet.
            onOpenPerson = onOpenPerson?.let { open ->
                { id ->
                    showCredits = false
                    open(id)
                }
            },
        )
    }

    val detailsMediaId = state.details?.summary?.id
    if (showAddToList && detailsMediaId != null) {
        val addToListViewModel = koinViewModel<AddToListViewModel> { parametersOf(detailsMediaId) }
        AddToListDialog(addToListViewModel, onDismiss = { showAddToList = false }, runWrite = viewModel::editLists)
    }
}

/**
 * The round back control over the artwork. It pads itself by [topInset] (the raw status-bar band, not an inset
 * modifier, because [ScreenInsets] already consumed the inset for its descendants) and clears the bar.
 */
@Composable
internal fun BackButton(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    topInset: Dp = immersiveTopPadding(),
) {
    Box(modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp, top = topInset + 12.dp)) {
        Surface(
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.45f),
            modifier = Modifier.size(36.dp).testTag(BACK_BUTTON_TAG),
        ) {
            IconButton(onClick = onBack) {
                Icon(MuvissIcons.Back, contentDescription = stringResource(Res.string.action_back), tint = Color.White)
            }
        }
    }
}

/** Test tag of the back control, so a layout test can read where it sits under the inset. */
internal const val BACK_BUTTON_TAG = "backButton"

/** The callbacks the screen's body raises, bundled so the two layouts share one shape. */
private class DetailCallbacks(
    val navigation: DetailNavigation,
    val onAddToList: () -> Unit,
    val onEditNote: () -> Unit,
    val credits: CreditsCallbacks,
    val onTapSeenEpisode: (EpisodeId) -> Unit,
    /** The Notification Nudge (EPIC 47), given the title; draws nothing unless it is due. */
    val notificationNudge: (@Composable (title: String) -> Unit)? = null,
)

/** "What's next?" under the actions of a Watched or Finished title (EPIC 51, #545). Draws nothing otherwise. */
@Composable
private fun CompletedNextPickEntry(state: DetailUiState, onOpenNextPick: ((MediaId) -> Unit)?) {
    val title = state.details?.summary?.id
    if (!state.completed || onOpenNextPick == null || title == null) return
    // The session opens anchored on this title (#664): "more like the one you just finished".
    WhatsNextButton(
        stringResource(Res.string.next_pick_entry),
        onClick = { onOpenNextPick(title) },
        modifier = Modifier.fillMaxWidth().testTag(NEXT_PICK_ENTRY_TAG),
    )
}

/**
 * Compact (phone): backdrop hero with the poster overlapping into content.
 *
 * A `LazyColumn`, not a scrolling `Column` (EPIC 28, #70): a long show's
 * expanded seasons used to compose every episode row up front. Each section,
 * season header and episode is its own item, keyed and typed, so only what is
 * on screen is composed.
 */
@Composable
private fun DetailCompact(
    state: DetailUiState,
    viewModel: DetailViewModel,
    callbacks: DetailCallbacks,
    bottomPadding: Dp,
    onOpenNextPick: ((MediaId) -> Unit)?,
    linkLanguage: String,
    topInset: Dp,
) {
    val details = state.details!!
    val seasons = rememberSeasonsController(details, state, viewModel.todayEpochDay)
    val inset = Modifier.padding(horizontal = MuvissSpacing.l)
    val listState = rememberLazyListState()
    val anchors = remember { DetailScrollAnchors() }
    val scrollToSpecials = rememberScrollToSpecials(listState, anchors, seasons)
    val sideInsets = immersiveSideInsets()
    DetailList(listState, bottomPadding, sideInsets, topInset) {
        indexed(anchors) {
            item(key = "hero", contentType = "hero") { DetailHero(details, callbacks.navigation.onOpenImage, sideInsets, topInset) }
            item(key = "actions", contentType = "actions") {
                Column(inset.padding(top = MuvissSpacing.m), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
                    ActionRow(state, viewModel, callbacks, scrollToSpecials)
                    CompletedNextPickEntry(state, onOpenNextPick)
                }
            }
            detailBody(DetailListContext(state, viewModel, details, seasons, callbacks, linkLanguage), inset)
            item(key = "end", contentType = "spacer") { Spacer(Modifier.height(MuvissSpacing.xl)) }
        }
    }
    SeasonsDialogs(seasons, viewModel)
}

/** Expanded (≥840dp): poster + actions pinned left, content right. */
@Composable
private fun DetailExpanded(
    state: DetailUiState,
    viewModel: DetailViewModel,
    callbacks: DetailCallbacks,
    bottomPadding: Dp,
    onOpenNextPick: ((MediaId) -> Unit)?,
    linkLanguage: String,
    topInset: Dp,
) {
    val details = state.details!!
    val seasons = rememberSeasonsController(details, state, viewModel.todayEpochDay)
    // The body lines up with the title column beside the poster, as it did
    // when it sat inside that column.
    val bodyColumn = Modifier
        .padding(start = MuvissSpacing.xxl + POSTER_COLUMN_WIDTH + MuvissSpacing.xl, end = MuvissSpacing.xxl)
        .widthIn(max = 640.dp)
    val listState = rememberLazyListState()
    val anchors = remember { DetailScrollAnchors() }
    val scrollToSpecials = rememberScrollToSpecials(listState, anchors, seasons)
    val sideInsets = immersiveSideInsets()
    DetailList(listState, bottomPadding, sideInsets, topInset) {
        indexed(anchors) {
            item(key = "hero", contentType = "hero") {
                Column {
                    DetailBackdrop(details, height = 200.dp, topInset = topInset, horizontalInsets = sideInsets, onOpenImage = callbacks.navigation.onOpenImage)
                    Row(
                        Modifier.padding(horizontal = MuvissSpacing.xxl).offset(y = (-56).dp),
                        horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.xl),
                    ) {
                        Column(Modifier.width(POSTER_COLUMN_WIDTH), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
                            Surface(shape = MaterialTheme.shapes.medium, shadowElevation = 8.dp, modifier = Modifier.trackImmersiveArtwork()) {
                                PosterImage(
                                    url = details.summary.posterUrl,
                                    title = details.summary.title,
                                    modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(MaterialTheme.shapes.medium)
                                        .opensImageViewer(drawnImageUrl(details.summary.posterUrl, PosterSize.Detail), ImageKind.Poster, callbacks.navigation.onOpenImage),
                                )
                            }
                            ActionRow(state, viewModel, callbacks, scrollToSpecials)
                        }
                        Column(
                            Modifier.weight(1f).padding(top = 64.dp).widthIn(max = 640.dp),
                            verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
                        ) {
                            Text(details.summary.title, style = MaterialTheme.typography.headlineMedium)
                            MetadataLine(details)
                            CompletedNextPickEntry(state, onOpenNextPick)
                        }
                    }
                }
            }
            detailBody(DetailListContext(state, viewModel, details, seasons, callbacks, linkLanguage), bodyColumn)
            item(key = "end", contentType = "spacer") { Spacer(Modifier.height(MuvissSpacing.xl)) }
        }
    }
    SeasonsDialogs(seasons, viewModel)
}

private val POSTER_COLUMN_WIDTH = 150.dp

/**
 * The sideways bands a landscape cutout takes, read both ways the list needs them: [left]/[right] are the physical
 * extension of the list itself, and [start]/[end] are the logical padding that puts every row back inside the safe
 * area (#1067).
 */
internal class SideBands(val left: Dp, val right: Dp, val start: Dp, val end: Dp)

/**
 * The Detail list. It runs sideways into a landscape cutout, as the Image Viewer does (#1067), and pads its rows back
 * inside the safe area, so only the hero draws into the band. A `LazyColumn` clips what it draws, so the hero cannot
 * extend past the list on its own: the list has to.
 */
@Composable
internal fun DetailList(
    listState: LazyListState,
    bottomPadding: Dp,
    horizontalInsets: WindowInsets,
    // The status-bar band the back control and the band sit in; a parameter because Skiko reports zero insets.
    topInset: Dp = immersiveTopPadding(),
    content: LazyListScope.() -> Unit,
) {
    val sides = sideBandsOf(horizontalInsets)
    // Past the first item is the hero gone: content from here on runs under the status bar and the back control (#1221).
    val artwork = LocalImmersiveArtwork.current ?: remember { ImmersiveArtwork() }
    val scrolled by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    }
    val isScrolled = scrolled
    SideEffect { artwork.reportScrolled(isScrolled) }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().extendIntoSideInsets(left = sides.left, right = sides.right).testTag(DETAIL_LIST_TAG),
            state = listState,
            contentPadding = PaddingValues(start = sides.start, end = sides.end, bottom = bottomPadding),
            content = content,
        )
        ScrolledTopBar(artwork, topInset)
    }
}

@Composable
internal fun sideBandsOf(insets: WindowInsets): SideBands {
    val padding = insets.asPaddingValues()
    val layoutDirection = LocalLayoutDirection.current
    return SideBands(
        left = padding.calculateLeftPadding(layoutDirection),
        right = padding.calculateRightPadding(layoutDirection),
        start = padding.calculateStartPadding(layoutDirection),
        end = padding.calculateEndPadding(layoutDirection),
    )
}

internal const val DETAIL_LIST_TAG = "detailList"

/** Test tag of the icon row under the poster (library, notifications, lists, favorite), for layout checks. */
internal const val DETAIL_ACTIONS_TAG = "detailActions"
internal const val ADD_TO_LIST_TAG = "detailAddToList"

/** The bulk-mark undo snackbar's host, so a test can find where it sits over the list. */
internal const val DETAIL_SNACKBAR_TAG = "detailSnackbar"

/** Where Detail can send the person from its list: another title, one episode, or an image full screen (the Image Viewer). */
private class DetailNavigation(
    val onOpenDetail: (MediaId) -> Unit,
    val onOpenEpisode: (EpisodeId) -> Unit,
    val onOpenImage: (ImageKind, String) -> Unit,
)

/** What the list items read: one bundle, so the item builders keep short signatures. */
private class DetailListContext(
    val state: DetailUiState,
    val viewModel: DetailViewModel,
    val details: MediaDetails,
    val seasons: SeasonsController,
    val callbacks: DetailCallbacks,
    /** The app's content language for the Wikipedia link (see [DEFAULT_LINK_LANGUAGE]). */
    val linkLanguage: String,
)

/** Everything below the hero/actions, shared by both layouts, as list items laid out with [inset]. */
private fun LazyListScope.detailBody(context: DetailListContext, inset: Modifier) {
    val state = context.state
    val viewModel = context.viewModel
    val details = context.details
    val callbacks = context.callbacks
    val section = inset.padding(top = MuvissSpacing.m)

    // Offline-first (EPIC 30, #73): the saved copy is showing because the
    // refresh failed. Say so, and offer the refresh again.
    state.staleNotice?.let { notice ->
        item(key = "stale", contentType = "banner") { Box(section) { StaleBanner(notice, onRetry = viewModel::load) } }
    }

    // The Notification Nudge (EPIC 47): non-blocking, once ever, only on the first saved TV show.
    callbacks.notificationNudge?.let { nudge ->
        item(key = "notificationNudge", contentType = "banner") { Box(section) { nudge(details.summary.title) } }
    }

    // A skipped title (ADR 0010) leaves nothing in the library, so this line
    // is the only way back to it once the deck's undo snackbar has gone.
    if (state.skipped) {
        item(key = "skipped", contentType = "banner") { Box(section) { SkippedBanner(onUndo = viewModel::unskip) } }
    }

    // Likewise for a postponed title (EPIC 42): a Snooze leaves nothing in the
    // library either, and it is the date rather than the fact that the user
    // cannot otherwise find out from here.
    state.snoozedUntilEpochDay?.let { due ->
        item(key = "snoozed", contentType = "banner") { Box(section) { SnoozedBanner(dueAtEpochDay = due, onUndo = viewModel::unsnooze) } }
    }

    // Rating + note (EPIC 15) only make sense once the title is saved —
    // consistent with the mute button, the other membership-gated affordance.
    if (state.saved) {
        item(key = "rating", contentType = "rating") {
            Column(section, verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xs)) {
                Text(stringResource(Res.string.your_rating), style = MaterialTheme.typography.titleSmall)
                RatingRow(state.rating, onRate = viewModel::setRating, onClear = viewModel::clearRating)
            }
        }
        item(key = "note", contentType = "note") { Box(section) { NoteField(state.note, onEdit = callbacks.onEditNote) } }
    }

    details.summary.overview?.let {
        item(key = "overview", contentType = "overview") {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = section)
        }
    }

    if (details.hasCredits()) {
        item(key = "credits", contentType = "credits") {
            CreditsSection(details, callbacks.credits, modifier = section)
        }
    }

    item(key = "links", contentType = "links") {
        val language = context.linkLanguage
        ExternalLinksRow(remember(details, language) { ExternalLinks.forTitle(details.id, details.anchors, language) }, modifier = section)
    }

    // A movie's watched state is the primary action at the top (#721), so the body has no toggle of its own.
    if (details.type == MediaType.TV) seasonItems(context, inset)

    state.watchProviders?.let { providers ->
        item(key = "providers", contentType = "providers") { Box(section) { WhereToWatchSection(providers) } }
    }

    item(key = "moreLikeThis", contentType = "moreLikeThis") { Box(section) { MoreLikeThisSection(state.moreLikeThis, callbacks.navigation.onOpenDetail) } }
}

/** 16:9 backdrop with a gradient into the background color. */
@Composable
internal fun DetailBackdrop(
    details: MediaDetails,
    height: androidx.compose.ui.unit.Dp,
    // The hero draws under the status bar (the route is immersive), so it grows by the inset.
    // A parameter because Skiko reports zero insets: tests pass a synthetic value.
    topInset: androidx.compose.ui.unit.Dp = immersiveTopPadding(),
    // The hero also follows the Image Viewer into the side bands of a landscape cutout (#1067).
    horizontalInsets: WindowInsets = immersiveSideInsets(),
    onOpenImage: (ImageKind, String) -> Unit = { _, _ -> },
) {
    val background = MaterialTheme.colorScheme.background
    val sides = sideBandsOf(horizontalInsets)
    Box(
        Modifier
            .fillMaxWidth()
            .height(height + topInset)
            .extendIntoSideInsets(left = sides.left, right = sides.right)
            .trackImmersiveArtwork()
            .testTag(DETAIL_BACKDROP_TAG)
            .opensImageViewer(details.backdropUrl, ImageKind.Backdrop, onOpenImage),
    ) {
        if (details.backdropUrl != null) {
            AsyncImage(
                model = details.backdropUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow))
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(0.4f to Color.Transparent, 1f to background)),
        )
    }
}

/** Compact hero: backdrop + poster overlapping down into the content. */
@Composable
private fun DetailHero(
    details: MediaDetails,
    onOpenImage: (ImageKind, String) -> Unit,
    horizontalInsets: WindowInsets,
    topInset: Dp,
) {
    Box(Modifier.fillMaxWidth()) {
        DetailBackdrop(details, height = 200.dp, topInset = topInset, horizontalInsets = horizontalInsets, onOpenImage = onOpenImage)
        Row(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = MuvissSpacing.l)
                .offset(y = 30.dp),
            horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
            verticalAlignment = Alignment.Bottom,
        ) {
            Surface(shape = MaterialTheme.shapes.small, shadowElevation = 8.dp, modifier = Modifier.trackImmersiveArtwork()) {
                PosterImage(
                    url = details.summary.posterUrl,
                    title = details.summary.title,
                    modifier = Modifier.width(72.dp).height(108.dp).clip(MaterialTheme.shapes.small)
                        .testTag(DETAIL_POSTER_TAG)
                        .opensImageViewer(drawnImageUrl(details.summary.posterUrl, PosterSize.Grid), ImageKind.Poster, onOpenImage),
                    size = PosterSize.Grid,
                )
            }
            Column(Modifier.padding(bottom = 6.dp, end = MuvissSpacing.l)) {
                Text(details.summary.title, style = MaterialTheme.typography.titleLarge, maxLines = 2)
                MetadataLine(details)
            }
        }
    }
    // Room for the poster overhang before the action row starts.
    Spacer(Modifier.height(34.dp))
}

@Composable
private fun MetadataLine(details: MediaDetails) {
    val parts = buildList {
        details.summary.year?.let { add(it.toString()) }
        add(stringResource(if (details.type == MediaType.TV) Res.string.type_tv else Res.string.type_movie))
        if (details.genres.isNotEmpty()) add(details.genres.take(2).joinToString(", "))
        // Labelled, because the poster badge and the star row on this same
        // screen show the *user's* rating out of five — this one is TMDB's
        // public average out of ten.
        details.summary.rating?.let { add(stringResource(Res.string.tmdb_score, it.toString().take(3))) }
    }
    Text(
        parts.joinToString(" · "),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Primary actions: amber add-to-library pill + round outlined icon buttons
 * for favorite / notification mute / add-to-list (replaces the old emoji
 * text buttons). The pill sits above the icons at every width.
 */
@Composable
private fun ActionRow(
    state: DetailUiState,
    viewModel: DetailViewModel,
    callbacks: DetailCallbacks,
    onScrollToSpecials: () -> Unit,
) {
    val pill: @Composable () -> Unit = {
        PrimaryActionButton(
            action = viewModel.primaryAction(state),
            onAdd = viewModel::addToLibrary,
            onMarkMovieWatched = viewModel::markMovieWatched,
            onWatchedAgain = { state.details?.let { callbacks.onTapSeenEpisode(EpisodeId.forMovie(it.id)) } },
            onTickNext = { episode -> viewModel.tickNext(episode.id) },
            onSpecialUnseen = onScrollToSpecials,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    val icons: @Composable () -> Unit = {
        // A FlowRow, not a Row: four 48 dp targets are wider than the 150 dp poster column, so a Row overflowed it.
        FlowRow(Modifier.testTag(DETAIL_ACTIONS_TAG), horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            // A removed title shown from its snapshot is read-only until Add restores it (#1256); a favorite is a library edit.
            if (!state.readOnly) {
                OutlinedIconButton(onClick = viewModel::toggleFavorite) {
                    Icon(
                        if (state.favorite) MuvissIcons.Favorite else MuvissIcons.FavoriteOutline,
                        contentDescription = stringResource(if (state.favorite) Res.string.favorite_remove else Res.string.favorite_add),
                        tint = if (state.favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Per-show new-episode notification mute (EPIC 5); only meaningful once saved.
            if (state.saved) {
                OutlinedIconButton(onClick = viewModel::toggleNotificationsMuted) {
                    Icon(
                        if (state.notificationsMuted) MuvissIcons.BellOff else MuvissIcons.Bell,
                        contentDescription = stringResource(if (state.notificationsMuted) Res.string.notifications_unmute else Res.string.notifications_mute),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Lists (EPIC 17) are orthogonal to library membership, so they stay available for a saved title. A removed
            // title shown read-only (#1256) offers none until Add restores it (#1275).
            if (!state.readOnly) {
                OutlinedIconButton(onClick = callbacks.onAddToList, modifier = Modifier.testTag(ADD_TO_LIST_TAG)) {
                    Icon(
                        MuvissIcons.AddToList,
                        contentDescription = stringResource(Res.string.add_to_list),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Library membership (#721): the bookmark removes a saved title (Undo brings it back) and adds an unsaved one.
            OutlinedIconButton(onClick = if (state.saved) viewModel::removeFromLibrary else viewModel::addToLibrary) {
                Icon(
                    if (state.saved) MuvissIcons.Saved else MuvissIcons.Later,
                    contentDescription = stringResource(if (state.saved) Res.string.remove_from_library else Res.string.add_to_library),
                    tint = if (state.saved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    // The pill keeps a row to itself at every width: beside four icons its label wraps, and a translation makes it worse.
    Column(verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
        pill()
        icons()
    }
}

/**
 * The one filled button under the poster (#721, ADR 0037). Its label follows the library state; a disabled
 * state says what comes next, so an empty tap target never leaves the user guessing.
 */
@Composable
internal fun PrimaryActionButton(
    action: PrimaryAction,
    onAdd: () -> Unit,
    onMarkMovieWatched: () -> Unit,
    onWatchedAgain: () -> Unit,
    onTickNext: (Episode) -> Unit,
    onSpecialUnseen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val look = when (action) {
        PrimaryAction.Add -> PrimaryLook(stringResource(Res.string.add_to_library), onClick = onAdd)

        PrimaryAction.MarkMovieWatched -> PrimaryLook(stringResource(Res.string.movie_mark_watched), onClick = onMarkMovieWatched)

        is PrimaryAction.WatchedAgain -> PrimaryLook(
            if (action.playCount > 1) stringResource(Res.string.movie_watched_times, action.playCount) else stringResource(Res.string.movie_watched),
            onClick = onWatchedAgain,
        )

        is PrimaryAction.TickNext -> PrimaryLook(
            label = stringResource(Res.string.primary_mark_next, action.episode.seasonNumber, action.episode.episodeNumber),
            subtitle = action.episode.name.takeIf { it.isNotBlank() },
            description = stringResource(Res.string.primary_mark_next_a11y, action.episode.seasonNumber, action.episode.episodeNumber),
            onClick = { onTickNext(action.episode) },
        )

        is PrimaryAction.SpecialUnseen -> PrimaryLook(
            label = stringResource(Res.string.primary_special_unseen),
            subtitle = action.special.name.takeIf { it.isNotBlank() },
            description = stringResource(Res.string.primary_special_unseen_a11y, action.special.episodeNumber),
            onClick = onSpecialUnseen,
        )

        is PrimaryAction.Waiting -> waitingLook(action)
    }
    Button(
        onClick = look.onClick,
        enabled = look.enabled,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(),
        modifier = modifier.testTag(PRIMARY_ACTION_TAG).then(look.description?.let { Modifier.semantics { contentDescription = it } } ?: Modifier),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(look.label)
            look.subtitle?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
        }
    }
}

/** What the primary button shows: its label, an optional second line, an optional spoken description, and what a tap does. */
private class PrimaryLook(
    val label: String,
    val subtitle: String? = null,
    val description: String? = null,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** The disabled states: nothing to tick right now, with the reason and the next episode when there is one. */
@Composable
private fun waitingLook(action: PrimaryAction.Waiting): PrimaryLook {
    val next = action.next
    return when (action.reason) {
        PrimaryAction.Waiting.Reason.Loading -> PrimaryLook(stringResource(Res.string.primary_loading), enabled = false, onClick = {})

        PrimaryAction.Waiting.Reason.Finished -> PrimaryLook(stringResource(Res.string.primary_finished), enabled = false, onClick = {})

        PrimaryAction.Waiting.Reason.NotAiredYet -> PrimaryLook(
            label = stringResource(Res.string.primary_not_aired),
            subtitle = next?.airDateEpochDay?.let { stringResource(Res.string.primary_premieres, dateText(it)) },
            enabled = false,
            onClick = {},
        )

        PrimaryAction.Waiting.Reason.CaughtUp -> PrimaryLook(
            label = stringResource(Res.string.primary_caught_up),
            subtitle = next?.let { stringResource(Res.string.primary_next_up, it.seasonNumber, it.episodeNumber, dateText(it.airDateEpochDay ?: 0L)) },
            enabled = false,
            onClick = {},
        )
    }
}

/** Test tag of the primary action (#721). */
internal const val PRIMARY_ACTION_TAG = "detailPrimaryAction"

/** "More like this" row (EPIC 16): recommendations, or similar titles as fallback. Hidden when empty. */
@Composable
private fun MoreLikeThisSection(items: List<MediaSummary>, onOpenDetail: (MediaId) -> Unit) {
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
        CarouselHeader(stringResource(Res.string.more_like_this), modifier = Modifier.padding(top = MuvissSpacing.s))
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

/** Streaming/rent/buy rows for the configured region; the caller only renders this when [providers] has data. */
@Composable
private fun WhereToWatchSection(providers: WatchProviders) {
    if (providers.isEmpty) return
    Column(verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
        Text(stringResource(Res.string.where_to_watch), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = MuvissSpacing.s))
        ProviderRow(stringResource(Res.string.providers_stream), providers.flatrate)
        ProviderRow(stringResource(Res.string.providers_rent), providers.rent)
        ProviderRow(stringResource(Res.string.providers_buy), providers.buy)
        // TMDB's terms require this attribution wherever JustWatch-sourced
        // provider data renders — do not remove without checking ADR 0001.
        Text(
            stringResource(Res.string.justwatch_attribution),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ProviderRow(label: String, providers: List<WatchProvider>) {
    if (providers.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xs)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            items(providers, key = { it.id }) { provider -> ProviderLogo(provider) }
        }
    }
}

@Composable
private fun ProviderLogo(provider: WatchProvider) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        if (provider.logoUrl != null) {
            AsyncImage(
                model = provider.logoUrl,
                contentDescription = provider.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(40.dp).clip(MaterialTheme.shapes.small),
            )
        } else {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                Text(provider.name.take(2), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

internal const val NOTE_FIELD_TAG = "detailNoteField"
internal const val NOTE_EDITOR_TAG = "detailNoteEditor"

/**
 * The personal note (EPIC 15) as one quiet line rather than an always-open
 * text field.
 *
 * A note is optional and usually absent, so an open `OutlinedTextField`
 * between the rating and the overview made the emptiest thing on the screen
 * the loudest. This shows the invitation when there is nothing to show and the
 * note itself — two lines at most — when there is; either way a tap opens
 * [NoteEditorSheet].
 */
@Composable
internal fun NoteField(note: String?, onEdit: () -> Unit) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onEdit)
            .testTag(NOTE_FIELD_TAG)
            .padding(vertical = MuvissSpacing.xs),
    ) {
        Icon(
            MuvissIcons.Note,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = note ?: stringResource(Res.string.note_add),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** [NoteEditorContent] in a modal bottom sheet; the sheet itself holds no logic. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoteEditorSheet(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    MuvissModalBottomSheet(onDismissRequest = onDismiss) {
        NoteEditorContent(initial = initial, onSave = onSave, onCancel = onDismiss)
    }
}

/**
 * The editor body, separate from the sheet so it can be driven directly in
 * tests. [initial] seeds the draft once — the persisted note cannot change
 * underneath an open editor without the sheet being dismissed first.
 *
 * Saving an empty field is how a note is deleted: collection's `:api`
 * normalizes a blank note to null.
 */
@Composable
internal fun NoteEditorContent(initial: String, onSave: (String) -> Unit, onCancel: () -> Unit) {
    var draft by remember { mutableStateOf(initial) }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = MuvissSpacing.l).padding(bottom = MuvissSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
    ) {
        Text(stringResource(Res.string.note_title), style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            placeholder = { Text(stringResource(Res.string.note_placeholder)) },
            shape = MaterialTheme.shapes.small,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().testTag(NOTE_EDITOR_TAG),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onCancel) { Text(stringResource(Res.string.action_cancel)) }
            Button(onClick = { onSave(draft) }) { Text(stringResource(Res.string.action_save)) }
        }
    }
}

/**
 * The seasons' UI state, created once per screen and read by the list items.
 *
 * [summaries] is the per-season aired/seen pass, computed once per change to
 * the seasons, the ticks or the day, not once per item recomposition (EPIC 28).
 */
@Stable
internal class SeasonsController(
    val expanded: MutableState<Set<Int>>,
    val confirmMarkShow: MutableState<Boolean>,
    val summaries: Map<Int, SeasonSummary>,
)

/** What a season's header says, from one pass over its episodes. */
@Immutable
internal data class SeasonSummary(val aired: Int, val seenAired: Int, val nextUpId: EpisodeId?) {
    val allAiredSeen: Boolean get() = aired > 0 && seenAired == aired
}

internal fun summarizeSeason(season: Season, state: DetailUiState, todayEpochDay: Long): SeasonSummary {
    val aired = season.episodes.filter { it.hasAiredBy(todayEpochDay) }
    return SeasonSummary(
        aired = aired.size,
        seenAired = aired.count { state.isSeen(it.id) },
        nextUpId = aired.firstOrNull { !state.isSeen(it.id) }?.id,
    )
}

@Composable
private fun rememberSeasonsController(details: MediaDetails, state: DetailUiState, todayEpochDay: Long): SeasonsController {
    val confirmMarkShow = rememberSaveable { mutableStateOf(false) }
    // Seeded once from where the user left off, then owned by the user: a
    // reseed on every progress change would slam a season shut mid-tick.
    val expanded = rememberSaveable(details.id.toString(), saver = expandedSeasonsSaver) {
        mutableStateOf(
            SeasonExpansion.initiallyExpandedIndex(details.seasons, state.seenEpisodes, todayEpochDay)
                ?.let { setOf(details.seasons[it].number) }
                .orEmpty(),
        )
    }
    val summaries = remember(details.seasons, state.seenEpisodes, todayEpochDay) {
        details.seasons.associate { it.number to summarizeSeason(it, state, todayEpochDay) }
    }
    return remember(expanded, confirmMarkShow, summaries) { SeasonsController(expanded, confirmMarkShow, summaries) }
}

private fun LazyListScope.seasonItems(context: DetailListContext, inset: Modifier) {
    val details = context.details
    val state = context.state
    val viewModel = context.viewModel
    val seasons = context.seasons
    val callbacks = context.callbacks
    item(key = "seasonsHeader", contentType = "seasonsHeader") {
        Column(inset.padding(top = MuvissSpacing.m), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
            SeasonsHeader(details.seasons.size)
            // Nothing aired means nothing to mark: the button is off and says so, rather than a silent no-op (#721).
            val anyAired = details.seasons.any { season -> season.episodes.any { it.hasAiredBy(viewModel.todayEpochDay) } }
            MarkShowSeenButton(
                enabled = anyAired && !state.readOnly,
                noneAired = !anyAired,
                onClick = { seasons.confirmMarkShow.value = true },
            )
        }
    }
    details.seasons.forEachIndexed { index, season ->
        val expanded = seasons.expanded
        seasonSection(
            season = season,
            summary = seasons.summaries[season.number] ?: summarizeSeason(season, state, viewModel.todayEpochDay),
            state = state,
            todayEpochDay = viewModel.todayEpochDay,
            expanded = season.number in expanded.value,
            onExpandedChange = { open -> expanded.value = if (open) expanded.value + season.number else expanded.value - season.number },
            actions = SeasonActions(
                onMarkSeasonSeen = {
                    viewModel.markSeasonSeen(season)
                    // Finished seasons get out of the way — except the last,
                    // which is where the next episode will land.
                    if (SeasonExpansion.collapsesAfterMarking(index, details.seasons.size)) {
                        expanded.value = expanded.value - season.number
                    }
                },
                onUnmarkSeason = { viewModel.unmarkSeason(season) },
                onTapEpisode = { episodeId ->
                    when {
                        !state.isSeen(episodeId) -> viewModel.toggleEpisodeSeen(episodeId)
                        !state.readOnly -> callbacks.onTapSeenEpisode(episodeId)
                    }
                },
                onCatchUp = viewModel::markPreviousSeen,
                onOpenEpisode = callbacks.navigation.onOpenEpisode,
                readOnly = state.readOnly,
            ),
            inset = inset,
        )
    }
}

/** The show-wide confirmation lives outside the list, so it survives the header scrolling away. */
@Composable
private fun SeasonsDialogs(seasons: SeasonsController, viewModel: DetailViewModel) {
    if (seasons.confirmMarkShow.value) {
        MarkShowSeenDialog(
            onConfirm = {
                viewModel.markShowSeen()
                seasons.confirmMarkShow.value = false
            },
            onDismiss = { seasons.confirmMarkShow.value = false },
        )
    }
}

/**
 * The Special unseen button's scroll (#797): opens the Specials season, then brings its header into view. The
 * index comes from [anchors], which the list fills as it is built, so a header that is not composed yet can be
 * reached.
 */
@Composable
private fun rememberScrollToSpecials(
    listState: LazyListState,
    anchors: DetailScrollAnchors,
    seasons: SeasonsController,
): () -> Unit {
    val scope = rememberCoroutineScope()
    return {
        seasons.expanded.value = seasons.expanded.value + EpisodeOrdering.SPECIALS_SEASON
        anchors.indexByKey["season-${EpisodeOrdering.SPECIALS_SEASON}"]?.let { index ->
            scope.launch { listState.animateScrollToItem(index) }
        }
    }
}

/** Season numbers survive rotation; a `Set<Int>` needs a saver of its own. */
private val expandedSeasonsSaver = listSaver<MutableState<Set<Int>>, Int>(
    save = { it.value.toList() },
    restore = { mutableStateOf(it.toSet()) },
)

/** Bundled so [SeasonSection] can be driven in tests without a ViewModel. */
internal class SeasonActions(
    val onMarkSeasonSeen: () -> Unit,
    val onUnmarkSeason: () -> Unit,
    val onTapEpisode: (EpisodeId) -> Unit,
    val onCatchUp: (EpisodeId) -> Unit,
    val onOpenEpisode: (EpisodeId) -> Unit,
    /** A removed title shown from its snapshot (#1256): its season and episode ticks take nothing. */
    val readOnly: Boolean = false,
)

@Composable
private fun MarkShowSeenButton(enabled: Boolean, noneAired: Boolean, onClick: () -> Unit) {
    Column {
        TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag(MARK_SHOW_TAG)) {
            Icon(MuvissIcons.CaughtUp, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(Res.string.mark_show_seen), modifier = Modifier.padding(start = MuvissSpacing.s))
        }
        // The reason is for a show with nothing aired. A read-only show is disabled for another reason, and its
        // banner already says why (#1256).
        if (noneAired) {
            Text(
                stringResource(Res.string.mark_show_seen_none_aired),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = MuvissSpacing.m),
            )
        }
    }
}

internal const val MARK_SHOW_TAG = "detailMarkShowSeen"

/**
 * Confirmation for the one action here that touches every season at once.
 * Reversible, but reversing it episode by episode would be miserable, so it
 * asks first.
 */
@Composable
private fun MarkShowSeenDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.mark_show_seen_question)) },
        text = { Text(stringResource(Res.string.mark_show_seen_body)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(Res.string.mark_seen)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

/**
 * The count is `seasons.size` — the seasons actually rendered below — rather
 * than TMDB's `number_of_seasons`, so the header can never disagree with the
 * rows under it. `TmdbProvider` drops season 0 ("Specials"), and the two
 * numbers differ for any show that has them.
 */
@Composable
internal fun SeasonsHeader(seasonCount: Int) {
    Text(
        stringResource(Res.string.seasons_header, seasonCount),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = MuvissSpacing.s).semantics { heading() },
    )
}

internal const val SEASON_HEADER_TAG_PREFIX = "seasonHeader"
internal const val SEASON_TOGGLE_TAG_PREFIX = "seasonToggle"
internal const val SEASON_EPISODES_TAG_PREFIX = "seasonEpisodes"

/**
 * One collapsible season.
 *
 * The header carries everything needed to decide whether to open it — name,
 * aired progress, a progress bar — plus the toggle that marks the season
 * seen. Counts are stated against *aired* episodes, not total: "12 / 12
 * aired" is a truthful "caught up" for a season still airing, where "12 / 22"
 * would read as unfinished forever.
 */
@Suppress("LongParameterList") // the season, what to show of it, and its callbacks; tests drive it without a ViewModel
internal fun LazyListScope.seasonSection(
    season: Season,
    summary: SeasonSummary,
    state: DetailUiState,
    todayEpochDay: Long,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    actions: SeasonActions,
    inset: Modifier = Modifier,
) {
    item(key = "season-${season.number}", contentType = "seasonHeader") {
        Column {
            // The gaps the seasons had as blocks of a Column: a section's own
            // vertical padding either side of the list's spacing between sections.
            SeasonHeader(
                season,
                summary,
                expanded,
                onExpandedChange,
                actions,
                inset.padding(top = MuvissSpacing.m + SEASON_PADDING, bottom = if (expanded) 0.dp else SEASON_PADDING),
                animate = state.animateTicks,
            )
            // Specials are never "next" and not counted by default (#938): say how many aired ones are still unwatched,
            // so a header does not read as finished while the show reads Caught up.
            if (season.number == EpisodeOrdering.SPECIALS_SEASON) {
                val unseen = season.episodes.count { it.hasAiredBy(todayEpochDay) && it.id !in state.seenEpisodes }
                if (unseen > 0) {
                    Text(
                        pluralStringResource(Res.plurals.specials_unseen, unseen, unseen),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = inset.padding(bottom = SEASON_PADDING),
                    )
                }
            }
        }
    }
    if (expanded) {
        val last = season.episodes.lastOrNull()?.id
        items(season.episodes, key = { it.id.toString() }, contentType = { "episode" }) { episode ->
            val bottom = if (episode.id == last) SEASON_PADDING else 0.dp
            Box(inset.padding(top = MuvissSpacing.xs, bottom = bottom).testTag("$SEASON_EPISODES_TAG_PREFIX${season.number}")) {
                SeasonEpisodeRow(episode, state, todayEpochDay, summary.nextUpId, actions)
            }
        }
    }
}

private val SEASON_PADDING = 6.dp

private const val PROGRESS_MILLIS = 400

@Composable
private fun SeasonHeader(
    season: Season,
    summary: SeasonSummary,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    actions: SeasonActions,
    modifier: Modifier,
    animate: Boolean,
) {
    val expandedState = stringResource(if (expanded) Res.string.a11y_expanded else Res.string.a11y_collapsed)
    // The checkbox pulses once when this tick completes the season, not when a finished
    // season scrolls into view.
    val pulse = remember { Animatable(1f) }
    var wasComplete by remember { mutableStateOf(summary.allAiredSeen) }
    LaunchedEffect(summary.allAiredSeen) {
        if (summary.allAiredSeen && !wasComplete && animate) {
            pulse.animateTo(
                targetValue = 1f,
                animationSpec = keyframes {
                    durationMillis = 300
                    1.35f at 120
                    1f at 300
                },
            )
        }
        wasComplete = summary.allAiredSeen
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xs)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                // A button that opens and closes, and says which it is now (EPIC 31b, #164).
                .clickable(role = Role.Button) { onExpandedChange(!expanded) }
                .semantics { stateDescription = expandedState }
                .testTag("$SEASON_HEADER_TAG_PREFIX${season.number}")
                .padding(vertical = MuvissSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                MuvissIcons.ChevronDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(20.dp)
                    .rotate(if (expanded) 0f else -90f),
            )
            Text(
                season.name,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f).padding(start = MuvissSpacing.xs),
            )
            // The count rolls up when a tick changes it.
            AnimatedContent(
                targetState = summary.seenAired,
                transitionSpec = {
                    if (animate) {
                        (slideInVertically { it } + fadeIn()) togetherWith (slideOutVertically { -it } + fadeOut()) using SizeTransform(clip = true)
                    } else {
                        EnterTransition.None togetherWith ExitTransition.None
                    }
                },
                label = "seasonSeenCount",
            ) { seenAired ->
                Text(
                    stringResource(Res.string.season_aired_progress, seenAired, summary.aired),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            // A season with nothing aired has nothing to mark, so the toggle
            // would be a control that silently does nothing.
            Checkbox(
                checked = summary.allAiredSeen,
                enabled = summary.aired > 0 && !actions.readOnly,
                onCheckedChange = { checked -> if (checked) actions.onMarkSeasonSeen() else actions.onUnmarkSeason() },
                modifier = Modifier
                    .testTag("$SEASON_TOGGLE_TAG_PREFIX${season.number}")
                    .graphicsLayer {
                        scaleX = pulse.value
                        scaleY = pulse.value
                    },
            )
        }
        val shown by animateFloatAsState(
            if (summary.aired == 0) 0f else summary.seenAired / summary.aired.toFloat(),
            if (animate) tween(PROGRESS_MILLIS) else snap(),
            label = "seasonProgress",
        )
        LinearProgressIndicator(
            progress = { shown },
            color = MaterialTheme.colorScheme.tertiary,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
        )
    }
}

@Composable
private fun SeasonEpisodeRow(
    episode: Episode,
    state: DetailUiState,
    todayEpochDay: Long,
    nextUpId: EpisodeId?,
    actions: SeasonActions,
) {
    val isSeen = state.isSeen(episode.id)
    val hasAired = episode.hasAiredBy(todayEpochDay)
    val playCount = state.playCountOf(episode.id)
    val code = stringResource(Res.string.episode_code, episode.seasonNumber, episode.episodeNumber)
    val watchedTimes = if (playCount > 1) stringResource(Res.string.episode_watched_times, playCount) else ""
    val notAired = if (!hasAired) stringResource(Res.string.episode_not_aired) else ""
    val subtitle = code + watchedTimes + notAired
    // Catch-up only makes sense for something already out, and only ahead of
    // where you are.
    val offerCatchUp = hasAired && !isSeen && episode.id != nextUpId && !actions.readOnly
    EpisodeRow(
        title = episode.name,
        subtitle = subtitle,
        seen = isSeen,
        // An unaired episode cannot be ticked: doing so pushes seen past
        // aired, which WatchProgress forbids and the library would throw on.
        // The toggle is disabled rather than left live to do nothing (#1256).
        toggleEnabled = hasAired && !actions.readOnly,
        onToggle = { if (hasAired && !actions.readOnly) actions.onTapEpisode(episode.id) },
        stillUrl = episode.stillUrl,
        nextUp = episode.id == nextUpId,
        onClick = { actions.onOpenEpisode(episode.id) },
        secondaryActionLabel = if (offerCatchUp) stringResource(Res.string.catch_up) else null,
        onSecondaryAction = if (offerCatchUp) {
            { actions.onCatchUp(episode.id) }
        } else {
            null
        },
        modifier = Modifier.fillMaxWidth(),
        animate = state.animateTicks,
    )
}

private fun Episode.hasAiredBy(todayEpochDay: Long): Boolean = EpisodeOrdering.hasAired(this, todayEpochDay)

@Composable
private fun SnoozedBanner(dueAtEpochDay: Long, onUndo: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = MuvissSpacing.m, vertical = MuvissSpacing.xs),
        ) {
            Icon(MuvissIcons.Snooze, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                stringResource(Res.string.snoozed_until, dateText(dueAtEpochDay)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = MuvissSpacing.s),
            )
            TextButton(onClick = onUndo) { Text(stringResource(Res.string.unsnooze)) }
        }
    }
}

@Composable
internal fun StaleBanner(notice: UiText, onRetry: () -> Unit, tag: String = DETAIL_STALE_BANNER_TAG) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = MuvissSpacing.m, vertical = MuvissSpacing.xs),
        ) {
            Icon(MuvissIcons.Error, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                stringResource(Res.string.stale_notice, notice.resolve()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = MuvissSpacing.s),
            )
            TextButton(onClick = onRetry) { Text(stringResource(Res.string.action_retry)) }
        }
    }
}

/** The "showing what's saved" banner on an offline Detail (EPIC 30, #73). */
internal const val DETAIL_STALE_BANNER_TAG = "detail-stale-banner"

@Composable
private fun SkippedBanner(onUndo: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = MuvissSpacing.m, vertical = MuvissSpacing.xs),
        ) {
            Icon(MuvissIcons.Skip, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                stringResource(Res.string.skipped_banner),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = MuvissSpacing.s),
            )
            TextButton(onClick = onUndo) { Text(stringResource(Res.string.action_undo)) }
        }
    }
}

/**
 * What tapping an already-ticked episode means. It used to mean "un-tick",
 * which made a second viewing unrecordable and turned a mis-tap and a rewatch
 * into the same gesture.
 *
 * "By mistake" drops the newest viewing only, so an episode watched three
 * times goes to two rather than losing the history behind the slip; clearing
 * it outright lives in episode detail, where it can be deliberate.
 */
@Composable
private fun WatchedAgainDialog(
    playCount: Int,
    onWatchedAgain: () -> Unit,
    onMistake: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.already_watched_title)) },
        text = {
            Text(
                if (playCount > 1) {
                    stringResource(Res.string.already_watched_times, playCount)
                } else {
                    stringResource(Res.string.already_watched_once)
                },
            )
        },
        confirmButton = { TextButton(onClick = onWatchedAgain) { Text(stringResource(Res.string.watched_again)) } },
        dismissButton = { TextButton(onClick = onMistake) { Text(stringResource(Res.string.tick_mistake)) } },
    )
}
