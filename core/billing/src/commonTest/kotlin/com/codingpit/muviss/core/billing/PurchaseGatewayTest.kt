package com.codingpit.muviss.core.billing

import com.codingpit.muviss.core.common.remoteconfig.DefaultsRemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class RecordingSdk(private val failOn: String? = null) : PurchasesSdk {
    val calls = mutableListOf<String>()

    private fun record(call: String) {
        calls += call
        if (call.substringBefore(":") == failOn) error("boom")
    }

    override fun configure(apiKey: String, appUserId: String) = record("configure:$apiKey:$appUserId")

    override suspend fun logIn(appUserId: String) = record("logIn:$appUserId")

    override suspend fun logOut() = record("logOut")

    override suspend fun restore() = record("restore")
}

class PurchaseGatewayTest {
    @Test
    fun blank_key_is_unavailable_and_never_touches_the_sdk() = runTest {
        val sdk = RecordingSdk()
        val gateway = ConfiguredOncePurchaseGateway("  ", sdk)

        assertFalse(gateway.isAvailable)
        assertTrue(gateway.logIn("u1").isFailure)
        assertTrue(gateway.logOut().isSuccess)
        assertTrue(gateway.restore().isFailure)
        assertEquals(emptyList(), sdk.calls)
    }

    @Test
    fun first_login_configures_with_that_user_and_does_not_log_in_again() = runTest {
        val sdk = RecordingSdk()
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        assertTrue(gateway.logIn("u1").isSuccess)

        assertEquals(listOf("configure:key:u1"), sdk.calls)
    }

    @Test
    fun same_user_twice_changes_nothing() = runTest {
        val sdk = RecordingSdk()
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        gateway.logIn("u1")
        gateway.logIn("u1")

        assertEquals(listOf("configure:key:u1"), sdk.calls)
    }

    @Test
    fun account_switch_logs_in_the_new_user_without_configuring_again() = runTest {
        val sdk = RecordingSdk()
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        gateway.logIn("u1")
        gateway.logIn("u2")

        assertEquals(listOf("configure:key:u1", "logIn:u2"), sdk.calls)
    }

    @Test
    fun logout_before_any_login_is_a_noop_success() = runTest {
        val sdk = RecordingSdk()
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        assertTrue(gateway.logOut().isSuccess)

        assertEquals(emptyList(), sdk.calls)
    }

    @Test
    fun logout_then_same_user_logs_in_again_without_reconfiguring() = runTest {
        val sdk = RecordingSdk()
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        gateway.logIn("u1")
        gateway.logOut()
        gateway.logOut()
        gateway.logIn("u1")

        assertEquals(listOf("configure:key:u1", "logOut", "logIn:u1"), sdk.calls)
    }

    @Test
    fun restore_needs_a_logged_in_user() = runTest {
        val sdk = RecordingSdk()
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        assertTrue(gateway.restore().isFailure)
        gateway.logIn("u1")
        assertTrue(gateway.restore().isSuccess)
        gateway.logOut()
        assertTrue(gateway.restore().isFailure)

        assertEquals(listOf("configure:key:u1", "restore", "logOut"), sdk.calls)
    }

    @Test
    fun sdk_failure_is_a_result_not_an_exception_and_the_next_call_still_runs() = runTest {
        val sdk = RecordingSdk(failOn = "logIn")
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        gateway.logIn("u1")
        assertTrue(gateway.logIn("u2").isFailure)
        assertTrue(gateway.logOut().isSuccess)

        assertEquals(listOf("configure:key:u1", "logIn:u2", "logOut"), sdk.calls)
    }

    @Test
    fun a_failed_configure_leaves_the_gateway_unconfigured_so_the_next_login_retries() = runTest {
        val sdk = RecordingSdk(failOn = "configure")
        val gateway = ConfiguredOncePurchaseGateway("key", sdk)

        assertTrue(gateway.logIn("u1").isFailure)
        assertTrue(gateway.logOut().isSuccess)
        assertTrue(gateway.logIn("u1").isFailure)

        assertEquals(listOf("configure:key:u1", "configure:key:u1"), sdk.calls)
    }

    @Test
    fun logged_in_is_true_only_while_a_user_is_held() = runTest {
        val gateway = ConfiguredOncePurchaseGateway("key", RecordingSdk())
        assertFalse(gateway.loggedIn.value)

        gateway.logIn("u1")
        assertTrue(gateway.loggedIn.value)

        gateway.logOut()
        assertFalse(gateway.loggedIn.value)
    }

    @Test
    fun a_failed_login_does_not_claim_a_user() = runTest {
        val gateway = ConfiguredOncePurchaseGateway("key", RecordingSdk(failOn = "configure"))

        gateway.logIn("u1")

        assertFalse(gateway.loggedIn.value)
    }

    @Test
    fun no_gateway_sells_nothing() = runTest {
        assertFalse(NoPurchaseGateway.isAvailable)
        assertTrue(NoPurchaseGateway.logIn("u1").isSuccess)
        assertTrue(NoPurchaseGateway.logOut().isSuccess)
        assertTrue(NoPurchaseGateway.restore().isFailure)
    }

    @Test
    fun paywall_switch_follows_the_served_value_and_defaults_off() = runTest {
        assertFalse(RemotePaywallSwitch(DefaultsRemoteConfig(RemoteValues(byokEnabled = false))).isOn())
        assertTrue(RemotePaywallSwitch(DefaultsRemoteConfig(RemoteValues(byokEnabled = false, paywallEnabled = true))).isOn())
        assertFalse(PaywallSwitch.AlwaysOff.isOn())
    }
}
