package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Covers `36.sqm` (#842, #1459): an existing install gets "Show titles with only specials left" on, which is what the
 * Watch Next row has always done, and "Include in assistant list" off, which is what the assistant list has always done.
 * Both are per device and must not disturb the row that carries them.
 */
class SpecialsLeftSettingsMigrationTest {

    private val fixtures = File("src/commonMain/sqldelight/databases")

    /** A v36 database: the v37 fixture with the two columns dropped, the version set back, and one settings row. */
    private fun v36(): JdbcSqliteDriver {
        val working = File(createTempDirectory("muviss-specials-left-migration").toFile(), "muviss.db")
        fixtures.resolve("37.db").copyTo(working)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${working.absolutePath}")
        driver.execute(null, "ALTER TABLE appSettings DROP COLUMN specialsLeftInAssistant", 0)
        driver.execute(null, "ALTER TABLE appSettings DROP COLUMN showSpecialsLeft", 0)
        driver.execute(null, "PRAGMA user_version = 36", 0)
        driver.execute(null, "INSERT OR IGNORE INTO appSettings(id, theme, language, region, notificationsEnabled) VALUES (0, 'SYSTEM', '', 'US', 0)", 0)
        return driver
    }

    private fun migrated(driver: JdbcSqliteDriver): AppSettings {
        runBlocking { MuvissDatabase.Schema.synchronous().migrate(driver, oldVersion = 36L, newVersion = MuvissDatabase.Schema.version) }
        return MuvissDatabase(driver).appSettingsQueries.selectSettings().executeAsOne()
    }

    @Test
    fun an_existing_install_upgrades_with_specials_left_shown_and_not_sent_to_the_assistant() {
        val row = migrated(v36())

        assertTrue(row.showSpecialsLeft)
        assertFalse(row.specialsLeftInAssistant)
    }

    @Test
    fun each_switch_writes_and_reads_back_without_touching_the_other() {
        val driver = v36()
        migrated(driver)
        val queries = MuvissDatabase(driver).appSettingsQueries

        runBlocking { queries.updateSpecialsLeftInAssistant(true) }
        queries.selectSettings().executeAsOne().let {
            assertTrue(it.specialsLeftInAssistant)
            assertTrue(it.showSpecialsLeft)
        }

        runBlocking { queries.updateShowSpecialsLeft(false) }
        queries.selectSettings().executeAsOne().let {
            assertFalse(it.showSpecialsLeft)
            assertTrue(it.specialsLeftInAssistant)
        }
    }
}
