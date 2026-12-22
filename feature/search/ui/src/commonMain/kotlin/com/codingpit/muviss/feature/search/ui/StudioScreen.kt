package com.codingpit.muviss.feature.search.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.genre_empty_title
import com.codingpit.muviss.feature.search.ui.generated.resources.studio_empty_body
import com.codingpit.muviss.feature.search.ui.generated.resources.studio_note_company
import com.codingpit.muviss.feature.search.ui.generated.resources.studio_note_network
import com.codingpit.muviss.models.MediaId
import org.jetbrains.compose.resources.stringResource

/** The films of a series (#1133), in release order. */
@Composable
fun FilmSeriesScreen(viewModel: NamedTitlesViewModel, onBack: () -> Unit, onOpenDetail: (MediaId) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    TitleGridPage(
        state,
        empty = EmptyCopy(stringResource(Res.string.genre_empty_title), stringResource(Res.string.studio_empty_body)),
        onBack = onBack,
        onLoadMore = viewModel::loadMore,
        onRetry = viewModel::retry,
        onOpenDetail = onOpenDetail,
    )
}

/** One production company's or TV network's titles (#1139), by name: no logo. */
@Composable
fun StudioScreen(viewModel: NamedTitlesViewModel, isNetwork: Boolean, onBack: () -> Unit, onOpenDetail: (MediaId) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    TitleGridPage(
        state,
        empty = EmptyCopy(stringResource(Res.string.genre_empty_title), stringResource(Res.string.studio_empty_body)),
        onBack = onBack,
        onLoadMore = viewModel::loadMore,
        onRetry = viewModel::retry,
        onOpenDetail = onOpenDetail,
        note = stringResource(if (isNetwork) Res.string.studio_note_network else Res.string.studio_note_company),
    )
}
