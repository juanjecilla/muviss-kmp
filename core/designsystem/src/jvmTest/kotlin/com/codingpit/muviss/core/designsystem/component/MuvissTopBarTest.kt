@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.core.designsystem.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.layout.ScreenInsets
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.TestSafeAreaInsets
import kotlin.test.Test
import kotlin.test.assertEquals

class MuvissTopBarTest {

    @Test
    fun the_title_is_a_heading_and_the_back_button_calls_back() = runComposeUiTest {
        var backs = 0
        setContent {
            MuvissTheme(darkTheme = false) {
                Scaffold(contentWindowInsets = WindowInsets(0, 0, 0, 0), topBar = { MuvissTopBar("Muted genres", onBack = { backs++ }) }) {}
            }
        }

        onNode(hasText("Muted genres") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
    }

    @Test
    fun a_closing_bar_takes_its_own_icon_and_label() = runComposeUiTest {
        var closes = 0
        setContent {
            MuvissTheme(darkTheme = false) {
                Scaffold(
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    topBar = {
                        MuvissTopBar("Introduction", onBack = { closes++ }, navigationIcon = MuvissIcons.Close, navigationLabel = "Close")
                    },
                ) {}
            }
        }

        onNodeWithContentDescription("Close").performClick()
        assertEquals(1, closes)
    }

    @Test
    fun actions_sit_in_the_bar_and_are_clickable() = runComposeUiTest {
        var taps = 0
        setContent {
            MuvissTheme(darkTheme = false) {
                Scaffold(
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    topBar = {
                        MuvissTopBar("Fill your library", onBack = {}, actions = { Text("How it works", Modifier.clickable { taps++ }) })
                    },
                ) {}
            }
        }

        onNodeWithText("How it works").performClick()
        assertEquals(1, taps)
    }

    /**
     * The production shape: [ScreenInsets] pads the band the status bar and cutout occupy, and the bar must start
     * right under it. Had the bar kept TopAppBar's own status-bar inset, it would start one band lower.
     */
    @Test
    fun the_bar_starts_below_the_safe_area_exactly_once() = runComposeUiTest {
        setContent {
            MuvissTheme(darkTheme = false) {
                ScreenInsets(insets = TestSafeAreaInsets) {
                    Scaffold(
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        topBar = { MuvissTopBar("Muted genres", onBack = {}, modifier = Modifier.testTag(BAR_TAG)) },
                    ) {}
                }
            }
        }

        onNodeWithTag(BAR_TAG).assertTopPositionInRootIsEqualTo(48.dp)
    }

    private companion object {
        const val BAR_TAG = "muvissTopBar"
    }
}
