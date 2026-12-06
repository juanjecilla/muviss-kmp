package com.codingpit.muviss.core.common.crash

import kotlin.test.Test
import kotlin.test.assertEquals

class NavigationBreadcrumbTest {

    @Test
    fun the_simple_class_name_is_kept_and_the_package_is_dropped() {
        assertEquals("PickSessionRoute", screenNameOf("com.codingpit.muviss.feature.nextpick.ui.PickSessionRoute"))
    }

    @Test
    fun the_argument_placeholders_of_a_pattern_are_dropped() {
        assertEquals("DetailRoute", screenNameOf("com.codingpit.muviss.feature.detail.ui.DetailRoute/{mediaId}"))
    }

    @Test
    fun a_query_string_is_dropped_with_its_values() {
        assertEquals("ListRoute", screenNameOf("com.codingpit.muviss.ListRoute?name=Alien%20Night"))
    }

    @Test
    fun a_value_that_lands_in_the_route_never_reaches_the_name() {
        assertEquals("unknown", screenNameOf("com.x.Route name/{id}"))
        assertEquals("unknown", screenNameOf("com.x.${"a".repeat(65)}"))
    }

    @Test
    fun a_missing_route_is_reported_as_unknown() {
        assertEquals("unknown", screenNameOf(null))
        assertEquals("unknown", screenNameOf(""))
    }
}
