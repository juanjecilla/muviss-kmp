package com.codingpit.muviss.feature.search.ui.accessibility

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.search.ui.ImageViewerContent
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.TitleImage
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/**
 * Accessibility Test Framework over the Image Viewer (#460). Pictures never load on the emulator
 * (no network), so what is checked is the chrome around them: the close and paging controls.
 *
 * Device-only; the `a11y-emulator` CI lane runs it.
 */
class ImageViewerAccessibilityTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        compose.enableAccessibilityChecks()
    }

    @Test
    fun imageViewerPassesAccessibilityChecks() {
        val images = listOf("a.jpg", "b.jpg", "c.jpg").map { TitleImage("https://image.tmdb.org/t/p/w1280/$it") }
        compose.setContent {
            MuvissTheme(darkTheme = true) {
                ImageViewerContent(images, ImageKind.Backdrop, onClose = {})
            }
        }
        compose.waitForIdle()
        // A check over a screen with nothing clickable would pass for the wrong reason.
        assertTrue(compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isNotEmpty(), "the viewer has no clickable node")
        compose.onRoot().tryPerformAccessibilityChecks()
    }
}
