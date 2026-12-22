package com.codingpit.muviss.core.common.crash

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkBreadcrumbTest {

    @Test
    fun every_network_breadcrumb_an_sdk_records_is_recognised() {
        assertTrue(isNetworkBreadcrumb(type = "http", category = "http"))
        assertTrue(isNetworkBreadcrumb(type = "http", category = null))
        assertTrue(isNetworkBreadcrumb(type = null, category = "fetch"))
        assertTrue(isNetworkBreadcrumb(type = null, category = "xhr"))
        assertTrue(isNetworkBreadcrumb(type = "system", category = "network.event"))
        assertTrue(isNetworkBreadcrumb(type = "connectivity", category = "device.connectivity"))
    }

    @Test
    fun the_screen_breadcrumb_and_other_entries_are_kept() {
        assertFalse(isNetworkBreadcrumb(type = "navigation", category = NAVIGATION_CATEGORY))
        assertFalse(isNetworkBreadcrumb(type = "system", category = "device.event"))
        assertFalse(isNetworkBreadcrumb(type = null, category = null))
    }
}
