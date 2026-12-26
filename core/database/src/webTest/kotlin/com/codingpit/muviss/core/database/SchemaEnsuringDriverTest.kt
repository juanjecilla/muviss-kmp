package com.codingpit.muviss.core.database

import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Ordering of the schema check against the first statement a caller sends.
 *
 * The delegate is a recorder whose every query fails, which is enough: the
 * schema check reads `PRAGMA user_version` before anything else, so if the
 * check runs first, the failure surfaces and nothing else reaches the worker.
 * A wrapper that forwarded `newTransaction()` straight through would have sent
 * `BEGIN` ahead of the check, and this test shows that as a second recorded call.
 */
class SchemaEnsuringDriverTest {

    private class SchemaProbeFailure : RuntimeException("probe")

    private class RecordingDriver : SqlDriver {
        val calls = mutableListOf<String>()

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            calls += "query:$sql"
            return QueryResult.AsyncValue { throw SchemaProbeFailure() }
        }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            calls += "execute:$sql"
            return QueryResult.AsyncValue { throw SchemaProbeFailure() }
        }

        override fun newTransaction(): QueryResult<Transacter.Transaction> {
            calls += "newTransaction"
            return QueryResult.AsyncValue { throw SchemaProbeFailure() }
        }

        override fun currentTransaction(): Transacter.Transaction? = null

        override fun addListener(vararg queryKeys: String, listener: Query.Listener) = Unit

        override fun removeListener(vararg queryKeys: String, listener: Query.Listener) = Unit

        override fun notifyListeners(vararg queryKeys: String) = Unit

        override fun close() = Unit
    }

    @Test
    fun the_schema_is_checked_before_a_transaction_reaches_the_worker() = runTest {
        val delegate = RecordingDriver()
        val driver = SchemaEnsuringDriver(delegate)

        assertFailsWith<SchemaProbeFailure> { driver.newTransaction().await() }

        assertEquals(listOf("query:PRAGMA user_version;"), delegate.calls)
    }

    /**
     * A caller cancelled while the worker's reply to `BEGIN` is pending must still get the transaction that `BEGIN`
     * opened. The worker has already set `inTransaction`, so a transaction the caller never receives is never ended,
     * and every later export waits for it. The schema is reported as current, so only the `BEGIN` reply is gated.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun a_caller_cancelled_while_begin_is_pending_still_receives_the_transaction() = runTest {
        val delegate = BeginGate()
        val driver = SchemaEnsuringDriver(delegate)
        val received = CompletableDeferred<Transacter.Transaction>()

        val caller = launch { received.complete(driver.newTransaction().await()) }
        runCurrent()
        delegate.beginSent.await()

        caller.cancel()
        delegate.beginReply.complete(Unit)
        caller.join()

        assertTrue(received.isCompleted, "the transaction BEGIN opened was dropped when the caller was cancelled")
    }

    /** Answers the schema probe as up to date, and parks the `BEGIN` reply until the test releases it. */
    private class BeginGate : SqlDriver {
        val beginSent = CompletableDeferred<Unit>()
        val beginReply = CompletableDeferred<Unit>()

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> = QueryResult.AsyncValue { mapper(UpToDateCursor()).await() }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> = QueryResult.AsyncValue { 0L }

        override fun newTransaction(): QueryResult<Transacter.Transaction> = QueryResult.AsyncValue {
            beginSent.complete(Unit)
            beginReply.await()
            Transaction()
        }

        override fun currentTransaction(): Transacter.Transaction? = null

        override fun addListener(vararg queryKeys: String, listener: Query.Listener) = Unit

        override fun removeListener(vararg queryKeys: String, listener: Query.Listener) = Unit

        override fun notifyListeners(vararg queryKeys: String) = Unit

        override fun close() = Unit

        private class Transaction : Transacter.Transaction() {
            override val enclosingTransaction: Transacter.Transaction? = null
            override fun endTransaction(successful: Boolean): QueryResult<Unit> = QueryResult.Value(Unit)
        }

        private class UpToDateCursor : SqlCursor {
            private var first = true

            override fun next(): QueryResult<Boolean> {
                val has = first
                first = false
                return QueryResult.Value(has)
            }

            override fun getString(index: Int): String? = null
            override fun getLong(index: Int): Long? = MuvissDatabase.Schema.version
            override fun getBytes(index: Int): ByteArray? = null
            override fun getDouble(index: Int): Double? = null
            override fun getBoolean(index: Int): Boolean? = null
        }
    }

    @Test
    fun the_schema_is_checked_before_a_statement_reaches_the_worker() = runTest {
        val delegate = RecordingDriver()
        val driver = SchemaEnsuringDriver(delegate)

        assertFailsWith<SchemaProbeFailure> { driver.execute(null, "SELECT 1", 0).await() }

        assertEquals(listOf("query:PRAGMA user_version;"), delegate.calls)
    }
}
