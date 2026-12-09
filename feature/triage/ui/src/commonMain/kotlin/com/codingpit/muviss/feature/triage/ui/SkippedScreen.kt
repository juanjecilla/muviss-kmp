package com.codingpit.muviss.feature.triage.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.component.EmptyState
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.component.MuvissTopBar
import com.codingpit.muviss.core.designsystem.component.PosterImage
import com.codingpit.muviss.core.designsystem.component.PosterSize
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.triage.ui.generated.resources.Res
import com.codingpit.muviss.feature.triage.ui.generated.resources.action_back
import com.codingpit.muviss.feature.triage.ui.generated.resources.nothing_skipped
import com.codingpit.muviss.feature.triage.ui.generated.resources.nothing_skipped_body
import com.codingpit.muviss.feature.triage.ui.generated.resources.restore
import com.codingpit.muviss.feature.triage.ui.generated.resources.skipped
import com.codingpit.muviss.models.MediaId
import org.jetbrains.compose.resources.stringResource

@Composable
fun SkippedScreen(
    viewModel: SkippedViewModel,
    onBack: () -> Unit,
    onOpenDetail: (MediaId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Scaffold(
        modifier = modifier,
        // ScreenInsets already pads the NavHost; see MuvissTopBar.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { MuvissTopBar(title = stringResource(Res.string.skipped), onBack = onBack) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            when {
                state.loading -> CircularProgressIndicator(Modifier.padding(MuvissSpacing.xl))

                state.error != null -> ErrorState(state.error!!, onRetry = viewModel::retry)

                state.titles.isEmpty() -> EmptyState(
                    icon = MuvissIcons.Skip,
                    title = stringResource(Res.string.nothing_skipped),
                    body = stringResource(Res.string.nothing_skipped_body),
                )

                else -> LazyColumn {
                    items(state.titles, key = { it.mediaId.toString() }) { skipped ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            // The row opens the title; Restore stays its own
                            // target, so a mis-tap reviews rather than un-skips.
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenDetail(skipped.mediaId) }
                                .padding(horizontal = MuvissSpacing.l, vertical = MuvissSpacing.s),
                        ) {
                            PosterImage(
                                url = skipped.posterUrl,
                                title = skipped.title,
                                modifier = Modifier.width(POSTER_WIDTH).height(POSTER_HEIGHT),
                                size = PosterSize.Thumbnail,
                            )
                            Text(
                                text = skipped.title,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(horizontal = MuvissSpacing.m),
                            )
                            TextButton(onClick = { viewModel.onRestore(skipped.mediaId) }) { Text(stringResource(Res.string.restore)) }
                        }
                    }
                }
            }
        }
    }
}

private val POSTER_WIDTH = 48.dp
private val POSTER_HEIGHT = 72.dp
