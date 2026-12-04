@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.OssLicense
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/** The About > Licenses controls wired to a real [LicensesViewModel], the way [LicensesScreen] wires them. */
class LicensesContentTest {

    private val original = Locale.getDefault()

    @BeforeTest
    fun setUp() {
        Locale.setDefault(Locale.US)
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        Locale.setDefault(original)
    }

    private val apache = "Apache License 2.0"
    private val mit = "MIT License"

    private val all = listOf(
        OssLicense("io.ktor", "ktor-client-core", "Ktor Client Core", apache, null),
        OssLicense("org.slf4j", "slf4j-api", "SLF4J API Module", mit, null),
        OssLicense("androidx.compose.ui", "ui", "Compose UI", apache, null),
    )

    @Composable
    private fun Harness() {
        val vm = remember { LicensesViewModel(all) }
        val state by vm.state.collectAsState()
        LicensesContent(
            state = state,
            onSearch = vm::onSearch,
            onLicense = vm::onLicense,
            onSort = vm::onSort,
            onClearFilters = vm::onClearFilters,
        )
    }

    @Test
    fun shows_the_result_count_and_the_search_narrows_it() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithText("3 results").assertIsDisplayed()

        onNodeWithTag(LICENSES_SEARCH_TAG).performTextInput("ktor")
        onNodeWithText("1 result").assertIsDisplayed()
        onNodeWithText("Ktor Client Core").assertIsDisplayed()
    }

    @Test
    fun the_license_chip_filters_and_the_clear_action_restores_the_list() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_LICENSE_MENU_TAG).performClick()
        onNodeWithTag(licenseOptionTag(mit)).performClick()
        onNodeWithText("1 result").assertIsDisplayed()

        onNodeWithText("Clear").performClick()
        onNodeWithText("3 results").assertIsDisplayed()
    }

    @Test
    fun a_query_with_no_match_shows_the_empty_state_and_clears_from_there() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_SEARCH_TAG).performTextInput("nothing-like-this")
        onNodeWithTag(LICENSES_EMPTY_TAG).assertIsDisplayed()

        onNodeWithText("Clear search and filters").performClick()
        onAllNodesWithTag(LICENSES_EMPTY_TAG).assertCountEquals(0)
        onNodeWithText("3 results").assertIsDisplayed()
    }

    @Test
    fun the_sort_menu_names_the_choice_it_made() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_SORT_MENU_TAG).performClick()
        onNodeWithTag(sortOptionTag(LicenseSort.LICENSE_DESC)).performClick()

        onNodeWithText("Sort: License, Z to A").assertIsDisplayed()
        onNodeWithText("SLF4J API Module").assertIsDisplayed()
    }
}
