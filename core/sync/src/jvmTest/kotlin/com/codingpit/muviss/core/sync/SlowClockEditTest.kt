package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.models.EpisodeId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val MINUTE = 60_000L

/**
 * #1681: an edit made after seeing another device's edit is the later one, whatever this device's clock says. The
 * server answers 2xx to a write it discards as older, so a lower stamp loses the edit without a trace. Two devices
 * through the app's real write paths, one of them ten minutes behind.
 */
class SlowClockEditTest {

    private val server = FakeSupabaseServer(serverClock = { TODAY_EPOCH_DAY * 86_400_000L + 60 * MINUTE })
    private val ahead = AppDevice(server).apply { at(30 * MINUTE) }
    private val behind = AppDevice(server).apply { at(20 * MINUTE) }

    private suspend fun syncAll() {
        behind.sync()
        ahead.sync()
    }

    @Test
    fun a_rating_from_the_slower_device_reaches_the_other() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.collection.setRating(SHOW, 2)
        ahead.sync()
        behind.sync()

        behind.collection.setRating(SHOW, 5)
        syncAll()

        assertEquals(5L, ahead.device.entry(SHOW.toString())?.rating)
        assertEquals(5L, behind.device.entry(SHOW.toString())?.rating)
        assertFalse(behind.device.entry(SHOW.toString())!!.isDirty)
    }

    @Test
    fun a_title_removed_and_added_back_on_the_slower_device_is_back_on_the_other() = runTest {
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.collection.remove(SHOW)
        ahead.sync()
        behind.sync()

        behind.collection.upsertSnapshot(showDetails(aired = 3))
        syncAll()

        assertEquals(false, ahead.device.entry(SHOW.toString())?.deleted)
    }

    @Test
    fun an_un_tick_from_the_slower_device_reaches_the_other_with_its_viewing() = runTest {
        val episode = episodeIds(1).single()
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.setSeen(episode, seen = true)
        ahead.sync()
        behind.sync()

        behind.progress.setSeen(episode, seen = false)
        syncAll()

        assertUnseen(ahead, episode)
        assertUnseen(behind, episode)
    }

    @Test
    fun a_tick_from_the_slower_device_after_an_un_tick_reaches_the_other() = runTest {
        val episode = episodeIds(1).single()
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.setSeen(episode, seen = true)
        ahead.progress.setSeen(episode, seen = false)
        ahead.sync()
        behind.sync()

        behind.progress.setSeen(episode, seen = true)
        syncAll()

        assertTrue(ahead.device.progress(SHOW.toString()).single().seen)
        val viewing = ahead.device.livePlays(SHOW.toString()).single()
        assertEquals(TODAY_EPOCH_DAY * 86_400_000L + 20 * MINUTE, viewing.watchedAtEpochMs, "only the stamp moves, not when it was watched")
    }

    /** Every edit to a title, and every way a viewing is taken back, on a clock behind the rows'. */
    @Test
    fun every_edit_is_stamped_after_the_row_it_edits() = runTest {
        val (first, second) = episodeIds(2)
        val database = ahead.device.database
        val id = SHOW.toString()
        ahead.collection.upsertSnapshot(showDetails(aired = 3))
        ahead.progress.setSeenBulk(listOf(first, second), seen = true)
        ahead.at(0)

        suspend fun assertLater(what: String, stamp: () -> Long, edit: suspend () -> Unit) {
            val before = stamp()
            edit()
            assertEquals(before + 1, stamp(), what)
        }

        val entry = { database.collectionEntryQueries.selectById(id).executeAsOne().updatedAtEpochMs }
        assertLater("favorite", entry) { ahead.collection.setFavorite(SHOW, true) }
        assertLater("rating", entry) { ahead.collection.setRating(SHOW, 4) }
        assertLater("note", entry) { ahead.collection.setNote(SHOW, "note") }
        assertLater("willingness", entry) { ahead.collection.setRevisitWillingness(SHOW, true) }
        assertLater("pin", entry) { ahead.collection.setCoWatchPinned(SHOW, true) }
        assertLater("remove", entry) { ahead.collection.remove(SHOW) }
        assertLater("restore", entry) { ahead.collection.restore(SHOW) }
        assertLater("guarded remove", entry) { ahead.collection.removeIfAddedAt(SHOW, TODAY_EPOCH_DAY * 86_400_000L + 30 * MINUTE) }

        fun tick(episode: EpisodeId) = { database.episodeProgressQueries.selectByEpisodeId(episode.toString()).executeAsOne().updatedAtEpochMs }
        fun viewing(episode: EpisodeId): () -> Long {
            val play = database.episodePlayQueries.selectForEpisode(episode.toString()).executeAsList().single().id
            return { database.episodePlayQueries.selectById(play).executeAsOne().updatedAtEpochMs }
        }
        val firstViewing = viewing(first)
        val secondViewing = viewing(second)
        assertLater("latest viewing", firstViewing) { ahead.progress.removeLatestPlay(first) }
        assertLater("the tick follows", tick(first)) { ahead.progress.recordPlay(first) }
        assertLater("all of a title", secondViewing) { ahead.progress.clearForMedia(SHOW) }
        assertLater("tick after a clear", tick(second)) { ahead.progress.setSeen(second, seen = true) }
        val byId = database.episodePlayQueries.selectForEpisode(second.toString()).executeAsList().single().id
        assertLater("one viewing", { database.episodePlayQueries.selectById(byId).executeAsOne().updatedAtEpochMs }) { ahead.progress.removePlay(byId) }
        assertLater("the same viewing again", { database.episodePlayQueries.selectById(byId).executeAsOne().updatedAtEpochMs }) { ahead.progress.recordPlay(second) }
    }

    private fun assertUnseen(device: AppDevice, episode: EpisodeId) {
        assertEquals(listOf(episode.toString() to false), device.device.progress(SHOW.toString()).map { it.episodeId to it.seen })
        assertEquals(emptyList(), device.device.livePlays(SHOW.toString()))
    }
}
