package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.component.MuvissTopBar
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.text.resolve
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.nextpick.api.ResultMode
import com.codingpit.muviss.feature.nextpick.api.SessionLength
import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.length_none
import com.codingpit.muviss.feature.settings.ui.generated.resources.length_quick
import com.codingpit.muviss.feature.settings.ui.generated.resources.length_standard
import com.codingpit.muviss.feature.settings.ui.generated.resources.muted_genres_count
import com.codingpit.muviss.feature.settings.ui.generated.resources.muted_genres_in_search
import com.codingpit.muviss.feature.settings.ui.generated.resources.muted_genres_in_search_body
import com.codingpit.muviss.feature.settings.ui.generated.resources.muted_genres_title
import com.codingpit.muviss.feature.settings.ui.generated.resources.next_pick_length
import com.codingpit.muviss.feature.settings.ui.generated.resources.next_pick_prompt
import com.codingpit.muviss.feature.settings.ui.generated.resources.next_pick_prompt_body
import com.codingpit.muviss.feature.settings.ui.generated.resources.next_pick_result
import com.codingpit.muviss.feature.settings.ui.generated.resources.personalization_title
import com.codingpit.muviss.feature.settings.ui.generated.resources.result_deck
import com.codingpit.muviss.feature.settings.ui.generated.resources.result_one
import com.codingpit.muviss.feature.settings.ui.generated.resources.result_top
import com.codingpit.muviss.feature.settings.ui.generated.resources.section_next_pick
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_profile_row_hint
import com.codingpit.muviss.feature.settings.ui.generated.resources.taste_profile_title
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun PersonalizationScreen(
    viewModel: PersonalizationViewModel,
    nextPick: NextPickSettingsViewModel,
    onBack: () -> Unit,
    onOpenMutedGenres: () -> Unit,
    onOpenTasteProfile: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val nextPickState by nextPick.state.collectAsStateWithLifecycle()
    Scaffold(
        // ScreenInsets already pads the NavHost; see MuvissTopBar.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { MuvissTopBar(title = stringResource(Res.string.personalization_title), onBack = onBack) },
    ) { padding ->
        val error = state.error
        // Settings that failed to load are defaults, not the person's choices, so the error replaces the rows (#73).
        if (state.loading || error != null) {
            Column(Modifier.padding(padding).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (error != null) {
                    ErrorState(error.resolve(), onRetry = viewModel::retry)
                } else {
                    CircularProgressIndicator(Modifier.padding(top = MuvissSpacing.xxl))
                }
            }
            return@Scaffold
        }
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(MuvissSpacing.l)
                .padding(bottom = MuvissSpacing.bottomContent),
            verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
        ) {
            SubmenuRow(
                icon = MuvissIcons.SearchOff,
                label = stringResource(Res.string.muted_genres_title),
                description = pluralStringResource(Res.plurals.muted_genres_count, state.mutedGenreCount, state.mutedGenreCount),
                onClick = onOpenMutedGenres,
            )
            RowDivider()
            SwitchRow(
                label = stringResource(Res.string.muted_genres_in_search),
                description = stringResource(Res.string.muted_genres_in_search_body),
                checked = state.mutedGenresInSearch,
                onToggle = viewModel::onMutedGenresInSearchToggled,
            )

            // "Your taste" sits with these: it is what the What's next? suggestions read (#541).
            SectionOverline(stringResource(Res.string.section_next_pick), topPadding = true)
            SwitchRow(
                label = stringResource(Res.string.next_pick_prompt),
                description = stringResource(Res.string.next_pick_prompt_body),
                checked = nextPickState.completionPromptEnabled,
                onToggle = nextPick::onCompletionPromptToggled,
                modifier = Modifier.testTag(NEXT_PICK_PROMPT_TAG),
            )
            RowDivider()
            PickerRow(
                label = stringResource(Res.string.next_pick_length),
                value = nextPickState.sessionLength.label(),
                options = SessionLength.entries.map { it.name to it.label() },
                selectedCode = nextPickState.sessionLength.name,
                onSelect = { name -> nextPick.onSessionLengthSelected(SessionLength.fromStored(name)) },
            )
            RowDivider()
            PickerRow(
                label = stringResource(Res.string.next_pick_result),
                value = nextPickState.resultMode.label(),
                options = ResultMode.entries.map { it.name to it.label() },
                selectedCode = nextPickState.resultMode.name,
                onSelect = { name -> nextPick.onResultModeSelected(ResultMode.fromStored(name)) },
            )
            RowDivider()
            SubmenuRow(
                icon = MuvissIcons.Favorite,
                label = stringResource(Res.string.taste_profile_title),
                description = stringResource(Res.string.taste_profile_row_hint),
                onClick = onOpenTasteProfile,
                modifier = Modifier.testTag(TASTE_PROFILE_ROW_TAG),
            )
        }
    }
}

@Composable
private fun RowDivider() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

@Composable
private fun SessionLength.label(): String = stringResource(
    when (this) {
        SessionLength.QUICK -> Res.string.length_quick
        SessionLength.STANDARD -> Res.string.length_standard
        SessionLength.NONE -> Res.string.length_none
    },
)

@Composable
private fun ResultMode.label(): String = stringResource(
    when (this) {
        ResultMode.ONE_PICK -> Res.string.result_one
        ResultMode.TOP_PICKS -> Res.string.result_top
        ResultMode.DECK -> Res.string.result_deck
    },
)

internal const val NEXT_PICK_PROMPT_TAG = "nextPickPrompt"
internal const val TASTE_PROFILE_ROW_TAG = "tasteProfileRow"
