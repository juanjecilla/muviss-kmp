@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.triage.ui

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.models.MetadataError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * A failed deck load, and a failed commit, both render the mapped copy on
 * Triage, and the raw exception text never reaches a node. Mirrors
 * [SearchScreenErrorCopyTest]'s shape (`feature/search/ui`); covers both
 * failure paths `TriageViewModelTest` already pins at the view-model level
 * ("load and commit").
 */
class TriageScreenErrorCopyTest {

    private val filmA = movie("1")

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    // --- load failure: rendered through ErrorState ---

    @Test
    fun a_load_time_metadata_error_shows_its_mapped_copy() = runComposeUiTest {
        val harness = TriageHarness(movies = listOf(filmA))
        harness.source.failure = MetadataError.RateLimited(retryAfterSeconds = 30)

        setContent { MuvissTheme { TriageScreen(harness.viewModel(), onBack = {}, onOpenSkipped = {}, onOpenSnoozed = {}, onOpenDetail = {}) } }
        waitForIdle()

        onNodeWithText(MetadataError.RateLimited().userMessage).assertExists()
        onNodeWithText("Retry").assertExists()
    }

    @Test
    fun a_load_time_raw_exception_shows_generic_copy_and_never_its_message() = runComposeUiTest {
        val harness = TriageHarness(movies = listOf(filmA))
        harness.source.failure = IllegalStateException("Unable to resolve host api.themoviedb.org?api_key=SECRET")

        setContent { MuvissTheme { TriageScreen(harness.viewModel(), onBack = {}, onOpenSkipped = {}, onOpenSnoozed = {}, onOpenDetail = {}) } }
        waitForIdle()

        onNodeWithText("Couldn't load more titles.").assertExists()
        onNodeWithText("SECRET", substring = true).assertDoesNotExist()
        onNodeWithText("themoviedb", substring = true).assertDoesNotExist()
    }

    // --- commit failure: rendered as a snackbar ---

    @Test
    fun a_commit_time_metadata_error_shows_its_mapped_copy_in_the_snackbar() = runComposeUiTest {
        val harness = TriageHarness(movies = listOf(filmA))
        harness.details.failure = MetadataError.Offline()

        setContent { MuvissTheme { TriageScreen(harness.viewModel(), onBack = {}, onOpenSkipped = {}, onOpenSnoozed = {}, onOpenDetail = {}) } }
        waitForIdle()

        // "Later" commits filmA's decision; the details fetch behind it is
        // what fails.
        onNodeWithText("Later").performClick()
        waitForIdle()

        // #159: the failure replaces the optimistic Undo snackbar at once,
        // rather than queueing behind its timeout.
        onNodeWithText(MetadataError.Offline().userMessage, substring = true).assertExists()
        onNodeWithText("Undo").assertDoesNotExist()
    }

    @Test
    fun the_failed_commit_snackbar_times_out_instead_of_sitting_over_the_buttons() = runComposeUiTest {
        val harness = TriageHarness(movies = listOf(filmA))
        harness.details.failure = MetadataError.Offline()

        setContent { MuvissTheme { TriageScreen(harness.viewModel(), onBack = {}, onOpenSkipped = {}, onOpenSnoozed = {}, onOpenDetail = {}) } }
        waitForIdle()

        // An action label makes Material3 default to Indefinite. Without an
        // explicit duration this failure would never leave the screen, and it
        // would sit over the verdict buttons until tapped.
        mainClock.autoAdvance = false
        onNodeWithText("Later").performClick()
        waitForIdle()
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        onNodeWithText(MetadataError.Offline().userMessage, substring = true).assertExists()

        mainClock.advanceTimeBy(15_000)
        waitForIdle()
        onNodeWithText(MetadataError.Offline().userMessage, substring = true).assertDoesNotExist()
    }

    @Test
    fun a_commit_time_raw_exception_shows_generic_copy_and_never_its_message() = runComposeUiTest {
        val harness = TriageHarness(movies = listOf(filmA))
        harness.details.failure = IllegalStateException("Unable to resolve host api.themoviedb.org?api_key=SECRET")

        setContent { MuvissTheme { TriageScreen(harness.viewModel(), onBack = {}, onOpenSkipped = {}, onOpenSnoozed = {}, onOpenDetail = {}) } }
        waitForIdle()

        onNodeWithText("Later").performClick()
        waitForIdle()

        // The failure reaches the snackbar through a queued coroutine (v2 StandardTestDispatcher), so wait for it.
        waitUntilAtLeastOneExists(hasText("Couldn't save that one.", substring = true))
        onNodeWithText("Couldn't save that one.", substring = true).assertExists()
        onNodeWithText("SECRET", substring = true).assertDoesNotExist()
        onNodeWithText("themoviedb", substring = true).assertDoesNotExist()
    }
}
