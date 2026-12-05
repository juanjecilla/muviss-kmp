package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Covers `34.sqm` (#565): `collectionEntry.genreIds` arrives empty on every existing row, and an existing row keeps every
 * other column exactly as it was. The column is `NOT NULL DEFAULT ''`, so the mapping can tell "no ids yet" from "no genres".
 */
class GenreIdsMigrationTest {

    private val fixtures = File("src/commonMain/sqldelight/databases")

    /** A v34 database: the v35 fixture with the column dropped, the version set back, and one library row written as v34 wrote it. */
    private fun v34(): JdbcSqliteDriver {
        val working = File(createTempDirectory("muviss-genre-ids-migration").toFile(), "muviss.db")
        fixtures.resolve("35.db").copyTo(working)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${working.absolutePath}")
        driver.execute(null, "ALTER TABLE collectionEntry DROP COLUMN genreIds", 0)
        driver.execute(null, "PRAGMA user_version = 34", 0)
        driver.execute(
            null,
            "INSERT INTO collectionEntry(mediaId, mediaType, title, productionStatus, genres, addedAtEpochMs, updatedAtEpochMs, isDirty, deleted) " +
                "VALUES ('tmdb:movie:603', 'MOVIE', 'The Matrix', 'RELEASED', 'Science Fiction,Action', 1, 2, 1, 0)",
            0,
        )
        return driver
    }

    @Test
    fun an_existing_row_gets_an_empty_genre_ids_and_keeps_its_names() {
        val driver = v34()

        runBlocking { MuvissDatabase.Schema.synchronous().migrate(driver, oldVersion = 34L, newVersion = MuvissDatabase.Schema.version) }

        val row = MuvissDatabase(driver).collectionEntryQueries.selectById("tmdb:movie:603").executeAsOne()
        assertEquals("", row.genreIds)
        assertEquals("Science Fiction,Action", row.genres)
        assertEquals(2L, row.updatedAtEpochMs)
        assertTrue(row.isDirty, "a schema migration must not clear the dirty flag it found")
    }

    @Test
    fun a_refresh_backfill_writes_ids_without_dirtying_the_row() = runBlocking {
        val driver = v34()
        MuvissDatabase.Schema.synchronous().migrate(driver, oldVersion = 34L, newVersion = MuvissDatabase.Schema.version)
        driver.execute(null, "UPDATE collectionEntry SET isDirty = 0", 0)
        val database = MuvissDatabase(driver)
        database.collectionEntryQueries.updateSnapshot(
            title = "The Matrix",
            posterUrl = null,
            releaseYear = 1999,
            productionStatus = "RELEASED",
            totalEpisodes = 0,
            airedEpisodes = 0,
            genres = "Science Fiction,Action",
            genreIds = "878,28",
            runtimeMinutes = 136,
            mediaId = "tmdb:movie:603",
        )

        val row = database.collectionEntryQueries.selectById("tmdb:movie:603").executeAsOne()
        assertEquals("878,28", row.genreIds)
        assertEquals(2L, row.updatedAtEpochMs, "a refresh is not an edit: the stamp is left alone")
        assertFalse(row.isDirty, "a refresh backfill must not dirty the row, or it would be pushed as an edit")
    }
}
