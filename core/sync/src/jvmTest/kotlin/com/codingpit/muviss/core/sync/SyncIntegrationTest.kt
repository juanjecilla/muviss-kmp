@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import app.cash.turbine.test
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val MINUTE = 60_000L
private const val DAY = 86_400_000L

/**
 * Two devices, each with its own real database and the app's real repositories,
 * and one [FakeSupabaseServer] between them. What is asserted is what a person
 * would see: the same library on both, and none of the states the audit found.
 *
 * Deliberately not a restatement of the unit suites: those pin one defect at a
 * time with hand-written rows. These drive the write paths the app actually
 * has, so a change to how a repository stamps or flags a row shows up here.
 */
class SyncIntegrationTest {

    private val movie = MediaId.tmdbMovie("603")
    private val second = MediaId.tmdbMovie("604")

    private fun newSetup(maxRows: Int = 1000): Triple<FakeSupabaseServer, AppDevice, AppDevice> {
        val server = FakeSupabaseServer(maxRows = maxRows)
        return Triple(server, AppDevice(server), AppDevice(server))
    }

    /** Everything a device holds for the ids a scenario touches, in the shape the backend sends, so two devices (or a device and the server) can be compared. */
    private fun AppDevice.snapshot(mediaIds: List<MediaId>, episodes: List<String> = emptyList(), lists: List<String> = emptyList()): SyncChangeSet {
        val db = device.database
        return SyncChangeSet(
            collectionEntries = mediaIds.mapNotNull { db.collectionEntryQueries.selectById(it.toString()).executeAsOneOrNull()?.toChange() },
            episodeProgress = episodes.mapNotNull { db.episodeProgressQueries.selectByEpisodeId(it).executeAsOneOrNull()?.toChange() },
            mediaLists = lists.mapNotNull { db.mediaListQueries.selectListById(it).executeAsOneOrNull()?.toChange() },
            triageDecisions = mediaIds.mapNotNull { db.triageDecisionQueries.selectById(it.toString()).executeAsOneOrNull()?.toChange() },
            episodePlays = db.episodePlayQueries.selectAll().executeAsList().map { it.toChange() }.sortedBy { it.id },
        )
    }

    private fun AppDevice.livePlayCount(mediaId: MediaId): Int = device.database.episodePlayQueries.selectAll().executeAsList().count { it.mediaId == mediaId.toString() }

    // --- convergence ------------------------------------------------------------

    @Test
    fun two_devices_converge_over_every_table_including_nulls_and_tombstones() = runTest {
        val (_, a, b) = newSetup()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 4))
        a.collection.upsertSnapshot(MediaDetails(MediaSummary(movie, "The Matrix", year = 1999)))
        a.collection.setRating(movie, 9)
        a.collection.setNote(movie, "loved it")
        a.collection.setFavorite(movie, true)
        a.progress.setSeenBulk(episodeIds(3), true)
        a.device.database.mediaListQueries.insertList("list-1", "Weekend", 1_000L, 1_000L, true, false)
        a.device.database.mediaListQueries.upsertEntry("list-1", movie.toString(), 1_000L, 1_000L, true, false)
        // Undo metadata that is not the default on any field: a stamp, and two viewing ids (#902, #790).
        val verdictViewings = episodeIds(3).take(2).map { EpisodePlay.idOf(it, 1_000L) }
        a.device.database.triageDecisionQueries.upsert(
            second.toString(), "movie", "SKIP", "Reloaded", null, 1_000L, true, 1_000L, true, false, true, 1_234L,
            verdictViewings.joinToString(","),
        )
        assertTrue(a.sync() is SyncOutcome.Success)
        assertTrue(b.sync() is SyncOutcome.Success)
        // The receiving device keeps the stamp and the viewing ids as the verdict wrote them.
        val verdictOnB = b.device.database.triageDecisionQueries.selectById(second.toString()).executeAsOne()
        assertEquals(1_234L, verdictOnB.entryAddedAtEpochMs)
        assertEquals(verdictViewings.joinToString(","), verdictOnB.tickedEpisodeIds)

        // Then the destructive half: clear a rating and a note, un-tick, remove, delete.
        a.at(5_000)
        a.collection.setRating(movie, null)
        a.collection.setNote(movie, null)
        a.progress.setSeen(episodeIds(3).first(), false)
        a.collection.remove(SHOW)
        a.device.database.mediaListQueries.softDeleteList(5_000L, "list-1")
        a.device.database.triageDecisionQueries.softDelete(5_000L, second.toString())
        a.sync()
        b.sync()

        val ids = listOf(movie, SHOW, second)
        val episodes = episodeIds(3).map { it.toString() }
        assertEquals(a.snapshot(ids, episodes, listOf("list-1")), b.snapshot(ids, episodes, listOf("list-1")))
        val onB = b.device.entry(movie.toString())!!
        assertNull(onB.rating, "the cleared rating arrived as a clear, not as the old value")
        assertNull(onB.note)
        assertTrue(b.device.entry(SHOW.toString())!!.deleted)
        assertTrue(b.device.database.mediaListQueries.selectListById("list-1").executeAsOne().deleted)
        assertEquals(false, b.device.progress(SHOW.toString()).first { it.episodeNumber == 1L }.seen)
    }

    // --- scale ------------------------------------------------------------------

    @Test
    fun a_2500_episode_library_survives_a_server_that_cuts_every_response_at_1000_rows() = runTest {
        val (_, a, b) = newSetup(maxRows = 1000)
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 2_500))
        a.progress.setSeenBulk(episodeIds(2_500), true)

        assertTrue(a.sync() is SyncOutcome.Success)
        val outcome = b.sync()

        assertTrue(outcome is SyncOutcome.Success)
        assertEquals(2_500, b.device.allProgress().size)
        assertEquals(2_500, b.livePlayCount(SHOW))
        b.collection.observeEntry(SHOW).test {
            val entry = awaitItem()!!
            assertEquals(2_500, entry.seenEpisodes)
            assertEquals(WatchStatus.WATCHED, entry.status, "every aired episode is seen and the show is still returning")
            cancelAndIgnoreRemainingEvents()
        }
    }

    // --- races and clocks -------------------------------------------------------

    @Test
    fun an_offline_edit_reaches_a_device_whose_cursor_has_already_moved_past_it() = runTest {
        val (_, a, b) = newSetup()
        a.at(1_000)
        a.collection.upsertSnapshot(MediaDetails(MediaSummary(movie, "The Matrix")))
        a.collection.upsertSnapshot(MediaDetails(MediaSummary(second, "Reloaded")))
        a.sync()
        b.sync()

        b.at(2_000)
        b.collection.setFavorite(movie, true)
        a.at(9_000)
        a.collection.setFavorite(second, true)
        a.sync()
        b.sync()
        a.sync()

        assertTrue(a.device.entry(movie.toString())!!.favorite)
        assertTrue(b.device.entry(second.toString())!!.favorite)
    }

    @Test
    fun a_snapshot_refresh_on_a_stale_device_does_not_beat_another_devices_edit_or_undo_its_removal() = runTest {
        val (_, a, b) = newSetup()
        a.at(1_000)
        a.collection.upsertSnapshot(MediaDetails(MediaSummary(movie, "The Matrix")))
        a.collection.upsertSnapshot(MediaDetails(MediaSummary(second, "Reloaded")))
        a.sync()
        b.sync()

        // B rates one title and removes the other. A, which has not synced since, opens the Library.
        b.at(5_000)
        b.collection.setRating(movie, 10)
        b.collection.remove(second)
        a.at(9_000)
        a.collection.refreshSnapshot(MediaDetails(MediaSummary(movie, "The Matrix (refreshed)")))
        a.collection.refreshSnapshot(MediaDetails(MediaSummary(second, "Reloaded (refreshed)")))
        assertTrue(a.device.database.collectionEntryQueries.selectDirty().executeAsList().isEmpty(), "looking at the Library must not queue anything to sync")
        a.sync()
        b.sync()
        a.sync()

        assertEquals(10L, a.device.entry(movie.toString())!!.rating, "the refresh did not outrank B's rating")
        assertTrue(a.device.entry(second.toString())!!.deleted, "and did not undo B's removal")
        assertEquals("The Matrix (refreshed)", a.device.entry(movie.toString())!!.title, "while A's own snapshot stayed as refreshed as it was")
    }

    /**
     * #1975. Only the provider is trusted to set a row's genre ids, so a pulled row arrives without them (its names are
     * what Next Pick maps) and a refresh fills them in, without that refresh becoming an edit to sync.
     */
    @Test
    fun a_pulled_title_ignores_the_servers_genre_ids_until_a_refresh_sets_them() = runTest {
        val (server, a, b) = newSetup()
        a.at(1_000)
        a.collection.upsertSnapshot(matrix(genreIds = listOf("18")))
        a.sync()

        b.sync()

        val pulled = b.device.entry(movie.toString())!!
        assertEquals("", pulled.genreIds, "ids from the server are not trusted")
        assertEquals("Science Fiction", pulled.genres, "the names are")

        b.at(5_000)
        b.collection.refreshSnapshot(matrix(genreIds = listOf("878", "28")))
        b.sync()

        val refreshed = b.device.entry(movie.toString())!!
        assertEquals("878,28", refreshed.genreIds)
        assertEquals(pulled.updatedAtEpochMs, refreshed.updatedAtEpochMs, "a refresh is not an edit")
        assertEquals("18", server.genreIds(), "so it is not pushed")

        // The next real edit carries the refreshed ids, which corrects the server.
        b.collection.setFavorite(movie, true)
        b.sync()
        assertEquals("878,28", server.genreIds())
        a.sync()
        assertEquals("18", a.device.entry(movie.toString())!!.genreIds, "a pull still never touches the ids a device holds")
    }

    /**
     * #565, #1975. A device whose copy of the row has no ids (pulled and never refreshed, or added before the column)
     * pushes an empty value when it edits the row. The server keeps what it has.
     */
    @Test
    fun a_device_without_genre_ids_cannot_erase_the_servers() = runTest {
        val (server, a, b) = newSetup()
        val c = AppDevice(server)
        a.at(1_000)
        a.collection.upsertSnapshot(matrix(genreIds = listOf("878", "28")))
        a.sync()

        // B only ever pulled the title.
        b.sync()
        b.at(5_000)
        b.collection.setRating(movie, 9)
        b.sync()
        assertEquals("878,28", server.genreIds(), "B's push carried no ids, and erased none")
        assertEquals(9L, c.also { it.sync() }.device.entry(movie.toString())!!.rating, "B's edit still lands")

        // Every row pushed again, as on a first sync for an account.
        b.device.database.collectionEntryQueries.markAllDirty()
        b.sync()
        assertEquals("878,28", server.genreIds())
        a.sync()
        assertEquals("878,28", a.device.entry(movie.toString())!!.genreIds, "A keeps its own")
    }

    private fun matrix(genreIds: List<String>) = MediaDetails(MediaSummary(movie, "The Matrix", genreIds = genreIds), genres = listOf("Science Fiction"))

    private fun FakeSupabaseServer.genreIds() = row("collection_entry", "alice", movie.toString())!!.getValue("genre_ids").jsonPrimitive.content

    // --- invariants the app throws on -------------------------------------------

    @Test
    fun ticks_pulled_ahead_of_this_devices_snapshot_do_not_break_status_derivation() = runTest {
        val (_, a, b) = newSetup()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 8))
        a.progress.setSeenBulk(episodeIds(8), true)
        a.sync()
        // B saved the show earlier, when only five had aired, and has not refreshed since.
        b.at(500)
        b.collection.upsertSnapshot(showDetails(aired = 5))
        b.device.database.collectionEntryQueries.markAllDirty()

        b.sync()

        b.collection.observeEntry(SHOW).test {
            val entry = awaitItem()!!
            assertEquals(8, entry.seenEpisodes)
            assertTrue(entry.airedEpisodes >= entry.seenEpisodes)
            entry.status // the derivation that throws when seen > aired
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun a_tick_on_one_device_and_an_untick_on_another_leaves_no_orphan_play() = runTest {
        val (_, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 3))
        a.progress.setSeen(episode, true)
        a.sync()
        b.sync()

        // B un-ticks at 2000. A, offline, watches it again at 1500's successor...
        b.at(3_000)
        b.progress.setSeen(episode, false)
        a.at(2_000)
        a.progress.recordPlay(episode)
        b.sync()
        a.sync()
        b.sync()

        assertEquals(false, a.device.progress(SHOW.toString()).single { it.episodeNumber == 1L }.seen)
        assertEquals(0, a.livePlayCount(SHOW), "an un-ticked episode keeps no live viewing")
        assertEquals(0, b.livePlayCount(SHOW))
        assertEquals(listOf(episode), a.progress.recordPlaysForUnseen(listOf(episode)), "and can be marked watched again, which a leftover play would have blocked")
    }

    // --- duplicate plays (#87/#97) -----------------------------------------------

    @Test
    fun two_devices_ticking_the_same_episode_minutes_apart_merge_into_one_viewing() = runTest {
        val (_, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        assertTrue(a.sync() is SyncOutcome.Success)
        b.sync()

        // Neither device has synced since: this is the exact shape #87/#97
        // describe, a first watch ticked on two phones before either goes
        // back online, 90 seconds apart.
        a.at(10_000)
        a.progress.setSeen(episode, true)
        b.at(10_000 + 90_000)
        b.progress.setSeen(episode, true)

        a.sync()
        b.sync() // pulls A's play, merges locally: B's own duplicate loses to A's earlier one.
        a.sync() // pulls B's (now-tombstoned-on-B-but-not-yet-pushed) play, merges the same way independently.

        assertEquals(1, a.livePlayCount(SHOW), "the two near-simultaneous ticks merge into one viewing")
        assertEquals(1, b.livePlayCount(SHOW))
        a.progressApi.observeRewatchCounts(0).test {
            assertEquals(emptyMap(), awaitItem(), "a merged duplicate must not be counted as a rewatch")
            cancelAndIgnoreRemainingEvents()
        }

        // One more round each way so both tombstones reach the server too —
        // full convergence, not just each device's own local view.
        b.sync()
        a.sync()
        assertEquals(a.snapshot(listOf(SHOW), listOf(episode.toString())), b.snapshot(listOf(SHOW), listOf(episode.toString())), "both devices and the server agree on exactly one surviving play")
    }

    @Test
    fun two_devices_watching_the_same_episode_weeks_apart_both_count_as_real_viewings() = runTest {
        val (_, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        assertTrue(a.sync() is SyncOutcome.Success)
        b.sync()

        a.at(10_000)
        a.progress.setSeen(episode, true)
        a.sync()
        b.sync()

        // B watches the same episode again three weeks later — a genuine
        // rewatch, not a duplicate, even though it is the same episode B
        // just pulled as already seen.
        b.at(10_000 + 21L * 24 * 60 * 60 * 1000)
        b.progress.recordPlay(episode)
        b.sync()
        a.sync()

        assertEquals(2, a.livePlayCount(SHOW), "outside the 5-minute window both viewings survive")
        assertEquals(2, b.livePlayCount(SHOW))
        a.progressApi.observeRewatchCounts(0).test {
            assertEquals(mapOf(SHOW to 1), awaitItem(), "and the second one is a genuine rewatch")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun a_rewatch_minutes_after_the_first_tick_survives_on_every_device() = listOf(false, true).forEach { syncedBetween ->
        runTest {
            val (server, a, b) = newSetup()
            val episode = episodeIds(1).single()
            a.at(1_000)
            a.collection.upsertSnapshot(showDetails(aired = 1))
            a.sync()
            b.sync()

            a.at(10_000)
            a.progress.setSeen(episode, true)
            if (syncedBetween) {
                a.sync()
                b.sync()
            }
            a.at(130_000)
            a.progress.recordPlay(episode)
            repeat(2) {
                a.sync()
                b.sync()
            }
            // Signed in later: it meets both viewings in one pull, with nothing to say they came from one device.
            val c = AppDevice(server).apply { at(200_000) }
            c.sync()
            a.sync()

            listOf(a, b, c).forEach { assertEquals(2, it.livePlayCount(SHOW), "synced between the two: $syncedBetween") }
        }
    }

    @Test
    fun another_devices_tick_merges_into_a_viewing_next_to_a_rewatch_and_the_rewatch_stays() = runTest {
        val (_, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        a.sync()
        b.sync()

        a.at(10_000)
        a.progress.setSeen(episode, true)
        a.at(130_000)
        a.progress.recordPlay(episode)
        b.at(60_000)
        b.progress.setSeen(episode, true)
        repeat(2) {
            a.sync()
            b.sync()
        }

        val expected = listOf(10_000L, 130_000L).map { TODAY_EPOCH_DAY * 86_400_000L + it }
        listOf(a, b).forEach { device -> assertEquals(expected, device.device.livePlays(SHOW.toString()).map { it.watchedAtEpochMs }.sorted()) }
    }

    /** A ticks at 30:00; B has pulled that tick, but its clock is three minutes slow when it logs "watched again". */
    private suspend fun rewatchDatedBeforeTheTick(a: AppDevice, b: AppDevice) {
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        a.at(30 * MINUTE)
        a.progress.setSeen(episode, true)
        a.sync()
        b.at(26 * MINUTE)
        b.sync()
        b.at(27 * MINUTE)
        b.progress.recordPlay(episode)
    }

    @Test
    fun a_rewatch_from_a_slow_device_does_not_remove_the_viewing_it_repeats() = runTest {
        val (server, a, b) = newSetup()
        rewatchDatedBeforeTheTick(a, b)
        repeat(2) {
            b.sync()
            a.sync()
        }
        val c = AppDevice(server).apply { at(40 * MINUTE) }
        c.sync()
        a.sync()

        listOf(a, b, c).forEach { assertViewings(it, 27 * MINUTE, 30 * MINUTE) }
    }

    @Test
    fun another_devices_tick_still_merges_when_the_rewatch_is_dated_first() = runTest {
        val (server, a, b) = newSetup()
        rewatchDatedBeforeTheTick(a, b)
        val c = AppDevice(server).apply { at(31 * MINUTE) }
        c.collection.upsertSnapshot(showDetails(aired = 1))
        c.progress.setSeen(episodeIds(1).single(), true)
        repeat(2) { listOf(b, c, a).forEach { it.sync() } }

        listOf(a, b, c).forEach { assertViewings(it, 27 * MINUTE, 30 * MINUTE) }
    }

    @Test
    fun another_devices_tick_just_after_a_rewatch_merges_into_it() = runTest {
        val (_, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        a.sync()
        b.sync()

        a.at(MINUTE)
        a.progress.setSeen(episode, true)
        a.at(5 * MINUTE)
        a.progress.recordPlay(episode)
        b.at(8 * MINUTE) // outside the first viewing's window, inside the rewatch's
        b.progress.setSeen(episode, true)
        repeat(2) {
            a.sync()
            b.sync()
        }

        listOf(a, b).forEach { assertViewings(it, MINUTE, 5 * MINUTE) }
    }

    /**
     * #1709: A logs a viewing at 10:00 and "watched again" three days later. B ticked at 12:00 before it pulled A's
     * tick, so the merge folds B's into A's. A removes its 10:00 viewing without having pulled B's. When B's arrives,
     * it is part of the viewing the person removed and must not come back, whether it arrives folded away or live.
     */
    private fun aDuplicateOfARemovedViewingStaysRemoved(foldedBeforeArrival: Boolean) = runTest {
        val (server, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        a.sync()
        b.sync()

        a.at(10 * MINUTE)
        a.progress.setSeen(episode, true)
        a.at(3 * DAY)
        a.progress.recordPlay(episode)
        a.sync()
        b.at(12 * MINUTE)
        b.progress.setSeen(episode, true)
        b.at(3 * DAY + MINUTE)
        b.sync()
        if (foldedBeforeArrival) b.sync()

        a.at(4 * DAY)
        a.progress.removePlay("$episode@${TODAY_EPOCH_DAY * DAY + 10 * MINUTE}")
        repeat(2) {
            a.sync()
            b.sync()
        }
        val c = AppDevice(server).apply { at(5 * DAY) }
        c.sync()

        listOf(a, b, c).forEach { assertViewings(it, 3 * DAY) }
    }

    @Test
    fun a_duplicate_folded_into_a_removed_viewing_stays_removed_when_it_arrives_after_the_removal() = aDuplicateOfARemovedViewingStaysRemoved(foldedBeforeArrival = true)

    @Test
    fun a_live_duplicate_of_a_removed_viewing_arriving_after_the_removal_is_removed_too() = aDuplicateOfARemovedViewingStaysRemoved(foldedBeforeArrival = false)

    @Test
    fun ticking_an_episode_again_a_minute_after_unticking_it_keeps_the_new_viewing() = runTest {
        val (_, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        a.at(10 * MINUTE)
        a.progress.setSeen(episode, true)
        a.sync()
        b.sync()
        a.at(11 * MINUTE)
        a.progress.setSeen(episode, false)
        a.at(12 * MINUTE)
        a.progress.setSeen(episode, true)
        repeat(2) {
            a.sync()
            b.sync()
        }

        listOf(a, b).forEach { assertViewings(it, 12 * MINUTE) }
    }

    private fun assertViewings(device: AppDevice, vararg watchedAt: Long) = assertEquals(
        watchedAt.map { TODAY_EPOCH_DAY * 86_400_000L + it },
        device.device.livePlays(SHOW.toString()).map { it.watchedAtEpochMs }.sorted(),
    )

    @Test
    fun a_first_viewing_logged_as_watched_again_still_merges_with_another_devices_tick() = runTest {
        val (_, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        a.sync()
        b.sync()

        a.at(10_000)
        a.progress.setSeen(episode, true)
        b.at(60_000)
        b.progress.recordPlay(episode) // nothing seen here yet, so this is not a rewatch
        a.sync()
        b.sync()
        a.sync()

        listOf(a, b).forEach { assertEquals(1, it.livePlayCount(SHOW)) }
    }

    @Test
    fun a_device_that_rebuilt_a_rewatch_from_its_tick_does_not_clear_the_mark() = runTest {
        val (server, a, b) = newSetup()
        val episode = episodeIds(1).single()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        a.at(10_000)
        a.progress.setSeen(episode, true)
        a.at(130_000)
        a.progress.recordPlay(episode)
        // A's plays never leave on this cycle, but its tick does. B pulls the tick alone and writes the viewing it proves.
        server.failWith(503, times = 1) { it.isUpsert && it.table == "episode_play" }
        assertTrue(a.sync() is SyncOutcome.Failed)
        b.at(140_000)
        b.sync()
        assertEquals(1, b.livePlayCount(SHOW))

        a.sync()
        b.sync()
        a.sync()
        b.sync()

        assertEquals(2, a.livePlayCount(SHOW))
        assertEquals(2, b.livePlayCount(SHOW))
    }

    // --- interruptions ----------------------------------------------------------

    @Test
    fun an_interrupted_push_resumes_without_resending_what_already_landed() = runTest {
        val (server, a, b) = newSetup()
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1_200))
        a.progress.setSeenBulk(episodeIds(1_200), true)
        var progressPosts = 0
        server.failWith(503, times = 1) { it.isUpsert && it.table == "episode_progress" && ++progressPosts == 2 }

        val failed = a.sync()
        assertTrue(failed is SyncOutcome.Failed)
        server.clearRecordedRequests()
        val resumed = a.sync()
        b.sync()

        assertTrue(resumed is SyncOutcome.Success)
        val resent = server.requestsTo("episode_progress", "POST").sumOf { it.rows.size }
        assertEquals(700, resent, "the 500 rows that landed before the failure were not sent again")
        assertEquals(1_200, b.device.allProgress().size)
    }

    @Test
    fun an_interrupted_pull_moves_nothing_and_the_retry_completes() = runTest {
        val (server, a, b) = newSetup(maxRows = 300)
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1_000))
        a.progress.setSeenBulk(episodeIds(1_000), true)
        a.sync()
        var progressGets = 0
        server.failWith(503, times = 1) { it.isSelect && it.table == "episode_progress" && ++progressGets == 3 }

        val failed = b.sync()
        assertTrue(failed is SyncOutcome.Failed)
        assertEquals(emptyList(), b.device.database.syncCursorQueries.selectAll().executeAsList(), "no cursor moved")

        val retried = b.sync()

        assertTrue(retried is SyncOutcome.Success)
        assertEquals(1_000, b.device.allProgress().size)
    }

    // --- accounts ---------------------------------------------------------------

    @Test
    fun switching_accounts_discards_the_first_library_and_never_sends_it_to_the_second() = runTest {
        val (server, a, _) = newSetup()
        a.at(1_000)
        a.collection.upsertSnapshot(MediaDetails(MediaSummary(movie, "Alice's movie")))
        a.sync()
        a.collection.upsertSnapshot(MediaDetails(MediaSummary(second, "Alice's unsent movie")))
        val bobsPhone = AppDevice(server, userId = "bob")
        bobsPhone.at(1_000)
        bobsPhone.collection.upsertSnapshot(MediaDetails(MediaSummary(MediaId.tmdbMovie("1"), "Bob's movie")))
        bobsPhone.sync()

        a.device.signInAs("bob")
        val stopped = a.sync()
        val resolved = a.device.engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData)

        assertEquals(SyncOutcome.AccountChanged("alice", "bob"), stopped)
        assertTrue(resolved is SyncOutcome.Success)
        assertEquals(listOf("tmdb:movie:1"), server.rows("collection_entry", "bob").map { it.getValue("media_id").toString().trim('"') }, "bob's account holds only bob's library")
        assertEquals(listOf("tmdb:movie:1"), a.device.database.collectionEntryQueries.selectAll().executeAsList().map { it.mediaId })
    }

    @Test
    fun the_first_sync_of_an_install_that_predates_the_plays_sends_them() = runTest {
        val (server, a, _) = newSetup()
        // A library from before plays synced: ticks and viewings, all marked clean because they were "pushed" long ago.
        a.device.tick(SHOW.toString(), episode = 1, updatedAt = 1_000L, isDirty = false)
        a.device.play(SHOW.toString(), episode = 1, watchedAt = 1_000L, isDirty = false)
        a.device.play(SHOW.toString(), episode = 1, watchedAt = 2_000L, isDirty = false)

        a.sync()

        assertEquals(2, server.rows("episode_play", "alice").size)
    }

    /**
     * CodeRabbit's Major on round 1 (#1709): A's rewatch never reaches the server with its tick, B rebuilds it unmarked
     * from the tick, and C's earlier tick makes B's merge tombstone it. The late marked write cannot revive it.
     * The server puts it back when the marked write arrives (`merged`, #1709).
     */
    @Test
    fun a_merge_on_a_rebuilt_rewatch_does_not_delete_it() = runTest {
        val (server, a, b) = newSetup()
        val c = AppDevice(server)
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        listOf(a, b, c).forEach { it.sync() }
        val episode = episodeIds(1).single()
        a.at(10_000)
        a.progress.setSeen(episode, true)
        a.at(130_000)
        a.progress.recordPlay(episode)
        server.failWith(503, times = 1) { it.isUpsert && it.table == "episode_play" }
        assertTrue(a.sync() is SyncOutcome.Failed)
        b.at(140_000)
        b.sync()
        c.at(125_000)
        c.progress.setSeen(episode, true)
        c.sync()
        b.at(150_000)
        b.sync()
        a.at(160_000)
        repeat(3) { listOf(a, b, c).forEach { it.sync() } }

        listOf(a, b, c).forEach { assertEquals(2, it.livePlayCount(SHOW)) }
    }

    /** Three devices with the show in their library, each holding nothing else yet. */
    private suspend fun threeDevices(): List<AppDevice> {
        val (server, a, b) = newSetup()
        val c = AppDevice(server)
        a.at(1_000)
        a.collection.upsertSnapshot(showDetails(aired = 1))
        listOf(a, b, c).forEach { it.sync() }
        return listOf(a, b, c)
    }

    private fun AppDevice.viewingsInSeconds(): List<Long> = device.livePlays(SHOW.toString()).map { (it.watchedAtEpochMs - TODAY_EPOCH_DAY * 86_400_000L) / 1_000 }.sorted()

    /** #1709 (CodeRabbit, round 1): the merge's answer depends on which ticks exist, not on the order they arrived in. */
    @Test
    fun three_unsynced_ticks_merge_the_same_whichever_syncs_first() = listOf(true, false).forEach { lateFirstTick ->
        runTest {
            val (a, b, c) = threeDevices()
            val episode = episodeIds(1).single()
            a.at(30_000)
            a.progress.setSeen(episode, true)
            b.at(4 * MINUTE)
            b.progress.setSeen(episode, true)
            c.at(8 * MINUTE)
            c.progress.setSeen(episode, true)
            val order = if (lateFirstTick) listOf(b, c, a) else listOf(a, b, c)
            order.forEach { it.sync() }
            repeat(2) { order.forEach { it.sync() } }

            listOf(a, b, c).forEach { assertEquals(listOf(30L, 480L), it.viewingsInSeconds(), "the 0:30 tick synced last: $lateFirstTick") }
        }
    }

    /** CodeRabbit's case on round 1: a rewatch reaching the others late no longer changes how their ticks merge. */
    @Test
    fun a_late_rewatch_leaves_the_same_viewings_as_an_early_one() = listOf(true, false).forEach { rewatchLate ->
        runTest {
            val (a, b, c) = threeDevices()
            val episode = episodeIds(1).single()
            a.at(MINUTE)
            a.progress.setSeen(episode, true)
            a.at(5 * MINUTE)
            a.progress.recordPlay(episode)
            b.at(9 * MINUTE)
            b.progress.setSeen(episode, true)
            c.at(13 * MINUTE)
            c.progress.setSeen(episode, true)
            val order = if (rewatchLate) listOf(b, c, a) else listOf(a, b, c)
            order.forEach { it.sync() }
            repeat(2) { order.forEach { it.sync() } }

            listOf(a, b, c).forEach { assertEquals(listOf(60L, 300L, 780L), it.viewingsInSeconds(), "the rewatch synced last: $rewatchLate") }
        }
    }

    /**
     * A viewing the person removes takes with it the ones the merge had folded into it: no merge brings them back. That
     * includes C's tick, dated inside the removed viewing's window and before the removal, which A meets only after
     * removing it (#1709). A tick dated after the removal is a new viewing; see
     * [ticking_an_episode_again_a_minute_after_unticking_it_keeps_the_new_viewing].
     */
    @Test
    fun removing_a_viewing_keeps_the_ticks_merged_into_it_removed() = runTest {
        val (a, b, c) = threeDevices()
        val episode = episodeIds(1).single()
        a.at(MINUTE)
        a.progress.setSeen(episode, true)
        b.at(2 * MINUTE)
        b.progress.setSeen(episode, true)
        a.sync()
        b.sync()
        a.sync()
        a.at(3 * 86_400_000L)
        a.progress.recordPlay(episode)
        a.progress.removePlay("$episode@${TODAY_EPOCH_DAY * 86_400_000L + MINUTE}")
        // C ticks just after the removed viewing, and it reaches the others before the removal does.
        c.at(150_000)
        c.progress.setSeen(episode, true)
        c.sync()
        repeat(3) { listOf(a, b, c).forEach { it.sync() } }

        listOf(a, b, c).forEach { assertEquals(listOf(3 * 86_400L), it.viewingsInSeconds()) }
    }
}
