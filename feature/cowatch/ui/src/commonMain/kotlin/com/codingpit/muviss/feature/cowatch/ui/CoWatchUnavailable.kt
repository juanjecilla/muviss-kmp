package com.codingpit.muviss.feature.cowatch.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.codingpit.muviss.core.designsystem.component.EmptyState
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.feature.cowatch.api.CoWatchAvailability
import com.codingpit.muviss.feature.cowatch.ui.generated.resources.Res
import com.codingpit.muviss.feature.cowatch.ui.generated.resources.unavailable_choice_body
import com.codingpit.muviss.feature.cowatch.ui.generated.resources.unavailable_choice_title
import com.codingpit.muviss.feature.cowatch.ui.generated.resources.unavailable_not_ready_body
import com.codingpit.muviss.feature.cowatch.ui.generated.resources.unavailable_not_ready_title
import org.jetbrains.compose.resources.stringResource

/** Shows [content] while co-watch is available, and otherwise why it is not. Nothing until [availability] is known. */
@Composable
internal fun WhenCoWatchAvailable(availability: CoWatchAvailability?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val (title, body) = when (availability) {
        null -> return
        CoWatchAvailability.AVAILABLE -> return content()
        CoWatchAvailability.ACCOUNT_CHOICE_PENDING -> Res.string.unavailable_choice_title to Res.string.unavailable_choice_body
        CoWatchAvailability.NOT_READY -> Res.string.unavailable_not_ready_title to Res.string.unavailable_not_ready_body
    }
    EmptyState(
        icon = MuvissIcons.Account,
        title = stringResource(title),
        body = stringResource(body),
        modifier = modifier.testTag(COWATCH_UNAVAILABLE_TAG),
    )
}

/** Identifies the message shown while co-watch is not available, for tests. */
const val COWATCH_UNAVAILABLE_TAG = "cowatch-unavailable"
