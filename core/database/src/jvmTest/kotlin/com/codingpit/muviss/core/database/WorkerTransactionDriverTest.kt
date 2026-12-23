@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.database

import app.cash.sqldelight.SuspendingTransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The web driver's transaction rules (#884, #1414), over a real SQLite standing in for the worker's.
 *
 * It runs here and not in `webTest` because CI does not run the browser tests while web is deferred, and nothing in
 * [WorkerTransactionDriver] touches the browser: it only sends SQL to the driver below it.
 */
class WorkerTransactionDriverTest {

    private val worker = StandInWorker()
    private val driver = WorkerTransactionDriver(worker)
    private val transacter = object : SuspendingTransacterImpl(driver) {}

    @AfterTest
    fun tearDown() = worker.close()

    private suspend fun insert(id: Int) {
        driver.execute(null, "INSERT INTO t VALUES($id);", 0).await()
    }

    @Test
    fun `a transaction sends one BEGIN and one END, and a nested one sends neither`() = runTest {
        transacter.transaction {
            insert(1)
            transacter.transaction { insert(2) }
        }

        assertEquals(listOf(BEGIN, END), worker.boundaries)
        assertEquals(listOf(1L, 2L), worker.rows())
        assertNull(driver.currentTransaction())
    }

    @Test
    fun `a nested failure rolls the whole transaction back`() = runTest {
        assertFailsWith<BodyFailure> {
            transacter.transaction {
                insert(1)
                transacter.transaction { throw BodyFailure() }
            }
        }

        assertEquals(listOf(BEGIN, ROLLBACK), worker.boundaries)
        assertEquals(emptyList(), worker.rows())
        assertNull(driver.currentTransaction())
    }

    @Test
    fun `after a BEGIN that fails the next transaction sends its own`() = runTest {
        worker.failNext = BEGIN
        assertFailsWith<BoundaryFailure> { transacter.transaction { insert(1) } }

        theNextTransactionIsProtected()
        assertEquals(emptyList(), worker.rows())
    }

    @Test
    fun `after a COMMIT that fails the next transaction sends its own BEGIN and can roll back`() = runTest {
        worker.failNext = END
        assertFailsWith<BoundaryFailure> { transacter.transaction { insert(1) } }

        theNextTransactionIsProtected()
        assertEquals(emptyList(), worker.rows(), "the failed commit's row and the rolled-back one are both gone")
    }

    @Test
    fun `after a ROLLBACK that fails the next transaction sends its own BEGIN and can roll back`() = runTest {
        worker.failNext = ROLLBACK
        assertFailsWith<BoundaryFailure> { transacter.transaction { throw BodyFailure() } }

        theNextTransactionIsProtected()
    }

    /** #1414: the body is cancelled, the ROLLBACK is sent, and its reply is still on its way. */
    @Test
    fun `a caller cancelled while its ROLLBACK is pending still leaves no transaction open`() = runTest {
        worker.gate(ROLLBACK)
        val inBody = CompletableDeferred<Unit>()
        val caller = launch {
            transacter.transaction {
                insert(1)
                inBody.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        inBody.await()
        caller.cancel()
        runCurrent()
        worker.release()
        caller.join()

        assertTrue(caller.isCancelled)
        assertEquals(listOf(BEGIN, ROLLBACK), worker.boundaries)
        theNextTransactionIsProtected()
        assertEquals(emptyList(), worker.rows())
    }

    @Test
    fun `a caller cancelled while its COMMIT is pending keeps the commit and leaves no transaction open`() = runTest {
        worker.gate(END)
        val caller = launch { transacter.transaction { insert(1) } }
        runCurrent()
        caller.cancel()
        runCurrent()
        worker.release()
        caller.join()

        theNextTransactionIsProtected()
        assertEquals(listOf(1L), worker.rows())
    }

    @Test
    fun `a transaction that starts while another one is ending waits for it instead of nesting into it`() = runTest {
        worker.gate(END)
        val first = launch { transacter.transaction { insert(1) } }
        runCurrent()
        val second = launch {
            runCatching {
                transacter.transaction {
                    insert(2)
                    throw BodyFailure()
                }
            }
        }
        runCurrent()
        worker.release()
        first.join()
        second.join()

        assertEquals(listOf(BEGIN, END, BEGIN, ROLLBACK), worker.boundaries)
        assertEquals(listOf(1L), worker.rows())
    }

    @Test
    fun `a transaction that starts while a BEGIN is pending sends its own once that BEGIN has failed`() = runTest {
        worker.failNext = BEGIN
        worker.gate(BEGIN)
        val first = launch { runCatching { transacter.transaction { insert(1) } } }
        runCurrent()
        val second = launch { transacter.transaction { insert(2) } }
        runCurrent()
        worker.release()
        first.join()
        second.join()

        assertEquals(listOf(BEGIN, BEGIN, END), worker.boundaries)
        assertEquals(listOf(2L), worker.rows())
    }

    /** #1742: sharing one transaction, the first caller's rollback took the second caller's write with it. */
    @Test
    fun `a transaction that overlaps another one waits its turn and keeps its own write`() = runTest {
        val firstMayFail = CompletableDeferred<Unit>()
        val first = launch {
            runCatching {
                transacter.transaction {
                    insert(1)
                    firstMayFail.await()
                    throw BodyFailure()
                }
            }
        }
        runCurrent()
        val second = launch { transacter.transaction { insert(2) } }
        runCurrent()
        assertEquals(listOf(BEGIN), worker.boundaries, "the second one has not started")

        firstMayFail.complete(Unit)
        first.join()
        second.join()

        assertEquals(listOf(BEGIN, ROLLBACK, BEGIN, END), worker.boundaries)
        assertEquals(listOf(2L), worker.rows())
    }

    @Test
    fun `a transaction cancelled while it waits its turn sends nothing and does not block the next one`() = runTest {
        val firstMayEnd = CompletableDeferred<Unit>()
        val first = launch {
            transacter.transaction {
                insert(1)
                firstMayEnd.await()
            }
        }
        runCurrent()
        val waiting = launch { transacter.transaction { insert(2) } }
        runCurrent()

        waiting.cancel()
        waiting.join()
        firstMayEnd.complete(Unit)
        first.join()

        assertEquals(listOf(BEGIN, END), worker.boundaries)
        theNextTransactionIsProtected()
        assertEquals(listOf(1L), worker.rows())
    }

    /** #1829: a write made outside any transaction used to land in the open one and be rolled back with it. */
    @Test
    fun `a write made outside a transaction survives the rollback of one that is open`() = runTest {
        val mayFail = CompletableDeferred<Unit>()
        val tick = launch {
            runCatching {
                transacter.transaction {
                    insert(1)
                    mayFail.await()
                    throw BodyFailure()
                }
            }
        }
        runCurrent()
        val setting = launch { insert(2) }
        runCurrent()
        assertEquals(listOf(1L), worker.rows(), "the outside write waits: only the transaction's own row is there")

        mayFail.complete(Unit)
        tick.join()
        setting.join()

        assertEquals(listOf(BEGIN, ROLLBACK), worker.boundaries)
        assertEquals(listOf(2L), worker.rows())
    }

    @Test
    fun `a read made outside a transaction waits for the open one and sees its result`() = runTest {
        val mayEnd = CompletableDeferred<Unit>()
        val tick = launch {
            transacter.transaction {
                insert(1)
                mayEnd.await()
            }
        }
        runCurrent()
        var seen: List<Long>? = null
        val reader = launch { seen = readIds() }
        runCurrent()
        assertNull(seen, "the read waits for the transaction")

        mayEnd.complete(Unit)
        tick.join()
        reader.join()

        assertEquals(listOf(1L), seen)
    }

    @Test
    fun `an outside write cancelled while it waits sends nothing`() = runTest {
        val mayEnd = CompletableDeferred<Unit>()
        val tick = launch { transacter.transaction { mayEnd.await() } }
        runCurrent()
        val setting = launch { insert(2) }
        runCurrent()

        setting.cancel()
        setting.join()
        mayEnd.complete(Unit)
        tick.join()

        assertEquals(emptyList(), worker.rows())
        theNextTransactionIsProtected()
    }

    @Test
    fun `a write made inside a transaction body still joins it`() = runTest {
        assertFailsWith<BodyFailure> {
            transacter.transaction {
                insert(1)
                withContext(NonCancellable) { insert(2) }
                throw BodyFailure()
            }
        }

        assertEquals(emptyList(), worker.rows())
    }

    private suspend fun readIds(): List<Long> = driver.executeQuery(
        identifier = null,
        sql = "SELECT id FROM t ORDER BY id;",
        mapper = { cursor ->
            val ids = mutableListOf<Long>()
            while (cursor.next().value) ids += checkNotNull(cursor.getLong(0))
            QueryResult.Value(ids.toList())
        },
        parameters = 0,
    ).await()

    /** A body that changes its job or its dispatcher is still inside its transaction: waiting for it would never end. */
    @Test
    fun `a nested transaction joins under another job or dispatcher`() = runTest {
        transacter.transaction {
            withContext(NonCancellable) { transacter.transaction { insert(1) } }
            withContext(UnconfinedTestDispatcher(testScheduler)) { transacter.transaction { insert(2) } }
        }

        assertEquals(listOf(BEGIN, END), worker.boundaries)
        assertEquals(listOf(1L, 2L), worker.rows())
    }

    /** The mark of an open transaction is inherited, so a coroutine that outlives the body must not pass for part of it. */
    @Test
    fun `work started in a body that outlives it does not join the transaction that follows`() = runTest {
        val leftoverMayRun = CompletableDeferred<Unit>()
        val nextMayFail = CompletableDeferred<Unit>()
        lateinit var leftover: Job
        transacter.transaction {
            leftover = CoroutineScope(currentCoroutineContext() + Job()).launch {
                leftoverMayRun.await()
                transacter.transaction { insert(1) }
            }
        }
        val next = launch {
            runCatching {
                transacter.transaction {
                    nextMayFail.await()
                    throw BodyFailure()
                }
            }
        }
        runCurrent()
        leftoverMayRun.complete(Unit)
        runCurrent()
        nextMayFail.complete(Unit)
        next.join()
        leftover.join()

        assertEquals(listOf(BEGIN, END, BEGIN, ROLLBACK, BEGIN, END), worker.boundaries)
        assertEquals(listOf(1L), worker.rows())
    }

    @Test
    fun `a nested transaction that outlives the one it joined is not made current again`() = runTest {
        val nestedMayEnd = CompletableDeferred<Unit>()
        lateinit var nested: Job
        transacter.transaction {
            nested = CoroutineScope(currentCoroutineContext() + Job()).launch { transacter.transaction { nestedMayEnd.await() } }
            runCurrent()
        }
        nestedMayEnd.complete(Unit)
        nested.join()

        theNextTransactionIsProtected()
    }

    /** The point of both issues: what follows must send BEGIN, and its rollback must undo its write. */
    private suspend fun theNextTransactionIsProtected() {
        assertNull(driver.currentTransaction(), "the driver still points at a transaction that is over")
        val before = worker.rows()
        worker.boundaries.clear()

        assertFailsWith<BodyFailure> {
            transacter.transaction {
                insert(99)
                throw BodyFailure()
            }
        }

        assertEquals(listOf(BEGIN, ROLLBACK), worker.boundaries)
        assertEquals(before, worker.rows())
    }

    private class BodyFailure : RuntimeException("body")

    private class BoundaryFailure : RuntimeException("boundary")

    /**
     * The worker's contract, over a real SQLite: a boundary that fails leaves no transaction open (the worker's own
     * Node tests hold it to that). A reply can be held, and waiting for one is cancellable, as `WebWorkerDriver`'s is.
     */
    private class StandInWorker(private val sqlite: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)) : SqlDriver by sqlite {
        val boundaries = mutableListOf<String>()
        var failNext: String? = null
        private var gated: String? = null
        private var reply: (() -> Unit)? = null

        init {
            sqlite.execute(null, "CREATE TABLE t(id INTEGER NOT NULL);", 0)
        }

        fun gate(boundary: String) {
            gated = boundary
        }

        fun release() {
            val held = checkNotNull(reply) { "nothing is held" }
            reply = null
            held()
        }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> = QueryResult.AsyncValue {
            if (sql !in listOf(BEGIN, END, ROLLBACK)) return@AsyncValue sqlite.execute(identifier, sql, parameters, binders).value
            boundaries += sql
            val fails = sql == failNext
            if (fails) {
                failNext = null
                if (sql != BEGIN) sqlite.execute(null, ROLLBACK, 0)
            } else {
                sqlite.execute(null, sql, 0)
            }
            if (sql == gated) {
                gated = null
                suspendCancellableCoroutine { continuation -> reply = { continuation.resume(Unit) } }
            }
            if (fails) throw BoundaryFailure()
            0L
        }

        fun rows(): List<Long> = sqlite.executeQuery(
            identifier = null,
            sql = "SELECT id FROM t ORDER BY id;",
            mapper = { cursor ->
                val ids = mutableListOf<Long>()
                while (cursor.next().value) ids += checkNotNull(cursor.getLong(0))
                QueryResult.Value(ids.toList())
            },
            parameters = 0,
        ).value
    }

    private companion object {
        const val BEGIN = "BEGIN TRANSACTION;"
        const val END = "END TRANSACTION;"
        const val ROLLBACK = "ROLLBACK TRANSACTION;"
    }
}
