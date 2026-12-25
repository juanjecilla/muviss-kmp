@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.TitleImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import coil3.size.Size as CoilSize

/**
 * A real zoom past 2x on a gallery page, down to what the fetcher is asked for (#1471). The threshold, the latch and
 * what is drawn are covered without a viewer in [GalleryOriginalTest].
 */
class ImageViewerZoomOriginalTest {

    private val first = TitleImage("https://image.tmdb.org/t/p/w1280/first.jpg")
    private val second = TitleImage("https://image.tmdb.org/t/p/w1280/second.jpg")
    private val firstOriginal = "https://image.tmdb.org/t/p/original/first.jpg"
    private val secondOriginal = "https://image.tmdb.org/t/p/original/second.jpg"

    @Test
    fun zooming_past_2x_requests_the_original_at_full_size_for_that_page_only() = runComposeUiTest {
        val loads = Answer.Loads(Size(1280f, 720f))
        val loader = installLoader(listOf(first.url, second.url, firstOriginal, secondOriginal).associateWith { loads })
        setContent {
            MuvissTheme(darkTheme = true) { ImageViewerContent(listOf(first, second), ImageKind.Backdrop, onClose = {}) }
        }
        waitUntil(timeoutMillis = 10_000) { showing(ShownImage.Replacement) }
        assertFalse(firstOriginal in loader.requested, "the original is not asked for before a zoom")

        wheel(-1f)
        assertFalse(firstOriginal in loader.requested, "one notch is under 2x, so nothing is asked for yet")
        repeat(NOTCHES) { wheel(-1f) }
        waitUntil(timeoutMillis = 10_000) { showing(ShownImage.Original) }
        assertEquals(CoilSize.ORIGINAL, loader.sizes[firstOriginal], "the original is decoded at its own size")

        // Back to the fitted zoom, where the arrow key turns the page instead of panning.
        repeat(NOTCHES * 2) { wheel(1f) }
        onNodeWithTag(IMAGE_VIEWER_TAG).performKeyInput { pressKey(Key.DirectionRight) }
        waitUntil(timeoutMillis = 10_000) { second.url in loader.finished }
        waitForIdle()

        assertFalse(secondOriginal in loader.requested, "the neighbouring page asked for its original without a zoom")
    }

    /** Scrolls over the viewer: the picture's tag changes when the original takes over, partway through a zoom. */
    private fun ComposeUiTest.wheel(notches: Float) {
        onNodeWithTag(IMAGE_VIEWER_TAG).performMouseInput { scroll(notches) }
        waitForIdle()
    }

    private fun ComposeUiTest.showing(shown: ShownImage): Boolean = onAllNodesWithTag(imageViewerImageTag(shown)).fetchSemanticsNodes().isNotEmpty()

    private companion object {
        /** Each notch zooms by 1.1, so these pass 2x with room to spare and stay under the 4x cap. */
        const val NOTCHES = 10
    }
}
