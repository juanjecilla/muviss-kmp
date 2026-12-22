package com.codingpit.muviss.core.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The row count a write answers, through SQLDelight's `WebWorkerDriver`, our worker and SQL.js in a browser (#1404).
 * The driver reads it from the first cell of the worker's answer, so the worker's own tests cannot show that the two
 * agree. Like [WebTransactionTest], CI does not run this while web is deferred. By hand:
 * `./gradlew :core:database:jsBrowserTest -Pmuviss.webTests=true`.
 */
class WebRowCountTest {

    private suspend fun SqlDriver.run(sql: String): Long = execute(null, sql, 0).await()

    private suspend fun openDriver(): SqlDriver = DatabaseDriverFactory().create().also { driver ->
        driver.run("DROP TABLE IF EXISTS rowCountTest;")
        driver.run("CREATE TABLE rowCountTest(id INTEGER PRIMARY KEY, seen INTEGER NOT NULL);")
        driver.run("INSERT INTO rowCountTest VALUES(1, 0), (2, 0), (3, 1);")
    }

    @Test
    fun a_write_answers_the_rows_it_changed() = runTest {
        val driver = openDriver()

        assertEquals(2L, driver.run("UPDATE rowCountTest SET seen = 1 WHERE seen = 0;"))
        assertEquals(0L, driver.run("UPDATE rowCountTest SET seen = 1 WHERE id = 404;"))
        assertEquals(0L, driver.run("INSERT OR IGNORE INTO rowCountTest VALUES(1, 0);"))
        assertEquals(3L, driver.run("DELETE FROM rowCountTest;"))
        driver.close()
    }

    @Test
    fun a_read_that_matches_nothing_has_no_rows() = runTest {
        val driver = openDriver()

        val found = driver.executeQuery(
            identifier = null,
            sql = "SELECT id FROM rowCountTest WHERE id = 404;",
            mapper = { cursor -> QueryResult.AsyncValue { cursor.next().await() } },
            parameters = 0,
        ).await()

        assertEquals(false, found)
        driver.close()
    }
}
