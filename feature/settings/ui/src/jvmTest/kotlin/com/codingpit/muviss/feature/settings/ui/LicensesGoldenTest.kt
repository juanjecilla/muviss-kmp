@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.core.testing.assertMatchesGolden
import com.codingpit.muviss.feature.settings.domain.LicenseQuery
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.OssLicense
import com.codingpit.muviss.feature.settings.domain.licenseNames
import com.codingpit.muviss.feature.settings.domain.withCanonicalLicenses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * About > Licenses with the MIT filter and a license sort applied: the search field, the filter and sort icon buttons
 * with their active badges, the result bar and the first rows of the list. Renders the stateless [LicensesContent] over
 * a fixed list: over the real one every dependency change would redraw the image, inside its tolerance, and leave it
 * stale (#1806). The count and the rows are asserted too, because that tolerance is wider than either. The filter sheet is framed on its own, since a modal's window is laid out outside a frame.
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
                        licenses = LICENSES.licenseNames(),
                        selected = "MIT License",
                        onDismiss = {},
                        onChoose = {},
                    )
                }
            }
        }
        waitForIdle()
        LICENSES.licenseNames().forEach { onNodeWithText(it).assertIsDisplayed() }
        assertMatchesGolden("licenses-filter-sheet", tolerance = LICENSES_TOLERANCE)
    }

    @Test
    fun licenses_filtered_light() = runComposeUiTest {
        val state = licensesStateFor(
            // The production ViewModel canonicalizes the list first; the golden must count the same rows.
            LICENSES.map { it.withCanonicalLicenses() },
            LicenseQuery(license = "MIT License", sort = LicenseSort.LICENSE_ASC),
            LICENSES.licenseNames(),
        )
        setContent {
            MuvissTheme(darkTheme = false) {
                GoldenSurface { LicensesPage(state, onBack = {}, onSearch = {}, onLicense = {}, onSort = {}, onClearFilters = {}) }
            }
        }
        waitForIdle()
        onNodeWithText("7 results").assertIsDisplayed()
        // By license, then by name; "MIT" is the same license as "MIT License".
        val rows = listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf").map { onNodeWithText("com.example:$it").getUnclippedBoundsInRoot().top }
        assertEquals(rows.sorted(), rows)
        onNodeWithText("com.example:hotel").assertDoesNotExist()
        assertMatchesGolden("licenses-filtered", tolerance = LICENSES_TOLERANCE)
    }
}

private fun license(artifact: String, name: String, license: String) = OssLicense("com.example", artifact, name, license, licenseUrl = null)

/** Out of order, and with every license name the app's real list has had, so the sheet shows one that wraps. */
private val LICENSES = listOf(
    license("golf", "Golf Logging", "MIT License"),
    license("hotel", "Hotel Images", "Apache License 2.0"),
    license("bravo", "Bravo Database", "MIT License"),
    license("india", "India Fonts", "SIL Open Font License 1.1"),
    license("alpha", "Alpha Network", "MIT License"),
    license("juliett", "Juliett Core", "Play Core Software Development Kit Terms of Service"),
    license("charlie", "Charlie Settings", "MIT"),
    license("kilo", "Kilo Platform", "Android Software Development Kit License"),
    license("foxtrot", "Foxtrot Dates", "MIT License"),
    license("lima", "Lima Codec", "LGPL-2.1-or-later"),
    license("echo", "Echo Testing", "MIT License"),
    license("mike", "Mike Compression", "BSD 3-Clause \"New\" or \"Revised\" License"),
    license("delta", "Delta Crypto", "MIT License"),
)

/**
 * Text-edge drift only: the same chrome, rows and positions on both hosts, with glyphs drawn heavier by CoreText than
 * FreeType. CI's Ubuntu run measured 2.697% of pixels moved (the diff is text edges only, no shapes or colours), so
 * this leaves headroom above that, as the Taste Profile editor's constant does. The two frames are redrawn with the
 * sheet redesign (the badge dots, the sheet): CI has not measured them yet, so the next CI run is the check on this
 * number for them.
 */
private const val LICENSES_TOLERANCE = 0.04
