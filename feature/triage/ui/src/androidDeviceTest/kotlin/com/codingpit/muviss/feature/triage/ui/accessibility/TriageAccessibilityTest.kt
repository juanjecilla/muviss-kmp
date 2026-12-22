package com.codingpit.muviss.feature.triage.ui.accessibility

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.triage.api.TriageVerdict
import com.codingpit.muviss.feature.triage.domain.ObserveSkippedUseCase
import com.codingpit.muviss.feature.triage.domain.ObserveSnoozedUseCase
import com.codingpit.muviss.feature.triage.domain.RestoreDecisionUseCase
import com.codingpit.muviss.feature.triage.domain.TriageDecision
import com.codingpit.muviss.feature.triage.domain.TriageSnooze
import com.codingpit.muviss.feature.triage.domain.UnsnoozeUseCase
import com.codingpit.muviss.feature.triage.ui.FakeTriageDecisionRepository
import com.codingpit.muviss.feature.triage.ui.FakeTriageSnoozeRepository
import com.codingpit.muviss.feature.triage.ui.SkippedScreen
import com.codingpit.muviss.feature.triage.ui.SkippedViewModel
import com.codingpit.muviss.feature.triage.ui.SnoozedScreen
import com.codingpit.muviss.feature.triage.ui.SnoozedViewModel
import com.codingpit.muviss.feature.triage.ui.TriageHarness
import com.codingpit.muviss.feature.triage.ui.TriageScreen
import com.codingpit.muviss.feature.triage.ui.movie
import com.codingpit.muviss.feature.triage.ui.show
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/**
 * Accessibility Test Framework over the Triage deck, the screen whose controls are most
 * likely to be icon-only: the verdict buttons and the snooze affordance on the card.
 *
 * Device-only, like `SearchDetailAccessibilityTest`; the `a11y-emulator` CI lane runs it.
 */
class TriageAccessibilityTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        compose.enableAccessibilityChecks()
    }

    @Test
    fun triageDeckPassesAccessibilityChecks() {
        val viewModel = TriageHarness(movies = listOf(movie("1"), movie("2")), tv = listOf(show("10"))).viewModel()
        // The deck loads in the background, and the spinner shown until then is an infinite animation.
        compose.waitUntil(LOAD_TIMEOUT_MS) { !viewModel.state.value.loading }
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                TriageScreen(viewModel = viewModel, onBack = {}, onOpenSkipped = {}, onOpenSnoozed = {}, onOpenDetail = {})
            }
        }
        compose.waitForIdle()
        // A check over a screen with nothing clickable would pass for the wrong reason.
        assertTrue(compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isNotEmpty(), "the deck has no clickable node")
        compose.onRoot().tryPerformAccessibilityChecks()
    }

    @Test
    fun skippedScreenPassesAccessibilityChecks() {
        val repository = FakeTriageDecisionRepository()
        val skipped = movie("3")
        repository.decisions.value = mapOf(
            skipped.id to TriageDecision(skipped.id, TriageVerdict.SKIP, skipped.title, null, decidedAtEpochMs = 0L),
        )
        val viewModel = SkippedViewModel(ObserveSkippedUseCase(repository), RestoreDecisionUseCase(repository))
        compose.waitUntil(LOAD_TIMEOUT_MS) { !viewModel.state.value.loading }
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                SkippedScreen(viewModel = viewModel, onBack = {}, onOpenDetail = {})
            }
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isNotEmpty(), "the Skipped list has no clickable node")
        compose.onRoot().tryPerformAccessibilityChecks()
    }

    @Test
    fun snoozedScreenPassesAccessibilityChecks() {
        val repository = FakeTriageSnoozeRepository()
        val snoozed = movie("4")
        repository.snoozes.value = mapOf(snoozed.id to TriageSnooze.of(snoozed, nowEpochMs = 0L, dueAtEpochDay = 20_007L))
        val viewModel = SnoozedViewModel(ObserveSnoozedUseCase(repository), UnsnoozeUseCase(repository))
        compose.waitUntil(LOAD_TIMEOUT_MS) { !viewModel.state.value.loading }
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                SnoozedScreen(viewModel = viewModel, onBack = {}, onOpenDetail = {})
            }
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isNotEmpty(), "the Snoozed list has no clickable node")
        compose.onRoot().tryPerformAccessibilityChecks()
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 10_000L
    }
}
