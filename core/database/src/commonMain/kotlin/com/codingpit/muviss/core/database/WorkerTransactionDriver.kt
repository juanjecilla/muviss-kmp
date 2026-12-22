package com.codingpit.muviss.core.database

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the web database's transactions, because SQLDelight's `WebWorkerDriver` (2.4.1) loses track of its own (#884,
 * #1414). That driver moves its current-transaction pointer back only once the reply to END or ROLLBACK has arrived. A
 * boundary that fails, or a caller cancelled while it waits for the reply, leaves the pointer on a transaction that is
 * over; every later transaction then nests into it, sends no BEGIN, and cannot roll back.
 *
 * Its transactions cannot be ended from outside (`endTransaction` is protected), so this driver never opens one. It
 * keeps its own pointer and sends the boundaries as SQL, which our worker recognises (`boundaryOf` in
 * `muviss-sqljs.worker.js`). Three rules:
 *
 * - A boundary runs under [NonCancellable]: once it is sent, its reply is awaited.
 * - The pointer leaves a transaction when its boundary is answered, whatever the answer. The worker's half of that is
 *   to leave no transaction open after a boundary it reports as failed.
 * - Boundaries take turns ([boundary]), so a transaction that starts while another one is beginning or ending waits to
 *   learn whether there is a transaction to join.
 *
 * Two coroutines whose transactions overlap still share one, as they do in `WebWorkerDriver`.
 *
 * Only web uses this. It is in `commonMain` so that `jvmTest` covers it: CI does not run the browser tests while web is
 * deferred.
 */
internal class WorkerTransactionDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    private val boundary = Mutex()
    private var current: Transaction? = null

    override fun currentTransaction(): Transacter.Transaction? = current

    override fun newTransaction(): QueryResult<Transacter.Transaction> = QueryResult.AsyncValue {
        atBoundary {
            val enclosing = current
            if (enclosing == null) send("BEGIN TRANSACTION;")
            Transaction(enclosing).also { current = it }
        }
    }

    private suspend fun <R> atBoundary(block: suspend () -> R): R = withContext(NonCancellable) { boundary.withLock { block() } }

    private suspend fun send(sql: String) {
        delegate.execute(identifier = null, sql = sql, parameters = 0).await()
    }

    private inner class Transaction(override val enclosingTransaction: Transaction?) : Transacter.Transaction() {
        private val outermost: Transaction = enclosingTransaction?.outermost ?: this

        override fun endTransaction(successful: Boolean): QueryResult<Unit> = QueryResult.AsyncValue {
            atBoundary { if (enclosingTransaction == null) endOutermost(successful) else endNested() }
        }

        private suspend fun endOutermost(successful: Boolean) {
            try {
                send(if (successful) "END TRANSACTION;" else "ROLLBACK TRANSACTION;")
            } finally {
                // An overlapping caller's transaction can still be nested in this one. It is over too.
                if (current?.outermost === this) current = null
            }
        }

        /** Moves the pointer only from this transaction: the outermost one may already have ended, and another begun. */
        private fun endNested() {
            if (current === this) current = enclosingTransaction
        }
    }
}
