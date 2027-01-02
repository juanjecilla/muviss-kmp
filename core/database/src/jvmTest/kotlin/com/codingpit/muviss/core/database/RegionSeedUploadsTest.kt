package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The seed's upload records (#1304, `recordRegionSeedUpload`): a set of every stamp a push of the seed was sent at,
 * only added to, capped at the newest eight, and never written without the seed's flag.
 */
class RegionSeedUploadsTest {

    private suspend fun seeded(region: String = "ES"): MuvissDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        MuvissDatabase.Schema.synchronous().create(driver)
        return MuvissDatabase(driver).also { it.appSettingsQueries.ensureRowForRegion(region).await() }
    }

    private suspend fun MuvissDatabase.uploads() = appSettingsQueries.selectRegionSeedUploads().awaitAsList().sorted()

    @Test
    fun `a later send adds to the set and never replaces an earlier stamp`() = runBlocking<Unit> {
        val database = seeded()

        database.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = 200L, region = "ES").await()
        database.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = 300L, region = "ES").await()
        database.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = 300L, region = "ES").await()

        assertEquals(listOf(200L, 300L), database.uploads(), "a retry at the same stamp adds nothing")
    }

    @Test
    fun `the set keeps the newest eight stamps`() = runBlocking<Unit> {
        val database = seeded()

        (1L..10L).forEach { database.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = it * 100, region = "ES").await() }

        assertEquals((3L..10L).map { it * 100 }, database.uploads())
    }

    @Test
    fun `nothing is recorded without the seed or for another region`() = runBlocking<Unit> {
        val us = seeded(region = "US")
        us.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = 200L, region = "US").await()
        assertEquals(emptyList(), us.syncCursorQueries.selectAll().awaitAsList().map { it.tableName })

        val es = seeded()
        es.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = 200L, region = "FR").await()
        assertEquals(emptyList(), es.uploads())
    }
}
