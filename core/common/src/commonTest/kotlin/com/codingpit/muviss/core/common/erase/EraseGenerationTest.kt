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
    fun rows_count_as_deleted_when_the_erase_says_so_or_returns_normally() = runTest {
        val erasures = EraseGeneration()
        val before = erasures.current()

        // Fails before its rows went: the library is still there.
        runCatching { erasures.running { error("disk full") } }
        assertFalse(erasures.rowsDeletedSince(before))

        // Deletes its rows, then a later step fails.
        val beforeSecond = erasures.current()
        var during = -1L
        runCatching {
            erasures.running {
                during = erasures.current()
                erasures.rowsDeleted()
                error("keychain locked")
            }
        }
        assertTrue(erasures.rowsDeletedSince(beforeSecond))
        assertTrue(erasures.rowsDeletedSince(during), "a choice made during that erase was about the deleted row")
        assertFalse(erasures.rowsDeletedSince(erasures.current()))

        // Returns normally.
        val beforeThird = erasures.current()
        erasures.running { }
        assertTrue(erasures.rowsDeletedSince(beforeThird))
    }
}
