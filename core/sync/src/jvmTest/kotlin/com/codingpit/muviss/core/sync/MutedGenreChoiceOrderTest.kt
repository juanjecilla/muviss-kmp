package com.codingpit.muviss.core.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MutedGenreChoiceOrderTest {

    private val small = "tv:10767:Talk"
    private val large = "tv:10767:Talk;movie:27:Horror"

    @Test
    fun `a_legacy_stamp_zero_is_never_earlier_than_a_dated_choice_whatever_the_snapshot`() {
        // Rule A (#813): stamp 0 yields to any dated stamp, including Long.MAX_VALUE with a lexically greater snapshot.
        assertFalse(MutedGenreChoiceOrder.isEarlier(0L, small, Long.MAX_VALUE, large))
        assertTrue(MutedGenreChoiceOrder.isEarlier(Long.MAX_VALUE, large, 0L, small))
        assertFalse(MutedGenreChoiceOrder.isEarlier(0L, small, 1_000L, large))
        assertTrue(MutedGenreChoiceOrder.isEarlier(1_000L, large, 0L, small))
    }

    @Test
    fun `two_legacy_stamps_zero_break_the_tie_on_the_snapshot`() {
        assertTrue(MutedGenreChoiceOrder.isEarlier(0L, small, 0L, large))
        assertFalse(MutedGenreChoiceOrder.isEarlier(0L, large, 0L, small))
    }

    @Test
    fun `dated_stamps_compare_by_value_and_break_a_tie_on_the_snapshot`() {
        assertTrue(MutedGenreChoiceOrder.isEarlier(1_000L, large, 2_000L, small))
        assertFalse(MutedGenreChoiceOrder.isEarlier(2_000L, small, 1_000L, large))
        assertTrue(MutedGenreChoiceOrder.isEarlier(Long.MAX_VALUE - 1, large, Long.MAX_VALUE, small))
        assertTrue(MutedGenreChoiceOrder.isEarlier(1_000L, small, 1_000L, large))
        assertFalse(MutedGenreChoiceOrder.isEarlier(1_000L, large, 1_000L, small))
    }
}
