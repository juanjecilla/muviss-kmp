@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.epochMsAtStartOfDay
import com.codingpit.muviss.core.common.widget.OpenTransaction
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private class CountingWidgetRefresher : WidgetRefresher {
    var refreshes = 0
        private set

    override suspend fun refresh() {
        refreshes++
    }
}

private class WidgetRefreshTestDispatchers(d: CoroutineDispatcher) : AppDispatchers {
    override val default = d
    override val io = d
}

/**
 * Every collection change that alters what "Watch next" shows wakes the home-screen widgets (#1375).
 *
 * A widget that misses a refresh does not break: it keeps showing a title the person already removed, with its
 * Seen button, until some unrelated write happens. Nothing in the app looks wrong, so each mutation is asserted.
 */
class CollectionWidgetRefreshTest {

    private lateinit var refresher: CountingWidgetRefresher
    private lateinit var repository: SqlDelightCollectionRepository
    private val show = MediaId.tmdbTv("1399")
    private val seasons = listOf(
        Season(1, "S1", listOf(Episode(EpisodeId(show, 1, 1), 1, 1, "Pilot", airDateEpochDay = 100L))),
    )

    @BeforeTest
    fun setUp() {
        refresher = CountingWidgetRefresher()
        repository = SqlDelightCollectionRepository(
            inMemoryDatabase().collectionEntryQueries,
            WidgetRefreshTestDispatchers(UnconfinedTestDispatcher()),
            FakeClock(epochMsAtStartOfDay(150)),
            refresher,
        )
    }

    private fun details() = MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons)

    @Test
    fun adding_a_title_refreshes_the_widgets() = runTest {
        repository.upsertSnapshot(details())

        assertEquals(1, refresher.refreshes)
    }

    @Test
    fun removing_a_title_refreshes_the_widgets() = runTest {
        repository.upsertSnapshot(details())
        repository.remove(show)

        assertEquals(2, refresher.refreshes, "the removed show has to leave the widget, not wait for the next tick")
    }

    @Test
    fun restoring_a_removed_title_refreshes_the_widgets() = runTest {
        repository.upsertSnapshot(details())
        repository.remove(show)
        repository.restore(show)

        assertEquals(3, refresher.refreshes)
    }

    @Test
    fun adding_back_a_removed_title_refreshes_the_widgets() = runTest {
        repository.upsertSnapshot(details())
        repository.remove(show)
        repository.upsertSnapshot(details())

        assertEquals(3, refresher.refreshes)
    }

    @Test
    fun a_write_inside_an_open_transaction_does_not_refresh_before_its_commit() = runTest {
        repository.upsertSnapshot(details())
        val before = refresher.refreshes

        withContext(OpenTransaction()) { repository.remove(show) }

        assertEquals(before, refresher.refreshes, "the transaction's owner refreshes once it has committed")
    }
}
