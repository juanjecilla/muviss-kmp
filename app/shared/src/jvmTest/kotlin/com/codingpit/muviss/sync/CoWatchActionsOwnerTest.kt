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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val START = 1_800_000_000_000L
private const val ALICE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val BOB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private const val CAROL = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
private const val DAVE = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
private const val NONCE = "0123456789abcdef"

/** Co-watch actions are available when the signed-in account owns the library, and come back once an account choice is made. */
class CoWatchActionsOwnerTest {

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

    private val SyncApp.coWatch: CoWatchApi get() = koin.get()

    /** Alice's library, linked to Carol, with Bob signed in and his choice still to make. */
    private suspend fun choicePending(dispatcher: CoroutineDispatcher): SyncApp {
        val app = SyncApp(server, dispatcher, LambdaClock { now }, userId = ALICE).also { this.app = it }
        listOf(ALICE, BOB, CAROL, DAVE).forEach { server.signUp(it) }
        app.signInAs(ALICE)
        assertIs<SyncOutcome.Success>(app.engine.syncNow())
        app.coWatch.acceptInvite("$CAROL.$NONCE").getOrThrow()
        app.signInAs(BOB)
        assertIs<SyncOutcome.AccountChanged>(app.engine.syncNow())
        return app
    }

    private suspend fun assertAvailable(app: SyncApp) {
        assertTrue(app.coWatch.createInvite().isSuccess)
        app.coWatch.acceptInvite("$DAVE.$NONCE").getOrThrow()
        assertTrue(DAVE in app.coWatch.observeCompanions().first().map { it.userId })
    }

    @Test
    fun actions_are_off_while_an_account_choice_is_pending() = runTest {
        val app = choicePending(UnconfinedTestDispatcher(testScheduler))
        val links = app.database.companionLinkQueries.selectAll().executeAsList()

        assertTrue(app.coWatch.createInvite().isFailure)
        assertTrue(app.coWatch.acceptInvite("$DAVE.$NONCE").isFailure)
        assertTrue(app.coWatch.confirmCompanion(CAROL).isFailure)
        app.coWatch.setLocalName(CAROL, "Name")
        app.coWatch.unlink(CAROL)

        assertEquals(links, app.database.companionLinkQueries.selectAll().executeAsList())
        assertEquals(emptyList(), app.coWatch.observeCompanions().first())
    }

    @Test
    fun actions_come_back_after_adding_the_library_to_the_account() = runTest {
        val app = choicePending(UnconfinedTestDispatcher(testScheduler))
        assertIs<SyncOutcome.Success>(app.engine.resolveAccountChange(AccountChangeResolution.MergeLocalDataIntoAccount))
        assertAvailable(app)
    }

    @Test
    fun actions_come_back_after_replacing_the_library() = runTest {
        val app = choicePending(UnconfinedTestDispatcher(testScheduler))
        assertIs<SyncOutcome.Success>(app.engine.resolveAccountChange(AccountChangeResolution.DiscardLocalData))
        assertAvailable(app)
    }

    @Test
    fun actions_come_back_when_the_owner_signs_in_again() = runTest {
        val app = choicePending(UnconfinedTestDispatcher(testScheduler))
        app.signInAs(ALICE)
        assertAvailable(app)
        assertEquals(setOf(CAROL, DAVE), app.coWatch.observeCompanions().first().map { it.userId }.toSet())
    }
}
