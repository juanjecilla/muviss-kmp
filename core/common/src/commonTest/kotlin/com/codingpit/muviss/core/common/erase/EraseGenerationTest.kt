package com.codingpit.muviss.core.common.erase

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #2008: the count is odd while an erase runs and even once it has ended, whether it succeeded or not. */
class EraseGenerationTest {

    @Test
    fun the_count_is_unsettled_while_an_erase_runs_and_settled_after_it() = runTest {
        val erasures = EraseGeneration()
        assertTrue(EraseGeneration.settled(erasures.current()))

        var during = -1L
        erasures.running { during = erasures.current() }

        assertFalse(EraseGeneration.settled(during))
        assertTrue(EraseGeneration.settled(erasures.current()))
        assertEquals(2L, erasures.current())
    }

    @Test
    fun a_failed_erase_still_settles_the_count() = runTest {
        val erasures = EraseGeneration()

        assertFailsWith<IllegalStateException> { erasures.running { error("disk full") } }

        assertTrue(EraseGeneration.settled(erasures.current()))
        assertEquals(2L, erasures.current())
    }

    @Test
    fun only_an_erase_that_completed_counts_as_having_overtaken_a_request() = runTest {
        val erasures = EraseGeneration()
        val before = erasures.current()

        runCatching { erasures.running { error("disk full") } }
        assertFalse(erasures.completedSince(before))

        erasures.running { }
        assertTrue(erasures.completedSince(before))
        assertFalse(erasures.completedSince(erasures.current()))
    }
}
