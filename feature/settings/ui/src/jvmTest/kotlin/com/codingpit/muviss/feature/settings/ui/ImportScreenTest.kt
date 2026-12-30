@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.settings.domain.ApplyImportUseCase
import com.codingpit.muviss.feature.settings.domain.GenericCsvImportParser
import com.codingpit.muviss.feature.settings.domain.ImportActions
import com.codingpit.muviss.feature.settings.domain.PreviewImportUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The import screen's top bar back action: it must leave the screen, once per tap, whatever the step. */
class ImportScreenTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(clock: AppClock = FakeClock(0L)): ImportViewModel {
        val actions = ImportActions(
            PreviewImportUseCase(listOf(GenericCsvImportParser()), FakeResolver()),
            ApplyImportUseCase(FakeDetailsSource(), FakeCollectionApi(), FakeProgressApi()),
            FakeRestorer(),
        )
        return ImportViewModel(actions, clock)
    }

    @Test
    fun the_back_action_calls_back_once_per_tap() = runComposeUiTest {
        var backs = 0
        val vm = viewModel()
        setContent {
            MuvissTheme(darkTheme = false) {
                ImportScreen(viewModel = vm, onBack = { backs++ }, onDone = {})
            }
        }
        waitForIdle()

        onNodeWithContentDescription("Back").performClick()

        assertEquals(1, backs)
    }
}
