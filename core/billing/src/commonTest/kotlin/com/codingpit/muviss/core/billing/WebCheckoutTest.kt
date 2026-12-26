package com.codingpit.muviss.core.billing

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebCheckoutTest {
    private val base = "https://pay.example.test/abc123"

    @Test
    fun the_user_id_is_the_last_path_segment() {
        assertEquals("$base/0b8f-user", webCheckoutUrl(base, "0b8f-user"))
        assertEquals("$base/0b8f-user", webCheckoutUrl("$base/", "0b8f-user"))
    }

    @Test
    fun a_user_id_cannot_add_a_segment_or_a_query() {
        assertEquals("$base/a%2Fb%3Fc%3Dd%23e%20f", webCheckoutUrl(base, "a/b?c=d#e f"))
        assertEquals("$base/%C3%B1", webCheckoutUrl(base, "ñ"))
    }

    @Test
    fun a_base_that_is_not_a_plain_https_link_sells_nothing() {
        listOf("", "  ", "http://pay.example.test/x", "https://", "pay.example.test/x", "https://x.test/a?b=1", "https://x.test/a#f", "https://x.test/a b")
            .forEach { assertNull(webCheckoutUrl(it, "u"), it) }
        assertNull(webCheckoutUrl(base, ""))
    }

    @Test
    fun a_blank_link_is_unavailable_and_refuses_to_log_in() = runTest {
        val gateway = WebCheckoutGateway("")
        assertFalse(gateway.isAvailable)
        assertTrue(gateway.logIn("u").isFailure)
        assertFalse(gateway.loggedIn.value)
        assertNull(gateway.checkoutUrl.value)
        assertTrue(gateway.logOut().isSuccess)
    }

    @Test
    fun logging_in_publishes_the_link_and_logging_out_withdraws_it() = runTest {
        val gateway = WebCheckoutGateway(base)
        assertTrue(gateway.isAvailable)
        assertTrue(gateway.logIn("u1").isSuccess)
        assertEquals("$base/u1", gateway.checkoutUrl.value)
        assertTrue(gateway.loggedIn.value)
        gateway.logIn("u2")
        assertEquals("$base/u2", gateway.checkoutUrl.value)
        gateway.logOut()
        assertNull(gateway.checkoutUrl.value)
        assertFalse(gateway.loggedIn.value)
    }

    @Test
    fun there_is_nothing_to_restore() = runTest {
        assertTrue(WebCheckoutGateway(base).restore().isFailure)
    }
}
