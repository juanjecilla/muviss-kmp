package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Covers `39.sqm`: the Discover category switches (EPIC 56, #1134). */
class DiscoverCategoriesMigrationTest {

    private val migratesFrom = 39L
    private val producesVersion = migratesFrom + 1

    private val fixtures = File("src/commonMain/sqldelight/databases")

    private fun migrated(seed: String): AppSettings {
        val working = File(createTempDirectory("muviss-discover-categories-migration").toFile(), "muviss.db")
        fixtures.resolve("$migratesFrom.db").copyTo(working)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${working.absolutePath}")
        driver.execute(null, seed, 0)
        runBlocking { MuvissDatabase.Schema.synchronous().migrate(driver, oldVersion = migratesFrom, newVersion = MuvissDatabase.Schema.version) }
        return MuvissDatabase(driver).appSettingsQueries.selectSettings().executeAsOne().also { driver.close() }
    }

    private fun AppSettings.switches() = listOf(discoverSeasonal, discoverEditorial, discoverSpotlight, discoverCharts, discoverForYou, discoverGenres, discoverPopular)

    @Test
    fun `39_sqm produced its own fixture`() {
        assertTrue(MuvissDatabase.Schema.version >= producesVersion)
        assertTrue(fixtures.resolve("$producesVersion.db").exists(), "$producesVersion.db fixture is missing — run generateCommonMainMuvissDatabaseSchema")
    }

    @Test
    fun `an upgraded install shows every category and has nothing new to sync`() {
        val row = migrated("INSERT INTO appSettings(id) VALUES (0)")

        assertEquals(List(7) { true }, row.switches())
        assertNull(row.displayPreferencesUpdatedAtEpochMs)
        assertFalse(row.displayPreferencesDirty)
    }

    @Test
    fun `an upgraded install keeps the group's stamp and what it chose`() {
        val row = migrated("INSERT INTO appSettings(id, theme, displayPreferencesUpdatedAtEpochMs, displayPreferencesDirty) VALUES (0, 'DARK', 5000, 0)")

        assertEquals(List(7) { true }, row.switches())
        assertEquals("DARK", row.theme)
        assertEquals(5_000L, row.displayPreferencesUpdatedAtEpochMs)
        assertFalse(row.displayPreferencesDirty)
    }
}
