package com.codingpit.muviss.feature.settings.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #1348: when the app-wide update banner shows a version. */
class UpdateBannerTest {

    @Test
    fun a_platform_without_the_check_never_shows_a_banner() {
        assertNull(bannerVersion(platformCanCheck = false, available = "2.0.0", dismissed = null))
    }

    @Test
    fun no_available_version_shows_no_banner() {
        assertNull(bannerVersion(platformCanCheck = true, available = null, dismissed = null))
    }

    @Test
    fun a_newer_version_shows_on_desktop() {
        assertEquals("2.0.0", bannerVersion(platformCanCheck = true, available = "2.0.0", dismissed = null))
    }

    @Test
    fun a_dismissed_version_stays_dismissed() {
        assertNull(bannerVersion(platformCanCheck = true, available = "2.0.0", dismissed = "2.0.0"))
    }

    @Test
    fun an_even_newer_version_shows_again_after_a_dismissal() {
        assertEquals("2.1.0", bannerVersion(platformCanCheck = true, available = "2.1.0", dismissed = "2.0.0"))
    }
}
