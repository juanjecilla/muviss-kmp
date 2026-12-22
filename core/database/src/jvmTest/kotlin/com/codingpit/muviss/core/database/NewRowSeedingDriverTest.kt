package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class NewRowSeedingDriverTest {

    private fun database(): MuvissDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        MuvissDatabase.Schema.synchronous().create(driver)
        return MuvissDatabase(NewRowSeedingDriver(driver) { "ES" })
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
