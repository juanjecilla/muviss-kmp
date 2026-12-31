package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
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

    /**
     * #1489: the fake server keeps its own copy of the order, so the same pairs the pgTAP suite runs through
     * `discard_later_choice()` (muted_genre_choice_earliest.test.sql) must settle to the same winner there, in both
     * push orders. The pairs are inlined: `:core:testing` cannot depend on `:core:sync`, so the check lives here.
     */
    @Test
    fun `the fake server settles on the client's winner of every pair in both push orders`() {
        val pairs = listOf(
            // A legacy conversion yields to a dated choice, whatever its snapshot.
            Marker(2_000L, "tv:10767:Talk") to Marker(0L, "tv:10800:Legacy"),
            // The earlier dated stamp wins.
            Marker(1_000L, "tv:10767:Talk") to Marker(2_000L, "tv:10763:News"),
            // Two legacy conversions break the tie on the snapshot's bytes.
            Marker(0L, "tv:10763:News") to Marker(0L, "tv:10800:Legacy"),
            // Equal dated stamps break the tie on the snapshot's bytes.
            Marker(1_000L, "tv:10763:News") to Marker(1_000L, "tv:10767:Talk"),
        )
        for ((winner, loser) in pairs) {
            assertTrue(MutedGenreChoiceOrder.isEarlier(winner.stamp, winner.defaults, loser.stamp, loser.defaults))
            assertEquals(winner, settle(winner, loser), "${winner.defaults} stored first")
            assertEquals(winner, settle(loser, winner), "${winner.defaults} pushed second")
        }
    }

    private data class Marker(val stamp: Long, val defaults: String)

    private fun settle(first: Marker, second: Marker): Marker {
        val server = FakeSupabaseServer()
        server.seed(TABLE, ACCOUNT, first.toRow())
        server.seed(TABLE, ACCOUNT, second.toRow())
        val stored = server.rows(TABLE, ACCOUNT).single()
        return Marker(stored.text("updated_at_epoch_ms").toLong(), stored.text("defaults_at_choice"))
    }

    private fun Marker.toRow(): JsonObject = buildJsonObject {
        put("defaults_at_choice", defaults)
        put("updated_at_epoch_ms", stamp)
    }

    private fun JsonObject.text(column: String): String = getValue(column).jsonPrimitive.content

    private companion object {
        const val ACCOUNT = "alice"
        const val TABLE = "muted_genre_choice"
    }
}
