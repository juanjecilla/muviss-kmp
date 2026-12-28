@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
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

    @Test
    fun concurrent_misses_for_one_key_share_one_fetch() = runTest {
        val cache = WatchProviderCatalogCache(SteppedClock())
        val gate = CompletableDeferred<List<WatchProvider>>()
        var fetches = 0

        val leader = async {
            cache.getOrFetch("tv:ES") {
                fetches++
                gate.await()
            }
        }
        val waiter = async {
            cache.getOrFetch("tv:ES") {
                fetches++
                two
            }
        }
        runCurrent()
        gate.complete(one)

        assertEquals(one, leader.await())
        assertEquals(one, waiter.await(), "the waiter takes the leader's answer, so an older response cannot replace a newer one")
        assertEquals(1, fetches)
    }

    @Test
    fun a_cancelled_leader_does_not_cancel_its_waiters() = runTest {
        val cache = WatchProviderCatalogCache(SteppedClock())
        val gate = CompletableDeferred<List<WatchProvider>>()

        val leader = async { cache.getOrFetch("tv:ES") { gate.await() } }
        val waiter = async { cache.getOrFetch("tv:ES") { two } }
        runCurrent()
        leader.cancel()

        assertEquals(two, waiter.await())
        assertEquals(two, cache.getOrFetch("tv:ES") { error("cached after the retry") })
    }
}
