@file:OptIn(ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.sync

import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.feature.cowatch.api.CoWatchApi
import com.codingpit.muviss.feature.cowatch.api.CompanionState
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val START = 1_800_000_000_000L
private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

/**
 * #1438 through the real engine, companion cycle and backend: a Companion who deletes their account leaves this
 * device within a week, although the server sends nothing to say so.
 */
class DeletedCompanionSyncTest {

    private var now = START
    private val server = FakeSupabaseServer(serverClock = { now })
    private var app: SyncApp? = null

    @AfterTest
    fun tearDown() {
        app?.close()
    }

    @Test
    fun a_companion_who_deleted_their_account_is_gone_after_the_weekly_full_pull() = runTest {
        val app = SyncApp(server, UnconfinedTestDispatcher(testScheduler), LambdaClock { now }).also { this@DeletedCompanionSyncTest.app = it }
        app.signIn()
        val friendToken = server.signUp("friend")
        val coWatch = app.koin.get<CoWatchApi>()
        val pool = app.database.companionPoolQueries

        server.seed("cowatch_link", "friend", friendsLink())
        server.seed("cowatch_pool_entry", "friend", friendsPoolEntry())
        sync(app)
        coWatch.confirmCompanion("friend").getOrThrow()
        sync(app)
        assertEquals(CompanionState.ACTIVE, coWatch.observeCompanions().first().single().state)
        assertEquals(1, pool.selectAllIn().executeAsList().size)

        HttpClient(server.engine).post("$FAKE_PROJECT_URL/functions/v1/delete-account") { header("Authorization", "Bearer $friendToken") }
        assertTrue(server.isDeleted("friend"))

        now += WEEK_MS - 1
        sync(app)
        assertEquals(1, pool.selectAllIn().executeAsList().size, "an incremental pull cannot see it")

        // Nothing is addressed to them, so only the complete pull can show that they are gone.
        now += 1
        sync(app)
        assertEquals(0, pool.selectAllIn().executeAsList().size)
        assertEquals(CompanionState.INVITED, coWatch.observeCompanions().first().single().state, "no longer a link both sides hold")
    }

    /** #1775: a row the server refuses because they are gone says so before the weekly pull does. */
    @Test
    fun a_companion_the_server_refuses_a_row_for_is_no_longer_active_inside_the_week() = runTest {
        val app = SyncApp(server, UnconfinedTestDispatcher(testScheduler), LambdaClock { now }).also { this@DeletedCompanionSyncTest.app = it }
        app.signIn()
        val friendToken = server.signUp("friend")
        val coWatch = app.koin.get<CoWatchApi>()
        server.seed("cowatch_link", "friend", friendsLink())
        server.seed("cowatch_pool_entry", "friend", friendsPoolEntry())
        sync(app)
        coWatch.confirmCompanion("friend").getOrThrow()
        sync(app)
        assertEquals(CompanionState.ACTIVE, coWatch.observeCompanions().first().single().state)
        HttpClient(server.engine).post("$FAKE_PROJECT_URL/functions/v1/delete-account") { header("Authorization", "Bearer $friendToken") }

        now += 1_000
        coWatch.confirmCompanion("friend").getOrThrow()
        sync(app)

        assertEquals(CompanionState.INVITED, coWatch.observeCompanions().first().single().state)
        assertEquals(0, app.database.companionPoolQueries.selectAllIn().executeAsList().size)
    }

    /** #1741: unlinking them queues a withdrawal addressed to nobody, which used to stop the cycle for everyone. */
    @Test
    fun unlinking_a_deleted_companion_does_not_stop_co_watch_with_the_others() = runTest {
        val app = SyncApp(server, UnconfinedTestDispatcher(testScheduler), LambdaClock { now }).also { this@DeletedCompanionSyncTest.app = it }
        app.signIn()
        val friendToken = server.signUp("friend")
        server.signUp("carol")
        val coWatch = app.koin.get<CoWatchApi>()
        server.seed("cowatch_link", "friend", friendsLink())
        server.seed("cowatch_link", "carol", friendsLink(from = "carol"))
        sync(app)
        coWatch.confirmCompanion("friend").getOrThrow()
        sync(app)
        HttpClient(server.engine).post("$FAKE_PROJECT_URL/functions/v1/delete-account") { header("Authorization", "Bearer $friendToken") }

        // Inside the week, so no complete pull is due.
        now += 1_000
        coWatch.unlink("friend")
        coWatch.confirmCompanion("carol").getOrThrow()
        server.seed("cowatch_pool_entry", "carol", friendsPoolEntry(from = "carol"))
        sync(app)

        assertEquals(listOf("carol"), server.rows("cowatch_link", "alice").map { it.getValue("recipient_id").jsonPrimitive.content })
        assertEquals(listOf("carol"), app.database.companionPoolQueries.selectAllIn().executeAsList().map { it.companionUserId })
        assertEquals(emptyList(), app.database.companionLinkQueries.selectDirty().executeAsList(), "nothing is left waiting for an account that is gone")

        server.clearRecordedRequests()
        sync(app)
        assertEquals(0, server.requests.count { it.isUpsert }, "and it is not tried again")
    }

    private suspend fun sync(app: SyncApp) {
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
    }

    private fun friendsLink(from: String = "friend") = buildJsonObject {
        put("user_id", from)
        put("recipient_id", "alice")
        put("state", "ACCEPTED")
        put("nonce", "nonce")
        put("created_at_epoch_ms", START)
        put("updated_at_epoch_ms", START)
        put("deleted", false)
    }

    private fun friendsPoolEntry(from: String = "friend") = buildJsonObject {
        put("user_id", from)
        put("recipient_id", "alice")
        put("media_id", "tmdb:movie:603")
        put("media_type", "movie")
        put("title", "The Matrix")
        put("updated_at_epoch_ms", START)
        put("deleted", false)
    }
}
