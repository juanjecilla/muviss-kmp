@file:OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.cowatch.api.CoWatchAvailability
import com.codingpit.muviss.feature.cowatch.api.CoWatchUnavailableException
import com.codingpit.muviss.feature.cowatch.api.Shortlist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Both co-watch screens say why they are off instead of offering anything, and return by themselves. */
class CoWatchUnavailableScreenTest {

    // The screens collect with `collectAsStateWithLifecycle`, which hops to Dispatchers.Main.
    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun ComposeUiTest.showCompanions(viewModel: CompanionsViewModel) {
        setContent { MuvissTheme(darkTheme = false) { CompanionsScreen(viewModel, onBack = {}, onOpenShortlist = {}) } }
        waitForIdle()
    }

    /** The message is up, and Back is the only thing left to press. */
    private fun ComposeUiTest.assertOnlyTheMessage(title: String) {
        onNodeWithTag(COWATCH_UNAVAILABLE_TAG).assertExists()
        onNodeWithText(title).assertIsDisplayed()
        onAllNodes(hasClickAction()).assertCountEquals(1)
    }

    @Test
    fun companions_waits_for_an_account_choice() = runComposeUiTest {
        val api = FakeCoWatchApi(companions = listOf(companion("pal", localName = "Alex")))
        api.availability.value = CoWatchAvailability.ACCOUNT_CHOICE_PENDING
        showCompanions(CompanionsViewModel(api))

        assertOnlyTheMessage("Choose a library first")

        api.availability.value = CoWatchAvailability.AVAILABLE
        waitForIdle()
        onNodeWithTag(COWATCH_UNAVAILABLE_TAG).assertDoesNotExist()
        onNodeWithText("Create a code").assertIsDisplayed()
    }

    @Test
    fun companions_asks_for_a_sign_in_and_a_sync() = runComposeUiTest {
        val api = FakeCoWatchApi()
        api.availability.value = CoWatchAvailability.NOT_READY
        showCompanions(CompanionsViewModel(api))

        assertOnlyTheMessage("Sign in and sync first")
    }

    @Test
    fun an_invite_code_does_not_outlast_the_account_that_made_it() = runComposeUiTest {
        val api = FakeCoWatchApi().apply { createInviteResult = Result.success("MUVISS-7742") }
        showCompanions(CompanionsViewModel(api))
        onNodeWithText("Create a code").performClick()
        waitForIdle()
        onNodeWithText("MUVISS-7742").assertIsDisplayed()

        api.availability.value = CoWatchAvailability.ACCOUNT_CHOICE_PENDING
        waitForIdle()
        api.availability.value = CoWatchAvailability.AVAILABLE
        waitForIdle()

        onNodeWithText("MUVISS-7742").assertDoesNotExist()
        onNodeWithText("Create a code").assertIsDisplayed()
    }

    @Test
    fun a_refusal_for_being_unavailable_is_not_reported_as_a_bad_code() {
        val api = FakeCoWatchApi().apply { acceptInviteResult = Result.failure(CoWatchUnavailableException()) }
        val viewModel = CompanionsViewModel(api)

        viewModel.acceptInvite("code")

        assertNull(viewModel.state.value.error)
    }

    @Test
    fun shortlist_waits_and_publishes_once_it_is_available() = runComposeUiTest {
        val api = FakeCoWatchApi()
        api.shortlists.value = mapOf("pal" to Shortlist(listOf(shortlistItem("603", title = "The Matrix")), companionPoolPublishedAtEpochMs = 1L))
        api.availability.value = CoWatchAvailability.ACCOUNT_CHOICE_PENDING
        val viewModel = ShortlistViewModel(api)
        setContent { MuvissTheme(darkTheme = false) { ShortlistScreen("pal", viewModel, onBack = {}, onOpenDetail = {}) } }
        waitForIdle()

        assertOnlyTheMessage("Choose a library first")
        assertEquals(0, api.refreshPublishedPoolCalls)

        api.availability.value = CoWatchAvailability.AVAILABLE
        waitForIdle()
        onNodeWithText("Details").assertIsDisplayed()
        assertEquals(1, api.refreshPublishedPoolCalls)
    }
}
