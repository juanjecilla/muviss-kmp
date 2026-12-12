@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, coil3.annotation.ExperimentalCoilApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.TitleImage
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A gallery page whose picture is not loaded yet, or cannot be fetched. Every load is scripted (see [Answer]), so each
 * state is held long enough to look at and then released; the viewer's gestures and close button are checked in the
 * failed state too, because a failed page must not trap the person.
 */
class ImageViewerFailureTest {

    private val first = TitleImage("https://image.tmdb.org/t/p/w1280/first.jpg")
    private val second = TitleImage("https://image.tmdb.org/t/p/w1280/second.jpg")
    private val secondSize = Size(1280f, 720f)

    private val reported = mutableMapOf<String, Size?>()
    private var closed = 0

    private fun ComposeUiTest.viewer(images: List<TitleImage>) = setContent {
        MuvissTheme(darkTheme = true) {
            ImageViewerContent(images, ImageKind.Backdrop, onClose = { closed++ }, onPageSize = { image, size -> reported[image.url] = size })
        }
    }

    private fun ComposeUiTest.present(tag: String): Boolean = onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun a_picture_that_is_still_loading_shows_the_loading_state_until_it_loads() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        installLoader(mapOf(second.url to Answer.Waits(gate, secondSize)))
        viewer(listOf(second))

        waitForIdle()
        assertTrue(present(IMAGE_VIEWER_LOADING_TAG), "a pending picture shows the loading state")
        assertFalse(present(IMAGE_VIEWER_FAILED_TAG), "a pending picture is not a failure")
        onNodeWithTag(IMAGE_VIEWER_LOADING_TAG).assertContentDescriptionEquals("Loading picture")

        gate.complete(Unit)
        waitUntil(timeoutMillis = 10_000) { present(imageViewerImageTag(ShownImage.Replacement)) }
        assertFalse(present(IMAGE_VIEWER_LOADING_TAG), "the loading state goes once the picture is drawn")
        assertEquals(secondSize, reported[second.url])
    }

    @Test
    fun a_picture_that_cannot_be_fetched_shows_the_failure_message_and_a_retry_instead_of_a_black_page() = runComposeUiTest {
        installLoader(mapOf(second.url to Answer.Fails))
        viewer(listOf(second))

        waitUntil(timeoutMillis = 10_000) { present(IMAGE_VIEWER_FAILED_TAG) }
        waitForIdle()
        assertFalse(present(IMAGE_VIEWER_LOADING_TAG), "a failed picture is not still loading")
        assertTrue(present(imageViewerImageTag(ShownImage.Nothing)))
        onNodeWithText("This picture could not load.").assertIsDisplayed()
        onNodeWithText("Retry").assertIsDisplayed()
        assertEquals(null, reported[second.url], "nothing is drawn, so there is no size to report")
    }

    @Test
    fun retry_asks_for_the_picture_again_and_draws_it_once_it_loads() = runComposeUiTest {
        // The same map is read on every request, so changing the answer before the retry is what the retry sees.
        val answers = mutableMapOf<String, Answer>(second.url to Answer.Fails)
        val loader = installLoader(answers)
        viewer(listOf(second))
        waitUntil(timeoutMillis = 10_000) { present(IMAGE_VIEWER_FAILED_TAG) }

        answers[second.url] = Answer.Loads(secondSize)
        onNodeWithText("Retry").performClick()
        waitUntil(timeoutMillis = 10_000) { present(imageViewerImageTag(ShownImage.Replacement)) }
        assertFalse(present(IMAGE_VIEWER_FAILED_TAG), "the failure message goes once the retry has loaded")
        assertEquals(2, loader.requested.count { it == second.url }, "the retry is a second request, not a reuse of the failed one")
        assertEquals(secondSize, reported[second.url])
    }

    @Test
    fun a_retry_that_fails_again_shows_the_failure_message_again() = runComposeUiTest {
        val loader = installLoader(mapOf(second.url to Answer.Fails))
        viewer(listOf(second))
        waitUntil(timeoutMillis = 10_000) { present(IMAGE_VIEWER_FAILED_TAG) }

        onNodeWithText("Retry").performClick()
        waitUntil(timeoutMillis = 10_000) { loader.finished.count { it == second.url } == 2 }
        waitForIdle()
        assertTrue(present(IMAGE_VIEWER_FAILED_TAG), "a retry that fails again is still a failure, with the retry offered")
        onNodeWithTag(IMAGE_VIEWER_CLOSE_TAG).performClick()
        assertEquals(1, closed, "and the close button still leaves")
    }

    @Test
    fun a_failed_page_keeps_the_close_button_and_paging_working() = runComposeUiTest {
        installLoader(mapOf(first.url to Answer.Fails, second.url to Answer.Loads(secondSize)))
        viewer(listOf(first, second))
        waitUntil(timeoutMillis = 10_000) { present(IMAGE_VIEWER_FAILED_TAG) }

        onNodeWithTag(IMAGE_VIEWER_CLOSE_TAG).performClick()
        assertEquals(1, closed, "the close button leaves from a failed page")

        onNodeWithTag(IMAGE_VIEWER_TAG).performKeyInput { pressKey(Key.DirectionRight) }
        waitUntil(timeoutMillis = 10_000) { reported[second.url] == secondSize }
        assertFalse(present(IMAGE_VIEWER_FAILED_TAG), "the page beyond the failed one is drawn")
    }

    @Test
    fun a_tap_on_a_failed_page_still_hides_the_controls() = runComposeUiTest {
        installLoader(mapOf(second.url to Answer.Fails))
        viewer(listOf(second))
        waitUntil(timeoutMillis = 10_000) { present(IMAGE_VIEWER_FAILED_TAG) }

        // Off the message and the retry button, which sit in the middle of the page.
        onNodeWithTag(imageViewerImageTag(ShownImage.Nothing)).performTouchInput { click(Offset(20f, 300f)) }
        waitUntil(timeoutMillis = 10_000) { !present(IMAGE_VIEWER_CLOSE_TAG) }
        assertTrue(present(IMAGE_VIEWER_FAILED_TAG), "hiding the controls leaves the failure message")
    }

    @Test
    fun a_swipe_on_a_failed_page_turns_to_the_next_picture() = runComposeUiTest {
        installLoader(mapOf(first.url to Answer.Fails, second.url to Answer.Loads(secondSize)))
        viewer(listOf(first, second))
        waitUntil(timeoutMillis = 10_000) { present(IMAGE_VIEWER_FAILED_TAG) }

        onNodeWithTag(imageViewerImageTag(ShownImage.Nothing)).performTouchInput { swipeLeft() }
        waitUntil(timeoutMillis = 10_000) { reported[second.url] == secondSize }
        assertFalse(present(IMAGE_VIEWER_FAILED_TAG), "the swipe turned to the picture beyond the failed one")
    }

    @Test
    fun a_flick_down_on_a_failed_page_leaves_the_viewer() = runComposeUiTest {
        installLoader(mapOf(second.url to Answer.Fails))
        viewer(listOf(second))
        waitUntil(timeoutMillis = 10_000) { present(IMAGE_VIEWER_FAILED_TAG) }

        onNodeWithTag(imageViewerImageTag(ShownImage.Nothing)).performTouchInput { swipeDown(durationMillis = 80) }
        waitUntil(timeoutMillis = 10_000) { closed == 1 }
        assertEquals(1, closed, "a flick down on a failed page leaves the viewer once")
    }
}
