@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.core.testing.assertMatchesGolden
import com.codingpit.muviss.feature.settings.domain.LicenseQuery
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.licenseNames
import com.codingpit.muviss.feature.settings.domain.ossLicenses
import com.codingpit.muviss.feature.settings.domain.withCanonicalLicenses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * About > Licenses with the MIT filter and a license sort applied: the search field, the filter and sort icon buttons
 * with their active badges, the result bar and the first rows of the list. Renders the stateless [LicensesContent] over
 * the real generated list. The filter sheet is framed on its own, since a modal's window is laid out outside a frame.
 *
 * `darkTheme` is passed explicitly, as CLAUDE.md asks; the Locale is pinned to US like the other settings goldens.
 */
class LicensesGoldenTest {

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

    @Test
    fun licenses_filter_sheet_light() = runComposeUiTest {
        setContent {
            MuvissTheme(darkTheme = false) {
                GoldenSurface {
                    LicenseFilterSheetContent(
                        licenses = ossLicenses.licenseNames(),
                        selected = "MIT License",
                        onDismiss = {},
                        onChoose = {},
                    )
                }
            }
        }
        waitForIdle()
        assertMatchesGolden("licenses-filter-sheet", tolerance = LICENSES_TOLERANCE)
    }

    @Test
    fun licenses_filtered_light() = runComposeUiTest {
        val state = licensesStateFor(
            // The production ViewModel canonicalizes the list first; the golden must count the same rows.
            ossLicenses.map { it.withCanonicalLicenses() },
            LicenseQuery(license = "MIT License", sort = LicenseSort.LICENSE_ASC),
            ossLicenses.licenseNames(),
        )
        setContent {
            MuvissTheme(darkTheme = false) {
                GoldenSurface { LicensesPage(state, onBack = {}, onSearch = {}, onLicense = {}, onSort = {}, onClearFilters = {}) }
            }
        }
        waitForIdle()
        assertMatchesGolden("licenses-filtered", tolerance = LICENSES_TOLERANCE)
    }
}

/**
 * Text-edge drift only: the same chrome, rows and positions on both hosts, with glyphs drawn heavier by CoreText than
 * FreeType. CI's Ubuntu run measured 2.697% of pixels moved (the diff is text edges only, no shapes or colours), so
 * this leaves headroom above that, as the Taste Profile editor's constant does. The two frames are redrawn with the
 * sheet redesign (the badge dots, the sheet): CI has not measured them yet, so the next CI run is the check on this
 * number for them.
 */
private const val LICENSES_TOLERANCE = 0.04
