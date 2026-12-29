@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.settings.domain.LicenseQuery
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.OssLicense
import com.codingpit.muviss.feature.settings.domain.licenseNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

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

    @Test
    fun the_bar_names_the_screen_as_a_heading() = runComposeUiTest {
        setContent {
            MuvissTheme(darkTheme = false) {
                LicensesPage(
                    state = licensesStateFor(all, LicenseQuery(), all.licenseNames()),
                    onBack = {},
                    onSearch = {},
                    onLicense = {},
                    onSort = {},
                    onClearFilters = {},
                )
            }
        }
        onNode(hasText("Open source licenses") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
    }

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
    fun the_search_field_keeps_its_accessible_name_once_text_is_typed() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_SEARCH_TAG).performTextInput("ktor")
        onNodeWithTag(LICENSES_SEARCH_TAG).assert(hasContentDescription("Search libraries"))
    }

    @Test
    fun the_back_button_on_the_page_calls_back() = runComposeUiTest {
        var backs = 0
        setContent {
            MuvissTheme(darkTheme = false) {
                LicensesPage(
                    state = licensesStateFor(all, LicenseQuery(), all.licenseNames()),
                    onBack = { backs++ },
                    onSearch = {},
                    onLicense = {},
                    onSort = {},
                    onClearFilters = {},
                )
            }
        }
        onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
    }

    @Test
    fun the_filter_sheet_selects_one_license_applies_it_and_closes() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_FILTER_BUTTON_TAG).performClick()
        onNodeWithText("Filter by license").assertIsDisplayed()
        onNodeWithTag(licenseOptionTag(null)).assertIsSelected()

        onNodeWithTag(licenseOptionTag(mit)).performClick()
        onAllNodesWithTag(licenseOptionTag(mit)).assertCountEquals(0)
        onNodeWithText("1 result").assertIsDisplayed()
        onNodeWithTag(LICENSES_FILTER_BUTTON_TAG).assert(hasContentDescription("Filter licenses, current: $mit", substring = true))
    }

    @Test
    fun the_filter_sheet_marks_the_applied_license_as_selected() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_FILTER_BUTTON_TAG).performClick()
        onNodeWithTag(licenseOptionTag(mit)).performClick()
        onNodeWithTag(LICENSES_FILTER_BUTTON_TAG).performClick()
        onNodeWithTag(licenseOptionTag(mit)).assertIsSelected()
    }

    @Test
    fun the_clear_action_restores_the_list() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_FILTER_BUTTON_TAG).performClick()
        onNodeWithTag(licenseOptionTag(mit)).performClick()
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
    fun the_sort_sheet_applies_the_choice_names_it_on_the_button_and_closes() = runComposeUiTest {
        setContent { MuvissTheme(darkTheme = false) { Harness() } }
        onNodeWithTag(LICENSES_SORT_BUTTON_TAG).performClick()
        onNodeWithText("Sort licenses").assertIsDisplayed()
        onNodeWithTag(sortOptionTag(LicenseSort.NAME_ASC)).assertIsSelected()

        onNodeWithTag(sortOptionTag(LicenseSort.LICENSE_DESC)).performClick()
        onAllNodesWithTag(sortOptionTag(LicenseSort.LICENSE_DESC)).assertCountEquals(0)
        onNodeWithTag(LICENSES_SORT_BUTTON_TAG).assert(hasContentDescription("Sort licenses, current: License, Z to A", substring = true))
    }

    @Test
    fun escape_in_the_sheet_dismisses_it_without_changing_the_query() = runComposeUiTest {
        var dismissed = 0
        setContent {
            MuvissTheme(darkTheme = false) {
                LicenseSortSheetContent(selected = LicenseSort.NAME_ASC, onDismiss = { dismissed++ }, onChoose = {})
            }
        }
        onNodeWithTag(sortOptionTag(LicenseSort.NAME_DESC)).requestFocus()
        onNodeWithTag(sortOptionTag(LicenseSort.NAME_DESC)).performKeyInput { pressKey(Key.Escape) }
        assertEquals(1, dismissed)
    }

    @Test
    fun the_filter_sheet_scrolls_to_the_last_of_many_licenses_in_a_short_frame() = runComposeUiTest {
        val many = (1..16).map { "License %02d".format(it) } + "A dual-licence name that is long enough to wrap across more than one line on a phone"
        setContent {
            MuvissTheme(darkTheme = false) {
                // A landscape phone is about 360dp tall; the sheet gets less than the full list's height.
                Box(Modifier.size(width = 640.dp, height = 360.dp)) {
                    LicenseFilterSheetContent(licenses = many, selected = null, onDismiss = {}, onChoose = {})
                }
            }
        }
        val last = many.last()
        onNodeWithTag(LICENSES_SHEET_LIST_TAG).performScrollToKey(licenseOptionTag(last))
        onNodeWithTag(licenseOptionTag(last)).assertIsDisplayed()
        onNodeWithText(last).assertIsDisplayed()
    }
}
