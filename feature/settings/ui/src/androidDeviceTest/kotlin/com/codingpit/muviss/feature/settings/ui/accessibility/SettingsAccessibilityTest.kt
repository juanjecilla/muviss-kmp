package com.codingpit.muviss.feature.settings.ui.accessibility

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.settings.domain.DeleteAllDataUseCase
import com.codingpit.muviss.feature.settings.domain.ExportDataUseCase
import com.codingpit.muviss.feature.settings.domain.MutedGenresActions
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.SetCrashReportsEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetDeviceBackupEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetLanguageUseCase
import com.codingpit.muviss.feature.settings.domain.SetNotificationsEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetRegionUseCase
import com.codingpit.muviss.feature.settings.domain.SetThemeUseCase
import com.codingpit.muviss.feature.settings.domain.SettingsActions
import com.codingpit.muviss.feature.settings.ui.DELETE_ALL_ROW_TAG
import com.codingpit.muviss.feature.settings.ui.FakeEraser
import com.codingpit.muviss.feature.settings.ui.FakeFeatureFlags
import com.codingpit.muviss.feature.settings.ui.FakePermission
import com.codingpit.muviss.feature.settings.ui.FakeSettingsRepository
import com.codingpit.muviss.feature.settings.ui.SettingsScreen
import com.codingpit.muviss.feature.settings.ui.SettingsViewModel
import com.codingpit.muviss.feature.settings.ui.settingsObservations
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/**
 * Accessibility Test Framework over the Settings root (#1483): the top of the list, with the
 * appearance and notification rows, and its end, with the data rows. The sync rows are on Profile.
 */
class SettingsAccessibilityTest {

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
    fun settingsRootPassesAccessibilityChecks() {
        val repository = FakeSettingsRepository()
        val viewModel = SettingsViewModel(
            settingsObservations(ObserveSettingsUseCase(repository)),
            SettingsActions(
                SetThemeUseCase(repository),
                SetLanguageUseCase(repository),
                SetRegionUseCase(repository),
                SetNotificationsEnabledUseCase(repository, FakePermission()),
                SetCrashReportsEnabledUseCase(repository),
                MutedGenresActions(repository),
                ExportDataUseCase(repository),
                SetDeviceBackupEnabledUseCase(repository),
            ),
            AppVersion(versionName = "1.0.0", versionCode = 1),
            FakeFeatureFlags(),
            DeleteAllDataUseCase(FakeEraser()),
            FakeClock(0L),
        )
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                SettingsScreen(viewModel = viewModel, onOpenLicenses = {}, onOpenImport = {}, onOpenTriage = {})
            }
        }
        check("the top of Settings")
        compose.onNodeWithTag(DELETE_ALL_ROW_TAG).performScrollTo()
        check("the end of Settings")
    }
}
