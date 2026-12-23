package com.codingpit.muviss.core.database

import app.cash.sqldelight.SuspendingTransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * [WorkerTransactionDriver]'s rules through the real thing: SQLDelight's `WebWorkerDriver`, our worker and SQL.js in a
 * browser (#884, #1414). `WorkerTransactionDriverTest` covers them on the JVM, where CI runs; CI does not run this while
 * web is deferred. By hand: `./gradlew :core:database:jsBrowserTest -Pmuviss.webTests=true`.
 */
class WebTransactionTest {

    private class BodyFailure : RuntimeException("body")

    private class Transactions(driver: SqlDriver) : SuspendingTransacterImpl(driver)

    /** `parent` is checked at COMMIT, which is the one way to make a real COMMIT fail and leave the transaction open. */
    private suspend fun openDriver(): SqlDriver = DatabaseDriverFactory().create().also { driver ->
        driver.run("PRAGMA foreign_keys = ON;")
        driver.run("DROP TABLE IF EXISTS transactionTest;")
        driver.run(
            "CREATE TABLE transactionTest(id INTEGER PRIMARY KEY, " +
                "parent INTEGER REFERENCES transactionTest(id) DEFERRABLE INITIALLY DEFERRED);",
        )
    }

    private suspend fun SqlDriver.run(sql: String) {
        execute(null, sql, 0).await()
    }

    private suspend fun SqlDriver.ids(): List<Long> = executeQuery(
        identifier = null,
        sql = "SELECT id FROM transactionTest ORDER BY id;",
        mapper = { cursor ->
            QueryResult.AsyncValue {
                val ids = mutableListOf<Long>()
                while (cursor.next().await()) ids += cursor.getLong(0) ?: error("no id")
                ids.toList()
            }
        },
        parameters = 0,
    ).await()

    private suspend fun aTransactionCanRollBackAndCommit(driver: SqlDriver) {
        assertNull(driver.currentTransaction())
        val before = driver.ids()
        assertFailsWith<BodyFailure> {
            Transactions(driver).transaction {
                driver.run("INSERT INTO transactionTest VALUES(98, NULL);")
                throw BodyFailure()
            }
        }
        assertEquals(before, driver.ids(), "the rollback did not undo the write")

        Transactions(driver).transaction { driver.run("INSERT INTO transactionTest VALUES(99, NULL);") }
        assertEquals(before + 99L, driver.ids())
    }

    @Test
    fun a_commit_that_fails_leaves_the_next_transaction_a_real_one() = runTest {
        val driver = openDriver()

        assertFails { Transactions(driver).transaction { driver.run("INSERT INTO transactionTest VALUES(1, 404);") } }

        assertEquals(emptyList(), driver.ids())
        aTransactionCanRollBackAndCommit(driver)
        driver.close()
    }

    @Test
    fun a_body_cancelled_while_its_rollback_is_in_flight_leaves_the_next_transaction_a_real_one() = runTest {
        val driver = openDriver()
        val written = CompletableDeferred<Unit>()
        val caller = launch(start = CoroutineStart.UNDISPATCHED) {
            Transactions(driver).transaction {
                driver.run("INSERT INTO transactionTest VALUES(1, NULL);")
                written.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        written.await()

        // The body resumes with the cancellation and sends ROLLBACK, whose reply needs the event loop to turn.
        caller.cancel()
        yield()
        caller.join()

        assertEquals(emptyList(), driver.ids())
        aTransactionCanRollBackAndCommit(driver)
        driver.close()
    }

    /** #1742: they used to share one transaction, and the first one's rollback undid the second one's write. */
    @Test
    fun a_transaction_that_overlaps_a_failing_one_keeps_its_write() = runTest {
        val driver = openDriver()
        val written = CompletableDeferred<Unit>()
        val mayFail = CompletableDeferred<Unit>()
        val failing = launch(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<BodyFailure> {
                Transactions(driver).transaction {
                    driver.run("INSERT INTO transactionTest VALUES(1, NULL);")
                    written.complete(Unit)
                    mayFail.await()
                    throw BodyFailure()
                }
            }
        }
        written.await()
        val overlapping = launch(start = CoroutineStart.UNDISPATCHED) {
            Transactions(driver).transaction { driver.run("INSERT INTO transactionTest VALUES(2, NULL);") }
        }
        mayFail.complete(Unit)
        failing.join()
        overlapping.join()

        assertEquals(listOf(2L), driver.ids())
        aTransactionCanRollBackAndCommit(driver)
        driver.close()
    }

    /** #1829: a write outside any transaction used to land in the open one and go with its rollback. */
    @Test
    fun a_write_made_outside_a_transaction_survives_the_rollback_of_an_open_one() = runTest {
        val driver = openDriver()
        val written = CompletableDeferred<Unit>()
        val mayFail = CompletableDeferred<Unit>()
        val failing = launch(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<BodyFailure> {
                Transactions(driver).transaction {
                    driver.run("INSERT INTO transactionTest VALUES(1, NULL);")
                    written.complete(Unit)
                    mayFail.await()
                    throw BodyFailure()
                }
            }
        }
        written.await()
        val outside = launch(start = CoroutineStart.UNDISPATCHED) { driver.run("INSERT INTO transactionTest VALUES(2, NULL);") }
        mayFail.complete(Unit)
        failing.join()
        outside.join()

        assertEquals(listOf(2L), driver.ids())
        aTransactionCanRollBackAndCommit(driver)
        driver.close()
    }

    /** The first use of the database, from two callers at once: the schema's own transaction must not wait for theirs. */
    @Test
    fun a_first_transaction_and_a_first_query_do_not_block_each_other() = runTest {
        val driver = DatabaseDriverFactory().create()

        val query = launch(start = CoroutineStart.UNDISPATCHED) { driver.run("SELECT 1;") }
        val transaction = launch(start = CoroutineStart.UNDISPATCHED) { Transactions(driver).transaction { driver.run("SELECT 1;") } }
        query.join()
        transaction.join()

        assertNull(driver.currentTransaction())
        driver.close()
    }
}
