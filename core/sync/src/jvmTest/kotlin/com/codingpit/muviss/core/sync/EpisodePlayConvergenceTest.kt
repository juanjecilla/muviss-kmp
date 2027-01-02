package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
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

    /** [removedAt] on a merged tombstone is an inferred removal (#1709): the person's against an unmarked merge write. */
    private data class State(val deleted: Boolean, val merged: Boolean, val rewatch: Boolean, val removedAt: Long? = null) {
        val personRemoval get() = deleted && !merged
        val inferredRemoval get() = deleted && merged && removedAt != null && !rewatch
        val unmarkedMerge get() = merged && !rewatch && removedAt == null
        override fun toString() = "deleted=$deleted merged=$merged rewatch=$rewatch removedAt=$removedAt"
    }

    private val flags = listOf(false, true)
    private val states = flags.flatMap { d -> flags.flatMap { m -> flags.map { r -> State(d, m, r) } } } +
        State(deleted = true, merged = true, rewatch = false, removedAt = 500L)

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
            device.device.database.episodePlayQueries.upsertFromElsewhere(
                PLAY, EPISODE, SHOW.toString(), 1_000L, localStamp, dirty, local.deleted, local.rewatch, local.merged, local.removedAt,
            )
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
        val onServer = State(stored.flag("deleted"), stored.flag("merged"), stored.flag("rewatch"), stored.long("removed_at_epoch_ms"))
        val deviceRow = device.device.database.episodePlayQueries.selectById(PLAY).executeAsOne()
        val onDevice = State(deviceRow.deleted, deviceRow.merged, deviceRow.rewatch, deviceRow.removedAtEpochMs)
        return when {
            deviceRow.isDirty -> "device row still dirty"
            onDevice != onServer -> "device holds $onDevice, server $onServer"
            onServer.deleted && onServer.merged && onServer.rewatch -> "a marked merge tombstone"
            (server.rewatch || (dirty && local.rewatch)) && !onServer.rewatch -> "the mark was lost"
            server.personRemoval && local.merged && !onServer.personRemoval -> "the merge overrode the server's removal"
            dirty && local.personRemoval && server.merged && !onServer.personRemoval -> "the merge overrode the device's removal"
            server.inferredRemoval && dirty && local.unmarkedMerge && !onServer.deleted -> "the merge overrode the server's inferred removal"
            dirty && local.inferredRemoval && server.unmarkedMerge && !onServer.deleted -> "the merge overrode the device's inferred removal"
            else -> null
        }
    }

    // --- Several viewings of one episode: the removal's time, not a stamp, is what a later viewing is compared with. ---

    /** #1709 r4: an inferred removal keeps the person's removal time, so a regrouping does not catch a later viewing. */
    @Test
    fun a_regrouped_inferred_removal_still_compares_with_the_persons_removal() = runTest {
        val database = seededWithRewatch()
        localPlay(database, at = 600 * SECOND, updatedAt = 660 * SECOND, deleted = true)
        localPlay(database, at = 630 * SECOND, deleted = true, merged = true)
        localPlay(database, at = 720 * SECOND)
        reconcile(database, now = 5 * DAY)
        assertEquals(660 * SECOND, database.episodePlayQueries.selectById(playId(630 * SECOND)).awaitAsOne().removedAtEpochMs)

        // An offline tick lands before the removed viewing: it now anchors that one, and 630 s anchors 720 s.
        localPlay(database, at = 315 * SECOND)
        reconcile(database, now = 6 * DAY)

        assertEquals(listOf(720 * SECOND, REWATCH_AT), live(database))
    }

    /** #1709 r4: a merge tombstone left alone once its live anchor is found removed comes back. */
    @Test
    fun the_merge_tombstone_left_after_a_removed_anchor_comes_back() = runTest {
        val database = inMemoryDatabase()
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, 12 * MINUTE, false)
        localPlay(database, at = 10 * MINUTE, updatedAt = 11 * MINUTE, deleted = true)
        localPlay(database, at = 10 * MINUTE + 30 * SECOND)
        localPlay(database, at = 12 * MINUTE, updatedAt = 14 * MINUTE, deleted = true, merged = true)

        reconcile(database, now = 15 * MINUTE)

        assertEquals(listOf(12 * MINUTE), live(database))
    }

    /** #1709 r4: a removal whose stamp moved past the removal (a restore or the server) keeps its time. */
    @Test
    fun a_removal_stamped_later_than_it_happened_does_not_catch_a_later_viewing() = runTest {
        val database = seededWithRewatch()
        localPlay(database, at = 9 * MINUTE, updatedAt = 20 * MINUTE, deleted = true, removedAt = 10 * MINUTE)
        localPlay(database, at = 11 * MINUTE)

        reconcile(database, now = DAY)

        assertEquals(listOf(11 * MINUTE, REWATCH_AT), live(database))

        // The server takes the same time when it lets an older removal win over a newer merge write.
        val backend = FakeSupabaseServer()
        backend.seed("episode_play", "alice", serverPlay(stamp = 20 * MINUTE, deleted = false, merged = true))
        backend.seed("episode_play", "alice", serverPlay(stamp = 10 * MINUTE, deleted = true, merged = false))
        val stored = backend.row("episode_play", "alice", PLAY)!!
        assertEquals(20 * MINUTE, stored.long("updated_at_epoch_ms"))
        assertEquals(10 * MINUTE, stored.long("removed_at_epoch_ms"))
    }

    /** #1709 r4 (the review's body): a rewatch rebuilt unmarked and inferred removed comes back with its mark. */
    @Test
    fun an_inferred_removal_comes_back_when_its_mark_arrives() = runTest {
        val database = seededWithRewatch()
        localPlay(database, at = 0L, updatedAt = 3 * MINUTE, deleted = true)
        localPlay(database, at = 2 * MINUTE)
        reconcile(database, now = DAY)
        assertEquals(listOf(REWATCH_AT), live(database))

        // The marked copy, stamped before the inferred removal: the pull keeps the local row and takes the mark.
        RemoteApplier(database, FakeClock(DAY)).applyPage(markedPage(at = 2 * MINUTE))
        reconcile(database, now = 2 * DAY)

        assertEquals(listOf(2 * MINUTE, REWATCH_AT), live(database))
        val revived = database.episodePlayQueries.selectById(playId(2 * MINUTE)).awaitAsOne()
        assertTrue(revived.rewatch && revived.isDirty && revived.removedAtEpochMs == null)

        // On the server: an unmarked merge write does not bring the inferred removal back, a stale marked one does.
        val backend = FakeSupabaseServer()
        backend.seed("episode_play", "alice", serverPlay(stamp = DAY, deleted = true, merged = true, removedAt = 3 * MINUTE))
        backend.seed("episode_play", "alice", serverPlay(stamp = 2 * DAY, deleted = false, merged = true))
        assertEquals(true, backend.row("episode_play", "alice", PLAY)!!.flag("deleted"))
        backend.seed("episode_play", "alice", serverPlay(stamp = 1_000L, deleted = false, merged = false, rewatch = true))
        val stored = backend.row("episode_play", "alice", PLAY)!!
        assertEquals(listOf(false, true), listOf(stored.flag("deleted"), stored.flag("rewatch")))
        assertEquals(JsonNull, stored.getValue("removed_at_epoch_ms"))
    }

    /**
     * #1709 r5 (5068009370): the same plays reach the same viewings in every arrival order, with a merge after each.
     * E 315 s, P 600 s removed at 660 s, Q 630 s and T 915 s. E and Q are within the window of P and recorded before
     * its removal; T is not within it. An inference drawn from an earlier inference made Q's removal depend on the order.
     */
    @Test
    fun inferred_removals_do_not_depend_on_arrival_order() = runTest {
        val arrivals: List<suspend (MuvissDatabase) -> Unit> = listOf(
            { localPlay(it, at = 315 * SECOND) },
            { localPlay(it, at = 600 * SECOND, updatedAt = 660 * SECOND, deleted = true) },
            { localPlay(it, at = 630 * SECOND) },
            { localPlay(it, at = 915 * SECOND) },
        )
        val outcomes = permutations(arrivals.indices.toList()).associateWith { order ->
            val database = seededWithRewatch()
            order.forEachIndexed { step, index ->
                arrivals[index](database)
                reconcile(database, now = DAY + step)
            }
            live(database)
        }
        assertEquals(setOf(listOf(915 * SECOND, REWATCH_AT)), outcomes.values.toSet(), outcomes.toString())
    }

    /** #1709 r5 (5068009377): a pending, newer, unmarked merge revival gives way to a pulled inferred removal now. */
    @Test
    fun a_pulled_inferred_removal_beats_a_pending_unmarked_merge_revival() = runTest {
        val database = inMemoryDatabase()
        database.episodePlayQueries.upsertFromElsewhere(PLAY, EPISODE, SHOW.toString(), 1_000L, 5_000L, true, false, false, true, null)

        RemoteApplier(database, FakeClock(DAY)).applyPage(inferredRemovalPage(rewatch = false))

        val row = database.episodePlayQueries.selectById(PLAY).awaitAsOne()
        assertEquals(listOf(true, true, false), listOf(row.deleted, row.merged, row.isDirty))
        assertEquals(3_000L, row.removedAtEpochMs)
    }

    /** #1709 r5 (5068009377): a marked revival is a rewatch the person recorded, and an inferred removal never beats it. */
    @Test
    fun a_pending_marked_revival_keeps_over_a_pulled_inferred_removal() = runTest {
        val database = inMemoryDatabase()
        database.episodePlayQueries.upsertFromElsewhere(PLAY, EPISODE, SHOW.toString(), 1_000L, 5_000L, true, false, true, true, null)

        RemoteApplier(database, FakeClock(DAY)).applyPage(inferredRemovalPage(rewatch = false))

        val row = database.episodePlayQueries.selectById(PLAY).awaitAsOne()
        assertEquals(listOf(false, true, true), listOf(row.deleted, row.rewatch, row.isDirty))
    }

    /**
     * #1709 r5 (the review's body): removing one viewing writes that viewing alone, so a rewatch inferred removed in
     * another viewing's window still comes back when its mark arrives.
     */
    @Test
    fun removing_another_viewing_leaves_an_inferred_removal_its_mark_can_bring_back() = runTest {
        val database = seededWithRewatch()
        localPlay(database, at = 0L, updatedAt = 3 * MINUTE, deleted = true)
        localPlay(database, at = 2 * MINUTE)
        reconcile(database, now = DAY)
        val inferred = database.episodePlayQueries.selectById(playId(2 * MINUTE)).awaitAsOne()

        // The person removes the rewatch three days later: a viewing outside the inferred removal's window.
        database.episodePlayQueries.deleteById(updatedAtEpochMs = 4 * DAY, id = playId(REWATCH_AT))
        assertEquals(inferred, database.episodePlayQueries.selectById(playId(2 * MINUTE)).awaitAsOne())

        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, 5 * DAY, false)
        RemoteApplier(database, FakeClock(5 * DAY)).applyPage(markedPage(at = 2 * MINUTE))
        reconcile(database, now = 5 * DAY)

        assertEquals(listOf(2 * MINUTE), live(database))
    }

    /**
     * #1709 r6 (5068262168): a device whose clock is six minutes ahead removes a viewing. The server clamps the stamp
     * to its own time plus a minute, and keeps the removal's time, so another device folds the duplicate recorded at
     * five and a half minutes into the removal exactly as the removing device would.
     */
    @Test
    fun a_removal_from_a_clock_ahead_infers_the_same_duplicates_on_every_device() = runTest {
        val serverNow = DAY
        val backend = FakeSupabaseServer(serverClock = { serverNow })
        val watchedAt = serverNow + 5 * MINUTE
        val removedAt = serverNow + 6 * MINUTE
        val removing = seededWithRewatch()
        localPlay(removing, at = watchedAt)
        removing.episodePlayQueries.deleteById(updatedAtEpochMs = removedAt, id = playId(watchedAt))
        val sent = removing.episodePlayQueries.selectById(playId(watchedAt)).awaitAsOne()
        assertEquals(removedAt, sent.removedAtEpochMs)

        backend.seed("episode_play", "alice", aheadRemoval(watchedAt, removedAt))
        val stored = backend.row("episode_play", "alice", playId(watchedAt))!!
        assertEquals(serverNow + MINUTE, stored.long("updated_at_epoch_ms"))
        assertEquals(removedAt, stored.long("removed_at_epoch_ms"))

        val other = seededWithRewatch()
        localPlay(other, at = serverNow + 5 * MINUTE + 30 * SECOND)
        RemoteApplier(other, FakeClock(serverNow)).applyPage(
            SyncPage(
                SyncTable.EPISODE_PLAY,
                SyncChangeSet(
                    episodePlays = listOf(
                        EpisodePlayChange(
                            playId(watchedAt), EPISODE, SHOW.toString(), watchedAt, updatedAtEpochMs = stored.long("updated_at_epoch_ms")!!,
                            deleted = true, rewatch = false, merged = false, removedAtEpochMs = stored.long("removed_at_epoch_ms"),
                        ),
                    ),
                ),
                SyncCursor(0L),
            ),
        )
        reconcile(other, now = serverNow)
        localPlay(removing, at = serverNow + 5 * MINUTE + 30 * SECOND)
        reconcile(removing, now = removedAt)

        assertEquals(listOf(REWATCH_AT), live(other))
        assertEquals(live(removing), live(other))
    }

    /**
     * #1709 r7 (5068547307): removing a marked rewatch leaves the viewing it repeats, before it or after it (a slow
     * clock on the device that recorded the rewatch).
     */
    @Test
    fun removing_a_rewatch_keeps_the_viewing_it_repeats() = runTest {
        listOf(0L to 2 * MINUTE, 2 * MINUTE to 0L).forEach { (original, rewatch) ->
            val database = inMemoryDatabase()
            database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, original, false)
            localPlay(database, at = original)
            localPlay(database, at = rewatch, updatedAt = 3 * MINUTE, deleted = true, rewatch = true, removedAt = 3 * MINUTE)

            reconcile(database, now = DAY)

            assertEquals(listOf(original), live(database), "original at $original, rewatch at $rewatch")
        }
    }

    /**
     * #1709 r8 (5068769470): removing the last viewing leaves the episode unseen, but the person removed that viewing
     * alone. The merge tombstone folded into it becomes an inferred removal, not theirs: a later tick does not bring
     * it back, and its mark, recorded on another device, does.
     */
    @Test
    fun removing_the_last_viewing_infers_its_merge_tombstones_without_making_them_the_persons() = runTest {
        val database = inMemoryDatabase()
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, 0L, false)
        localPlay(database, at = 0L)
        localPlay(database, at = MINUTE, updatedAt = 2 * MINUTE, deleted = true, merged = true)
        database.episodePlayQueries.deleteById(updatedAtEpochMs = 10 * MINUTE, id = playId(0L))
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, false, 10 * MINUTE, true)

        reconcile(database, now = DAY)

        val folded = database.episodePlayQueries.selectById(playId(MINUTE)).awaitAsOne()
        assertEquals(listOf(true, true), listOf(folded.deleted, folded.merged), "an inferred removal")
        assertEquals(10 * MINUTE, folded.removedAtEpochMs)

        localPlay(database, at = 2 * DAY)
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, 2 * DAY, true)
        reconcile(database, now = 2 * DAY)
        assertEquals(listOf(2 * DAY), live(database))

        RemoteApplier(database, FakeClock(3 * DAY)).applyPage(markedPage(at = MINUTE))
        reconcile(database, now = 3 * DAY)
        assertEquals(listOf(MINUTE, 2 * DAY), live(database))
    }

    /** #1709 r8: a clear on another device reaches a merge tombstone only this one has, and it stays removed. */
    @Test
    fun a_clear_elsewhere_removes_a_merge_tombstone_it_never_saw() = runTest {
        val database = inMemoryDatabase()
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, 0L, false)
        localPlay(database, at = 0L)
        localPlay(database, at = MINUTE, updatedAt = 2 * MINUTE, deleted = true, merged = true)
        // What the clear sent: the viewing it had, the person's, and the un-tick.
        localPlay(database, at = 0L, updatedAt = 10 * MINUTE, deleted = true, removedAt = 10 * MINUTE)
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, false, 10 * MINUTE, false)

        reconcile(database, now = DAY)
        assertEquals(emptyList(), live(database))
        assertEquals(10 * MINUTE, database.episodePlayQueries.selectById(playId(MINUTE)).awaitAsOne().removedAtEpochMs)

        localPlay(database, at = 2 * DAY)
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, 2 * DAY, true)
        reconcile(database, now = 2 * DAY)
        assertEquals(listOf(2 * DAY), live(database))
    }

    private fun aheadRemoval(watchedAt: Long, removedAt: Long) = JsonObject(
        mapOf(
            "id" to JsonPrimitive(playId(watchedAt)),
            "episode_id" to JsonPrimitive(EPISODE),
            "media_id" to JsonPrimitive(SHOW.toString()),
            "watched_at_epoch_ms" to JsonPrimitive(watchedAt),
            "updated_at_epoch_ms" to JsonPrimitive(removedAt),
            "deleted" to JsonPrimitive(true),
            "merged" to JsonPrimitive(false),
            "rewatch" to JsonPrimitive(false),
            "removed_at_epoch_ms" to JsonPrimitive(removedAt),
        ),
    )

    private fun inferredRemovalPage(rewatch: Boolean) = SyncPage(
        SyncTable.EPISODE_PLAY,
        SyncChangeSet(
            episodePlays = listOf(
                EpisodePlayChange(
                    PLAY, EPISODE, SHOW.toString(), 1_000L, updatedAtEpochMs = 4_000L, deleted = true, rewatch = rewatch,
                    merged = true, removedAtEpochMs = 3_000L,
                ),
            ),
        ),
        SyncCursor(0L),
    )

    private fun <T> permutations(items: List<T>): List<List<T>> = if (items.size <= 1) {
        listOf(items)
    } else {
        items.flatMap { head -> permutations(items - head).map { listOf(head) + it } }
    }

    /** Seen, with a marked rewatch days later that keeps it seen whatever happens to the first viewing. */
    private suspend fun seededWithRewatch(): MuvissDatabase = inMemoryDatabase().also { database ->
        database.episodeProgressQueries.upsert(EPISODE, SHOW.toString(), 1L, 1L, true, REWATCH_AT, false)
        localPlay(database, at = REWATCH_AT, rewatch = true)
    }

    @Suppress("LongParameterList") // a row builder: every column is a named default a test may override
    private suspend fun localPlay(
        database: MuvissDatabase,
        at: Long,
        updatedAt: Long = at,
        deleted: Boolean = false,
        merged: Boolean = false,
        rewatch: Boolean = false,
        removedAt: Long? = null,
    ) = database.episodePlayQueries.upsertFromElsewhere(playId(at), EPISODE, SHOW.toString(), at, updatedAt, false, deleted, rewatch, merged, removedAt)

    private suspend fun reconcile(database: MuvissDatabase, now: Long) = RemoteApplier(database, FakeClock(now)).reconcile(setOf(SHOW.toString())) {}

    private suspend fun live(database: MuvissDatabase): List<Long> = database.episodePlayQueries.selectAll().awaitAsList().filter { it.episodeId == EPISODE }.map { it.watchedAtEpochMs }.sorted()

    private fun markedPage(at: Long) = SyncPage(
        SyncTable.EPISODE_PLAY,
        SyncChangeSet(
            episodePlays = listOf(
                EpisodePlayChange(playId(at), EPISODE, SHOW.toString(), at, updatedAtEpochMs = at, deleted = false, rewatch = true),
            ),
        ),
        SyncCursor(0L),
    )

    private fun serverPlay(stamp: Long, deleted: Boolean, merged: Boolean, rewatch: Boolean = false, removedAt: Long? = null) = JsonObject(
        mapOf(
            "id" to JsonPrimitive(PLAY),
            "episode_id" to JsonPrimitive(EPISODE),
            "media_id" to JsonPrimitive(SHOW.toString()),
            "watched_at_epoch_ms" to JsonPrimitive(1_000L),
            "updated_at_epoch_ms" to JsonPrimitive(stamp),
            "deleted" to JsonPrimitive(deleted),
            "merged" to JsonPrimitive(merged),
            "rewatch" to JsonPrimitive(rewatch),
            "removed_at_epoch_ms" to (removedAt?.let { JsonPrimitive(it) } ?: JsonNull),
        ),
    )

    private fun JsonObject.long(name: String) = getValue(name).jsonPrimitive.longOrNull

    private fun playId(at: Long) = "$EPISODE@$at"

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
            "removed_at_epoch_ms" to (state.removedAt?.let { JsonPrimitive(it) } ?: JsonNull),
        ),
    )

    private fun JsonObject.flag(name: String) = getValue(name).jsonPrimitive.content.toBoolean()

    private companion object {
        val EPISODE = "$SHOW/1/1"
        val PLAY = "$EPISODE@1000"
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val DAY = 86_400_000L
        const val REWATCH_AT = 3 * DAY
    }
}
