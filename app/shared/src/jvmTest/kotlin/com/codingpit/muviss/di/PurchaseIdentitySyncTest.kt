package com.codingpit.muviss.di

import com.codingpit.muviss.core.billing.PaywallSwitch
import com.codingpit.muviss.core.billing.PurchaseGateway
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class RecordingGateway(override val isAvailable: Boolean = true, private val failLogIn: Boolean = false) : PurchaseGateway {
    val calls = mutableListOf<String>()
    override val loggedIn = MutableStateFlow(false)

    override suspend fun logIn(appUserId: String): Result<Unit> {
        calls += "logIn:$appUserId"
        return if (failLogIn) Result.failure(IllegalStateException("boom")) else Result.success(Unit)
    }

    override suspend fun logOut(): Result<Unit> {
        calls += "logOut"
        return Result.success(Unit)
    }

    override suspend fun restore(): Result<Unit> = Result.success(Unit)
}

private class MutableSwitch(initial: Boolean) : PaywallSwitch {
    val state = MutableStateFlow(initial)
    override val enabled = state

    override suspend fun isOn(): Boolean = state.value
}

private fun session(userId: String) = SyncSession(SyncBackendId.SUPABASE, userId, null, "t-$userId", "r-$userId", null)

@OptIn(ExperimentalCoroutinesApi::class)
class PurchaseIdentitySyncTest {
    private fun TestScope.start(sessions: MutableStateFlow<SyncSession?>, switch: PaywallSwitch, gateway: PurchaseGateway) = PurchaseIdentitySync(sessions, switch, gateway).start(this)

    @Test
    fun signing_in_with_selling_on_logs_the_user_in() = runTest(UnconfinedTestDispatcher()) {
        val sessions = MutableStateFlow<SyncSession?>(null)
        val gateway = RecordingGateway()
        val job = start(sessions, MutableSwitch(true), gateway)

        sessions.value = session("u1")

        assertEquals(listOf("logOut", "logIn:u1"), gateway.calls)
        job!!.cancel()
    }

    @Test
    fun sign_out_logs_out_and_account_switch_logs_in_the_new_user() = runTest(UnconfinedTestDispatcher()) {
        val sessions = MutableStateFlow<SyncSession?>(session("u1"))
        val gateway = RecordingGateway()
        val job = start(sessions, MutableSwitch(true), gateway)

        sessions.value = session("u2")
        sessions.value = null

        assertEquals(listOf("logIn:u1", "logIn:u2", "logOut"), gateway.calls)
        job!!.cancel()
    }

    @Test
    fun a_token_refresh_for_the_same_user_does_nothing() = runTest(UnconfinedTestDispatcher()) {
        val sessions = MutableStateFlow<SyncSession?>(session("u1"))
        val gateway = RecordingGateway()
        val job = start(sessions, MutableSwitch(true), gateway)

        sessions.value = session("u1").copy(accessToken = "fresh")

        assertEquals(listOf("logIn:u1"), gateway.calls)
        job!!.cancel()
    }

    @Test
    fun selling_off_never_identifies_anyone() = runTest(UnconfinedTestDispatcher()) {
        val sessions = MutableStateFlow<SyncSession?>(session("u1"))
        val gateway = RecordingGateway()
        val job = start(sessions, MutableSwitch(false), gateway)

        sessions.value = session("u2")

        assertEquals(listOf("logOut"), gateway.calls)
        job!!.cancel()
    }

    @Test
    fun switching_selling_off_after_on_logs_out_and_back_on_logs_in_again() = runTest(UnconfinedTestDispatcher()) {
        val sessions = MutableStateFlow<SyncSession?>(session("u1"))
        val switch = MutableSwitch(true)
        val gateway = RecordingGateway()
        val job = start(sessions, switch, gateway)

        switch.state.value = false
        switch.state.value = true

        assertEquals(listOf("logIn:u1", "logOut", "logIn:u1"), gateway.calls)
        job!!.cancel()
    }

    @Test
    fun a_build_that_cannot_sell_never_starts() = runTest(UnconfinedTestDispatcher()) {
        val sessions = MutableStateFlow<SyncSession?>(session("u1"))
        val gateway = RecordingGateway(isAvailable = false)

        assertNull(start(sessions, MutableSwitch(true), gateway))
        assertEquals(emptyList(), gateway.calls)
    }

    @Test
    fun a_failed_login_is_reported_not_thrown_and_the_next_change_still_runs() = runTest(UnconfinedTestDispatcher()) {
        val sessions = MutableStateFlow<SyncSession?>(null)
        val gateway = RecordingGateway(failLogIn = true)
        val job = start(sessions, MutableSwitch(true), gateway)

        sessions.value = session("u1")
        sessions.value = session("u2")

        assertEquals(listOf("logOut", "logIn:u1", "logIn:u2"), gateway.calls)
        job!!.cancel()
    }
}
