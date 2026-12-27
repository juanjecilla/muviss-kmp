package com.codingpit.muviss.backup

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.codingpit.muviss.core.database.MuvissDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #1977, #2011: a phone restored from Device Backup starts with the assistant choice off, and it fails closed. */
class RestoredChoicesTest {

    private fun column(driver: SqlDriver, name: String): Long? = driver.executeQuery(null, "SELECT $name FROM appSettings WHERE id = 0", { cursor ->
        QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null)
    }, 0).value

    private fun choices() = RestoredChoices.inDirectory(Files.createTempDirectory("no-backup").toFile())

    @Test
    fun `a restored database starts with the assistant choice off and the rest as it was`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { MuvissDatabase.Schema.synchronous().create(it) }
        driver.execute(null, "INSERT OR IGNORE INTO appSettings (id) VALUES (0)", 0)
        driver.execute(
            null,
            "UPDATE appSettings SET specialsLeftInAssistant = 1, deviceBackupEnabled = 1, showSpecialsLeft = 0 WHERE id = 0",
            0,
        )

        driver.execute(null, RestoredChoices.RESET_SQL, 0)

        assertEquals(0L, column(driver, "specialsLeftInAssistant"))
        assertEquals(1L, column(driver, "deviceBackupEnabled"))
        assertEquals(0L, column(driver, "showSpecialsLeft"))
    }

    @Test
    fun `a restored database with no settings row is left without one`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { MuvissDatabase.Schema.synchronous().create(it) }
        driver.execute(null, "DELETE FROM appSettings", 0)

        driver.execute(null, RestoredChoices.RESET_SQL, 0)

        assertEquals(null, column(driver, "specialsLeftInAssistant"))
    }

    /** The agent keeps the reset owed instead: the migration that adds the column gives it its default, off. */
    @Test
    fun `a database from before the column fails instead of writing anything`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, "CREATE TABLE appSettings (id INTEGER PRIMARY KEY, deviceBackupEnabled INTEGER NOT NULL DEFAULT 0)", 0)

        assertFails { driver.execute(null, RestoredChoices.RESET_SQL, 0) }
    }

    @Test
    fun `while a reset is owed the assistant sees the switch off, whatever the row says`() = runTest {
        val choices = choices()
        val stored = MutableStateFlow(true)

        choices.markPending()
        assertFalse(choices.gate(stored).first())

        choices.clear()
        assertTrue(choices.gate(stored).first())
        stored.value = false
        assertFalse(choices.gate(stored).first())
    }

    @Test
    fun `a failed retry keeps the reset owed and a later one that succeeds clears it`() = runTest {
        val choices = choices()
        val stored = MutableStateFlow(true)
        choices.markPending()

        choices.finishPending { error("database is locked") }
        assertTrue(choices.pending())
        assertFalse(choices.gate(stored).first())

        choices.finishPending { stored.value = false }
        assertFalse(choices.pending())
        assertFalse(stored.value)
    }

    @Test
    fun `with no reset owed the retry does nothing`() = runTest {
        val choices = choices()
        var ran = false

        choices.finishPending { ran = true }

        assertFalse(ran)
    }
}
