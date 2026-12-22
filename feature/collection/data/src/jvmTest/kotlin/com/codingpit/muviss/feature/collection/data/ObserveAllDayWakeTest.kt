@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import app.cash.turbine.test
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.CountingDriver
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #1192: `observeAll()` must not restart its Library query on a wake-up that finds the same local day. The day stream
 * wakes at every local midnight, and a clock that stands still wakes again on the same day each time. Without
 * `distinctUntilChanged()` on that stream, each wake cancels the running query and starts a new one (counted here as
 * `executeQuery` calls, not timed), so a test asserting only on emissions passes with or without the operator.
 */
class ObserveAllDayWakeTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    private val dayMs = 86_400_000L

    @Test
    fun same_day_wake_ups_do_not_restart_the_library_query() = runTest {
        val scheduler = testScheduler
        val driver = inMemoryDriver(::CountingDriver)
        val database = MuvissDatabase(driver)
        val repository = SqlDelightCollectionRepository(database.collectionEntryQueries, dispatchers, FakeClock(1_000L))
        repository.upsertSnapshot(movie())

        repository.observeAll().test {
            assertEquals(1, awaitItem().size)
            driver.reset()

            // The clock never moves, so the wake-up to midnight fires again and again on the same day.
            scheduler.advanceTimeBy(3 * dayMs)
            assertEquals(0, driver.queries, "a same-day wake-up restarted the library query:\n" + driver.executedSql.joinToString("\n"))

            // Positive control: the counter does see the library query when its table changes.
            repository.setFavorite(movie().summary.id, favorite = true)
            assertEquals(true, awaitItem().single().favorite)
            assertEquals(1, driver.queries, driver.executedSql.joinToString("\n"))
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun movie() = MediaDetails(
        MediaSummary(MediaId.tmdbMovie("603"), "The Matrix", year = 1999),
        productionStatus = ProductionStatus.RELEASED,
    )
}
