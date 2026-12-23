package com.codingpit.muviss.core.database

import app.cash.sqldelight.SuspendingTransacter
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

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
 * - Boundaries take turns ([boundary]), so one that starts while another is in flight, as two transactions begun at once
 *   inside a running one can, waits to learn whether there is a transaction to join.
 *
 * Transactions themselves take turns too ([dispatch], #1742). The database has one connection, so two that overlapped
 * would share one, and a failure in either would undo the writes of both. A transaction begun inside a running one still
 * joins it. A statement sent outside any transaction takes a turn too (#1829): left alone it would land in whichever
 * transaction is open, and be undone if that one failed. A statement from inside a transaction's body goes straight through.
 *
 * Only web uses this. It is in `commonMain` so that `jvmTest` covers it: CI does not run the browser tests while web is
 * deferred.
 */
internal class WorkerTransactionDriver(private val delegate: SqlDriver) :
    SqlDriver by delegate,
    SuspendingTransacter.TransactionDispatcher {
    private val turn = Mutex()
    private val runningKey = object : CoroutineContext.Key<Running> {}
    private val boundary = Mutex()
    private var current: Transaction? = null

    /**
     * SQLDelight runs every `transaction { }` through this, from before its BEGIN until after its END. The wait can be
     * cancelled, as nothing has been sent yet. Whether the caller is inside a running transaction is read from its
     * coroutine context, not its job: a body may switch job, to [NonCancellable] for one, and waiting there for the
     * transaction it is part of would never end.
     */
    override suspend fun <R> dispatch(transaction: suspend () -> R): R {
        if (currentCoroutineContext()[runningKey]?.isOver == false) return transaction()
        return turn.withLock {
            val running = Running(runningKey)
            try {
                withContext(running) { transaction() }
            } finally {
                running.isOver = true
            }
        }
    }

    /** Runs [block] at once from inside a running transaction, and otherwise when no transaction is running. */
    private suspend fun <R> inTurn(block: suspend () -> R): R {
        if (currentCoroutineContext()[runningKey]?.isOver == false) return block()
        return turn.withLock { block() }
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = QueryResult.AsyncValue {
        inTurn { delegate.execute(identifier, sql, parameters, binders).await() }
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = QueryResult.AsyncValue {
        inTurn { delegate.executeQuery(identifier, sql, mapper, parameters, binders).await() }
    }

    /** Marks the coroutines of a running transaction. One started in the body inherits it and can outlive it, hence [isOver]. */
    private class Running(key: CoroutineContext.Key<Running>) : AbstractCoroutineContextElement(key) {
        var isOver = false
    }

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
                // One begun by a coroutine that outlives this body can still be nested in it. It is over too.
                if (current?.outermost === this) current = null
            }
        }

        /** Moves the pointer only from this transaction: the outermost one may already have ended, and another begun. */
        private fun endNested() {
            if (current === this) current = enclosingTransaction
        }
    }
}
