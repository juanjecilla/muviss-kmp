package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * In-memory answers to "which services does TMDB list in this region" (#585). A region's catalogue changes
 * over months, not minutes, so a day is the TTL; it is process-lived like [NotFoundTitles], and a restart
 * costs one request per region. A failed fetch throws before anything is stored, so it is never cached and
 * the next call asks again.
 */
internal class WatchProviderCatalogCache(
    private val clock: AppClock,
    private val ttlMs: Long = TTL_MS,
) {
    private val lock = Mutex()
    private val entries = mutableMapOf<String, Entry>()

    private class Entry(val storedAtEpochMs: Long, val providers: List<WatchProvider>)

    /** The cached answer for [key] while it is fresh; otherwise [fetch]'s answer, stored under [key]. */
    suspend fun getOrFetch(key: String, fetch: suspend () -> List<WatchProvider>): List<WatchProvider> {
        lock.withLock {
            val now = clock.nowEpochMs()
            entries[key]?.takeIf { now - it.storedAtEpochMs < ttlMs }?.let { return it.providers }
        }
        val fetched = fetch()
        lock.withLock { entries[key] = Entry(clock.nowEpochMs(), fetched) }
        return fetched
    }

    companion object {
        /** A day: TMDB's catalogue for a region moves on the scale of partner deals, not hours. */
        const val TTL_MS: Long = 24 * 60 * 60 * 1000L
    }
}
