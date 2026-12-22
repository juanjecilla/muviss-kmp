package com.codingpit.muviss.core.designsystem.layout

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The system navigation bar's bottom height, as the app root measures it (`MuvissApp` provides it).
 *
 * A modal sheet is its own window, and on a Samsung phone with three-button navigation that window's content was laid
 * out under the navigation bar: the last options sat behind it (#1219 review, S10). The root's window does report the
 * bar, so the root reads it once and the sheets read the value rather than their own window's insets. Zero everywhere
 * the bar is not a bottom inset (desktop, web, iOS), which is what those sheets had before.
 */
val LocalNavigationBarBottomInset = compositionLocalOf { 0.dp }

/** The navigation bar's bottom height as the composable's own window reports it, for the root to provide. */
@Composable
fun navigationBarBottomHeight(): Dp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

/**
 * Every modal bottom sheet in the app. Use this, not `ModalBottomSheet`: the sheet's content is padded above the system
 * navigation bar, read from the app root (see [LocalNavigationBarBottomInset]), so no option is drawn under the bar.
 * Everything else is Material's default: the top and sides come from the sheet's own window.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MuvissModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Opens at the sheet's full height instead of Material's half-screen partial state. A list that must scroll inside the
     * sheet needs this: at half height its content runs past the visible sheet (#1219 review, S10). Sheets that size to
     * their content keep the partial state.
     */
    skipPartiallyExpanded: Boolean = false,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = skipPartiallyExpanded),
    content: @Composable ColumnScope.() -> Unit,
) {
    val navigationBarBottom = with(LocalDensity.current) { LocalNavigationBarBottomInset.current.roundToPx() }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        contentWindowInsets = {
            WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                .union(WindowInsets(bottom = navigationBarBottom))
        },
        content = content,
    )
}
