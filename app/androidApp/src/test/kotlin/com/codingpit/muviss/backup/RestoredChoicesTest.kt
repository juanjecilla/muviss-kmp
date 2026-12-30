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

    /** The agent swallows this: the migration that adds the column gives it its default, off. */
    @Test
    fun `a database from before the column fails instead of writing anything`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, "CREATE TABLE appSettings (id INTEGER PRIMARY KEY, deviceBackupEnabled INTEGER NOT NULL DEFAULT 0)", 0)

        assertFails { driver.execute(null, RestoredChoices.RESET_SQL, 0) }
    }

    /** The round-10 case: the agent could neither reset the column nor record anything, and the app has not run yet. */
    @Test
    fun `a restored On that nothing has reset or confirmed is off to the assistant`() = runTest {
        val choices = choices()

        assertFalse(choices.gate(MutableStateFlow(true)).first())
    }

    @Test
    fun `once this install has confirmed the switch the assistant follows the row`() = runTest {
        val choices = choices()
        val stored = MutableStateFlow(true)

        choices.confirm { stored.value = false }
        assertTrue(choices.confirmed())
        assertFalse(choices.gate(stored).first(), "the confirmation turned the restored On off")

        stored.value = true // a choice made on this phone
        assertTrue(choices.gate(stored).first())
    }

    @Test
    fun `a failed reset stays unconfirmed and a later start that succeeds confirms it`() = runTest {
        val choices = choices()
        val stored = MutableStateFlow(true)

        choices.confirm { error("database is locked") }
        assertFalse(choices.confirmed())
        assertFalse(choices.gate(stored).first())

        choices.confirm { stored.value = false }
        assertTrue(choices.confirmed())
        assertFalse(stored.value)
    }

    @Test
    fun `a confirmed install does not reset the switch again`() = runTest {
        val choices = choices()
        choices.confirm { }
        var resets = 0

        choices.confirm { resets++ }

        assertEquals(0, resets)
    }

    /** A restore onto a phone that already had the app: the agent withdraws the confirmation. */
    @Test
    fun `a restore withdraws an earlier confirmation`() = runTest {
        val choices = choices()
        choices.confirm { }

        choices.invalidate()

        assertFalse(choices.confirmed())
        assertFalse(choices.gate(MutableStateFlow(true)).first())
    }
}
