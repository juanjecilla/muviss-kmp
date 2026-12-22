@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import com.codingpit.muviss.core.designsystem.layout.ScreenInsets
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.core.testing.TestSafeAreaInsets
import com.codingpit.muviss.core.testing.assertMatchesGolden
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The two row kinds Settings still lays out as label-beside-value — [PickerRow] and [ActionRow] — at 200% font scale.
 * Text is scaled alone, as the user's font setting does. At that size the value used to take the room the label
 * needed, and both wrapped one letter to a line. Each row is scrolled into view and captured on its own.
 *
 * Tests run in en-US (the JVM convention), so the labels below are the English strings.
 */
class SettingsRowsFontScaleGoldenTest {
    private val original = Locale.getDefault()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        Locale.setDefault(original)
    }

    @Test
    fun picker_row_at_double_font_scale() = runComposeUiTest {
        show()
        onNodeWithText("TMDB language").performScrollTo()
        waitForIdle()
        assertMatchesGolden("settings-picker-row-font-200", tolerance = ROWS_TOLERANCE)
    }

    @Test
    fun action_row_at_double_font_scale() = runComposeUiTest {
        show()
        onNodeWithText("Fill your library").performScrollTo()
        waitForIdle()
        assertMatchesGolden("settings-action-row-font-200", tolerance = ROWS_TOLERANCE)
    }

    @Test
    fun delete_all_row_at_double_font_scale() = runComposeUiTest {
        show()
        onNodeWithTag(DELETE_ALL_ROW_TAG).performScrollTo()
        waitForIdle()
        assertMatchesGolden("settings-delete-row-font-200", tolerance = ROWS_TOLERANCE)
    }

    private fun ComposeUiTest.show() {
        // Built once, outside composition, so a recomposition cannot rebuild a view model and reset its state.
        val settings = settingsViewModel(FakeRepository())
        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                MuvissTheme(darkTheme = false) {
                    GoldenSurface {
                        ScreenInsets(insets = TestSafeAreaInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) {
                            SettingsScreen(settings, onOpenLicenses = {}, onOpenImport = {}, onOpenTriage = {})
                        }
                    }
                }
            }
        }
        waitForIdle()
    }
}

/** Same headroom as the other Settings goldens for Ubuntu's heavier glyphs; the rows are small, so one row is a few percent at most. */
private const val ROWS_TOLERANCE = 0.04
