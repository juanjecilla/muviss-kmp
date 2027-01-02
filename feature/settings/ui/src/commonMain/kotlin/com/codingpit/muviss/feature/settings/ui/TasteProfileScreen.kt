package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.component.MuvissTopBar
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_company_alone
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_company_family
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_company_partner
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_format_limited
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_format_movie
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_format_series
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_genres_offline
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_genres_retry
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_more_services
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_muted_hint
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_profile_body
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_profile_title
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_section_company
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_section_formats
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_section_genres_movies
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_section_genres_tv
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_section_languages
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_section_more_services
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_section_services
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

const val TASTE_PROFILE_LIST_TAG = "tasteProfileList"
const val TASTE_GENRES_RETRY_TAG = "tasteGenresRetry"
const val TASTE_MORE_SERVICES_TAG = "tasteMoreServices"

/** Test tag of one chip, `tasteOption-<KIND>-<value>`, so a test can find and tap a specific item. */
fun tasteOptionTag(option: TasteOption): String = "tasteOption-${option.item.id}"

@Composable
fun TasteProfileScreen(viewModel: TasteProfileViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    TasteProfilePage(
        state = state,
        onToggle = viewModel::onToggle,
        onRetryGenres = viewModel::retryGenres,
        onBack = onBack,
        onMoreServices = viewModel::onMoreServices,
    )
}

/**
 * The screen with its top bar. Its own function so the golden frames what ships, bar included. The title lives in the
 * bar, so the list opens on the body text.
 */
@Composable
fun TasteProfilePage(
    state: TasteProfileUiState,
    onToggle: (TasteOption) -> Unit,
    onRetryGenres: () -> Unit,
    onBack: () -> Unit,
    onMoreServices: () -> Unit = {},
) {
    Scaffold(
        // ScreenInsets already pads the NavHost; see MuvissTopBar.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { MuvissTopBar(title = stringResource(Res.string.taste_profile_title), onBack = onBack) },
    ) { padding ->
        TasteProfileContent(state, onToggle, onRetryGenres, onMoreServices, Modifier.padding(padding))
    }
}

/** Stateless so screenshots and tests render exactly what ships. */
@Composable
fun TasteProfileContent(
    state: TasteProfileUiState,
    onToggle: (TasteOption) -> Unit,
    onRetryGenres: () -> Unit = {},
    onMoreServices: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (state.loading) {
        Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(Modifier.padding(top = MuvissSpacing.xxl))
        }
        return
    }
    LazyColumn(
        modifier.fillMaxSize().padding(horizontal = MuvissSpacing.l).testTag(TASTE_PROFILE_LIST_TAG),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.xs),
    ) {
        item {
            Text(stringResource(Res.string.taste_profile_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = MuvissSpacing.l))
        }
        chipSection(Res.string.taste_section_genres_movies, state.movieGenres, onToggle)
        chipSection(Res.string.taste_section_genres_tv, state.tvGenres, onToggle)
        if (state.genresFailed) {
            item {
                Column {
                    Text(stringResource(Res.string.taste_genres_offline), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = onRetryGenres, modifier = Modifier.testTag(TASTE_GENRES_RETRY_TAG)) {
                        Text(stringResource(Res.string.taste_genres_retry))
                    }
                }
            }
        }
        if (state.movieGenres.any { it.muted } || state.tvGenres.any { it.muted }) {
            item { Text(stringResource(Res.string.taste_muted_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        chipSection(Res.string.taste_section_formats, state.formats, onToggle)
        chipSection(Res.string.taste_section_services, state.services, onToggle)
        if (state.moreServices.isNotEmpty()) {
            if (state.moreServicesOpen) {
                chipSection(Res.string.taste_section_more_services, state.moreServices, onToggle)
            } else {
                item {
                    TextButton(onClick = onMoreServices, modifier = Modifier.testTag(TASTE_MORE_SERVICES_TAG)) {
                        Text(stringResource(Res.string.taste_more_services))
                    }
                }
            }
        }
        chipSection(Res.string.taste_section_languages, state.languages, onToggle)
        chipSection(Res.string.taste_section_company, state.companies, onToggle)
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.chipSection(
    header: StringResource,
    options: List<TasteOption>,
    onToggle: (TasteOption) -> Unit,
) {
    if (options.isEmpty()) return
    item {
        Text(
            stringResource(header),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = MuvissSpacing.m),
        )
    }
    item {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
            options.forEach { option -> TasteChip(option, onToggle) }
        }
    }
}

@Composable
private fun TasteChip(option: TasteOption, onToggle: (TasteOption) -> Unit) {
    // Genres, services and languages carry their own name; only the keyed kinds need a localized one.
    val label = keyedName(option)?.let { stringResource(it) } ?: option.item.label
    FilterChip(
        selected = option.liked,
        // A muted genre is disabled, not hidden: the person can see why it is not on offer (ADR 0031).
        // It never reads as liked: ObserveTasteProfileUseCase drops a like on a muted genre.
        enabled = !option.muted,
        onClick = { onToggle(option) },
        label = { Text(label) },
        modifier = Modifier.testTag(tasteOptionTag(option)),
    )
}

/** The localized name of a format or company, which are stored as keys. Null for every other kind, which show their own label. */
private fun keyedName(option: TasteOption): StringResource? = when (option.item.kind) {
    TasteKind.FORMAT -> when (option.item.value) {
        "SERIES" -> Res.string.taste_format_series
        "LIMITED_SERIES" -> Res.string.taste_format_limited
        else -> Res.string.taste_format_movie
    }

    TasteKind.COMPANY -> when (option.item.value) {
        "PARTNER" -> Res.string.taste_company_partner
        "FAMILY" -> Res.string.taste_company_family
        else -> Res.string.taste_company_alone
    }

    TasteKind.GENRE, TasteKind.SERVICE, TasteKind.LANGUAGE -> null
}
