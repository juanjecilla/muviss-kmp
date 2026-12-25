@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.core.testing

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Text that arrives from a real thread while the test clock is stopped, the way a string resource does. */
class AwaitNodeTest {

    @Composable
    private fun SlowText() {
        var text by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) { text = withContext(Dispatchers.IO) { Thread.sleep(SLOW_READ_MS).let { "Loaded" } } }
        text?.let { BasicText(it, Modifier.testTag("slow")) }
    }

    @Test
    fun one_fixed_advance_ends_before_a_slow_read_does() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent { SlowText() }
        mainClock.advanceTimeBy(100)
        onNodeWithText("Loaded").assertDoesNotExist()
    }

    @Test
    fun it_waits_for_a_slow_read_by_text_and_by_tag() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent { SlowText() }
        awaitText("Loaded")
        awaitTag("slow")
    }

    @Test
    fun a_node_that_never_comes_fails_the_test() {
        assertFailsWith<AssertionError> {
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { BasicText("Something else") }
                awaitText("Loaded")
            }
        }
    }
}

private const val SLOW_READ_MS = 400L
