package com.codingpit.muviss.feature.search.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.component.CarouselHeader
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.component.PosterImage
import com.codingpit.muviss.core.designsystem.component.PosterSize
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.layout.extendIntoSideInsets
import com.codingpit.muviss.core.designsystem.layout.extendIntoTopInset
import com.codingpit.muviss.core.designsystem.layout.immersiveSideInsets
import com.codingpit.muviss.core.designsystem.layout.immersiveTopPadding
import com.codingpit.muviss.core.designsystem.text.dateText
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.action_cancel
import com.codingpit.muviss.feature.search.ui.generated.resources.action_retry
import com.codingpit.muviss.feature.search.ui.generated.resources.clear
import com.codingpit.muviss.feature.search.ui.generated.resources.clear_history
import com.codingpit.muviss.feature.search.ui.generated.resources.clear_history_body
import com.codingpit.muviss.feature.search.ui.generated.resources.clear_history_question
import com.codingpit.muviss.feature.search.ui.generated.resources.crew
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_code
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_log_details_failed
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_log_details_unavailable
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_mark_watched
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_not_watched
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_watched_again
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_watched_many
import com.codingpit.muviss.feature.search.ui.generated.resources.episode_watched_once
import com.codingpit.muviss.feature.search.ui.generated.resources.guest_stars
import com.codingpit.muviss.feature.search.ui.generated.resources.runtime_minutes
import com.codingpit.muviss.feature.search.ui.generated.resources.tmdb_score
import com.codingpit.muviss.feature.search.ui.generated.resources.undo_last
import com.codingpit.muviss.models.EpisodeCredit
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.PersonId
import org.jetbrains.compose.resources.stringResource

/**
 * One episode, in full: the source's still, overview, guest cast and crew,
 * plus the user's own watch history of it.
 *
 * The history section is the reason this screen exists as more than a nicety —
 * it is where "clear watch history" lives. The detail screen's "I ticked it by
 * mistake" deliberately only drops the newest viewing, so wiping an episode's
 * history outright needs somewhere it cannot be reached by a stray tap.
 */
@Composable
fun EpisodeDetailScreen(
    viewModel: EpisodeDetailViewModel,
    onBack: () -> Unit,
    /** Opens the Image Viewer on the episode's stills; the url is the one tapped (see [ImageViewerRoute]). */
    onOpenImage: (ImageKind, String) -> Unit = { _, _ -> },
    /** A guest star or crew card opens this person; null leaves the cards plain. */
    onOpenPerson: ((PersonId) -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }

    // Raw, because ScreenInsets already consumed the inset for this subtree; see immersiveTopPadding.
    val topInset = immersiveTopPadding()
    // Extends up into the band ScreenInsets padded, in every state, so its placement never changes during a transition.
    // Only the loaded body has artwork under the status bar, and the still reports itself (trackImmersiveArtwork).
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

                state.details != null -> EpisodeBody(
                    details = state.details!!,
                    state = state,
                    onWatchedAgain = viewModel::recordRewatch,
                    onUndoLatest = viewModel::undoLatestPlay,
                    onClearHistory = { confirmClear = true },
                    onRetryLibrary = viewModel::retryLibrary,
                    onOpenImage = onOpenImage,
                    onOpenPerson = onOpenPerson,
                    topInset = topInset,
                )
            }

            ImmersiveStatusBar(artwork, topInset, Modifier.align(Alignment.TopCenter))

            BackButton(onBack, topInset = topInset)
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(Res.string.clear_history_question)) },
            text = { Text(stringResource(Res.string.clear_history_body)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearHistory()
                    confirmClear = false
                }) { Text(stringResource(Res.string.clear)) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

@Composable
internal fun EpisodeBody(
    details: EpisodeDetails,
    state: EpisodeDetailUiState,
    onWatchedAgain: () -> Unit,
    onUndoLatest: () -> Unit,
    onClearHistory: () -> Unit,
    onRetryLibrary: () -> Unit,
    onOpenImage: (ImageKind, String) -> Unit,
    onOpenPerson: ((PersonId) -> Unit)?,
    // The still follows the Image Viewer into the side bands of a landscape cutout (#1089). A parameter because Skiko
    // reports zero insets: tests pass a synthetic cutout.
    horizontalInsets: WindowInsets = immersiveSideInsets(),
    // Raw, as the still's is: the band the screen extends up into. A parameter because Skiko reports zero insets.
    topInset: Dp = immersiveTopPadding(),
    // Injected so a test can start the body scrolled past the still; the screen never passes one.
    scroll: ScrollState = rememberScrollState(),
) {
    // The scrolling column clips what it draws, so it runs into the side bands itself and pads its text back inside
    // the safe area, as DetailList does; only the still draws into the bands (#1089).
    val sides = sideBandsOf(horizontalInsets)
    // Past the still is the hero gone: the text below runs under the status bar and the back control (#1221).
    val artwork = LocalImmersiveArtwork.current ?: remember { ImmersiveArtwork() }
    val scrolled by remember(scroll) { derivedStateOf { scroll.value > 0 } }
    val isScrolled = scrolled
    SideEffect { artwork.reportScrolled(isScrolled) }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .extendIntoSideInsets(left = sides.left, right = sides.right)
                .verticalScroll(scroll)
                .padding(bottom = MuvissSpacing.bottomContent),
        ) {
            EpisodeStill(details, onOpenImage, sideBands = sides.left + sides.right, topInset = topInset)
            Column(
                Modifier
                    .padding(start = sides.start + MuvissSpacing.l, end = sides.end + MuvissSpacing.l)
                    .padding(top = MuvissSpacing.m),
                verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
            ) {
                Text(
                    stringResource(Res.string.episode_code, details.seasonNumber, details.episodeNumber),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(details.name, Modifier.testTag(EPISODE_TITLE_TAG), style = MaterialTheme.typography.headlineSmall)
                EpisodeMetadataLine(details)

                details.overview?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                WatchHistorySection(state, onWatchedAgain, onUndoLatest, onClearHistory, onRetryLibrary)

                CreditRow(stringResource(Res.string.guest_stars), details.guestStars, onOpenPerson) { it.character }
                CreditRow(stringResource(Res.string.crew), details.crew, onOpenPerson) { it.job }
            }
        }
        ScrolledTopBar(artwork, topInset)
    }
}

/** Test tags of the still and the title under it, for layout checks (#1089). */
internal const val EPISODE_STILL_TAG = "episodeStill"
internal const val EPISODE_TITLE_TAG = "episodeTitle"

@Composable
private fun EpisodeStill(
    details: EpisodeDetails,
    onOpenImage: (ImageKind, String) -> Unit,
    // The cutout bands the still runs into (#1089). The width includes them, the 16:9 height does not: the frame stays
    // the height it had inside the safe area, so the title below it does not move.
    sideBands: Dp = 0.dp,
    // The still draws under the status bar (the route is immersive), so it grows by the inset.
    // A parameter because Skiko reports zero insets: tests pass a synthetic value.
    topInset: Dp = immersiveTopPadding(),
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height((maxWidth - sideBands) * 9f / 16f + topInset)
                .testTag(EPISODE_STILL_TAG)
                .trackImmersiveArtwork()
                .opensImageViewer(drawnImageUrl(details.stillUrl, PosterSize.Still), ImageKind.Still, onOpenImage)
                .background(MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            PosterImage(url = details.stillUrl, title = details.name, modifier = Modifier.fillMaxSize(), size = PosterSize.Still)
        }
    }
}

@Composable
private fun EpisodeMetadataLine(details: EpisodeDetails) {
    val parts = buildList {
        details.runtimeMinutes?.let { add(stringResource(Res.string.runtime_minutes, it)) }
        details.airDateEpochDay?.let { add(dateText(it)) }
        // Labelled "TMDB" for the same reason the title screen's is: the stars
        // elsewhere in the app are the user's own rating, out of five.
        details.voteAverage?.let { add(stringResource(Res.string.tmdb_score, it.toString().take(3))) }
    }
    if (parts.isEmpty()) return
    Text(
        parts.joinToString(" · "),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The user's own half of the screen: how many times, and when. */
@Composable
private fun WatchHistorySection(
    state: EpisodeDetailUiState,
    onWatchedAgain: () -> Unit,
    onUndoLatest: () -> Unit,
    onClearHistory: () -> Unit,
    onRetryLibrary: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(MuvissSpacing.m), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            Text(
                when (state.playCount) {
                    0 -> stringResource(Res.string.episode_not_watched)
                    1 -> stringResource(Res.string.episode_watched_once)
                    else -> stringResource(Res.string.episode_watched_many, state.playCount)
                },
                style = MaterialTheme.typography.titleSmall,
            )
            if (state.plays.isNotEmpty()) {
                Text(
                    state.playDays.map { dateText(it) }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.aired) {
                Row(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = onWatchedAgain, enabled = state.canLog == true, shape = CircleShape) {
                        Text(stringResource(if (state.seen) Res.string.episode_watched_again else Res.string.episode_mark_watched))
                    }
                    if (state.seen) {
                        OutlinedButton(onClick = onUndoLatest, shape = CircleShape) { Text(stringResource(Res.string.undo_last)) }
                    }
                }
                if (state.canLog == false) {
                    Text(
                        stringResource(
                            if (state.libraryOffline) Res.string.episode_log_details_unavailable else Res.string.episode_log_details_failed,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = onRetryLibrary, enabled = !state.libraryRefreshing, shape = CircleShape) {
                        Text(stringResource(Res.string.action_retry))
                    }
                }
            } else if (state.seen) {
                Row(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
                    OutlinedButton(onClick = onUndoLatest, shape = CircleShape) { Text(stringResource(Res.string.undo_last)) }
                }
            }
            if (state.seen) {
                TextButton(onClick = onClearHistory, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(Res.string.clear_history), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun CreditRow(title: String, credits: List<EpisodeCredit>, onOpenPerson: ((PersonId) -> Unit)?, subtitleOf: (EpisodeCredit) -> String?) {
    if (credits.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
        CarouselHeader(title, modifier = Modifier.padding(top = MuvissSpacing.s))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
            items(credits, key = { it.name + it.character + it.job }) { credit ->
                PersonCard(credit.name, credit.profileUrl, subtitleOf(credit), onClick = credit.personId?.let { id -> onOpenPerson?.let { open -> { open(id) } } })
            }
        }
    }
}
