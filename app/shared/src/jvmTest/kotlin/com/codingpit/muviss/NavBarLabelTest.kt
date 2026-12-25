package com.codingpit.muviss

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1883: the bottom bar's labels at 200 % text on a 360dp phone. Each label gets a fifth of the
 * bar, and the Spanish names are long; with the default `Clip` the last letters were cut with no
 * sign. The label must ellipsize, stay on one line, and keep its whole name for screen readers.
 *
 * The labels are the Spanish strings (`values-es`) typed out, so the test does not depend on the
 * host locale; `NAV_LABEL_MAX_FONT_SCALE` caps the 2.0 down to what the bar lays out.
 */
@OptIn(ExperimentalTestApi::class)
class NavBarLabelTest {

    private val spanishLabels = listOf("Buscar", "Biblioteca", "Progreso", "Perfil", "Ajustes")

    @Test
    fun every_bottom_bar_label_ellipsizes_on_one_line_at_200_percent_text_on_a_360dp_bar() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 2.625f, fontScale = 2f)) {
                MuvissTheme(darkTheme = false) {
                    NavigationBar(modifier = Modifier.widthIn(max = 360.dp)) {
                        spanishLabels.forEach { label ->
                            NavigationBarItem(
                                selected = false,
                                onClick = {},
                                icon = { Box(Modifier.size(24.dp)) },
                                label = { NavBarLabel(label) },
                            )
                        }
                    }
                }
            }
        }

        spanishLabels.forEach { label ->
            val layout = textLayoutOf(onNode(hasText(label)))
            assertEquals(TextOverflow.Ellipsis, layout.layoutInput.overflow, "$label must ellipsize, not clip")
            assertEquals(1, layout.lineCount, "$label must stay on one line")
        }
    }

    private fun textLayoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val action = node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)
            ?: error("the label has no text layout")
        action.action?.invoke(results)
        return results.single()
    }
}
