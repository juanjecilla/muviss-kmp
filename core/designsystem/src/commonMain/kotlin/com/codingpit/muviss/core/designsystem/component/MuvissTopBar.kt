package com.codingpit.muviss.core.designsystem.component

import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.codingpit.muviss.core.designsystem.generated.resources.Res
import com.codingpit.muviss.core.designsystem.generated.resources.action_back
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import org.jetbrains.compose.resources.stringResource

/**
 * The top bar every screen one level into the app shares: a heading [title], a navigation button that calls [onBack],
 * and optional [actions] on the trailing edge. Use it inside a `Scaffold`'s `topBar`.
 *
 * - The title is a heading, so a screen reader can jump to it. It may wrap to two lines rather than truncate on a
 *   narrow phone with actions beside it (a localized title, #984).
 * - [navigationIcon] and [navigationLabel] default to a back arrow named "Back". A screen whose navigation is closing
 *   something rather than stepping back passes [MuvissIcons.Close] and its own label.
 * - The bar takes no window insets of its own. The app shell's `ScreenInsets` already pads the status bar and the
 *   display cutout for every route, so the bar would otherwise pad the same band twice. Call sites give their
 *   `Scaffold` `contentWindowInsets = WindowInsets(0)` for the same reason.
 * - System back is not intercepted here. A sheet or dialog that is open closes first, because it handles back itself.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MuvissTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    navigationIcon: ImageVector = MuvissIcons.Back,
    navigationLabel: String = stringResource(Res.string.action_back),
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
        },
        modifier = modifier,
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(navigationIcon, contentDescription = navigationLabel)
            }
        },
        actions = actions,
        windowInsets = WindowInsets(0, 0, 0, 0),
    )
}
