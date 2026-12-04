@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Settings > Import (EPIC 18) on the real view model over the shared [importViewModelFor] fakes. */
class ImportScreenTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun the_bar_names_the_screen_as_a_heading_and_its_back_leaves_it() = runComposeUiTest {
        var backs = 0
        setContent { MuvissTheme(darkTheme = false) { ImportScreen(importViewModelFor(), onBack = { backs++ }, onDone = {}) } }

        onNode(hasText("Import") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
    }
}
