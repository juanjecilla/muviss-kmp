@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.sync

import com.codingpit.muviss.core.sync.AccountChangeResolution
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.PagedResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val CLOCK_BASE = 1_800_000_000_000L

/**
 * #1774: a For you fetch still in flight when the person picks "Replace with this account" must not store what it
 * brings back. Over the real graph, because what matters is that the engine and the feed share one fence.
 */
class ReplaceLibraryFenceTest {

    private var app: SyncApp? = null
    private val seeds = listOf(MediaId.tmdbMovie("603"))
    private val answer = Result.success(PagedResult(listOf(MediaSummary(MediaId.tmdbMovie("604"), "The Matrix Reloaded")), 1, 1))

    @AfterTest
    fun tearDown() {
        app?.close()
    }

    /** A device whose library is alice's, with bob now signed in and the choice still to be made. */
    private suspend fun TestScope.bobSignedInOverAlice(): SyncApp {
        val server = FakeSupabaseServer()
        listOf("alice", "bob").forEach { server.grantEntitlement(it) }
        val device = SyncApp(server, UnconfinedTestDispatcher(testScheduler), LambdaClock { CLOCK_BASE + testScheduler.currentTime }).also { app = it }
        device.signInWithOAuth("alice")
        assertIs<SyncOutcome.Success>(device.engine.syncNow())
        device.signInWithOAuth("bob")
        assertIs<SyncOutcome.AccountChanged>(device.engine.syncNow())
        return device
    }

    @Test
    fun a_for_you_fetch_that_straddles_a_replace_stores_nothing() = runTest {
        val device = bobSignedInOverAlice()
        val feed = device.koin.get<DiscoverFeed>()
        val requested = CompletableDeferred<Unit>()
        val tmdb = CompletableDeferred<Unit>()
        val refresh = async {
            feed.refreshForYou(feed.startForYou(seeds), stored = null) {
                requested.complete(Unit)
                tmdb.await()
                answer
            }
        }
        requested.await()

        assertIs<SyncOutcome.Success>(device.engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData))
        tmdb.complete(Unit)
        refresh.await()

        assertNull(feed.forYouStored(feed.startForYou(seeds)), "the previous library's copy came back after Replace")
    }

    @Test
    fun a_for_you_fetch_started_after_a_replace_is_stored() = runTest {
        val device = bobSignedInOverAlice()
        val feed = device.koin.get<DiscoverFeed>()
        assertIs<SyncOutcome.Success>(device.engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData))

        feed.refreshForYou(feed.startForYou(seeds), stored = null) { answer }

        assertEquals(seeds, assertNotNull(feed.forYouStored(feed.startForYou(seeds))).map { it.seed })
    }

    /** Merge keeps the library the answers were asked for, so a fetch in flight is still good. */
    @Test
    fun a_for_you_fetch_that_straddles_a_merge_is_stored() = runTest {
        val device = bobSignedInOverAlice()
        val feed = device.koin.get<DiscoverFeed>()

        feed.refreshForYou(feed.startForYou(seeds), stored = null) {
            assertIs<SyncOutcome.Success>(device.engine.resolveAccountChange(AccountChangeResolution.MergeLocalDataIntoAccount))
            answer
        }

        assertNotNull(feed.forYouStored(feed.startForYou(seeds)))
    }
}
