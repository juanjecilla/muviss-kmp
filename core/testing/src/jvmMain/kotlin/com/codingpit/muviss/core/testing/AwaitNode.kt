@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.core.testing

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText

/**
 * Waits for [text] in a test whose clock is stopped (`mainClock.autoAdvance = false`).
 *
 * A snackbar's message comes from `getString`, which reads the string resource on a real thread. One fixed advance can
 * end before that read does, and nothing moves the clock afterwards (#1689). So this steps one frame at a time and
 * gives the read real time in between. The virtual time it can spend (3.3 s) stays under a short snackbar's 4 s timeout.
 *
 * Once the node is there it runs [SETTLE_MS] more: a screen measures its snackbar first and only then pads its list by
 * that height, so a test that scrolled to the end on the very first frame would scroll to the old end.
 */
fun ComposeUiTest.awaitText(text: String) = awaitNode(hasText(text))

/** [awaitText] for a node known by its test tag. */
fun ComposeUiTest.awaitTag(tag: String) = awaitNode(hasTestTag(tag))

private fun ComposeUiTest.awaitNode(matcher: SemanticsMatcher) {
    repeat(MAX_FRAMES) {
        mainClock.advanceTimeByFrame()
        if (onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) {
            mainClock.advanceTimeBy(SETTLE_MS)
            return
        }
        Thread.sleep(REAL_PAUSE_MS)
    }
    onNode(matcher).assertExists()
}

private const val MAX_FRAMES = 200
private const val REAL_PAUSE_MS = 25L
private const val SETTLE_MS = 100L
