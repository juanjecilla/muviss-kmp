@file:OptIn(ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.sync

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
private const val SESSION_MS = 3_600_000L
private const val ALICE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val BOB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private const val CAROL = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
private const val NONCE = "0123456789abcdef"

/** Co-watch follows the library's owner: it runs for the account the library belongs to, and waits for any other. */
class CompanionLibraryOwnerTest {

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

    private fun SyncApp.owner(): String? = database.syncStateQueries.selectState().executeAsOneOrNull()?.ownerAccountId

    private fun SyncApp.waiting(): Int = database.companionLinkQueries.selectDirty().executeAsList().size +
        database.companionPoolQueries.selectDirtyOut().executeAsList().size

    /** The library is Alice's, with a link and a pool row to Carol still to send. */
    private suspend fun aliceWithUnsentRows(dispatcher: CoroutineDispatcher): SyncApp {
        val app = SyncApp(server, dispatcher, LambdaClock { now }, userId = ALICE).also { this.app = it }
        listOf(ALICE, BOB, CAROL).forEach { server.signUp(it) }
        app.signInAs(ALICE)
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        app.koin.get<CoWatchApi>().acceptInvite("$CAROL.$NONCE").getOrThrow()
        app.database.companionPoolQueries.upsertOut(CAROL, "tmdb:movie:603", "movie", "The Matrix", null, "", null, false, false, false, now, true, false, "")
        assertEquals(2, app.waiting())
        return app
    }

    private fun recipients(table: String, author: String) = server.rows(table, author).map { it.getValue("recipient_id").jsonPrimitive.content }

    private suspend fun assertOnlyAliceSendsThem(app: SyncApp) {
        assertEquals(ALICE, app.owner(), "the library is still Alice's")
        assertEquals(emptyList(), recipients("cowatch_link", BOB))
        assertEquals(emptyList(), recipients("cowatch_pool_entry", BOB))
        assertEquals(2, app.waiting(), "they wait for the account they belong to")

        app.signInAs(ALICE)
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        assertEquals(listOf(CAROL), recipients("cowatch_link", ALICE))
        assertEquals(listOf(CAROL), recipients("cowatch_pool_entry", ALICE))
        assertEquals(0, app.waiting())
    }

    @Test
    fun co_watch_waits_when_the_library_cycle_failed_before_it_read_the_owner() = runTest {
        val app = aliceWithUnsentRows(UnconfinedTestDispatcher(testScheduler))
        app.signInAs(BOB)
        // Close enough to expiry that the library cycle renews first, and that one renewal fails.
        now += SESSION_MS - 31_000
        server.failWith(status = 503, times = 1) { it.path == "/auth/v1/token" }
        server.clearRecordedRequests()

        assertIs<SyncOutcome.Failed>(app.engine.syncNow())

        val renewals = server.requests.count { it.path == "/auth/v1/token" }
        assertOnlyAliceSendsThem(app)
        assertEquals(1, renewals, "co-watch does not even renew the session")
    }

    @Test
    fun co_watch_waits_when_another_account_signs_in_as_the_library_cycle_ends() = runTest {
        val app = aliceWithUnsentRows(UnconfinedTestDispatcher(testScheduler))
        var switched = false
        // The library's last request: its cycle ends as a success for Alice, with Bob signed in.
        server.onRequest = { request ->
            if (request.table == "taste_profile" && !switched) {
                switched = true
                app.signInAs(BOB)
            }
        }

        assertIs<SyncOutcome.Success>(app.engine.syncNow())

        assertTrue(switched)
        assertOnlyAliceSendsThem(app)
    }
}
