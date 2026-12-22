@file:OptIn(ExperimentalTestApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.settings.domain.UpdateNotice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The desktop update notice rows in Settings > About (#82, ADR 0041). The screen decides nothing: it renders what the view model says. */
class UpdateNoticeRowTest {

    @Test
    fun no_notice_state_means_no_update_rows_at_all() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { AboutSection("1.6.0", onOpenLicenses = {}, onTestCrash = {}) } }
        waitForIdle()

        assertTrue(onAllNodesWithTag(UPDATE_CHECK_ROW_TAG).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithTag(UPDATE_AVAILABLE_TAG).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun the_switch_starts_off_with_no_notice_and_a_tap_asks_to_turn_it_on() = runComposeUiTest {
        var toggled: Boolean? = null
        setContent {
            MuvissTheme(darkTheme = false) {
                AboutSection(
                    "1.6.0",
                    onOpenLicenses = {},
                    onTestCrash = {},
                    updateNotice = UpdateNotice(enabled = false),
                    onUpdateCheckToggled = { toggled = it },
                    onOpenUpdate = null,
                )
            }
        }
        waitForIdle()

        onNodeWithTag(UPDATE_CHECK_ROW_TAG).performClick()
        waitForIdle()
        assertEquals(true, toggled)
        onNodeWithTag(UPDATE_CHECK_ROW_TAG).assertIsOff()
        assertTrue(onAllNodesWithTag(UPDATE_AVAILABLE_TAG).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun a_newer_version_shows_its_line_and_opens_the_download_page() = runComposeUiTest {
        var opened = false
        setContent {
            MuvissTheme(darkTheme = false) {
                AboutSection(
                    "1.6.0",
                    onOpenLicenses = {},
                    onTestCrash = {},
                    updateNotice = UpdateNotice(enabled = true, availableVersion = "1.7.0"),
                    onUpdateCheckToggled = {},
                    onOpenUpdate = { opened = true },
                )
            }
        }
        waitForIdle()

        onNodeWithTag(UPDATE_CHECK_ROW_TAG).assertIsOn()
        onNodeWithTag(UPDATE_AVAILABLE_TAG).performClick()
        waitForIdle()
        assertTrue(opened)
    }
}
