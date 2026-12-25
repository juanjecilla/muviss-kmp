package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A clock the test moves by hand, so the TTL is exercised without sleeping. */
private class SteppedClock(var nowMs: Long = 1_000_000L) : AppClock {
    override fun nowEpochMs(): Long = nowMs
}

class WatchProviderCatalogCacheTest {

    private val one = listOf(WatchProvider(id = "8", name = "Netflix"))
    private val two = listOf(WatchProvider(id = "9", name = "Amazon Prime Video"))

    @Test
    fun an_answer_is_kept_for_a_day_and_then_fetched_again() = runTest {
        val clock = SteppedClock()
        val cache = WatchProviderCatalogCache(clock)
        var fetches = 0
        suspend fun fetch(): List<WatchProvider> = cache.getOrFetch("tv:ES") {
            fetches++
            if (fetches == 1) one else two
        }

        assertEquals(one, fetch())
        clock.nowMs += WatchProviderCatalogCache.TTL_MS - 1
        assertEquals(one, fetch(), "still fresh one millisecond before the TTL")
        assertEquals(1, fetches)

        clock.nowMs += 1
        assertEquals(two, fetch())
        assertEquals(2, fetches)
    }

    @Test
    fun a_failed_fetch_stores_nothing() = runTest {
        val cache = WatchProviderCatalogCache(SteppedClock())

        assertFailsWith<IllegalStateException> { cache.getOrFetch("tv:ES") { error("offline") } }

        assertEquals(one, cache.getOrFetch("tv:ES") { one })
    }

    @Test
    fun keys_are_independent() = runTest {
        val cache = WatchProviderCatalogCache(SteppedClock())

        cache.getOrFetch("tv:ES") { one }

        assertEquals(two, cache.getOrFetch("tv:US") { two })
        assertEquals(one, cache.getOrFetch("tv:ES") { two })
    }
}
