package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * One viewing, every way a device and the server can disagree about it (#1709): the server's row over `deleted`,
 * `merged` and `rewatch`, against the device's over the same three plus `isDirty`, at an older, equal and newer
 * stamp. After a few syncs the two must hold the same row, and the rules the server enforces must hold on both:
 * the mark is kept, the merge never deletes a marked viewing, and a removal by the person beats the merge's state.
 *
 * No `episodeProgress` row, so reconciliation leaves a lone play alone: what is checked is push, ack and pull. The
 * second sweep writes the device's row while the first pull is in flight, after the push: the one moment a pulled
 * row meets a pending local edit, and what the pull's own precedence is for.
 */
class EpisodePlayConvergenceTest {

    private data class State(val deleted: Boolean, val merged: Boolean, val rewatch: Boolean) {
        val personRemoval get() = deleted && !merged
        override fun toString() = "deleted=$deleted merged=$merged rewatch=$rewatch"
    }

    private val flags = listOf(false, true)
    private val states = flags.flatMap { d -> flags.flatMap { m -> flags.map { r -> State(d, m, r) } } }

    @Test
    fun every_disagreement_over_one_viewing_converges_to_the_rules() = sweep(midPull = false)

    @Test
    fun an_edit_that_lands_while_the_viewing_is_pulled_converges_to_the_rules() = sweep(midPull = true)

    private fun sweep(midPull: Boolean) = runTest {
        val failures = mutableListOf<String>()
        // The server never stores a marked merge tombstone, so it is not a server state to start from.
        for (server in states.filterNot { it.deleted && it.merged && it.rewatch }) {
            for (local in states) {
                for (dirty in if (midPull) listOf(true) else flags) {
                    for (localStamp in listOf(1_000L, 2_000L, 3_000L)) {
                        val case = "server($server @2000) local($local dirty=$dirty @$localStamp)"
                        runCase(server, local, dirty, localStamp, midPull)?.let { failures += "$case: $it" }
                    }
                }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    private suspend fun runCase(server: State, local: State, dirty: Boolean, localStamp: Long, midPull: Boolean): String? {
        val backend = FakeSupabaseServer()
        val device = AppDevice(backend)
        device.at(500)
        device.sync()
        backend.seed("episode_play", "alice", row(server, 2_000L))
        val writeLocal: suspend () -> Unit = {
            device.device.database.episodePlayQueries.upsert(PLAY, EPISODE, SHOW.toString(), 1_000L, localStamp, dirty, local.deleted, local.rewatch, local.merged)
        }
        if (midPull) {
            var written = false
            backend.onRequest = { request ->
                if (!written && request.isSelect && request.table == "episode_play") {
                    written = true
                    writeLocal()
                }
            }
        } else {
            writeLocal()
        }
        device.at(10_000)
        repeat(3) { device.sync() }

        val stored = backend.row("episode_play", "alice", PLAY) ?: return "no server row"
        val onServer = State(stored.flag("deleted"), stored.flag("merged"), stored.flag("rewatch"))
        val deviceRow = device.device.database.episodePlayQueries.selectById(PLAY).executeAsOne()
        val onDevice = State(deviceRow.deleted, deviceRow.merged, deviceRow.rewatch)
        return when {
            deviceRow.isDirty -> "device row still dirty"
            onDevice != onServer -> "device holds $onDevice, server $onServer"
            onServer.deleted && onServer.merged && onServer.rewatch -> "a marked merge tombstone"
            (server.rewatch || (dirty && local.rewatch)) && !onServer.rewatch -> "the mark was lost"
            server.personRemoval && local.merged && !onServer.personRemoval -> "the merge overrode the server's removal"
            dirty && local.personRemoval && server.merged && !onServer.personRemoval -> "the merge overrode the device's removal"
            else -> null
        }
    }

    private fun row(state: State, stamp: Long) = JsonObject(
        mapOf(
            "id" to JsonPrimitive(PLAY),
            "episode_id" to JsonPrimitive(EPISODE),
            "media_id" to JsonPrimitive(SHOW.toString()),
            "watched_at_epoch_ms" to JsonPrimitive(1_000L),
            "updated_at_epoch_ms" to JsonPrimitive(stamp),
            "deleted" to JsonPrimitive(state.deleted),
            "merged" to JsonPrimitive(state.merged),
            "rewatch" to JsonPrimitive(state.rewatch),
        ),
    )

    private fun JsonObject.flag(name: String) = getValue(name).jsonPrimitive.content.toBoolean()

    private companion object {
        val EPISODE = "$SHOW/1/1"
        val PLAY = "$EPISODE@1000"
    }
}
