package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NewRowSeedingDriverTest {

    private suspend fun database(region: String = "ES", existingRow: Boolean = false): MuvissDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        MuvissDatabase.Schema.synchronous().create(driver)
        if (existingRow) MuvissDatabase(driver).appSettingsQueries.ensureRow()
        return MuvissDatabase(NewRowSeedingDriver(driver) { region })
    }

    private suspend fun MuvissDatabase.regionSeeded() = appSettingsQueries.selectRegionSeeded().awaitAsOne()

    @Test
    fun `a seeded region is recorded as the device's seed, not a choice`() = runBlocking<Unit> {
        val database = database()

        database.appSettingsQueries.ensureRow()

        assertTrue(database.regionSeeded())
    }

    @Test
    fun `a US seed and an existing row record no seed`() = runBlocking<Unit> {
        val us = database(region = "US")
        us.appSettingsQueries.ensureRow()
        assertFalse(us.regionSeeded())

        val upgraded = database(existingRow = true)
        upgraded.appSettingsQueries.ensureRow()
        assertEquals("US", upgraded.appSettingsQueries.selectSettings().awaitAsOne().region)
        assertFalse(upgraded.regionSeeded())
    }

    @Test
    fun `choosing a region, even the seeded one, ends the seed`() = runBlocking<Unit> {
        val database = database()

        database.appSettingsQueries.updateRegionStamped("ES", 100).await()

        assertFalse(database.regionSeeded())
    }

    @Test
    fun `a rolled back first transaction does not lose the seeded region`() = runBlocking<Unit> {
        val database = database()

        database.transaction {
            database.appSettingsQueries.ensureRow()
            rollback()
        }
        database.appSettingsQueries.ensureRow()

        assertEquals("ES", database.appSettingsQueries.selectSettings().awaitAsOne().region)
    }
}
