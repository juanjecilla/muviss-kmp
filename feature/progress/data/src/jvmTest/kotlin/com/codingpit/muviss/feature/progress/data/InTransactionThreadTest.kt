package com.codingpit.muviss.feature.progress.data

import com.codingpit.muviss.core.common.DefaultAppDispatchers
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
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
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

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

    private val database = inMemoryDatabase()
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

        migrate = true
        job.cancelAndJoin()
        migrate = false

        assertEquals(0, database.episodeProgressQueries.selectAll().executeAsList().size, "the cancelled body's tick survived")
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
            repository.inTransaction {
                secondStarted.complete(Unit)
                repository.setSeen(ep2, seen = true)
            }
        }
        withTimeoutOrNull(SHORT_WAIT_MS) { secondStarted.await() }
        release.complete(Unit)
        joinAll(first, second)

        val seen = database.episodeProgressQueries.selectAll().executeAsList().filter { it.seen }.map { EpisodeId.parse(it.episodeId) }
        assertEquals(listOf(ep2), seen, "the second transaction's tick was lost with the first one's rollback")
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val SHORT_WAIT_MS = 200L
        const val NOW_EPOCH_MS = 1_700_000_000_000L

        fun thread(name: String) = Executors.newSingleThreadExecutor { Thread(it, "in-transaction-$name").apply { isDaemon = true } }
            .asCoroutineDispatcher()
    }
}
