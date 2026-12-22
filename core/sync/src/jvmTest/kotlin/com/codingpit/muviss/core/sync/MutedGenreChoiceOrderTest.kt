package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1489: the marker's order is written in the client ([MutedGenreChoiceOrder]), in [FakeSupabaseServer] and in
 * Postgres (`discard_later_choice()`). `:core:testing` must not depend on `:core:sync`, so the fake keeps a copy of
 * its own, and this test holds the copies together: the pairs come from the pgTAP suite that runs them through the
 * trigger, so a copy that changes alone fails either here or there.
 */
class MutedGenreChoiceOrderTest {

    private data class Marker(val stamp: Long, val defaults: String)

    private class Pair(val name: String, val winner: Marker, val loser: Marker)

    private val pairs: List<Pair> = File(checkNotNull(System.getProperty("muviss.muted.genre.choice.order")))
        .readLines()
        .dropWhile { it != "-- pairs:begin" }
        .drop(1)
        .takeWhile { it != "-- pairs:end" }
        .map { line ->
            val match = checkNotNull(PAIR.matchEntire(line)) { "not a pair this test can read: $line" }
            val fields = match.groupValues
            Pair(fields[1], winner = Marker(fields[2].toLong(), fields[3]), loser = Marker(fields[4].toLong(), fields[5]))
        }

    @Test
    fun `the shared pairs are read and cover a legacy stamp and a tie`() {
        assertTrue(pairs.any { it.winner.stamp == 0L && it.loser.stamp > 0L }, "a stamp of 0 against a dated one")
        assertTrue(pairs.any { it.winner.stamp == it.loser.stamp && it.winner != it.loser }, "an equal-stamp tie")
    }

    @Test
    fun `the client order picks the winner of every shared pair`() {
        for (pair in pairs) {
            assertEquals(pair.winner != pair.loser, pair.winner.isEarlierThan(pair.loser), pair.name)
            assertFalse(pair.loser.isEarlierThan(pair.winner), "${pair.name}, the other way round")
        }
    }

    @Test
    fun `the fake server settles on the winner of every shared pair in both push orders`() {
        for (pair in pairs) {
            assertEquals(pair.winner, settle(pair.winner, pair.loser), "${pair.name}, stored first")
            assertEquals(pair.winner, settle(pair.loser, pair.winner), "${pair.name}, pushed second")
        }
    }

    private fun Marker.isEarlierThan(other: Marker) = MutedGenreChoiceOrder.isEarlier(stamp, defaults, other.stamp, other.defaults)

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

        /** `('name', 1000, 'winner', 2000, 'loser')`, with a comma after all but the last. */
        val PAIR = Regex("""\s*\('([^']+)', (\d+), '([^']*)', (\d+), '([^']*)'\),?""")
    }
}
