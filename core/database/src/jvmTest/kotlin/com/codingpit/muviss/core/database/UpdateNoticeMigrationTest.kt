package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers `34.sqm`: the desktop update notice's five per-device columns and the `localErase` marker (#82, ADR 0041).
 *
 * What `verifyMigrations` cannot see: that an install which already has the app comes out with the check **off**
 * (no request is made until the person turns it on), with no stored check and no stored version, and that its
 * other preferences are left alone.
 */
class UpdateNoticeMigrationTest {

    // The one place this suite knows the migration's number; see the note in DeviceBackupMigrationTest.
    private val migratesFrom = 34L
    private val producesVersion = migratesFrom + 1

    private val fixtures = File("src/commonMain/sqldelight/databases")

    private fun oldDriver(): JdbcSqliteDriver {
        val working = File(createTempDirectory("muviss-update-notice-migration").toFile(), "muviss.db")
        fixtures.resolve("$migratesFrom.db").copyTo(working)
        return JdbcSqliteDriver("jdbc:sqlite:${working.absolutePath}")
    }

    private fun migrate(driver: JdbcSqliteDriver) {
        runBlocking { MuvissDatabase.Schema.synchronous().migrate(driver, oldVersion = migratesFrom, newVersion = MuvissDatabase.Schema.version) }
    }

    @Test
    fun `34_sqm produced its own fixture`() {
        assertTrue(MuvissDatabase.Schema.version >= producesVersion)
        assertTrue(fixtures.resolve("$producesVersion.db").exists(), "$producesVersion.db fixture is missing: run generateCommonMainMuvissDatabaseSchema")
    }

    @Test
    fun `an upgraded install has the update check off with nothing recorded, and keeps its other preferences`() {
        val driver = oldDriver()
        runBlocking {
            val queries = MuvissDatabase(driver).appSettingsQueries
            queries.ensureRow()
            queries.updateMutedGenresInSearch(true)
        }
        migrate(driver)

        val database = MuvissDatabase(driver)
        val row = database.appSettingsQueries.selectSettings().executeAsOne()
        val lastErase = database.localEraseQueries.selectLastErase().executeAsOneOrNull()
        driver.close()

        assertNull(row.updateCheckClaim)
        assertNull(row.updateCheckSwitchedAtEpochMs)
        assertNull(lastErase, "an upgraded install has never run Delete all data as far as the marker knows")
        assertFalse(row.updateCheckEnabled)
        assertNull(row.updateCheckedAtEpochMs)
        assertNull(row.updateLatestVersion)
        assertTrue(row.mutedGenresInSearch, "the migration must not reset a neighbouring preference")
    }
}
