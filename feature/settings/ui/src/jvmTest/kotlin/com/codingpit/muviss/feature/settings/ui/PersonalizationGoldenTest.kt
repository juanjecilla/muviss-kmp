@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.codingpit.muviss.core.designsystem.layout.ScreenInsets
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeFeatureFlags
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
import kotlin.test.assertEquals

/** Settings > Personalization as it ships, top bar included. `darkTheme` is explicit so the host cannot change it. */
class PersonalizationGoldenTest {
    private val original = Locale.getDefault()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        Locale.setDefault(original)
    }

    @Test
    fun personalization_light() = runComposeUiTest {
        show(darkTheme = false)
        assertLabelOnOneLine("Your taste")
        assertMatchesGolden("personalization-screen", tolerance = PERSONALIZATION_TOLERANCE)
    }

    @Test
    fun personalization_dark() = runComposeUiTest {
        show(darkTheme = true)
        assertMatchesGolden("personalization-screen-dark", tolerance = PERSONALIZATION_TOLERANCE)
    }

    @Test
    fun personalization_in_spanish() = runComposeUiTest {
        Locale.setDefault(Locale.forLanguageTag("es-ES"))
        show(darkTheme = false)
        assertMatchesGolden("personalization-screen-es", tolerance = PERSONALIZATION_TOLERANCE)
    }

    /** #810: at 200% font scale the label still fits on one line, the value is what gives way. */
    @Test
    fun your_taste_label_stays_on_one_line_at_double_font_scale() = runComposeUiTest {
        show(darkTheme = false, fontScale = 2f)
        assertLabelOnOneLine("Your taste")
    }

    /** The Settings row that leads here, in the longer language at 200%: its description wraps by words. */
    @Test
    fun settings_row_at_double_font_scale_in_spanish() = runComposeUiTest {
        Locale.setDefault(Locale.forLanguageTag("es-ES"))
        val settings = settingsViewModel(FakeRepository())
        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                MuvissTheme(darkTheme = false) { GoldenSurface { SettingsScreen(settings, {}, {}, {}) } }
            }
        }
        onNodeWithTag(PERSONALIZATION_ROW_TAG).performScrollTo()
        waitForIdle()
        assertMatchesGolden("settings-personalization-row-font-200-es", tolerance = PERSONALIZATION_TOLERANCE)
    }

    /** One text layout, so the label has not wrapped: a second line would make the count two. */
    private fun ComposeUiTest.assertLabelOnOneLine(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertEquals(1, layouts.single().lineCount, "\"$label\" should stay on one line")
    }

    private fun ComposeUiTest.show(darkTheme: Boolean, fontScale: Float = 1f) {
        // Built once, outside composition, so a recomposition cannot rebuild a view model and reset its state.
        val viewModel = personalization(FakeRepository())
        val nextPick = NextPickSettingsViewModel(FakeFeatureFlags(), FakeNextPickPreferences())
        setContent {
            // Scales text only, as the user's font setting does: density and every other size stay the same.
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MuvissTheme(darkTheme = darkTheme) {
                    GoldenSurface {
                        // The shell's safe area, without the bottom inset: the nav bar pads that side, as in the app.
                        ScreenInsets(insets = TestSafeAreaInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) {
                            PersonalizationScreen(viewModel, nextPick, onBack = {}, onOpenMutedGenres = {}, onOpenTasteProfile = {})
                        }
                    }
                }
            }
        }
        waitForIdle()
    }
}

/** Text from edge to edge; the same headroom for Ubuntu's heavier glyphs as `SETTINGS_TOLERANCE`. CI has not measured it. */
private const val PERSONALIZATION_TOLERANCE = 0.04
