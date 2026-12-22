package com.codingpit.muviss.feature.nextpick.ui.accessibility

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.nextpick.api.NextPickPreferences
import com.codingpit.muviss.feature.nextpick.api.ResultMode
import com.codingpit.muviss.feature.nextpick.api.SessionLength
import com.codingpit.muviss.feature.nextpick.domain.PickContext
import com.codingpit.muviss.feature.nextpick.ui.PickSessionScreen
import com.codingpit.muviss.feature.nextpick.ui.PickSessionViewModel
import com.codingpit.muviss.feature.nextpick.ui.RecordingNextPickActions
import com.codingpit.muviss.feature.nextpick.ui.candidate
import com.codingpit.muviss.feature.nextpick.ui.engineOver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/** Accessibility Test Framework over the Next Pick sheet (#1483), on its first question. */
class PickSessionAccessibilityTest {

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
    fun firstQuestionPassesAccessibilityChecks() {
        val viewModel = PickSessionViewModel(
            context = { PickContext(length = SessionLength.STANDARD) },
            engine = engineOver(listOf(candidate("1"), candidate("2"))),
            actions = RecordingNextPickActions(),
            preferences = OnePickPreferences(),
        )
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                PickSessionScreen(viewModel, onLeave = {}, onOpenDeck = {})
            }
        }
        check("the first question")
    }

    private class OnePickPreferences : NextPickPreferences {
        override val sessionLength: Flow<SessionLength> = flowOf(SessionLength.NONE)
        override val resultMode: Flow<ResultMode> = flowOf(ResultMode.ONE_PICK)

        override suspend fun setSessionLength(length: SessionLength) = Unit

        override suspend fun setResultMode(mode: ResultMode) = Unit
    }
}
