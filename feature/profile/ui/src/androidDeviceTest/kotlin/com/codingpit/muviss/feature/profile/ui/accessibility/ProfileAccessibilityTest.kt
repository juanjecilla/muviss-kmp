package com.codingpit.muviss.feature.profile.ui.accessibility

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.profile.domain.ObserveLastSyncedAtUseCase
import com.codingpit.muviss.feature.profile.domain.ObserveProfileStatsUseCase
import com.codingpit.muviss.feature.profile.domain.ObserveProfileUseCase
import com.codingpit.muviss.feature.profile.domain.ObserveSyncAccountUseCase
import com.codingpit.muviss.feature.profile.domain.ProfileActions
import com.codingpit.muviss.feature.profile.domain.SetAvatarUseCase
import com.codingpit.muviss.feature.profile.domain.SetDisplayNameUseCase
import com.codingpit.muviss.feature.profile.domain.SyncAccountState
import com.codingpit.muviss.feature.profile.domain.SyncActions
import com.codingpit.muviss.feature.profile.ui.FakeCollectionApi
import com.codingpit.muviss.feature.profile.ui.FakeProfileRepository
import com.codingpit.muviss.feature.profile.ui.FakeProgressApi
import com.codingpit.muviss.feature.profile.ui.FakeSyncRepository
import com.codingpit.muviss.feature.profile.ui.PROFILE_LIST_TAG
import com.codingpit.muviss.feature.profile.ui.ProfileScreen
import com.codingpit.muviss.feature.profile.ui.ProfileViewModel
import com.codingpit.muviss.feature.profile.ui.SYNC_SIGN_OUT_TAG
import com.codingpit.muviss.feature.profile.ui.SYNC_UNLOCK_TAG
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/** Accessibility Test Framework over Profile (#1483): the signed-in sync rows, and the paywall row with its sheet. */
class ProfileAccessibilityTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        compose.enableAccessibilityChecks()
    }

    /** A check over a screen with nothing clickable would pass for the wrong reason, so that is asserted first. */
    private fun check(what: String) {
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isNotEmpty(), "$what has no clickable node")
        compose.onRoot().tryPerformAccessibilityChecks()
    }

    @Test
    fun syncRowsPassAccessibilityChecks() {
        showProfile(SyncAccountState.SignedIn(email = "person@example.com"))
        compose.onNodeWithTag(PROFILE_LIST_TAG).performScrollToNode(hasTestTag(SYNC_SIGN_OUT_TAG))
        check("the sync rows")
    }

    @Test
    fun paywallRowAndSheetPassAccessibilityChecks() {
        showProfile(SyncAccountState.Locked(email = "person@example.com"))
        compose.onNodeWithTag(PROFILE_LIST_TAG).performScrollToNode(hasTestTag(SYNC_UNLOCK_TAG))
        check("the paywall row")

        compose.onNodeWithTag(SYNC_UNLOCK_TAG).performClick()
        compose.waitForIdle()
        // The sheet is its own window, so it is a second root.
        val roots = compose.onAllNodes(isRoot())
        assertTrue(roots.fetchSemanticsNodes().size > 1, "the paywall sheet did not open")
        roots[roots.fetchSemanticsNodes().lastIndex].tryPerformAccessibilityChecks()
    }

    private fun showProfile(account: SyncAccountState) {
        val profile = FakeProfileRepository()
        val sync = FakeSyncRepository(initialAccount = account)
        val clock = FakeClock(0L)
        val viewModel = ProfileViewModel(
            ObserveProfileUseCase(profile),
            ObserveProfileStatsUseCase(FakeCollectionApi(), FakeProgressApi(), clock),
            ProfileActions(SetDisplayNameUseCase(profile), SetAvatarUseCase(profile)),
            SyncActions(sync, ObserveSyncAccountUseCase(sync), ObserveLastSyncedAtUseCase(sync)),
            clock,
        )
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                ProfileScreen(viewModel = viewModel, onOpenRewatch = {}, onOpenCompanions = null)
            }
        }
        compose.waitUntil(LOAD_TIMEOUT_MS) { !viewModel.state.value.loading }
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 10_000L
    }
}
