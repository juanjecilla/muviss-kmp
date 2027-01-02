package com.codingpit.muviss.core.common

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Abstraction over coroutine dispatchers so use cases and repositories can be
 * driven with a test dispatcher. [io] is backed by a real IO pool on JVM/Android
 * and falls back to [Dispatchers.Default] where no IO pool exists.
 *
 * [transactions] pins a database transaction to one thread (see [TransactionThread]). It is null where
 * nothing needs pinning, which runs a transaction body in place as before; test fixtures leave it so.
 */
interface AppDispatchers {
    val default: CoroutineDispatcher
    val io: CoroutineDispatcher
    val transactions: TransactionThread? get() = null
}

/**
 * Production dispatchers. [io] is [platformIoDispatcher] with one exception: work started inside a transaction
 * (see [TransactionThread]) is dispatched to that transaction's thread, so the statements a transaction body makes
 * through `io` join its connection and its thread-bound transaction.
 */
class DefaultAppDispatchers(
    platformIo: CoroutineDispatcher = platformIoDispatcher(),
    transactionThread: CoroutineDispatcher = newTransactionThreadDispatcher(),
) : AppDispatchers {
    override val default: CoroutineDispatcher = Dispatchers.Default
    override val io: CoroutineDispatcher = TransactionAwareDispatcher(platformIo)
    override val transactions: TransactionThread = TransactionThread(transactionThread)
}

/** IO dispatcher where the platform provides one, otherwise [Dispatchers.Default]. */
expect fun platformIoDispatcher(): CoroutineDispatcher

/** The dispatcher [TransactionThread] runs on: a dedicated thread, or [Dispatchers.Default] on JS and Wasm. */
expect fun newTransactionThreadDispatcher(): CoroutineDispatcher

/**
 * A thread that runs database transactions, one at a time. SQLDelight keeps an open transaction in a thread-local
 * and refuses to end it on another thread (`checkThreadConfinement`), so a body that suspends and resumes elsewhere
 * would leave its transaction open and unrolled-back (#1406). Pinning the body to one thread prevents that.
 *
 * Only a body that can actually suspend needs it. The generated queries complete without suspending on the Android,
 * iOS and JVM drivers, so the `transaction { }` blocks that run only those and plain code stay where they are
 * (#1413: sync, backup restore, delete all data, lists, co-watch and the episode catalog). A body that switches
 * dispatcher, collects a `Flow`, takes a `Mutex` or delays must run through [TransactionThread.runInTransaction].
 *
 * Inside such a body, SQL must stay on the transaction thread, or be started through `AppDispatchers.io`, which
 * [TransactionAwareDispatcher] sends to the open transaction's thread. SQL started under a dispatcher that moves work
 * to another thread, such as `Dispatchers.Default`, is outside the transaction on desktop (JVM), where it runs on a
 * thread with its own connection and cannot see the transaction's uncommitted writes. On JS and Wasm the transaction thread is `Dispatchers.Default`
 * and the web worker runs every statement on one database connection, so SQL started there joins the open transaction
 * and is rolled back with it. The body itself resumes on the transaction thread once the `withContext` call returns.
 */
class TransactionThread(private val thread: CoroutineDispatcher) {
    private val lock = Mutex()

    /**
     * Runs [block] on the transaction thread, holding the lock for its whole duration. A call made from inside a
     * running transaction joins it and runs in place: taking the lock again would deadlock, and a second body on
     * the same thread would find the first one's transaction and nest into it.
     */
    suspend fun <T> runInTransaction(block: suspend () -> T): T {
        if (coroutineContext[TransactionScope] != null) return block()
        return lock.withLock { withContext(thread + TransactionScope(thread)) { block() } }
    }
}

/** Marks a coroutine as running inside a transaction on [thread]. */
internal class TransactionScope(val thread: CoroutineDispatcher) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransactionScope>
}

/** Dispatches work to the open transaction's thread when it has one, and to [base] otherwise. */
internal class TransactionAwareDispatcher(private val base: CoroutineDispatcher) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val target = context[TransactionScope]?.thread ?: base
        target.dispatch(context, block)
    }
}
