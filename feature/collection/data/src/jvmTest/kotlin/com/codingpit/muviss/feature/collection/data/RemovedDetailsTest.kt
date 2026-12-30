@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.epochMsAtStartOfDay
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The snapshot of a removed title (#1256) against real SQLite: it is readable for an offline Detail, and every other
 * read of the library still treats the title as absent.
 */
class RemovedDetailsTest {

    private lateinit var db: MuvissDatabase
    private lateinit var repository: SqlDelightCollectionRepository
    private val movie = MediaId.tmdbMovie("603")
    private val details = MediaDetails(
        summary = MediaSummary(movie, "The Matrix", year = 1999, posterUrl = "https://image.test/matrix.jpg"),
        genres = listOf("Action", "Science Fiction"),
        runtimeMinutes = 136,
        productionStatus = ProductionStatus.RELEASED,
    )

    @BeforeTest
    fun setUp() {
        db = inMemoryDatabase()
        repository = SqlDelightCollectionRepository(db.collectionEntryQueries, RemovedTestDispatchers(UnconfinedTestDispatcher()), FakeClock(epochMsAtStartOfDay(150)))
    }

    @Test
    fun a_removed_title_reads_back_its_snapshot() = runTest {
        repository.upsertSnapshot(details)
        repository.remove(movie)

        val removed = repository.removedDetails(movie)

        assertEquals(movie, removed?.summary?.id)
        assertEquals("The Matrix", removed?.summary?.title)
        assertEquals(1999, removed?.summary?.year)
        assertEquals("https://image.test/matrix.jpg", removed?.summary?.posterUrl)
        assertEquals(listOf("Action", "Science Fiction"), removed?.genres)
        assertEquals(136, removed?.runtimeMinutes)
        assertEquals(ProductionStatus.RELEASED, removed?.productionStatus)
    }

    @Test
    fun a_live_title_is_not_a_removed_one() = runTest {
        repository.upsertSnapshot(details)

        assertNull(repository.removedDetails(movie))
    }

    @Test
    fun an_absent_title_is_not_a_removed_one() = runTest {
        assertNull(repository.removedDetails(movie))
    }

    @Test
    fun saved_details_still_hide_a_removed_title() = runTest {
        repository.upsertSnapshot(details)
        repository.remove(movie)

        assertNull(repository.observeEntry(movie).first())
    }

    @Test
    fun restoring_makes_the_title_live_again_and_the_removed_read_stops_answering() = runTest {
        repository.upsertSnapshot(details)
        repository.remove(movie)
        repository.restore(movie)

        assertNull(repository.removedDetails(movie))
    }
}

private class RemovedTestDispatchers(d: CoroutineDispatcher) : AppDispatchers {
    override val default = d
    override val io = d
}
