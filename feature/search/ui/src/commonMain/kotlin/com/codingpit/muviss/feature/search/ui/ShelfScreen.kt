package com.codingpit.muviss.feature.search.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.component.EmptyState
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.component.PosterCard
import com.codingpit.muviss.core.designsystem.component.posterGridCells
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.action_back
import com.codingpit.muviss.feature.search.ui.generated.resources.shelf_empty_body
import com.codingpit.muviss.feature.search.ui.generated.resources.shelf_empty_title
import com.codingpit.muviss.models.MediaId
import org.jetbrains.compose.resources.stringResource

internal const val SHELF_GRID_TAG = "shelfGrid"

/** Titles from the end at which the next page is asked for. */
private const val LOAD_MORE_THRESHOLD = 6

private const val HEADER_KEY = "header"

private val ShelfUiState.hasNothing get() = items.isEmpty() && !loading && error == null

/** Every title of one Lineup shelf (EPIC 54). */
@Composable
fun ShelfScreen(viewModel: ShelfViewModel, onBack: () -> Unit, onOpenDetail: (MediaId) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    TitleGridPage(state, EmptyCopy(stringResource(Res.string.shelf_empty_title), stringResource(Res.string.shelf_empty_body)), onBack, viewModel::loadMore, viewModel::retry, onOpenDetail)
}

/** What a page says when it has no titles. */
internal class EmptyCopy(val title: String, val body: String)

/** A named, paged grid of posters: a shelf's page, or a studio's with the [note] that says what it lists. */
@Composable
internal fun TitleGridPage(
    state: ShelfUiState,
    empty: EmptyCopy,
    onBack: () -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenDetail: (MediaId) -> Unit,
    note: String? = null,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = MuvissSpacing.l)) {
        Row(Modifier.fillMaxWidth().padding(vertical = MuvissSpacing.s), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(MuvissIcons.Back, contentDescription = stringResource(Res.string.action_back)) }
            Text(state.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = MuvissSpacing.s).semantics { heading() })
        }
        val error = state.error
        // With titles, the note is the grid's first item, so it scrolls with them; without, it sits above the message.
        val noteHeader: (@Composable () -> Unit)? = if (note == null) {
            null
        } else {
            { NoteLine(note) }
        }
        if (state.items.isEmpty()) note?.let { NoteLine(it) }
        when {
            state.items.isNotEmpty() -> ShelfGrid(state, onLoadMore, onRetry, onOpenDetail, header = noteHeader)
            state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { ErrorState(error, onRetry) }
            else -> EmptyState(MuvissIcons.SearchOff, empty.title, empty.body)
        }
    }
}

@Composable
private fun NoteLine(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = MuvissSpacing.m))
}

@Composable
internal fun ShelfGrid(
    state: ShelfUiState,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenDetail: (MediaId) -> Unit,
    /** Sits above the titles and scrolls with them. */
    header: (@Composable () -> Unit)? = null,
    /** Shown once there is nothing to list. */
    empty: (@Composable () -> Unit)? = null,
) {
    val grid = rememberLazyGridState()
    LaunchedEffect(grid) {
        // The total is read too: a page too short to fill the screen moves nothing, and must still ask for the next.
        // And the key: under a header, the spinner and a page of one title are the same index and total.
        snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull().let { Triple(it?.index ?: -1, it?.key, grid.layoutInfo.totalItemsCount) } }
            .collect { (last, _, total) -> if (total > 0 && last >= total - LOAD_MORE_THRESHOLD) onLoadMore() }
    }
    LazyVerticalGrid(
        state = grid,
        columns = posterGridCells(),
        horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.m),
        contentPadding = PaddingValues(bottom = MuvissSpacing.bottomContent),
        modifier = Modifier.fillMaxSize().testTag(SHELF_GRID_TAG),
    ) {
        header?.let { item(key = HEADER_KEY, span = { GridItemSpan(maxLineSpan) }) { it() } }
        items(state.items, key = { it.id.toString() }) { item ->
            PosterCard(title = item.title, posterUrl = item.posterUrl, onClick = { onOpenDetail(item.id) })
        }
        state.error?.let { error -> item(span = { GridItemSpan(maxLineSpan) }) { ErrorState(error, onRetry) } }
        if (state.loading) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(vertical = MuvissSpacing.m), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        }
        if (empty != null && state.hasNothing) item(span = { GridItemSpan(maxLineSpan) }) { empty() }
    }
}
