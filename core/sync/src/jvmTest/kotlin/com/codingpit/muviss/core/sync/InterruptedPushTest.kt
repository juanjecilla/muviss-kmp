package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIsNot

private const val MINUTE = 60_000L
private const val START = TODAY_EPOCH_DAY * 86_400_000L

/**
 * A push that stops after the ticks and before the viewings (#1681). The other device sees a tick with no viewing and
 * writes one at the tick's stamp. A tick can be stamped after the moment it was watched, so that stand-in is not the
 * same row as the real viewing, and can be further from it than the near-duplicate merge looks.
 */
class InterruptedPushTest {

    private val server = FakeSupabaseServer(serverClock = { START + 60 * MINUTE })
    private val ahead = AppDevice(server).apply { at(30 * MINUTE) }
    private val behind = AppDevice(server).apply { at(20 * MINUTE) }
    private val episode = episodeIds(1).single()

    /** [device]'s ticks arrive and its viewings do not. [other] syncs twice in between, so its stand-in is sent too. */
    private suspend fun interruptedPush(device: AppDevice, other: AppDevice) {
        server.failWith(status = 503) { it.table == "episode_play" && it.isUpsert }
        assertIsNot<SyncOutcome.Success>(device.sync())
        server.clearFailures()
        repeat(2) { other.sync() }
    }

    private suspend fun settle() = repeat(2) {
        behind.sync()
        ahead.sync()
    }

    private fun assertViewings(vararg minutes: Long) {
        val expected = minutes.map { START + it * MINUTE }
        assertEquals(expected, ahead.device.livePlays(SHOW.toString()).map { it.watchedAtEpochMs }.sorted(), "ahead")
        assertEquals(expected, behind.device.livePlays(SHOW.toString()).map { it.watchedAtEpochMs }.sorted(), "behind")
        val served = server.rows("episode_play", "alice").filterNot { it.getValue("deleted").jsonPrimitive.boolean }
        assertEquals(expected, served.map { it.getValue("watched_at_epoch_ms").jsonPrimitive.long }.sorted(), "server")
    }

    private suspend fun unTickedOnBoth() {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.setSeen(episode, seen = true)
        ahead.progress.setSeen(episode, seen = false)
        ahead.sync()
        behind.sync()
    }

    @Test
    fun a_tick_on_the_slower_device_after_an_un_tick_is_one_viewing() = runTest {
        unTickedOnBoth()

        behind.progress.setSeen(episode, seen = true)
        interruptedPush(behind, other = ahead)
        settle()

        assertViewings(20)
    }

    @Test
    fun a_rewatch_logged_before_the_first_viewing_arrives_is_kept() = runTest {
        unTickedOnBoth()

        behind.progress.setSeen(episode, seen = true)
        interruptedPush(behind, other = ahead)
        ahead.at(50 * MINUTE)
        ahead.progress.recordPlay(episode)
        settle()

        assertViewings(20, 50)
    }

    @Test
    fun a_viewing_dated_earlier_is_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.recordFirstPlays(listOf(episode), watchedAtEpochMs = START)
        interruptedPush(ahead, other = behind)
        settle()

        assertViewings(0)
    }

    @Test
    fun a_first_tick_is_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        behind.progress.setSeen(episode, seen = true)
        interruptedPush(behind, other = ahead)
        settle()

        assertViewings(20)
    }
}
