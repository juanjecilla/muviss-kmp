@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.feature.onboarding.ui

import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import com.codingpit.muviss.core.designsystem.layout.ScreenInsets
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.TestSafeAreaInsets
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The introduction has no navigation bar of its own (`NavigationSuiteType.None` in MuvissApp), so nothing insets its
 * bottom and the Next / Back row sat under the Android 3-button bar (#1291). Skiko reports zero insets, so this injects
 * a 24dp bottom band and asserts the row ends above it. The top and sides go through [ScreenInsets] exactly as the app
 * applies them; the bottom is the screen's own, passed as [OnboardingContent]'s `insets`.
 */
class OnboardingInsetsTest {

    private val pages = pagesFor(canNotify = true, byokOffered = true, canBackUp = true)

    @Test
    fun next_clears_the_navigation_bar_band() = runComposeUiTest {
        var density = Density(1f)
        setContent {
            MuvissTheme(darkTheme = false) {
                density = LocalDensity.current
                ScreenInsets(insets = TestSafeAreaInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) {
                    OnboardingContent(
                        state = OnboardingUiState(pages = pages, index = 1, keySource = TmdbDataSource.MUVISS),
                        onNext = {},
                        onBack = {},
                        onFinish = {},
                        onOpenImport = {},
                        onNotificationsToggled = {},
                        onDeviceBackupToggled = {},
                        onOpenSystemNotificationSettings = {},
                        onSaveKey = { _, _ -> },
                        onUseMuvissKey = {},
                        onDismissKeyProblem = {},
                        insets = TestSafeAreaInsets.only(WindowInsetsSides.Bottom),
                    )
                }
            }
        }
        waitForIdle()

        val bandTop = onRoot().fetchSemanticsNode().boundsInRoot.bottom -
            TestSafeAreaInsets.only(WindowInsetsSides.Bottom).getBottom(density)
        val nextBottom = onNodeWithTag(ONBOARDING_NEXT_TAG).fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(nextBottom <= bandTop, "Next ends at $nextBottom px, inside the navigation bar band that starts at $bandTop px")
    }
}
