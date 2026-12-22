@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.MediaId
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * When a tick is disabled because the show's details could not load, the notice says what is wrong and what to do,
 * and offers a retry (ADR 0037).
 */
class EpisodeLogNoticeTest {

    private val episodeId = EpisodeId(MediaId.tmdbTv("1399"), 3, 9)
    private val details = EpisodeDetails(episodeId, "The Rains of Castamere", 3, 9, airDateEpochDay = -3650L)

    @Test
    fun an_unloaded_show_explains_the_connection_is_needed_and_offers_a_retry() = runComposeUiTest {
        var retried = 0
        setContent { Body(canLog = false, libraryOffline = true, onRetry = { retried++ }) }

        onAllNodesWithText("Could not load the show's details. Connect to the internet, then try again.").assertCountEquals(1)
        onNodeWithText("Mark watched").assertIsNotEnabled()
        // Below the fold of the test window, so the click is sent as the semantics action, not a touch gesture.
        onNodeWithText("Retry").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, retried, "the retry button asks the view model to load the show again")
    }

    @Test
    fun an_unloaded_show_that_failed_for_another_reason_offers_a_retry_without_the_connection_advice() = runComposeUiTest {
        var retried = 0
        setContent { Body(canLog = false, libraryOffline = false, onRetry = { retried++ }) }

        onAllNodesWithText("Could not load the show's details. Try again.").assertCountEquals(1)
        onNodeWithText("Connect to the internet", substring = true).assertDoesNotExist()
        onNodeWithText("Mark watched").assertIsNotEnabled()
        onNodeWithText("Retry").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, retried, "the retry button asks the view model to load the show again")
    }

    @Test
    fun a_loadable_show_shows_no_notice_and_no_retry() = runComposeUiTest {
        setContent { Body(canLog = true, onRetry = {}) }

        onNodeWithText("Could not load the show's details. Connect to the internet, then try again.").assertDoesNotExist()
        onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun a_show_not_yet_known_disables_the_tick_without_a_notice() = runComposeUiTest {
        setContent { Body(canLog = null, onRetry = {}) }

        onNodeWithText("Mark watched").assertIsNotEnabled()
        onNodeWithText("Could not load the show's details. Connect to the internet, then try again.").assertDoesNotExist()
        onNodeWithText("Retry").assertDoesNotExist()
    }

    @Composable
    private fun Body(canLog: Boolean?, libraryOffline: Boolean = false, onRetry: () -> Unit) {
        MuvissTheme(darkTheme = false) {
            // Tall enough that the notice and its button sit inside the test window, not under the fold.
            Box(Modifier.requiredSize(width = 400.dp, height = 2000.dp)) {
                EpisodeBody(
                    details = details,
                    // A loaded episode that has aired: the watch controls are shown, and canLog decides whether they are enabled.
                    state = EpisodeDetailUiState(
                        loading = false,
                        details = details,
                        aired = true,
                        canLog = canLog,
                        libraryOffline = libraryOffline,
                    ),
                    onWatchedAgain = {},
                    onUndoLatest = {},
                    onClearHistory = {},
                    onOpenImage = { _: ImageKind, _: String -> },
                    onOpenPerson = null,
                    onRetryLibrary = onRetry,
                )
            }
        }
    }
}
