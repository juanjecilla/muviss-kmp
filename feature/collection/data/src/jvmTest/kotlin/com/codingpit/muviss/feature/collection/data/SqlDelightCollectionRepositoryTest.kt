@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import app.cash.turbine.test
import com.codingpit.muviss.core.database.CollectionEntryQueries
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDelightCollectionRepositoryTest {

    private lateinit var queries: CollectionEntryQueries
    private lateinit var clock: FakeClock
    private lateinit var database: MuvissDatabase
    private lateinit var repository: SqlDelightCollectionRepository

    @BeforeTest
    fun setUp() {
        database = inMemoryDatabase()
        queries = database.collectionEntryQueries
        clock = FakeClock(1_000L)
        repository = SqlDelightCollectionRepository(queries, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)
    }

    private fun details(
        id: MediaId = MediaId.tmdbMovie("603"),
        title: String = "The Matrix",
        productionStatus: ProductionStatus = ProductionStatus.RELEASED,
        genres: List<String> = emptyList(),
        runtimeMinutes: Int? = null,
    ) = MediaDetails(MediaSummary(id, title, year = 1999), productionStatus = productionStatus, genres = genres, runtimeMinutes = runtimeMinutes)

    @Test
    fun upsertSnapshot_adds_a_new_entry() = runTest {
        repository.upsertSnapshot(details())

        repository.observeAll().test {
            val entry = awaitItem().single()
            assertEquals(MediaId.tmdbMovie("603"), entry.mediaId)
            assertEquals("The Matrix", entry.title)
            assertEquals(false, entry.favorite)
            assertEquals(1_000L, entry.addedAtEpochMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun upsertSnapshot_refresh_preserves_favorite_and_original_addedAt() = runTest {
        repository.upsertSnapshot(details())
        repository.setFavorite(MediaId.tmdbMovie("603"), favorite = true)

        clock.advanceTo(5_000L)
        repository.upsertSnapshot(details(title = "The Matrix Reloaded"))

        repository.observeAll().test {
            val entry = awaitItem().single()
            assertEquals("The Matrix Reloaded", entry.title)
            assertTrue(entry.favorite)
            assertEquals(1_000L, entry.addedAtEpochMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun remove_soft_deletes_and_hides_from_observeAll() = runTest {
        repository.upsertSnapshot(details())
        repository.remove(MediaId.tmdbMovie("603"))

        repository.observeAll().test {
            assertTrue(awaitItem().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun remove_then_readd_undeletes_and_stamps_a_new_addedAt() = runTest {
        repository.upsertSnapshot(details())
        repository.remove(MediaId.tmdbMovie("603"))

        clock.advanceTo(9_000L)
        repository.upsertSnapshot(details())

        // A re-add is a new add, so it carries the new date. Triage's undo compares this stamp (#902), and a
        // title removed and added back must not look like the entry the verdict made. Undoing a removal keeps
        // the original stamp; that is CollectionRestoreTest.
        repository.observeAll().test {
            val entry = awaitItem().single()
            assertEquals(9_000L, entry.addedAtEpochMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun upsertSnapshot_stores_genres_and_movie_runtime() = runTest {
        repository.upsertSnapshot(details(genres = listOf("Action", "Sci-Fi"), runtimeMinutes = 136))

        repository.observeAll().test {
            val entry = awaitItem().single()
            assertEquals(listOf("Action", "Sci-Fi"), entry.genres)
            assertEquals(136, entry.runtimeMinutes)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun upsertSnapshot_with_no_genres_or_runtime_round_trips_to_empty_and_null() = runTest {
        repository.upsertSnapshot(details())

        repository.observeAll().test {
            val entry = awaitItem().single()
            assertEquals(emptyList(), entry.genres)
            assertEquals(null, entry.runtimeMinutes)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun upsertSnapshot_stores_a_tv_show_average_episode_runtime() = runTest {
        val show = MediaId.tmdbTv("1399")
        val episodes = listOf(
            Episode(EpisodeId(show, 1, 1), 1, 1, "E1", runtimeMinutes = 40),
            Episode(EpisodeId(show, 1, 2), 1, 2, "E2", runtimeMinutes = 50),
            Episode(EpisodeId(show, 1, 3), 1, 3, "E3", runtimeMinutes = null), // unknown runtime, excluded from the average.
        )
        repository.upsertSnapshot(
            MediaDetails(
                MediaSummary(show, "Show"),
                productionStatus = ProductionStatus.RETURNING,
                seasons = listOf(Season(1, "S1", episodes)),
            ),
        )

        repository.observeAll().test {
            assertEquals(45, awaitItem().single().runtimeMinutes)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setFavorite_toggles_independently_of_status() = runTest {
        repository.upsertSnapshot(details())
        repository.setFavorite(MediaId.tmdbMovie("603"), favorite = true)

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()
            assertTrue(entry!!.favorite)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun new_entries_default_to_not_muted() = runTest {
        repository.upsertSnapshot(details())

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            assertEquals(false, awaitItem()!!.notificationsMuted)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setNotificationsMuted_round_trips_and_is_independent_of_favorite() = runTest {
        repository.upsertSnapshot(details())
        repository.setNotificationsMuted(MediaId.tmdbMovie("603"), muted = true)

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()!!
            assertTrue(entry.notificationsMuted)
            assertEquals(false, entry.favorite)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setNotificationsMuted_survives_a_snapshot_refresh_like_favorite_does() = runTest {
        repository.upsertSnapshot(details())
        repository.setNotificationsMuted(MediaId.tmdbMovie("603"), muted = true)

        clock.advanceTo(5_000L)
        repository.upsertSnapshot(details(title = "The Matrix Reloaded"))

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()!!
            assertEquals("The Matrix Reloaded", entry.title)
            assertTrue(entry.notificationsMuted)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** The mute never leaves the device (ADR 0009), so it is not an edit sync may weigh against another device's (#1678). */
    @Test
    fun setNotificationsMuted_neither_stamps_the_row_nor_changes_whether_it_is_dirty() = runTest {
        val id = MediaId.tmdbMovie("603")
        repository.upsertSnapshot(details())
        val unsent = database.collectionEntryQueries.selectById(id.toString()).executeAsOne()

        clock.advanceTo(5_000L)
        repository.setNotificationsMuted(id, muted = true)
        assertEquals(unsent.copy(notificationsMuted = true), database.collectionEntryQueries.selectById(id.toString()).executeAsOne(), "an unsent row stays unsent")

        database.collectionEntryQueries.clearDirty(id.toString(), unsent.updatedAtEpochMs)
        repository.setNotificationsMuted(id, muted = false)
        assertEquals(unsent.copy(isDirty = false), database.collectionEntryQueries.selectById(id.toString()).executeAsOne(), "a sent row stays sent")
    }

    @Test
    fun new_entries_default_to_unrated_with_no_note() = runTest {
        repository.upsertSnapshot(details())

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()!!
            assertEquals(null, entry.rating)
            assertEquals(null, entry.note)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setRating_round_trips_and_is_independent_of_favorite() = runTest {
        repository.upsertSnapshot(details())
        repository.setRating(MediaId.tmdbMovie("603"), 8)

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()!!
            assertEquals(8, entry.rating)
            assertEquals(false, entry.favorite)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setRating_with_null_clears_it() = runTest {
        repository.upsertSnapshot(details())
        repository.setRating(MediaId.tmdbMovie("603"), 8)
        repository.setRating(MediaId.tmdbMovie("603"), null)

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            assertEquals(null, awaitItem()!!.rating)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setRating_survives_a_snapshot_refresh_like_favorite_does() = runTest {
        repository.upsertSnapshot(details())
        repository.setRating(MediaId.tmdbMovie("603"), 9)

        clock.advanceTo(5_000L)
        repository.upsertSnapshot(details(title = "The Matrix Reloaded"))

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()!!
            assertEquals("The Matrix Reloaded", entry.title)
            assertEquals(9, entry.rating)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setNote_round_trips_and_is_independent_of_rating() = runTest {
        repository.upsertSnapshot(details())
        repository.setNote(MediaId.tmdbMovie("603"), "Holds up on rewatch")

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()!!
            assertEquals("Holds up on rewatch", entry.note)
            assertEquals(null, entry.rating)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setNote_with_null_clears_it() = runTest {
        repository.upsertSnapshot(details())
        repository.setNote(MediaId.tmdbMovie("603"), "Holds up on rewatch")
        repository.setNote(MediaId.tmdbMovie("603"), null)

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            assertEquals(null, awaitItem()!!.note)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setNote_survives_a_snapshot_refresh_like_favorite_does() = runTest {
        repository.upsertSnapshot(details())
        repository.setNote(MediaId.tmdbMovie("603"), "Holds up on rewatch")

        clock.advanceTo(5_000L)
        repository.upsertSnapshot(details(title = "The Matrix Reloaded"))

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            val entry = awaitItem()!!
            assertEquals("The Matrix Reloaded", entry.title)
            assertEquals("Holds up on rewatch", entry.note)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeEntry_is_null_for_an_unsaved_title() = runTest {
        repository.observeEntry(MediaId.tmdbMovie("999")).test {
            assertNull(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeEntry_is_null_after_remove() = runTest {
        repository.upsertSnapshot(details())
        repository.remove(MediaId.tmdbMovie("603"))

        repository.observeEntry(MediaId.tmdbMovie("603")).test {
            assertNull(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeEntry_seenEpisodes_reflects_progress_api() = runTest {
        val id = MediaId.tmdbMovie("603")
        repository.upsertSnapshot(details(id))

        repository.observeEntry(id).test {
            val notStarted = awaitItem()!!
            assertEquals(0, notStarted.seenEpisodes)
            assertEquals(WatchStatus.NOT_STARTED, notStarted.status)

            tick(EpisodeId.forMovie(id))
            val watched = awaitItem()!!
            assertEquals(1, watched.seenEpisodes)
            assertEquals(WatchStatus.WATCHED, watched.status)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeAll_seenEpisodes_reacts_to_progress_ticks_per_entry() = runTest {
        val show = MediaId.tmdbTv("1399")
        val movie = MediaId.tmdbMovie("603")
        repository.upsertSnapshot(details(show, productionStatus = ProductionStatus.RETURNING))
        repository.upsertSnapshot(details(movie))

        repository.observeAll()
            .map { entries -> entries.associate { it.mediaId to it.seenEpisodes } }
            .test {
                assertEquals(mapOf(show to 0, movie to 0), awaitItem())

                tick(EpisodeId.forMovie(movie))
                assertEquals(mapOf(show to 0, movie to 1), awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
    }

    /** A tick as the progress feature stores it; the repository reads the count straight off this table. */
    private suspend fun tick(episodeId: EpisodeId) {
        database.episodeProgressQueries.upsert(
            episodeId.toString(),
            episodeId.show.toString(),
            episodeId.seasonNumber.toLong(),
            episodeId.episodeNumber.toLong(),
            true,
            clock.nowEpochMs(),
            true,
        )
    }

    @Test
    fun upsertSnapshot_on_a_removed_title_floors_its_counts_at_the_ticks_it_kept() = runTest {
        // A removed title keeps its ticks. Coming back with provider data that reports nothing aired must not
        // leave seen above aired, which WatchProgress rejects with a throw when status is derived.
        val show = MediaId.tmdbTv("1399")
        repository.upsertSnapshot(details(id = show, title = "Game of Thrones"))
        repository.remove(show)
        repeat(3) { i ->
            database.episodeProgressQueries.upsert(EpisodeId(show, 1, i + 1).toString(), show.toString(), 1L, (i + 1).toLong(), true, 1_000L, false)
        }

        repository.upsertSnapshot(details(id = show, title = "Game of Thrones"))

        repository.observeAll().test {
            val entry = awaitItem().single()
            assertEquals(3, entry.seenEpisodes)
            assertTrue(entry.airedEpisodes >= entry.seenEpisodes, "aired ${entry.airedEpisodes} < seen ${entry.seenEpisodes}")
            assertTrue(entry.totalEpisodes >= entry.seenEpisodes, "total ${entry.totalEpisodes} < seen ${entry.seenEpisodes}")
            entry.status
            cancelAndIgnoreRemainingEvents()
        }
    }
}
