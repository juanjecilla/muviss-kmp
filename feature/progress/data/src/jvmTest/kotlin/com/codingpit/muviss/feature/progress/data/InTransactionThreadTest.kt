package com.codingpit.muviss.feature.progress.data

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.codingpit.muviss.core.common.DefaultAppDispatchers
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A progress transaction whose body resumes on another thread must still roll back (#1406). SQLDelight keeps the open
 * transaction in a thread-local and refuses to end it on another thread, so the thread change is forced, not raced: the
 * dispatcher the body resumes on is switched between suspending and cancelling.
 */
class InTransactionThreadTest {

    private val home = thread("home")
    private val away = thread("away")

    @Volatile
    private var migrate = false

    /** Runs on [home] until [migrate] is set, then on [away]: the body's resumption after the cancel lands on [away]. */
    private val switching = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (migrate) away.dispatch(context, block) else home.dispatch(context, block)
        }
    }

    private val ioPool = thread("io")

    /** Threads a transaction ended on that did not begin it, and how many ended at all (SQLDelight's #1406 invariant). */
    private val endedElsewhere = ConcurrentLinkedQueue<String>()
    private val endings = AtomicInteger()

    private val database = MuvissDatabase(inMemoryDriver { EndingThreadCheckingDriver(it, endedElsewhere, endings) })
    private val repository = SqlDelightProgressRepository(
        database.episodeProgressQueries,
        database.episodePlayQueries,
        DefaultAppDispatchers(platformIo = switching, transactionThread = home),
        FakeClock(NOW_EPOCH_MS),
        NoOpWidgetRefresher,
    )

    private val show = MediaId.tmdbTv("1399")
    private val ep1 = EpisodeId(show, 1, 1)
    private val ep2 = EpisodeId(show, 1, 2)

    @Test
    fun a_cancelled_transaction_body_that_resumes_on_another_thread_rolls_back() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val job = launch(switching) {
            repository.inTransaction {
                repository.setSeen(ep1, seen = true)
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(TIMEOUT_MS) { entered.await() }
        // `home` is single-threaded. This no-op runs only after the body suspends and releases the thread.
        withContext(home) {}

        migrate = true
        job.cancelAndJoin()
        migrate = false

        assertEquals(0, database.episodeProgressQueries.selectAll().executeAsList().size, "the cancelled body's tick survived")
        assertTrue(endings.get() > 0, "no transaction end was observed, so the thread check proved nothing")
        assertEquals(emptyList(), endedElsewhere.toList(), "a transaction ended on a thread other than the one that began it")
    }

    /**
     * Two transactions on the same thread must not nest: the second one, started while the first is suspended, must wait
     * for it. Nested, it would join the first one's transaction and be rolled back with it.
     */
    @Test
    fun a_second_transaction_waits_for_a_suspended_one_instead_of_nesting_into_it() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondAttempting = CompletableDeferred<Unit>()

        val first = launch(switching) {
            runCatching {
                repository.inTransaction {
                    repository.setSeen(ep1, seen = true)
                    entered.complete(Unit)
                    release.await()
                    error("the first transaction fails")
                }
            }
        }
        withTimeout(TIMEOUT_MS) { entered.await() }

        val second = launch(switching) {
            secondAttempting.complete(Unit)
            repository.inTransaction {
                secondStarted.complete(Unit)
                repository.setSeen(ep2, seen = true)
            }
        }
        // The checkpoint: the second transaction has reached its entry point. Its body cannot run until the first
        // transaction lets go of the lock, so draining `home` a few times gives it every turn it needs to get there.
        withTimeout(TIMEOUT_MS) { secondAttempting.await() }
        repeat(SETTLE_TURNS) { withContext(home) {} }
        assertFalse(secondStarted.isCompleted, "the second transaction's body entered before the first one released")
        release.complete(Unit)
        joinAll(first, second)

        val seen = database.episodeProgressQueries.selectAll().executeAsList().filter { it.seen }.map { EpisodeId.parse(it.episodeId) }
        assertEquals(listOf(ep2), seen, "the second transaction's tick was lost with the first one's rollback")
    }

    /**
     * A caller cancelled after the commit but before the transaction hands control back to `io` must still have the
     * widgets refreshed (review of #1418). The hop is held open here: the body commits on the transaction thread, the
     * hand-back to `io` is parked, the job is cancelled, and only then is the hand-back let through.
     */
    @Test
    fun a_cancel_between_the_commit_and_the_hop_back_still_refreshes_the_widgets() = runBlocking {
        val hopBack = CompletableDeferred<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (Thread.currentThread().name.startsWith("in-transaction-home")) hopBack.complete(block) else ioPool.dispatch(context, block)
            }
        }
        val refreshes = AtomicInteger()
        val refreshing = SqlDelightProgressRepository(
            database.episodeProgressQueries,
            database.episodePlayQueries,
            DefaultAppDispatchers(platformIo = io, transactionThread = home),
            FakeClock(NOW_EPOCH_MS),
            WidgetRefresher { refreshes.incrementAndGet() },
        )

        val job = launch {
            refreshing.inTransaction { refreshing.setSeen(ep1, seen = true) }
        }
        val parked = withTimeout(TIMEOUT_MS) { hopBack.await() }
        job.cancel()
        ioPool.dispatch(EmptyCoroutineContext, parked)
        job.join()

        assertEquals(listOf(ep1), database.episodeProgressQueries.selectAll().executeAsList().filter { it.seen }.map { EpisodeId.parse(it.episodeId) }, "the write did not commit")
        assertEquals(1, refreshes.get(), "the committed write was not refreshed after a cancel in the hop back")
    }

    /**
     * Statements a transaction body makes after hopping through `io` must still run on the transaction thread. The
     * body's `io` is a separate pool here, so the redirect is what keeps those statements on the transaction's
     * connection; on desktop's file driver a statement on another thread would wait behind the open `BEGIN IMMEDIATE`.
     */
    @Test
    fun statements_a_transaction_body_makes_through_io_run_on_the_transaction_thread() = runBlocking {
        val pool = thread("pool")
        val statementThreads = ConcurrentLinkedQueue<String>()
        var recorder: ThreadRecordingDriver? = null
        val recorded = MuvissDatabase(inMemoryDriver { delegate -> ThreadRecordingDriver(delegate, statementThreads).also { recorder = it } })
        val repository = SqlDelightProgressRepository(
            recorded.episodeProgressQueries,
            recorded.episodePlayQueries,
            DefaultAppDispatchers(platformIo = pool, transactionThread = home),
            FakeClock(NOW_EPOCH_MS),
            NoOpWidgetRefresher,
        )

        recorder?.recording = true
        repository.inTransaction {
            repository.setSeen(ep1, seen = true)
            repository.setSeen(ep2, seen = true)
        }
        recorder?.recording = false

        assertTrue(statementThreads.isNotEmpty(), "the body made no statements to check")
        // The thread name carries a coroutine suffix ("@coroutine#n") while a body runs, so match the prefix.
        val offThread = statementThreads.filterNot { it.startsWith("in-transaction-home") }
        assertTrue(offThread.isEmpty(), "statements ran off the transaction thread: $offThread")
    }

    /**
     * Checks that every transaction ends on the thread that began it. The in-memory JDBC driver does not enforce that
     * itself, so the pinning is only observable here: a rollback or commit hook runs on the thread ending the transaction.
     */
    private class EndingThreadCheckingDriver(
        private val delegate: SqlDriver,
        private val mismatches: ConcurrentLinkedQueue<String>,
        private val endings: AtomicInteger,
    ) : SqlDriver by delegate {
        override fun newTransaction(): QueryResult<Transacter.Transaction> {
            val began = Thread.currentThread()
            val transaction = delegate.newTransaction().value
            val check = {
                endings.incrementAndGet()
                if (Thread.currentThread() !== began) mismatches.add("began on ${began.name}, ended on ${Thread.currentThread().name}")
            }
            transaction.afterCommit(check)
            transaction.afterRollback(check)
            return QueryResult.Value(transaction)
        }
    }

    /** Records the thread of each statement while [recording] is set. */
    private class ThreadRecordingDriver(private val delegate: SqlDriver, private val threads: ConcurrentLinkedQueue<String>) : SqlDriver by delegate {
        @Volatile
        var recording = false

        override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> {
            if (recording) threads.add(Thread.currentThread().name)
            return delegate.execute(identifier, sql, parameters, binders)
        }

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            if (recording) threads.add(Thread.currentThread().name)
            return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val SETTLE_TURNS = 5
        const val NOW_EPOCH_MS = 1_700_000_000_000L

        fun thread(name: String) = Executors.newSingleThreadExecutor { Thread(it, "in-transaction-$name").apply { isDaemon = true } }
            .asCoroutineDispatcher()
    }
}
