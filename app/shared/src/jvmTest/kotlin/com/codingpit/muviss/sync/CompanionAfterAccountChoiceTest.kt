@file:OptIn(ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.sync

import com.codingpit.muviss.core.sync.AccountChangeResolution
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.feature.cowatch.api.CoWatchApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val START = 1_800_000_000_000L
private const val ALICE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val BOB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private const val CAROL = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
private const val NONCE = "0123456789abcdef"

/** #1802: an account choice and a full resync run co-watch's cycle too, without waiting for the next trigger. */
class CompanionAfterAccountChoiceTest {

    private var now = START
    private val server = FakeSupabaseServer(serverClock = { now })
    private var app: SyncApp? = null

    @AfterTest
    fun tearDown() {
        app?.close()
    }

    private suspend fun SyncApp.signInAs(userId: String) {
        koin.get<SyncBackend>().signOut()
        signInWithOAuth(userId)
        now += 1_000
    }

    /** Alice's library, with a link to Carol that has not been sent. */
    private suspend fun aliceWithAnUnsentLink(dispatcher: CoroutineDispatcher): SyncApp {
        val app = SyncApp(server, dispatcher, LambdaClock { now }, userId = ALICE).also { this.app = it }
        listOf(ALICE, BOB, CAROL).forEach { server.signUp(it) }
        app.signInAs(ALICE)
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        app.koin.get<CoWatchApi>().acceptInvite("$CAROL.$NONCE").getOrThrow()
        return app
    }

    private suspend fun SyncApp.signInBobWithTheChoicePending() {
        signInAs(BOB)
        assertIs<SyncOutcome.AccountChanged>(engine.syncNow())
    }

    private fun linksSentBy(author: String) = server.rows("cowatch_link", author).map { it.getValue("recipient_id").jsonPrimitive.content }

    @Test
    fun a_full_resync_sends_co_watch_rows() = runTest {
        val app = aliceWithAnUnsentLink(UnconfinedTestDispatcher(testScheduler))

        assertIs<SyncOutcome.Success>(app.engine.resyncEverything())

        assertEquals(listOf(CAROL), linksSentBy(ALICE))
    }

    /** Adding keeps the library, not the previous person's Companions: the links are theirs, and stay out of the new account. */
    @Test
    fun adding_the_library_to_the_account_sends_none_of_the_previous_accounts_co_watch_rows() = runTest {
        val app = aliceWithAnUnsentLink(UnconfinedTestDispatcher(testScheduler))
        val pools = app.database.companionPoolQueries
        pools.upsertOut(CAROL, "tmdb:movie:1", "movie", "Ours", null, "", null, false, false, false, now, true, false, "")
        pools.upsertIn(CAROL, "tmdb:movie:2", "movie", "Theirs", null, "", null, false, false, false, now, "")
        app.signInBobWithTheChoicePending()
        server.clearRecordedRequests()

        assertIs<SyncOutcome.Success>(app.engine.resolveAccountChange(AccountChangeResolution.MergeLocalDataIntoAccount))

        assertTrue(server.requests.any { it.table == "cowatch_link" && !it.isUpsert }, "co-watch was read")
        assertEquals(emptyList(), linksSentBy(BOB))
        assertEquals(0, server.rows("cowatch_pool_entry", BOB).size)
        assertEquals(null, app.database.companionLinkQueries.selectById(CAROL).executeAsOneOrNull())
        assertEquals(emptyList(), pools.selectOutForCompanion(CAROL).executeAsList())
        assertEquals(emptyList(), pools.selectAllIn().executeAsList())
    }

    /** The rows are the previous person's: running co-watch straight after Replace must not send them as the new account's. */
    @Test
    fun replacing_the_library_reads_co_watch_and_sends_nothing_of_the_previous_account() = runTest {
        val app = aliceWithAnUnsentLink(UnconfinedTestDispatcher(testScheduler))
        app.signInBobWithTheChoicePending()
        server.clearRecordedRequests()

        assertIs<SyncOutcome.Success>(app.engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData))

        assertTrue(server.requests.any { it.table == "cowatch_link" && !it.isUpsert }, "co-watch was read")
        assertEquals(emptyList(), linksSentBy(BOB))
        assertEquals(emptyList(), app.database.companionLinkQueries.selectAll().executeAsList())
    }
}
