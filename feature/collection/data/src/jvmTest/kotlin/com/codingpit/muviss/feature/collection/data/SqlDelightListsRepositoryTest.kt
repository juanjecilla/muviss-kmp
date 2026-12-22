@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import app.cash.turbine.test
import com.codingpit.muviss.core.database.CollectionEntryQueries
import com.codingpit.muviss.core.database.MediaListQueries
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SqlDelightListsRepositoryTest {

    private lateinit var listQueries: MediaListQueries
    private lateinit var collectionQueries: CollectionEntryQueries
    private lateinit var clock: FakeClock
    private lateinit var repository: SqlDelightListsRepository

    private val matrix = MediaId.tmdbMovie("603")
    private val show = MediaId.tmdbTv("1399")

    @BeforeTest
    fun setUp() {
        val database = inMemoryDatabase()
        listQueries = database.mediaListQueries
        collectionQueries = database.collectionEntryQueries
        clock = FakeClock(1_000L)
        repository = SqlDelightListsRepository(listQueries, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)
    }

    /** Saves a minimal library snapshot for [mediaId] so it has a live `collectionEntry` row to join against. */
    private suspend fun saveSnapshot(mediaId: MediaId, title: String = mediaId.toString()) {
        collectionQueries.upsert(
            mediaId = mediaId.toString(),
            mediaType = mediaId.type.wireName,
            title = title,
            posterUrl = null,
            releaseYear = null,
            productionStatus = "RELEASED",
            totalEpisodes = 0,
            airedEpisodes = 0,
            favorite = false,
            genres = "",
            runtimeMinutes = null,
            addedAtEpochMs = clock.nowEpochMs(),
            updatedAtEpochMs = clock.nowEpochMs(),
            isDirty = true,
            deleted = false,
            notificationsMuted = false,
            rating = null,
            note = null,
            revisitWillingness = null,
            coWatchPinned = false,
        )
    }

    @Test
    fun createList_adds_a_list_with_zero_entries() = runTest {
        repository.createList("Marathon 2026")

        repository.observeLists().test {
            val list = awaitItem().single()
            assertEquals("Marathon 2026", list.name)
            assertEquals(0, list.entryCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun createList_generates_distinct_ids_for_lists_created_at_the_same_instant() = runTest {
        val first = repository.createList("First")
        val second = repository.createList("Second")

        assertTrue(first.id != second.id)
    }

    @Test
    fun renameList_updates_the_name() = runTest {
        val list = repository.createList("Original name")

        repository.renameList(list.id, "New name")

        repository.observeLists().test {
            assertEquals("New name", awaitItem().single().name)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun deleteList_soft_deletes_and_hides_from_observeLists() = runTest {
        val list = repository.createList("Temporary")

        repository.deleteList(list.id)

        repository.observeLists().test {
            assertTrue(awaitItem().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun restoreList_brings_back_the_list_and_only_the_entries_its_delete_took() = runTest {
        // EPIC 30 (#73): Undo after a list delete. An entry removed *before*
        // the delete must stay removed; the stamp is what tells them apart.
        saveSnapshot(matrix)
        saveSnapshot(show)
        val list = repository.createList("Marathon")
        repository.addEntry(list.id, matrix)
        repository.addEntry(list.id, show)
        clock.advanceTo(2_000L)
        repository.removeEntry(list.id, show)
        clock.advanceTo(3_000L)
        val deletedAt = repository.deleteList(list.id)
        clock.advanceTo(4_000L)

        repository.restoreList(list.id, deletedAt)

        repository.observeLists().test {
            assertEquals(listOf("Marathon"), awaitItem().map { it.name })
            cancelAndIgnoreRemainingEvents()
        }
        repository.observeListIdsContaining(matrix).test {
            assertEquals(setOf(list.id), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        repository.observeListIdsContaining(show).test {
            assertTrue(awaitItem().isEmpty(), "removed before the delete, so not restored")
            cancelAndIgnoreRemainingEvents()
        }
        // Restored rows are dirty and re-stamped, so sync carries the undo.
        assertTrue(listQueries.selectDirtyLists().executeAsList().any { it.id == list.id && it.updatedAtEpochMs == 4_000L && !it.deleted })
    }

    @Test
    fun deleteList_cascades_to_its_entries() = runTest {
        saveSnapshot(matrix)
        val list = repository.createList("Temporary")
        repository.addEntry(list.id, matrix)

        repository.deleteList(list.id)

        // The membership row is gone too, not just hidden behind the deleted list.
        repository.observeListIdsContaining(matrix).test {
            assertTrue(awaitItem().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun addEntry_then_observeListContents_shows_the_saved_title() = runTest {
        saveSnapshot(matrix, title = "The Matrix")
        val list = repository.createList("Favorites")

        repository.addEntry(list.id, matrix)

        repository.observeListContents(list.id).test {
            val item = awaitItem().single()
            assertEquals(matrix, item.mediaId)
            assertEquals("The Matrix", item.title)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun removeEntry_soft_deletes_and_hides_from_observeListContents() = runTest {
        saveSnapshot(matrix)
        val list = repository.createList("Favorites")
        repository.addEntry(list.id, matrix)

        repository.removeEntry(list.id, matrix)

        repository.observeListContents(list.id).test {
            assertTrue(awaitItem().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun removeEntry_then_readd_undeletes_and_keeps_original_addedAt() = runTest {
        saveSnapshot(matrix)
        val list = repository.createList("Favorites")
        repository.addEntry(list.id, matrix)
        repository.removeEntry(list.id, matrix)

        clock.advanceTo(9_000L)
        repository.addEntry(list.id, matrix)

        repository.observeListContents(list.id).test {
            assertEquals(1_000L, awaitItem().single().addedAtEpochMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeListContents_hides_an_entry_with_no_library_snapshot() = runTest {
        val list = repository.createList("Watchlist")

        // Added to the list without ever being saved to the library.
        repository.addEntry(list.id, matrix)

        repository.observeListContents(list.id).test {
            assertTrue(awaitItem().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeListContents_reappears_once_the_title_is_saved() = runTest {
        val list = repository.createList("Watchlist")
        repository.addEntry(list.id, matrix)

        saveSnapshot(matrix, title = "The Matrix")

        repository.observeListContents(list.id).test {
            assertEquals("The Matrix", awaitItem().single().title)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeListContents_hides_an_entry_whose_title_was_removed_from_the_library() = runTest {
        saveSnapshot(matrix)
        val list = repository.createList("Favorites")
        repository.addEntry(list.id, matrix)
        collectionQueries.softDelete(now = clock.nowEpochMs(), mediaId = matrix.toString())

        repository.observeListContents(list.id).test {
            assertTrue(awaitItem().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun entryCount_matches_the_visible_contents_count_not_the_raw_membership_count() = runTest {
        saveSnapshot(matrix)
        val list = repository.createList("Mixed")
        repository.addEntry(list.id, matrix) // visible
        repository.addEntry(list.id, show) // orphaned: never saved

        repository.observeLists().test {
            assertEquals(1, awaitItem().single().entryCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeListIdsContaining_reflects_membership_across_multiple_lists() = runTest {
        saveSnapshot(matrix)
        val marathon = repository.createList("Marathon 2026")
        val favorites = repository.createList("Favorites")
        repository.addEntry(marathon.id, matrix)
        repository.addEntry(favorites.id, matrix)

        repository.observeListIdsContaining(matrix).test {
            assertEquals(setOf(marathon.id, favorites.id), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeListIdsContaining_is_empty_for_an_unlisted_title() = runTest {
        repository.observeListIdsContaining(matrix).test {
            assertTrue(awaitItem().isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** #1681: the clock went back, as it does for a row pulled from a device whose clock is ahead. */
    @Test
    fun every_edit_is_stamped_after_the_row_it_edits() = runTest {
        val list = repository.createList("Marathon")
        repository.addEntry(list.id, matrix)
        clock.advanceTo(10L)
        val listStamps = mutableListOf(1_000L)
        val entryStamps = mutableListOf(1_000L)
        suspend fun record() {
            listStamps += listQueries.selectListById(list.id).executeAsOne().updatedAtEpochMs
            entryStamps += listQueries.selectEntry(list.id, matrix.toString()).executeAsOne().updatedAtEpochMs
        }

        repository.renameList(list.id, "Weekend")
        repository.removeEntry(list.id, matrix)
        record()
        repository.addEntry(list.id, matrix)
        val deletedAt = repository.deleteList(list.id)
        record()
        repository.restoreList(list.id, deletedAt)
        record()

        assertEquals(listStamps.distinct().sorted(), listStamps)
        assertEquals(entryStamps.distinct().sorted(), entryStamps)
        assertEquals(1_000L, listQueries.selectEntry(list.id, matrix.toString()).executeAsOne().addedAtEpochMs)
    }

    /** One stamp covers the whole delete, so undo finds an entry stamped ahead of the clock, and not one removed before. */
    @Test
    fun restoreList_finds_its_entries_when_they_were_stamped_ahead_of_the_clock() = runTest {
        saveSnapshot(matrix)
        saveSnapshot(show)
        val list = repository.createList("Marathon")
        clock.advanceTo(5_000L)
        repository.addEntry(list.id, matrix)
        repository.addEntry(list.id, show)
        clock.advanceTo(8_000L)
        repository.removeEntry(list.id, show)
        clock.advanceTo(2_000L)

        val deletedAt = repository.deleteList(list.id)
        repository.restoreList(list.id, deletedAt)

        assertEquals(8_001L, deletedAt)
        assertEquals(false, listQueries.selectEntry(list.id, matrix.toString()).executeAsOne().deleted)
        assertEquals(true, listQueries.selectEntry(list.id, show.toString()).executeAsOne().deleted)
    }
}
