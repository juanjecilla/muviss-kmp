package com.codingpit.muviss.feature.profile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.component.EmptyState
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.component.StatTile
import com.codingpit.muviss.core.designsystem.component.measureSnackbarHeight
import com.codingpit.muviss.core.designsystem.component.rememberSnackbarClearance
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.text.resolve
import com.codingpit.muviss.core.designsystem.text.resolveAsync
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.profile.domain.AvatarPreset
import com.codingpit.muviss.feature.profile.domain.AvatarPresets
import com.codingpit.muviss.feature.profile.domain.LocalProfile
import com.codingpit.muviss.feature.profile.domain.ProfileStats
import com.codingpit.muviss.feature.profile.domain.RewatchEntry
import com.codingpit.muviss.feature.profile.domain.SyncAccountState
import com.codingpit.muviss.feature.profile.domain.SyncProvider
import com.codingpit.muviss.feature.profile.ui.generated.resources.Res
import com.codingpit.muviss.feature.profile.ui.generated.resources.action_cancel
import com.codingpit.muviss.feature.profile.ui.generated.resources.action_save
import com.codingpit.muviss.feature.profile.ui.generated.resources.avatar
import com.codingpit.muviss.feature.profile.ui.generated.resources.by_genre
import com.codingpit.muviss.feature.profile.ui.generated.resources.by_status
import com.codingpit.muviss.feature.profile.ui.generated.resources.days_short
import com.codingpit.muviss.feature.profile.ui.generated.resources.edit_name
import com.codingpit.muviss.feature.profile.ui.generated.resources.hours_short
import com.codingpit.muviss.feature.profile.ui.generated.resources.most_rewatched
import com.codingpit.muviss.feature.profile.ui.generated.resources.no_stats_body
import com.codingpit.muviss.feature.profile.ui.generated.resources.no_stats_title
import com.codingpit.muviss.feature.profile.ui.generated.resources.nothing_rewatched_card
import com.codingpit.muviss.feature.profile.ui.generated.resources.rewatch_how_to
import com.codingpit.muviss.feature.profile.ui.generated.resources.see_all
import com.codingpit.muviss.feature.profile.ui.generated.resources.stat_episodes_seen
import com.codingpit.muviss.feature.profile.ui.generated.resources.stat_hours_watched
import com.codingpit.muviss.feature.profile.ui.generated.resources.stat_movies_watched
import com.codingpit.muviss.feature.profile.ui.generated.resources.stat_streak
import com.codingpit.muviss.feature.profile.ui.generated.resources.stats
import com.codingpit.muviss.feature.profile.ui.generated.resources.watch_together
import com.codingpit.muviss.feature.profile.ui.generated.resources.watch_together_body
import com.codingpit.muviss.feature.profile.ui.generated.resources.your_name
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import kotlin.math.round
import kotlin.time.Duration.Companion.seconds

/** How often the "Synced Xm ago" label re-renders while the screen is open — see the `LaunchedEffect(Unit)` below. */
private val LAST_SYNCED_LABEL_TICK = 30.seconds

@Composable
fun ProfileScreen(viewModel: ProfileViewModel, onOpenRewatch: () -> Unit, onOpenCompanions: (() -> Unit)?) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    // Purely presentational — whether a sheet is open is not something the
    // ViewModel or the domain has any use for.
    val paywall = rememberPaywallPresenter()
    var paywallVisible by remember { mutableStateOf(false) }

    LaunchedEffect(state.sync.message) {
        val message = state.sync.message ?: return@LaunchedEffect
        coroutineScope.launch { snackbarHostState.showSnackbar(message.resolveAsync()) }
        viewModel.syncMessageShown()
    }

    // Sign-in leaves the app: the provider's page runs in a browser and comes
    // back as a redirect into MainActivity, not as a result here. Consuming
    // the URL immediately keeps returning to this screen from reopening it.
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(state.sync.pendingAuthUrl) {
        val url = state.sync.pendingAuthUrl ?: return@LaunchedEffect
        uriHandler.openUri(url)
        viewModel.authUrlOpened()
    }

    // #117: the "Synced Xm ago" label is otherwise only recomputed when the
    // status stream emits, so it goes stale on a screen left open with
    // nothing else happening. Ticking from here — the composition's own
    // effect, cancelled automatically when this screen leaves composition —
    // rather than from a `viewModelScope` coroutine in `ProfileViewModel`:
    // see `refreshLastSynced`'s KDoc for why a ViewModel-owned infinite
    // loop is the wrong place for this.
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(LAST_SYNCED_LABEL_TICK)
            viewModel.refreshLastSynced()
        }
    }

    // The snackbar's measured height, so the end of the list clears a message that wraps (a long
    // message, a large font) and not only the one-line case (#474, #475, #567).
    val snackbarClearance = rememberSnackbarClearance()

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                snackbarHostState,
                Modifier
                    .measureSnackbarHeight(snackbarClearance)
                    .testTag(PROFILE_SNACKBAR_TAG),
            )
        },
    ) { padding ->
        if (state.loading) {
            Column(Modifier.fillMaxSize().padding(padding), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(Modifier.padding(top = MuvissSpacing.xxl))
            }
            return@Scaffold
        }

        // A failed read leaves a default profile and zeroed stats in state;
        // showing those would read as real numbers, so the error replaces them.
        state.error?.let { message ->
            Column(Modifier.fillMaxSize().padding(padding), horizontalAlignment = Alignment.CenterHorizontally) {
                ErrorState(message.resolve(), onRetry = viewModel::retry)
            }
            return@Scaffold
        }

        Column(
            Modifier
                .fillMaxSize()
                .testTag(PROFILE_LIST_TAG)
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(start = MuvissSpacing.l, top = MuvissSpacing.l, end = MuvissSpacing.l, bottom = snackbarClearance.bottomPadding),
            verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xl),
        ) {
            IdentitySection(
                profile = state.profile,
                onEditName = viewModel::onEditNameRequested,
                onAvatarSelected = viewModel::onAvatarSelected,
            )
            HorizontalDivider()
            SyncSection(
                sync = state.sync,
                actions = SyncSectionActions(
                    onSignInClicked = viewModel::onSignInClicked,
                    onSyncNowClicked = viewModel::onSyncNowClicked,
                    onSignOutClicked = viewModel::onSignOutClicked,
                    onUnlockClicked = { paywallVisible = true },
                    onAutomaticSyncToggled = viewModel::onAutomaticSyncToggled,
                    onResyncEverythingRequested = viewModel::onResyncEverythingRequested,
                    onResyncEverythingConfirmed = viewModel::onResyncEverythingConfirmed,
                    onResyncEverythingDismissed = viewModel::onResyncEverythingDismissed,
                    onAccountChoiceMade = viewModel::onAccountChoiceMade,
                    onAccountChoiceDeferred = viewModel::onAccountChoiceDeferred,
                    onAccountChoiceRequested = viewModel::onAccountChoiceRequested,
                    onDeleteAccountRequested = viewModel::onDeleteAccountRequested,
                    onDeleteAccountConfirmed = viewModel::onDeleteAccountConfirmed,
                    onDeleteAccountDismissed = viewModel::onDeleteAccountDismissed,
                    onAccountDeletionResultClosed = viewModel::onAccountDeletionResultClosed,
                ),
            )
            HorizontalDivider()

            // Co-watch lives beside the sync row because it is built on sync and
            // priced with it: an account, an entitlement and a linked Companion
            // are the three things it needs, and two of them are explained here
            // already (EPIC 41, ADR 0022).
            // Null when this build has no sync, like the sync row above.
            if (onOpenCompanions != null) {
                CompanionsRow(onOpenCompanions)
                HorizontalDivider()
            }

            if (state.stats.isEmpty) {
                EmptyLibraryState()
            } else {
                StatsSection(state.stats, onOpenRewatch)
            }
        }

        paywall.Paywall(visible = paywallVisible, onDismiss = { paywallVisible = false })

        if (state.isEditingName) {
            EditNameDialog(
                currentName = state.profile.displayName,
                onConfirm = viewModel::onDisplayNameConfirmed,
                onDismiss = viewModel::onEditNameDismissed,
            )
        }
    }
}

@Composable
private fun IdentitySection(
    profile: LocalProfile,
    onEditName: () -> Unit,
    onAvatarSelected: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.l)) {
            AvatarBadge(profile.avatar, profile.displayName, size = 64.dp)
            Column {
                Text(profile.displayName, style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = onEditName, contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(Res.string.edit_name))
                }
            }
        }
        Text(stringResource(Res.string.avatar), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        LazyRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
            items(AvatarPresets.all, key = { it.id }) { preset ->
                AvatarBadge(
                    preset = preset,
                    displayName = profile.displayName,
                    size = 48.dp,
                    selected = preset.id == profile.avatarId,
                    onClick = { onAvatarSelected(preset.id) },
                )
            }
        }
    }
}

@Composable
private fun AvatarBadge(
    preset: AvatarPreset,
    displayName: String,
    size: Dp,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val color = Color(preset.colorArgb)
    val initial = displayName.trim().take(1).uppercase().ifEmpty { "?" }
    var modifier = Modifier.size(size).background(color, CircleShape)
    if (selected) modifier = modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
    if (onClick != null) modifier = modifier.clickable(onClick = onClick)

    Box(modifier, contentAlignment = Alignment.Center) {
        Text(initial, color = Color.White, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun EditNameDialog(
    currentName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(currentName) { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.your_name)) },
        text = {
            OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true)
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = name.isNotBlank()) { Text(stringResource(Res.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

@Composable
private fun EmptyLibraryState() {
    EmptyState(
        icon = MuvissIcons.Profile,
        title = stringResource(Res.string.no_stats_title),
        body = stringResource(Res.string.no_stats_body),
    )
}

/**
 * The stats block: tiles, the status bars, the genre donut and the rewatch
 * card.
 *
 * `internal` rather than private so a screenshot test can render it directly —
 * the alignment of the donut against the screen's gutter is the kind of thing
 * only a picture of the whole section shows (same reason [MostRewatchedCard]
 * is internal).
 *
 * Spacing inside the section is one step below the gap *between* sections, so
 * the blocks in here read as belonging together.
 */
@Composable
internal fun StatsSection(
    stats: ProfileStats,
    onOpenRewatch: () -> Unit,
    wide: Boolean = rememberWideChartLayout(),
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.l)) {
        Text(stringResource(Res.string.stats), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
            StatTile(stats.moviesWatched.toString(), stringResource(Res.string.stat_movies_watched), Modifier.weight(1f))
            StatTile(stats.episodesSeen.toString(), stringResource(Res.string.stat_episodes_seen), Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m)) {
            StatTile(stringResource(Res.string.hours_short, formatHours(stats.estimatedHoursWatched)), stringResource(Res.string.stat_hours_watched), Modifier.weight(1f))
            StatTile(stringResource(Res.string.days_short, stats.streak.currentDays), stringResource(Res.string.stat_streak, stats.streak.longestDays), Modifier.weight(1f))
        }

        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            Text(stringResource(Res.string.by_status), style = MaterialTheme.typography.labelLarge, modifier = Modifier.semantics { heading() })
            StatusBarChart(stats.statusBreakdown, Modifier.fillMaxWidth())
        }

        if (stats.genreBreakdown.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
                Text(stringResource(Res.string.by_genre), style = MaterialTheme.typography.labelLarge, modifier = Modifier.semantics { heading() })
                GenreDonutChart(foldGenresIntoOther(stats.genreBreakdown), wide = wide)
            }
        }

        MostRewatchedCard(stats.mostRewatched, onOpenRewatch)
    }
}

/**
 * Top rewatched titles, and the way into the full ranking.
 *
 * It renders even with nothing in it, which is deliberate: the backfill that
 * shipped with the rewatch history gave every already-seen episode exactly one
 * viewing (ADR 0011), so every install's first look at this card is the empty
 * one — and the "Watched again" gesture that fills it is advertised nowhere
 * else in the app.
 *
 * Shows and films sit in one list here, which the full screen does not allow
 * itself; the per-row unit is what makes the mix readable (ADR 0012).
 */
@Composable
internal fun MostRewatchedCard(entries: List<RewatchEntry>, onOpenRewatch: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().testTag(MOST_REWATCHED_CARD_TAG),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = entries.isNotEmpty(), onClick = onOpenRewatch),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(Res.string.most_rewatched), style = MaterialTheme.typography.labelLarge, modifier = Modifier.semantics { heading() })
            if (entries.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(Res.string.see_all), style = MaterialTheme.typography.labelMedium)
                    Icon(MuvissIcons.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            }
        }

        if (entries.isEmpty()) {
            Text(
                stringResource(Res.string.nothing_rewatched_card, stringResource(Res.string.rewatch_how_to)),
                modifier = Modifier.testTag(MOST_REWATCHED_EMPTY_TAG),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            entries.forEach { entry ->
                Row(
                    Modifier.fillMaxWidth().testTag(MOST_REWATCHED_ROW_TAG),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(entry.title, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        entry.rewatchLabel(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

const val MOST_REWATCHED_CARD_TAG = "most_rewatched_card"
const val MOST_REWATCHED_ROW_TAG = "most_rewatched_row"
const val MOST_REWATCHED_EMPTY_TAG = "most_rewatched_empty"

private const val ONE_DECIMAL = 10.0

private fun formatHours(hours: Double): String {
    val roundedToOneDecimal = round(hours * ONE_DECIMAL) / ONE_DECIMAL
    return roundedToOneDecimal.toString()
}

/** Entry point to managing Companions (EPIC 41). */
@Composable
private fun CompanionsRow(onOpenCompanions: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenCompanions)
            .padding(MuvissSpacing.l),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xs),
    ) {
        Text(stringResource(Res.string.watch_together), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(
            stringResource(Res.string.watch_together_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Identifies the scrolling profile column, for tests. */
const val PROFILE_LIST_TAG = "profile_list"

/** Identifies the sync-message snackbar, for tests (#567). */
const val PROFILE_SNACKBAR_TAG = "profile_snackbar"
