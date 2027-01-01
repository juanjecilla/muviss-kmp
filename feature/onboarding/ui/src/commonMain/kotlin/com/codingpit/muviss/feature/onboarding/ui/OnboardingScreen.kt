package com.codingpit.muviss.feature.onboarding.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.common.notifications.platformHasHomeWidgets
import com.codingpit.muviss.core.designsystem.component.MuvissTopBar
import com.codingpit.muviss.core.designsystem.component.PosterImage
import com.codingpit.muviss.core.designsystem.component.PosterSize
import com.codingpit.muviss.core.designsystem.component.TmdbKeyDialog
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.Res
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_back
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_backup_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_backup_switch
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_backup_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_close
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_discover_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_discover_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_done_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_done_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_import_action
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_import_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_import_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_introduction
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_key_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_key_change
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_key_muviss
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_key_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_key_use_own
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_key_yours
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_library_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_library_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_more
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_news
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_news_examples
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_reality
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_reality_examples
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_soap
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_soap_examples
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_talk
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_talk_examples
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_muted_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_next
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_notifications_blocked
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_notifications_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_notifications_open_settings
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_notifications_switch
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_notifications_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_skip
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_start
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_all_services
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_company
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_company_alone
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_company_family
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_company_partner
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_format_limited
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_format_movie
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_format_series
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_formats
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_more
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_more_services
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_more_services_unavailable
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_10749
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_10751
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_16
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_18
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_27
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_28
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_35
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_53
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_80
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_878
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_9648
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genre_99
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_movie_genres
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_services
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_10751
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_10759
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_10762
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_10765
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_10768
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_16
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_18
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_35
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_37
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_80
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_9648
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genre_99
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_taste_tv_genres
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_watch_next_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_watch_next_title
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_watch_next_widget
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_welcome_body
import com.codingpit.muviss.feature.onboarding.ui.generated.resources.onboarding_welcome_title
import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import org.jetbrains.compose.resources.stringResource

const val ONBOARDING_SKIP_TAG = "onboardingSkip"
const val ONBOARDING_TASTE_MORE_SERVICES_TAG = "onboardingTasteMoreServices"
const val ONBOARDING_NEXT_TAG = "onboardingNext"
const val ONBOARDING_BACK_TAG = "onboardingBack"
const val ONBOARDING_START_TAG = "onboardingStart"
const val ONBOARDING_NOTIFICATIONS_SWITCH_TAG = "onboardingNotificationsSwitch"
const val ONBOARDING_DEVICE_BACKUP_SWITCH_TAG = "onboardingDeviceBackupSwitch"
const val ONBOARDING_KEY_BUTTON_TAG = "onboardingKeyButton"

/** Test tag of a page's content, suffixed with the page's name: `onboardingPage-WELCOME`. */
fun onboardingPageTag(page: OnboardingPage): String = "onboardingPage-${page.name}"

@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    onFinished: () -> Unit,
    onOpenImport: () -> Unit,
    replay: Boolean = false,
    onLeave: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val onboardingContent: @Composable (Modifier) -> Unit = { modifier ->
        OnboardingContent(
            modifier = modifier,
            state = state,
            onNext = viewModel::next,
            onBack = viewModel::back,
            onFinish = { viewModel.finish(onFinished) },
            onOpenImport = onOpenImport,
            onNotificationsToggled = viewModel::onNotificationsToggled,
            onDeviceBackupToggled = viewModel::onDeviceBackupToggled,
            onOpenSystemNotificationSettings = viewModel::openSystemNotificationSettings,
            onSaveKey = viewModel::saveKey,
            onUseMuvissKey = viewModel::useMuvissKey,
            onDismissKeyProblem = viewModel::dismissKeyProblem,
            onGenreMutedToggled = viewModel::onGenreMutedToggled,
            onTasteToggled = viewModel::onTasteToggled,
            onMoreServices = viewModel::onMoreServices,
        )
    }
    // The first run is the app's start screen and has no bar. A replay from Settings is a page one level in, so it
    // gets the shared bar, and its close leaves (pops) rather than finishing, which would only pop anyway.
    if (replay) {
        Scaffold(
            // ScreenInsets already pads the NavHost; see MuvissTopBar.
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                MuvissTopBar(
                    title = stringResource(Res.string.onboarding_introduction),
                    onBack = { viewModel.close(onLeave) },
                    navigationIcon = MuvissIcons.Close,
                    navigationLabel = stringResource(Res.string.onboarding_close),
                )
            },
        ) { padding -> onboardingContent(Modifier.padding(padding)) }
    } else {
        onboardingContent(Modifier)
    }
}

/**
 * Stateless so the screenshots render exactly what ships. Skip is on every page but the last,
 * including the first: nothing here is required, and a person who skips keeps whatever they set.
 */
@Composable
internal fun OnboardingContent(
    state: OnboardingUiState,
    modifier: Modifier = Modifier,
    onNext: () -> Unit,
    onBack: () -> Unit,
    onFinish: () -> Unit,
    onOpenImport: () -> Unit,
    onNotificationsToggled: (Boolean) -> Unit,
    onDeviceBackupToggled: (Boolean) -> Unit,
    onOpenSystemNotificationSettings: () -> Unit,
    onSaveKey: (String, () -> Unit) -> Unit,
    onUseMuvissKey: (() -> Unit) -> Unit,
    onDismissKeyProblem: () -> Unit,
    onGenreMutedToggled: (MutedGenreChoice, Boolean) -> Unit = { _, _ -> },
    onTasteToggled: (TasteItem, Boolean) -> Unit = { _, _ -> },
    onMoreServices: () -> Unit = {},
    /**
     * The bottom band the buttons must clear. The introduction has no navigation bar of its own (MuvissApp gives it
     * `NavigationSuiteType.None`), so nothing else insets it. Read here, not inherited: [ScreenInsets] pads only the top
     * and sides, by design. Consumed by [windowInsetsPadding], so an ancestor that already applied it leaves nothing.
     */
    insets: WindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom),
) {
    val page = state.page ?: return
    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(insets)
            .padding(horizontal = MuvissSpacing.xl, vertical = MuvissSpacing.l),
    ) {
        Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (!state.isLast) {
                TextButton(onClick = onFinish, modifier = Modifier.testTag(ONBOARDING_SKIP_TAG)) { Text(stringResource(Res.string.onboarding_skip)) }
            }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).testTag(onboardingPageTag(page)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            PageContent(
                page = page,
                state = state,
                onOpenImport = onOpenImport,
                onNotificationsToggled = onNotificationsToggled,
                onDeviceBackupToggled = onDeviceBackupToggled,
                onOpenSystemNotificationSettings = onOpenSystemNotificationSettings,
                onSaveKey = onSaveKey,
                onUseMuvissKey = onUseMuvissKey,
                onDismissKeyProblem = onDismissKeyProblem,
                onGenreMutedToggled = onGenreMutedToggled,
                onTasteToggled = onTasteToggled,
                onMoreServices = onMoreServices,
            )
        }
        Dots(count = state.pages.size, current = state.index)
        Spacer(Modifier.height(MuvissSpacing.l))
        Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            if (state.isFirst) {
                Box(Modifier.size(1.dp))
            } else {
                TextButton(onClick = onBack, modifier = Modifier.testTag(ONBOARDING_BACK_TAG)) { Text(stringResource(Res.string.onboarding_back)) }
            }
            if (state.isLast) {
                Button(onClick = onFinish, modifier = Modifier.testTag(ONBOARDING_START_TAG)) { Text(stringResource(Res.string.onboarding_start)) }
            } else {
                Button(onClick = onNext, modifier = Modifier.testTag(ONBOARDING_NEXT_TAG)) { Text(stringResource(Res.string.onboarding_next)) }
            }
        }
    }
}

@Composable
private fun PageContent(
    page: OnboardingPage,
    state: OnboardingUiState,
    onOpenImport: () -> Unit,
    onNotificationsToggled: (Boolean) -> Unit,
    onDeviceBackupToggled: (Boolean) -> Unit,
    onOpenSystemNotificationSettings: () -> Unit,
    onSaveKey: (String, () -> Unit) -> Unit,
    onUseMuvissKey: (() -> Unit) -> Unit,
    onDismissKeyProblem: () -> Unit,
    onGenreMutedToggled: (MutedGenreChoice, Boolean) -> Unit,
    onTasteToggled: (TasteItem, Boolean) -> Unit,
    onMoreServices: () -> Unit,
) {
    when (page) {
        OnboardingPage.WELCOME -> Plain(MuvissIcons.Library, Res.string.onboarding_welcome_title, Res.string.onboarding_welcome_body)

        OnboardingPage.LIBRARY -> Plain(MuvissIcons.Check, Res.string.onboarding_library_title, Res.string.onboarding_library_body)

        OnboardingPage.WATCH_NEXT -> Plain(MuvissIcons.WatchNext, Res.string.onboarding_watch_next_title, Res.string.onboarding_watch_next_body) {
            // The widget exists on Android and iOS only; saying so elsewhere would promise a thing that is not there.
            if (platformHasHomeWidgets) PageText(stringResource(Res.string.onboarding_watch_next_widget))
        }

        OnboardingPage.DISCOVER -> Plain(MuvissIcons.Search, Res.string.onboarding_discover_title, Res.string.onboarding_discover_body)

        OnboardingPage.IMPORT -> Plain(MuvissIcons.AddToList, Res.string.onboarding_import_title, Res.string.onboarding_import_body) {
            OutlinedButton(onClick = onOpenImport) { Text(stringResource(Res.string.onboarding_import_action)) }
        }

        OnboardingPage.DEVICE_BACKUP -> Plain(MuvissIcons.Library, Res.string.onboarding_backup_title, Res.string.onboarding_backup_body) {
            // The whole row is the switch, so a screen reader announces its label (#164, as Settings' SwitchRow).
            Row(
                Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .toggleable(value = state.deviceBackupEnabled, role = Role.Switch, onValueChange = onDeviceBackupToggled)
                    .testTag(ONBOARDING_DEVICE_BACKUP_SWITCH_TAG),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(Res.string.onboarding_backup_switch), style = MaterialTheme.typography.bodyLarge)
                Switch(checked = state.deviceBackupEnabled, onCheckedChange = null)
            }
        }

        OnboardingPage.NOTIFICATIONS -> Plain(MuvissIcons.Bell, Res.string.onboarding_notifications_title, Res.string.onboarding_notifications_body) {
            // The whole row is the switch, so a screen reader announces its label (#164, as Settings' SwitchRow).
            Row(
                Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .toggleable(value = state.notificationsEnabled, role = Role.Switch, onValueChange = onNotificationsToggled)
                    .testTag(ONBOARDING_NOTIFICATIONS_SWITCH_TAG),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(Res.string.onboarding_notifications_switch), style = MaterialTheme.typography.bodyLarge)
                Switch(checked = state.notificationsEnabled, onCheckedChange = null)
            }
            if (state.notificationsDenied) {
                PageText(stringResource(Res.string.onboarding_notifications_blocked), error = true)
                TextButton(onClick = onOpenSystemNotificationSettings) { Text(stringResource(Res.string.onboarding_notifications_open_settings)) }
            }
        }

        OnboardingPage.TMDB_KEY -> {
            var open by remember { mutableStateOf(false) }
            Plain(MuvissIcons.Settings, Res.string.onboarding_key_title, Res.string.onboarding_key_body) {
                val own = state.keySource == TmdbDataSource.YOURS
                PageText(stringResource(if (own) Res.string.onboarding_key_yours else Res.string.onboarding_key_muviss))
                OutlinedButton(onClick = { open = true }, modifier = Modifier.testTag(ONBOARDING_KEY_BUTTON_TAG)) {
                    Text(stringResource(if (own) Res.string.onboarding_key_change else Res.string.onboarding_key_use_own))
                }
            }
            if (open) {
                TmdbKeyDialog(
                    title = stringResource(Res.string.onboarding_key_title),
                    usingOwnKey = state.keySource == TmdbDataSource.YOURS,
                    checking = state.keyChecking,
                    problem = state.keyProblem,
                    onSave = { raw -> onSaveKey(raw) { open = false } },
                    onUseMuviss = { onUseMuvissKey { open = false } },
                    onDismiss = {
                        open = false
                        onDismissKeyProblem()
                    },
                )
            }
        }

        OnboardingPage.MUTED_GENRES -> Plain(MuvissIcons.SearchOff, Res.string.onboarding_muted_title, Res.string.onboarding_muted_body) {
            MutedGenreChoice.entries.forEach { choice ->
                MutedGenreRow(choice, muted = choice in state.mutedGenres, posters = state.genrePosters[choice].orEmpty(), onToggle = { onGenreMutedToggled(choice, it) })
            }
            Spacer(Modifier.height(MuvissSpacing.s))
            PageText(stringResource(Res.string.onboarding_muted_more))
        }

        OnboardingPage.TASTE -> Plain(MuvissIcons.Favorite, Res.string.onboarding_taste_title, Res.string.onboarding_taste_body) {
            val formats = TasteChoices.formats.associateWith { formatName(it) }
            val companies = TasteChoices.companies.associateWith { companyName(it) }
            TasteGroup(Res.string.onboarding_taste_formats, TasteChoices.formats, state, onTasteToggled) { formats.getValue(it) }
            // The bundled genres (#807): offline, so the page never waits on TMDB's catalogue.
            val movieGenres = TasteChoices.movieGenres.associateWith { genreName(it) }
            val tvGenres = TasteChoices.tvGenres.associateWith { genreName(it) }
            TasteGroup(Res.string.onboarding_taste_movie_genres, TasteChoices.movieGenres, state, onTasteToggled) { movieGenres.getValue(it) }
            TasteGroup(Res.string.onboarding_taste_tv_genres, TasteChoices.tvGenres, state, onTasteToggled) { tvGenres.getValue(it) }
            // The curated per-region list, then any saved service that list does not offer (#1285), so a legacy choice stays visible.
            TasteGroup(Res.string.onboarding_taste_services, state.services + state.savedServices, state, onTasteToggled) { it.label }
            // TMDB's full catalogue, storefronts included, only when the person asks for it (#1286).
            if (state.moreServicesOpen) {
                TasteGroup(Res.string.onboarding_taste_all_services, state.moreServices, state, onTasteToggled) { it.label }
            } else {
                if (state.moreServicesUnavailable) PageText(stringResource(Res.string.onboarding_taste_more_services_unavailable), error = true)
                TextButton(onClick = onMoreServices, modifier = Modifier.testTag(ONBOARDING_TASTE_MORE_SERVICES_TAG)) {
                    Text(stringResource(Res.string.onboarding_taste_more_services))
                }
            }
            TasteGroup(Res.string.onboarding_taste_company, companies.keys.toList(), state, onTasteToggled) { companies.getValue(it) }
            Spacer(Modifier.height(MuvissSpacing.s))
            PageText(stringResource(Res.string.onboarding_taste_more))
        }

        OnboardingPage.DONE -> Plain(MuvissIcons.CheckCircle, Res.string.onboarding_done_title, Res.string.onboarding_done_body)
    }
}

/** Test tag of one Taste chip, suffixed with the item's id (`KIND:value`): `onboardingTaste-FORMAT:MOVIE`. */
fun onboardingTasteTag(item: TasteItem): String = "onboardingTaste-${item.id}"

/** A labelled group of chips. Each chip is a toggle the person can flip at any time; the page writes it straight away. */
@Composable
private fun TasteGroup(
    header: org.jetbrains.compose.resources.StringResource,
    options: List<TasteItem>,
    state: OnboardingUiState,
    onToggle: (TasteItem, Boolean) -> Unit,
    label: (TasteItem) -> String,
) {
    Text(
        stringResource(header),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = MuvissSpacing.m, bottom = MuvissSpacing.xs),
    )
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xs),
    ) {
        options.forEach { item ->
            val selected = item.id in state.likedTaste
            FilterChip(
                selected = selected,
                // Disabled while its own write is in flight, so a second tap cannot queue a value the first one already set.
                enabled = item.id !in state.tastePending,
                onClick = { onToggle(item, !selected) },
                label = { Text(label(item)) },
                modifier = Modifier.testTag(onboardingTasteTag(item)),
            )
        }
    }
}

/** The formats are stored as keys, so their names are localized here; services carry their own. */
@Composable
private fun formatName(item: TasteItem): String = stringResource(
    when (item.value) {
        "SERIES" -> Res.string.onboarding_taste_format_series
        "LIMITED_SERIES" -> Res.string.onboarding_taste_format_limited
        else -> Res.string.onboarding_taste_format_movie
    },
)

/** The bundled genre's name, keyed by its type and TMDB id (`movie:28`, `tv:10759`), see [genreNames]. */
@Composable
private fun genreName(item: TasteItem): String = stringResource(
    checkNotNull(genreNames[item.value]) { "no name for bundled genre ${item.value}" },
)

/** Each bundled genre's name, keyed by its `<movie|tv>:<tmdb id>` value, the same key a Muted Genre uses. */
private val genreNames: Map<String, org.jetbrains.compose.resources.StringResource> = mapOf(
    "movie:28" to Res.string.onboarding_taste_movie_genre_28,
    "movie:35" to Res.string.onboarding_taste_movie_genre_35,
    "movie:18" to Res.string.onboarding_taste_movie_genre_18,
    "movie:27" to Res.string.onboarding_taste_movie_genre_27,
    "movie:878" to Res.string.onboarding_taste_movie_genre_878,
    "movie:10749" to Res.string.onboarding_taste_movie_genre_10749,
    "movie:53" to Res.string.onboarding_taste_movie_genre_53,
    "movie:16" to Res.string.onboarding_taste_movie_genre_16,
    "movie:99" to Res.string.onboarding_taste_movie_genre_99,
    "movie:9648" to Res.string.onboarding_taste_movie_genre_9648,
    "movie:80" to Res.string.onboarding_taste_movie_genre_80,
    "movie:10751" to Res.string.onboarding_taste_movie_genre_10751,
    "tv:10759" to Res.string.onboarding_taste_tv_genre_10759,
    "tv:35" to Res.string.onboarding_taste_tv_genre_35,
    "tv:18" to Res.string.onboarding_taste_tv_genre_18,
    "tv:80" to Res.string.onboarding_taste_tv_genre_80,
    "tv:9648" to Res.string.onboarding_taste_tv_genre_9648,
    "tv:10765" to Res.string.onboarding_taste_tv_genre_10765,
    "tv:16" to Res.string.onboarding_taste_tv_genre_16,
    "tv:99" to Res.string.onboarding_taste_tv_genre_99,
    "tv:10751" to Res.string.onboarding_taste_tv_genre_10751,
    "tv:10762" to Res.string.onboarding_taste_tv_genre_10762,
    "tv:37" to Res.string.onboarding_taste_tv_genre_37,
    "tv:10768" to Res.string.onboarding_taste_tv_genre_10768,
)

/** The company choices are stored as the Pick Session's enum names, so their labels are localized here. */
@Composable
private fun companyName(item: TasteItem): String = stringResource(
    when (item.value) {
        "PARTNER" -> Res.string.onboarding_taste_company_partner
        "FAMILY" -> Res.string.onboarding_taste_company_family
        else -> Res.string.onboarding_taste_company_alone
    },
)

@Composable
private fun Plain(
    icon: ImageVector,
    title: org.jetbrains.compose.resources.StringResource,
    body: org.jetbrains.compose.resources.StringResource,
    extra: @Composable () -> Unit = {},
) {
    Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(72.dp))
    Spacer(Modifier.height(MuvissSpacing.xl))
    Text(stringResource(title), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
    Spacer(Modifier.height(MuvissSpacing.m))
    PageText(stringResource(body))
    Spacer(Modifier.height(MuvissSpacing.l))
    extra()
}

@Composable
private fun PageText(text: String, error: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodyLarge,
        textAlign = TextAlign.Center,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = MuvissSpacing.s),
    )
}

@Composable
private fun Dots(count: Int, current: Int) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        repeat(count) { i ->
            Box(
                Modifier
                    .padding(horizontal = 4.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (i == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

/** Test tag of one genre's switch on the Muted Genres page, suffixed with the choice's name. */
fun mutedGenreSwitchTag(choice: MutedGenreChoice): String = "onboardingMuted-${choice.name}"

/**
 * One genre: a switch, a plain-words name, the shows it would hide (always, from the string table),
 * and a strip of real posters when the network supplied them. The whole row is the switch, so it is
 * announced with its name.
 */
@Composable
private fun MutedGenreRow(choice: MutedGenreChoice, muted: Boolean, posters: List<String>, onToggle: (Boolean) -> Unit) {
    val name = stringResource(choice.nameRes())
    Column(
        Modifier
            .fillMaxWidth()
            .toggleable(value = muted, role = Role.Switch, onValueChange = onToggle)
            .padding(vertical = MuvissSpacing.s)
            .testTag(mutedGenreSwitchTag(choice)),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = MuvissSpacing.s)) {
                Text(name, style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(choice.examplesRes()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = muted, onCheckedChange = null)
        }
        if (posters.isNotEmpty()) {
            Row(Modifier.padding(top = MuvissSpacing.xs), horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.xs)) {
                posters.take(POSTERS_PER_GENRE).forEach { url ->
                    PosterImage(url = url, title = name, size = PosterSize.Thumbnail, modifier = Modifier.height(64.dp).aspectRatio(2f / 3f).clip(MaterialTheme.shapes.small))
                }
            }
        }
    }
}

private const val POSTERS_PER_GENRE = 3

private fun MutedGenreChoice.nameRes(): org.jetbrains.compose.resources.StringResource = when (this) {
    MutedGenreChoice.TALK -> Res.string.onboarding_muted_talk
    MutedGenreChoice.NEWS -> Res.string.onboarding_muted_news
    MutedGenreChoice.REALITY -> Res.string.onboarding_muted_reality
    MutedGenreChoice.SOAP -> Res.string.onboarding_muted_soap
}

private fun MutedGenreChoice.examplesRes(): org.jetbrains.compose.resources.StringResource = when (this) {
    MutedGenreChoice.TALK -> Res.string.onboarding_muted_talk_examples
    MutedGenreChoice.NEWS -> Res.string.onboarding_muted_news_examples
    MutedGenreChoice.REALITY -> Res.string.onboarding_muted_reality_examples
    MutedGenreChoice.SOAP -> Res.string.onboarding_muted_soap_examples
}
