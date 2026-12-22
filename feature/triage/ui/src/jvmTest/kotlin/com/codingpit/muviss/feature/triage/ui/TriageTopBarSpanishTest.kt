@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.triage.ui

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Spanish deck title sits beside three actions on a 412dp phone. It may wrap to two lines, as #984 asked, but it
 * must not truncate. No Spanish triage golden exists, so this is the check that would catch the regression.
 */
class TriageTopBarSpanishTest {

    private val original = Locale.getDefault()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        Locale.setDefault(Locale.forLanguageTag("es-ES"))
    }

    @AfterTest
    fun tearDown() {
        Locale.setDefault(original)
        Dispatchers.resetMain()
    }

    @Test
    fun the_spanish_title_wraps_inside_the_bar_rather_than_truncating_beside_its_actions() = runComposeUiTest {
        val harness = TriageHarness(movies = listOf(movie("1")))
        setContent {
            MuvissTheme(darkTheme = false) {
                TriageScreen(
                    harness.viewModel(),
                    onBack = {},
                    onOpenSkipped = {},
                    onOpenSnoozed = {},
                    onOpenDetail = {},
                    modifier = Modifier.size(width = 412.dp, height = 892.dp),
                )
            }
        }
        waitForIdle()

        val title = onNode(hasText("Llena tu biblioteca") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(title.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true)
        val layout = layouts.single()
        // Not `hasVisualOverflow`: on this Compose version it reports true for a title that fits whole on one line
        // (measured: line end 19 of 19 characters, width 193 inside a 252 constraint). Truncation is what matters, so
        // compare what the layout shows with what it was given: an ellipsised title stops short of its last character.
        val text = layout.layoutInput.text.text
        assertFalse(layout.didOverflowHeight, "the Spanish deck title needs more lines than the bar allows (#984)")
        assertEquals(
            text.length,
            layout.getLineEnd(layout.lineCount - 1),
            "the Spanish deck title is truncated beside the bar's actions (#984)",
        )
    }
}
