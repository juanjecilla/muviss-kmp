package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.feature.progress.api.EpisodePlay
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

    private var serverMinute = 60L
    private val server = FakeSupabaseServer(serverClock = { START + serverMinute * MINUTE })
    private val ahead = AppDevice(server).apply { at(30 * MINUTE) }
    private val behind = AppDevice(server).apply { at(20 * MINUTE) }
    private val episode = episodeIds(1).single()

    /** [device]'s ticks arrive and its viewings do not. [other] syncs twice in between, so its stand-in is sent too. */
    private suspend fun interruptedPush(device: AppDevice, other: AppDevice, otherSyncs: Int = 2) {
        server.failWith(status = 503) { it.table == "episode_play" && it.isUpsert }
        assertIsNot<SyncOutcome.Success>(device.sync())
        server.clearFailures()
        repeat(otherSyncs) { other.sync() }
    }

    /** A removal is written on one sync and sent on the next, so a device that only finds it at the end needs a third round. */
    private suspend fun settle(rounds: Int = 2) = repeat(rounds) {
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

    /** #1800: the tick takes a new stamp and nothing was watched, so the viewing it stands for has to follow it. */
    @Test
    fun ticking_an_episode_already_seen_leaves_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.setSeen(episode, seen = true)
        ahead.at(45 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind)
        settle()

        assertViewings(30)
    }

    @Test
    fun ticking_seen_episodes_in_bulk_leaves_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.setSeen(episode, seen = true)
        ahead.at(45 * MINUTE)
        ahead.progress.setSeenBulk(listOf(episode), seen = true)
        interruptedPush(ahead, other = behind)
        settle()

        assertViewings(30)
    }

    @Test
    fun removing_the_latest_of_several_viewings_leaves_the_others() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        listOf(10, 20, 30).forEach { minute ->
            ahead.at(minute * MINUTE)
            ahead.progress.recordPlay(episode)
        }
        ahead.at(45 * MINUTE)
        ahead.progress.removeLatestPlay(episode)
        interruptedPush(ahead, other = behind)
        settle()

        assertViewings(10, 20)
    }

    @Test
    fun removing_one_viewing_by_id_leaves_the_others() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(10 * MINUTE)
        ahead.progress.recordPlay(episode)
        ahead.at(30 * MINUTE)
        ahead.progress.recordPlay(episode)
        ahead.at(45 * MINUTE)
        ahead.progress.removePlay(EpisodePlay.idOf(episode, START + 10 * MINUTE))
        interruptedPush(ahead, other = behind)
        settle()

        assertViewings(30)
    }

    @Test
    fun removing_the_latest_viewing_on_the_slower_device_leaves_the_others() = runTest {
        unTickedOnBoth()
        behind.progress.recordPlay(episode)
        behind.at(28 * MINUTE)
        behind.progress.recordPlay(episode)
        behind.at(29 * MINUTE)
        behind.progress.removeLatestPlay(episode)
        interruptedPush(behind, other = ahead)
        settle()

        assertViewings(20)
    }

    /** The stand-in is dated at the tick that was sent, so an edit made before the next sync must not lose that date. */
    @Test
    fun ticking_again_after_the_interruption_leaves_one_viewing() = runTest {
        unTickedOnBoth()
        behind.progress.setSeen(episode, seen = true)
        interruptedPush(behind, other = ahead)
        behind.at(45 * MINUTE)
        behind.progress.setSeen(episode, seen = true)
        settle()

        assertViewings(20)
    }

    @Test
    fun removing_the_latest_viewing_after_the_interruption_leaves_the_others() = runTest {
        unTickedOnBoth()
        behind.progress.recordPlay(episode)
        behind.at(28 * MINUTE)
        behind.progress.recordPlay(episode)
        interruptedPush(behind, other = ahead)
        behind.at(45 * MINUTE)
        behind.progress.removeLatestPlay(episode)
        settle()

        assertViewings(20)
    }

    @Test
    fun ticking_twice_after_the_interruption_leaves_one_viewing() = runTest {
        unTickedOnBoth()
        behind.progress.setSeen(episode, seen = true)
        interruptedPush(behind, other = ahead)
        listOf(45, 46).forEach { minute ->
            behind.at(minute * MINUTE)
            behind.progress.setSeen(episode, seen = true)
        }
        settle()

        assertViewings(20)
    }

    @Test
    fun removing_two_viewings_after_the_interruption_leaves_the_first() = runTest {
        unTickedOnBoth()
        listOf(10, 16, 22).forEach { minute ->
            behind.at(minute * MINUTE)
            behind.progress.recordPlay(episode)
        }
        interruptedPush(behind, other = ahead)
        listOf(45, 46).forEach { minute ->
            behind.at(minute * MINUTE)
            behind.progress.removeLatestPlay(episode)
        }
        settle()

        assertViewings(10)
    }

    /** The other device already has a viewing that was sent, so no stand-in is written and nothing needs to follow the tick. */
    @Test
    fun a_viewing_already_sent_is_not_sent_again_by_a_new_tick() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.setSeen(episode, seen = true)
        ahead.sync()
        val sent = ahead.device.livePlays(SHOW.toString()).single()
        ahead.at(45 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)

        assertEquals(sent, ahead.device.livePlays(SHOW.toString()).single())
        settle()
        assertViewings(30)
    }

    /** #1800: the server caps the tick at its own time plus a minute, so the other device's stand-in is dated there, before the viewing. */
    @Test
    fun a_tick_on_a_device_with_a_fast_clock_is_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind)
        serverMinute = 65
        ahead.at(95 * MINUTE)
        settle(rounds = 3)

        assertViewings(90)
    }

    @Test
    fun a_stand_in_sent_after_the_fast_device_recovered_is_removed() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind, otherSyncs = 1)
        serverMinute = 65
        ahead.at(95 * MINUTE)
        ahead.sync()
        settle(rounds = 3)

        assertViewings(90)
    }

    /** The tick is applied and the cycle stops before the viewings, so the next pull no longer sees the tick come back capped. */
    @Test
    fun a_pull_that_stops_after_the_capped_tick_still_leaves_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind)
        serverMinute = 65
        server.failWith(status = 503) { it.table == "episode_play" && !it.isUpsert }
        assertIsNot<SyncOutcome.Success>(ahead.sync())
        server.clearFailures()
        settle(rounds = 3)

        assertViewings(90)
    }

    @Test
    fun a_viewing_dated_earlier_on_a_device_with_a_fast_clock_is_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.recordFirstPlays(listOf(episode), watchedAtEpochMs = START)
        interruptedPush(ahead, other = behind)
        serverMinute = 65
        settle(rounds = 3)

        assertViewings(0)
    }

    /** Within five minutes the near-duplicate merge keeps the earlier one on every device, so removing it as well would leave none. */
    @Test
    fun a_fast_clock_within_the_merge_window_leaves_the_earlier_date() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(64 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind)
        serverMinute = 62
        ahead.sync()
        settle(rounds = 3)

        assertViewings(61)
    }

    @Test
    fun a_rewatch_on_another_device_is_kept_when_the_fast_device_recovers() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        ahead.sync()
        behind.sync()
        serverMinute = 80
        behind.at(75 * MINUTE)
        behind.progress.recordPlay(episode)
        behind.sync()
        settle(rounds = 3)

        assertViewings(75, 90)
    }

    /** #1966: the tick that comes back is the other device's own, not this one's capped, so its viewing is nobody's stand-in. */
    @Test
    fun a_tick_the_other_device_made_itself_keeps_its_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind, otherSyncs = 0)
        serverMinute = 80
        behind.at(75 * MINUTE)
        behind.progress.setSeen(episode, seen = true)
        behind.sync()
        ahead.at(110 * MINUTE)
        settle(rounds = 3)

        assertViewings(75, 90)
    }

    @Test
    fun a_viewing_dated_earlier_does_not_cost_the_other_device_its_own() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.recordFirstPlays(listOf(episode), watchedAtEpochMs = START)
        interruptedPush(ahead, other = behind, otherSyncs = 0)
        serverMinute = 80
        behind.at(75 * MINUTE)
        behind.progress.setSeen(episode, seen = true)
        behind.sync()
        ahead.at(110 * MINUTE)
        settle(rounds = 3)

        assertViewings(0, 75)
    }

    /** A third device wrote a stand-in for the capped tick before another device's own tick replaced it on the server. */
    @Test
    fun a_stand_in_goes_and_the_other_devices_own_viewing_stays() = runTest {
        val third = AppDevice(server).apply { at(20 * MINUTE) }
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = third)
        serverMinute = 80
        behind.at(75 * MINUTE)
        behind.progress.setSeen(episode, seen = true)
        behind.sync()
        ahead.at(110 * MINUTE)
        settle(rounds = 3)

        assertViewings(75, 90)
    }

    @Test
    fun ticking_again_on_a_fast_device_after_the_interruption_leaves_one_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind)
        serverMinute = 65
        ahead.at(95 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        settle(rounds = 3)

        assertViewings(90)
    }

    @Test
    fun a_rewatch_on_the_other_device_before_the_fast_one_recovers_leaves_two_viewings() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        interruptedPush(ahead, other = behind)
        serverMinute = 80
        behind.at(75 * MINUTE)
        behind.progress.recordPlay(episode)
        behind.sync()
        ahead.at(110 * MINUTE)
        settle(rounds = 3)

        assertViewings(75, 90)
    }

    /** The answer is about the tick that was sent. One made while it was on the wire keeps its own stamp and is sent next time. */
    @Test
    fun a_tick_made_while_a_capped_one_is_sent_stays_unsent() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(90 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        server.failWith(status = 503) { it.table == "episode_play" && it.isUpsert }
        server.onRequest = { request ->
            if (request.table == "episode_progress" && request.isUpsert) {
                server.onRequest = null
                ahead.at(91 * MINUTE)
                ahead.progress.setSeen(episode, seen = true)
            }
        }
        ahead.sync()

        val tick = ahead.device.progress(SHOW.toString()).single()
        assertEquals(START + 91 * MINUTE, tick.updatedAtEpochMs)
        assertEquals(true, tick.isDirty)
    }

    /** The tick held is the other device's, so an edit here must not give its stamp to a viewing of this device (#1966). */
    @Test
    fun ticking_again_over_the_other_devices_tick_keeps_its_viewing() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.at(50 * MINUTE)
        ahead.progress.setSeen(episode, seen = true)
        server.failWith(status = 503) { it.table == "episode_play" && it.isUpsert }
        ahead.sync()
        server.clearFailures()
        // Ticked here between this device's push and its pull, so the viewing is unsent when the later tick replaces its own.
        server.onRequest = { request ->
            if (request.table == "episode_progress" && request.isSelect) {
                server.onRequest = null
                behind.progress.setSeen(episode, seen = true)
            }
        }
        behind.sync()
        behind.at(21 * MINUTE)
        behind.progress.setSeen(episode, seen = true)
        settle(rounds = 3)

        assertViewings(20, 50)
    }
}
