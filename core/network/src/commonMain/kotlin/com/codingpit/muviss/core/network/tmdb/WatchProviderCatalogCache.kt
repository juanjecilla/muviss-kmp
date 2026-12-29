package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * In-memory answers to "which services does TMDB list in this region" (#585). A region's catalogue changes
 * over months, not minutes, so a day is the TTL; it is process-lived like [NotFoundTitles], and a restart
 * costs one request per region. A failed fetch throws before anything is stored, so it is never cached and
 * the next call asks again.
 *
 * Concurrent misses for one key share a single fetch: the first caller leads it, the others wait for its
 * answer. That is what keeps a slow, older response from landing after a newer one and replacing it. If the
 * leader is cancelled, its waiters ask again instead of inheriting the cancellation.
 */
internal class WatchProviderCatalogCache(
    private val clock: AppClock,
    private val ttlMs: Long = TTL_MS,
) {
    private val lock = Mutex()
    private val entries = mutableMapOf<String, Entry>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<List<WatchProvider>>>()

    private class Entry(val storedAtEpochMs: Long, val providers: List<WatchProvider>)

    /** The cached answer for [key] while it is fresh; otherwise [fetch]'s answer, stored under [key]. */
    suspend fun getOrFetch(key: String, fetch: suspend () -> List<WatchProvider>): List<WatchProvider> {
        while (true) {
            var leading: CompletableDeferred<List<WatchProvider>>? = null
            var waitingOn: CompletableDeferred<List<WatchProvider>>? = null
            lock.withLock {
                val now = clock.nowEpochMs()
                entries[key]?.takeIf { now - it.storedAtEpochMs < ttlMs }?.let { return it.providers }
                val pending = inFlight[key]
                if (pending != null) {
                    waitingOn = pending
                } else {
                    leading = CompletableDeferred<List<WatchProvider>>().also { inFlight[key] = it }
                }
            }
            waitingOn?.let { pending ->
                try {
                    return pending.await()
                } catch (@Suppress("SwallowedException") leaderCancelled: CancellationException) {
                    // The leader was cancelled, not this caller: ask again. If this caller was cancelled, this throws.
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            return lead(key, checkNotNull(leading), fetch)
        }
    }

    private suspend fun lead(
        key: String,
        deferred: CompletableDeferred<List<WatchProvider>>,
        fetch: suspend () -> List<WatchProvider>,
    ): List<WatchProvider> {
        // Captured rather than thrown, so the bookkeeping below runs whatever the outcome, even if this caller
        // is being cancelled: a waiter must never be left on a deferred nobody will complete.
        val outcome = try {
            Result.success(fetch())
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            Result.failure(failure)
        }
        withContext(NonCancellable) {
            lock.withLock {
                outcome.onSuccess { entries[key] = Entry(clock.nowEpochMs(), it) }
                if (inFlight[key] === deferred) inFlight.remove(key)
            }
        }
        outcome.onSuccess { deferred.complete(it) }.onFailure { deferred.completeExceptionally(it) }
        return outcome.getOrThrow()
    }

    companion object {
        /** A day: TMDB's catalogue for a region moves on the scale of partner deals, not hours. */
        const val TTL_MS: Long = 24 * 60 * 60 * 1000L
    }
}
