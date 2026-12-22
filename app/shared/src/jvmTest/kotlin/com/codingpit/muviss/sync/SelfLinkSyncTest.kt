@file:OptIn(ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.sync

import com.codingpit.muviss.core.sync.AccountChangeResolution
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.feature.cowatch.api.CoWatchApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private const val START = 1_800_000_000_000L
private const val ALICE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val BOB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private const val CAROL = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
private const val NONCE = "0123456789abcdef"

/**
 * An invite to yourself is refused when it is accepted, but a link does not say which account wrote it, so one written
 * by a different account on this device can turn out to be addressed to whoever is signed in now. The server refuses
 * such a row (`cowatch_link_not_self`) with the whole request it is in.
 */
class SelfLinkSyncTest {

    private var now = START
    private val server = FakeSupabaseServer(serverClock = { now })
    private var app: SyncApp? = null

    @AfterTest
    fun tearDown() {
        app?.close()
    }

    private fun newApp(testDispatcher: CoroutineDispatcher) = SyncApp(server, testDispatcher, LambdaClock { now }, userId = ALICE).also { app = it }

    private suspend fun SyncApp.signInAs(userId: String) {
        server.signUp(userId)
        koin.get<SyncBackend>().signOut()
        signInWithOAuth(userId)
        now += 1_000
    }

    @Test
    fun a_link_to_the_account_that_then_took_over_the_library_does_not_stop_co_watch() = runTest {
        val app = newApp(UnconfinedTestDispatcher(testScheduler))
        server.signUp(CAROL)
        val coWatch = app.koin.get<CoWatchApi>()
        app.signInAs(ALICE)
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        coWatch.acceptInvite("$BOB.$NONCE").getOrThrow()

        app.signInAs(BOB)
        assertIs<SyncOutcome.AccountChanged>(app.engine.syncNow())
        assertEquals(listOf(BOB), app.linkedTo(), "nothing is dropped before the person chooses")
        assertIs<SyncOutcome.Success>(app.engine.resolveAccountChange(AccountChangeResolution.MergeLocalDataIntoAccount))
        coWatch.acceptInvite("$CAROL.$NONCE").getOrThrow()
        assertIs<SyncOutcome.Success>(app.engine.syncNow())

        assertOnlyCarol(app, author = BOB)
    }

    @Test
    fun a_stored_link_to_the_owner_does_not_stop_co_watch() = runTest {
        val app = newApp(UnconfinedTestDispatcher(testScheduler))
        server.signUp(CAROL)
        val coWatch = app.koin.get<CoWatchApi>()
        app.signInAs(ALICE)
        assertIs<SyncOutcome.Success>(app.engine.syncNow())

        // Written directly: accepting your own invite is refused.
        app.database.companionLinkQueries.upsert(ALICE, null, NONCE, "ACCEPTED", null, now, now, true, false)
        coWatch.acceptInvite("$CAROL.$NONCE").getOrThrow()
        assertIs<SyncOutcome.Success>(app.engine.syncNow())

        assertOnlyCarol(app, author = ALICE)
    }

    private fun SyncApp.linkedTo() = database.companionLinkQueries.selectAll().executeAsList().map { it.companionUserId }

    private suspend fun assertOnlyCarol(app: SyncApp, author: String) {
        assertEquals(listOf(CAROL), server.rows("cowatch_link", author).map { it.getValue("recipient_id").jsonPrimitive.content })
        assertEquals(listOf(CAROL), app.koin.get<CoWatchApi>().observeCompanions().first().map { it.userId }, "nobody is their own Companion")
        assertEquals(emptyList(), app.database.companionLinkQueries.selectDirty().executeAsList())

        server.clearRecordedRequests()
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        assertEquals(0, server.requests.count { it.isUpsert }, "nothing is left to send")
    }
}
