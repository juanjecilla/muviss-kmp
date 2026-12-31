@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import app.cash.turbine.test
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.CountingDriver
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.feature.settings.domain.MutedGenresCodec
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The settings flow re-reads on every write to its three tables, sync's no-op `ensureRow` included. That re-read
 * must take no transaction (#2030): on desktop a transaction is `BEGIN IMMEDIATE`, a write lock, and an idle app
 * re-emits often. It is one statement instead, which SQLite reads as one snapshot (#814).
 */
class SettingsFlowTransactionTest {

    private class Immediate(d: CoroutineDispatcher) : AppDispatchers {
        override val default = d
        override val io = d
    }

    private val driver = inMemoryDriver { CountingDriver(it) }
    private val database = MuvissDatabase(driver)
    private val repository = SqlDelightSettingsRepository(
        database.appSettingsQueries,
        ExportQueries(database),
        Immediate(UnconfinedTestDispatcher()),
        FakeClock(1_000L),
        AppVersion("1.2.3", 42L),
        database,
    )

    @Test
    fun an_idle_re_emission_reads_without_a_transaction() = runTest {
        repository.observeSettings().test {
            awaitItem()
            driver.reset()

            // What every sync cycle does: a write that changes nothing, which still notifies the flow.
            database.appSettingsQueries.ensureRow()
            database.mutedGenreQueries.markAllDirty()

            assertTrue(driver.queries > 0, "the flow re-read: ${driver.executedSql}")
            assertEquals(0, driver.transactions, "and took no transaction to do it")
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun the_flow_shows_the_marker_and_its_decisions_together() = runTest {
        repository.observeSettings().test {
            assertEquals(MutedGenresCodec.DEFAULTS.map { it.key }.toSet(), awaitItem().mutedGenres.map { it.key }.toSet())

            repository.setGenreMuted(GenreKey(MediaType.MOVIE, "27"), "Horror", muted = true)

            val muted = expectMostRecentItem().mutedGenres.map { it.key }.toSet()
            assertEquals(MutedGenresCodec.DEFAULTS.map { it.key }.toSet() + GenreKey(MediaType.MOVIE, "27"), muted)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
