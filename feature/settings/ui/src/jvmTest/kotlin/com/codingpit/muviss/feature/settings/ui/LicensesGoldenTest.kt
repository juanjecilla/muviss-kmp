@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.core.testing.assertMatchesGolden
import com.codingpit.muviss.feature.settings.domain.LicenseQuery
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.licenseNames
import com.codingpit.muviss.feature.settings.domain.ossLicenses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * About > Licenses with the MIT filter chosen and sorted by license: the search field, the filter row, the result bar
 * and the first rows of the list. Renders the stateless [LicensesContent] over the real generated list.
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
    fun licenses_filtered_light() = runComposeUiTest {
        val state = licensesStateFor(
            ossLicenses,
            LicenseQuery(license = "MIT License", sort = LicenseSort.LICENSE_ASC),
            ossLicenses.licenseNames(),
        )
        setContent {
            MuvissTheme(darkTheme = false) {
                GoldenSurface { LicensesContent(state, onSearch = {}, onLicense = {}, onSort = {}, onClearFilters = {}) }
            }
        }
        waitForIdle()
        assertMatchesGolden("licenses-filtered", tolerance = LICENSES_TOLERANCE)
    }
}

/**
 * Text-edge drift only: the same chrome, rows and positions on both hosts, with glyphs drawn heavier by CoreText than
 * FreeType. CI's Ubuntu run measured 2.697% of pixels moved (the diff is text edges only, no shapes or colours), so
 * this leaves headroom above that, as the Taste Profile editor's constant does.
 */
private const val LICENSES_TOLERANCE = 0.04
