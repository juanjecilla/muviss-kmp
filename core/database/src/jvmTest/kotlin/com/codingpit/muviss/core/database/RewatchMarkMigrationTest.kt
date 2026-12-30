package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Covers `37.sqm` (#1680, #1709): a second viewing already on the device is marked as the rewatch it was, and nothing
 * else is; and no tombstone already here becomes a merge's.
 */
class RewatchMarkMigrationTest {

    /** A v37 database: the v38 fixture with the two columns dropped and the version set back. */
    private fun v37(): JdbcSqliteDriver {
        val working = File(createTempDirectory("muviss-rewatch-migration").toFile(), "muviss.db")
        File("src/commonMain/sqldelight/databases/38.db").copyTo(working)
        return JdbcSqliteDriver("jdbc:sqlite:${working.absolutePath}").apply {
            execute(null, "ALTER TABLE episodePlay DROP COLUMN rewatch", 0)
            execute(null, "ALTER TABLE episodePlay DROP COLUMN merged", 0)
            execute(null, "ALTER TABLE episodePlay DROP COLUMN removedAtEpochMs", 0)
            execute(null, "PRAGMA user_version = 37", 0)
        }
    }

    private fun JdbcSqliteDriver.play(episode: String, watchedAt: Long, deleted: Boolean = false) = execute(
        null,
        "INSERT INTO episodePlay(id, episodeId, mediaId, watchedAtEpochMs, updatedAtEpochMs, isDirty, deleted) " +
            "VALUES ('$episode@$watchedAt', '$episode', 'show', $watchedAt, $watchedAt, 0, ${if (deleted) 1 else 0})",
        0,
    )

    @Test
    fun only_a_viewing_with_an_earlier_live_one_is_marked_and_sent_again() {
        val driver = v37()
        driver.play("twice", 1_000)
        driver.play("twice", 2_000)
        driver.play("once", 1_000)
        driver.play("retaken", 1_000, deleted = true)
        driver.play("retaken", 2_000)
        driver.play("undone", 1_000)
        driver.play("undone", 2_000, deleted = true)

        runBlocking { MuvissDatabase.Schema.synchronous().migrate(driver, oldVersion = 37L, newVersion = MuvissDatabase.Schema.version) }

        val rows = MuvissDatabase(driver).episodePlayQueries.selectAllIncludingDeleted().executeAsList()
        assertEquals(7, rows.size)
        assertEquals(listOf("twice@2000"), rows.filter { it.rewatch }.map { it.id })
        assertEquals(listOf("twice@2000"), rows.filter { it.isDirty }.map { it.id })
        // #1709: nothing recorded which tombstones the merge wrote, so every one already here is final.
        assertEquals(emptyList(), rows.filter { it.merged }.map { it.id })
    }
}
