@file:OptIn(ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.sync

import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSessionStore
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.feature.cowatch.api.CoWatchApi
import com.codingpit.muviss.feature.cowatch.api.CompanionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private const val START = 1_800_000_000_000L
private const val MINUTE_MS = 60_000L
private const val DEVICE_BEHIND_MS = 5 * MINUTE_MS
private const val GRANT_ENDS = START + 10 * MINUTE_MS
private const val FULL_PULL_KEY = "_lastCompanionFullPullAt"

/**
 * #1742: the server stops serving co-watch rows once the grant ends by its own clock, and answers `200 []`. A complete
 * pull drops what it did not get back, so a device whose clock runs behind must not take that answer for "everything is
 * gone". Through the real engine, companion cycle and backend.
 */
class SlowClockCompanionSyncTest {

    private var serverNow = START
    private val server = FakeSupabaseServer(serverClock = { serverNow })
    private var app: SyncApp? = null

    @AfterTest
    fun tearDown() {
        app?.close()
    }

    @Test
    fun a_grant_that_ended_by_the_servers_clock_only_empties_nothing() = runTest {
        val app = appWithAnActiveCompanion(UnconfinedTestDispatcher(testScheduler))

        serverNow = GRANT_ENDS + MINUTE_MS
        app.engine.syncNow()

        assertCompanionKept(app)
    }

    @Test
    fun a_grant_that_ends_by_the_servers_clock_during_the_pull_empties_nothing() = runTest {
        val app = appWithAnActiveCompanion(UnconfinedTestDispatcher(testScheduler))

        endGrantDuringTheCompanionPull(at = GRANT_ENDS + MINUTE_MS)
        app.engine.syncNow()

        assertCompanionKept(app)
    }

    /** The server's time reaches the device in whole seconds, so a grant that ended within the last one still reads as live. */
    @Test
    fun a_grant_that_ended_within_the_last_second_empties_nothing() = runTest {
        val app = appWithAnActiveCompanion(UnconfinedTestDispatcher(testScheduler), grantEnds = GRANT_ENDS + 200)

        endGrantDuringTheCompanionPull(at = GRANT_ENDS + 700)
        app.engine.syncNow()

        assertCompanionKept(app)
    }

    /** #1862: a purchase confirmed later in the same pull renews the token, so the one stored at the end says nothing about the links read. */
    @Test
    fun links_read_without_a_grant_empty_nothing_though_the_token_is_renewed_later_in_the_pull() = runTest {
        val app = appWithAnActiveCompanion(UnconfinedTestDispatcher(testScheduler))

        endGrantBeforeTheLinksAndRenewItBeforeThePool(app, at = GRANT_ENDS + MINUTE_MS)
        app.engine.syncNow()

        assertCompanionKept(app)
        server.onRequest = null
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        assertEquals(serverNow - DEVICE_BEHIND_MS, lastFullPullAt(app), "the next cycle completes the pull")
        assertEquals(CompanionState.ACTIVE, app.koin.get<CoWatchApi>().observeCompanions().first().single().state)
    }

    /** #1862 with #1742's margin: the links' own token has to have the minute left, not the one that replaced it. */
    @Test
    fun links_read_within_a_second_of_the_grants_end_empty_nothing_though_the_token_is_renewed_later() = runTest {
        val app = appWithAnActiveCompanion(UnconfinedTestDispatcher(testScheduler), grantEnds = GRANT_ENDS + 200)

        endGrantBeforeTheLinksAndRenewItBeforeThePool(app, at = GRANT_ENDS + 700)
        app.engine.syncNow()

        assertCompanionKept(app)
    }

    /** The control: with time left on the grant, the same pull runs to its end and is recorded. */
    @Test
    fun a_live_grant_still_completes_the_pull() = runTest {
        val app = appWithAnActiveCompanion(UnconfinedTestDispatcher(testScheduler))

        assertIs<SyncOutcome.Success>(app.engine.syncNow())

        assertEquals(serverNow - DEVICE_BEHIND_MS, lastFullPullAt(app))
        assertEquals(1, app.database.companionPoolQueries.selectAllIn().executeAsList().size)
    }

    private fun endGrantDuringTheCompanionPull(at: Long) {
        server.onRequest = { request -> if (request.isSelect && request.table == "cowatch_link") serverNow = at }
    }

    private suspend fun endGrantBeforeTheLinksAndRenewItBeforeThePool(app: SyncApp, at: Long) {
        // The hook runs again for the retry, so it expires this token by value and never the renewed one.
        val token = checkNotNull(app.koin.get<SyncSessionStore>().load()).accessToken
        server.onRequest = { request ->
            if (request.isSelect && request.table == "cowatch_link") serverNow = at
            if (request.isSelect && request.table == "cowatch_pool_entry") {
                server.grantEntitlement("alice", expiresAtEpochMs = at + 60 * MINUTE_MS)
                server.expireAccessToken(token)
            }
        }
    }

    /** Signed in with a grant that ends at [grantEnds], linked to a Companion whose pool is cached, and due a complete pull. */
    private suspend fun appWithAnActiveCompanion(dispatcher: CoroutineDispatcher, grantEnds: Long = GRANT_ENDS): SyncApp {
        val app = SyncApp(server, dispatcher, LambdaClock { serverNow - DEVICE_BEHIND_MS }).also { this.app = it }
        val token = server.signUp("alice", accessToken = FakeSupabaseServer.accessToken("alice", syncUntil = Instant.ofEpochMilli(grantEnds).toString()))
        server.grantEntitlement("alice", expiresAtEpochMs = grantEnds)
        app.koin.get<SyncSessionStore>().save(SyncSession(SyncBackendId.SUPABASE, "alice", "alice@example.com", token, "refresh-alice", null))
        server.signUp("friend")
        server.seed("cowatch_link", "friend", friendsLink())
        server.seed("cowatch_pool_entry", "friend", friendsPoolEntry())

        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        app.koin.get<CoWatchApi>().confirmCompanion("friend").getOrThrow()
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        assertEquals(CompanionState.ACTIVE, app.koin.get<CoWatchApi>().observeCompanions().first().single().state)
        app.database.syncCursorQueries.upsert(FULL_PULL_KEY, 0L)
        return app
    }

    private suspend fun assertCompanionKept(app: SyncApp) {
        assertEquals(1, app.database.companionPoolQueries.selectAllIn().executeAsList().size, "the Companion's cached titles")
        assertEquals(CompanionState.ACTIVE, app.koin.get<CoWatchApi>().observeCompanions().first().single().state)
        assertEquals(0L, lastFullPullAt(app), "the complete pull is still due")
    }

    private fun lastFullPullAt(app: SyncApp): Long? = app.database.syncCursorQueries.selectByName(FULL_PULL_KEY).executeAsOneOrNull()?.seq

    private fun friendsLink() = buildJsonObject {
        put("user_id", "friend")
        put("recipient_id", "alice")
        put("state", "ACCEPTED")
        put("nonce", "nonce")
        put("created_at_epoch_ms", START)
        put("updated_at_epoch_ms", START)
        put("deleted", false)
    }

    private fun friendsPoolEntry() = buildJsonObject {
        put("user_id", "friend")
        put("recipient_id", "alice")
        put("media_id", "tmdb:movie:603")
        put("media_type", "movie")
        put("title", "The Matrix")
        put("updated_at_epoch_ms", START)
        put("deleted", false)
    }
}
