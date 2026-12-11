package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeLinks
import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.update_available
import com.codingpit.muviss.feature.settings.ui.generated.resources.update_banner_dismiss
import com.codingpit.muviss.feature.settings.ui.generated.resources.update_banner_open
import org.jetbrains.compose.resources.stringResource

/** Test tag of the app-wide update banner (#1348). */
const val UPDATE_BANNER_TAG = "updateBanner"

/**
 * The desktop update banner (#1348): one line at the top of the app saying a newer version exists, with a link to its
 * release page and a dismiss. Drawn only where the app shell composes it, which is only where the platform checks.
 */
@Composable
fun UpdateBanner(viewModel: UpdateBannerViewModel) {
    val version by viewModel.version.collectAsState()
    val uriHandler = LocalUriHandler.current
    val current = version ?: return
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(UPDATE_BANNER_TAG),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(Res.string.update_available, current),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { uriHandler.openUri(UpdateNoticeLinks.releasePage(current)) }) {
            Text(stringResource(Res.string.update_banner_open), style = MaterialTheme.typography.labelLarge)
        }
        IconButton(onClick = viewModel::dismiss, modifier = Modifier.size(40.dp)) {
            Icon(
                MuvissIcons.Close,
                contentDescription = stringResource(Res.string.update_banner_dismiss),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}
