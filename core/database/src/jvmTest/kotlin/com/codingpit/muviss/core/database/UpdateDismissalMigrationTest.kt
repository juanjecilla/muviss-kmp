package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Covers `40.sqm`: the version whose update banner was dismissed (#1464). An upgraded install has dismissed none. */
class UpdateDismissalMigrationTest {

    private val migratesFrom = 40L
    private val producesVersion = migratesFrom + 1

    private val fixtures = File("src/commonMain/sqldelight/databases")

    /** `40.db`, or the newest one before it while the migrations claimed in between are on other branches. */
    private val oldVersion = (migratesFrom downTo 35L).first { fixtures.resolve("$it.db").exists() }

    @Test
    fun `40_sqm produced its own fixture`() {
        assertTrue(MuvissDatabase.Schema.version >= producesVersion)
        assertTrue(fixtures.resolve("$producesVersion.db").exists(), "$producesVersion.db fixture is missing: run generateCommonMainMuvissDatabaseSchema")
    }

    @Test
    fun `an upgraded install has no dismissal and keeps its update check`() {
        val working = File(createTempDirectory("muviss-update-dismissal-migration").toFile(), "muviss.db")
        fixtures.resolve("$oldVersion.db").copyTo(working)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${working.absolutePath}")
        runBlocking {
            // Raw SQL: the queries generated from today's schema name columns this database does not have yet.
            driver.execute(null, "INSERT INTO appSettings(id, updateCheckEnabled, updateLatestVersion) VALUES (0, 1, '1.7.0')", 0)
            MuvissDatabase.Schema.synchronous().migrate(driver, oldVersion = oldVersion, newVersion = MuvissDatabase.Schema.version)
        }

        val row = MuvissDatabase(driver).appSettingsQueries.selectUpdateNotice().executeAsOne()
        driver.close()

        assertNull(row.updateDismissedVersion)
        assertTrue(row.updateCheckEnabled)
        assertEquals("1.7.0", row.updateLatestVersion)
    }
}
