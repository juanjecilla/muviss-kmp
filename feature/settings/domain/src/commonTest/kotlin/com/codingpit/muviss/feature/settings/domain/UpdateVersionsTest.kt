package com.codingpit.muviss.feature.settings.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateVersionsTest {

    @Test
    fun a_leading_v_is_read_and_a_stable_version_parses_to_its_numbers() {
        assertEquals(listOf(1, 6, 0), UpdateVersions.parse("v1.6.0"))
        assertEquals(listOf(1, 6, 0), UpdateVersions.parse("1.6.0"))
        assertEquals(listOf(2), UpdateVersions.parse("2"))
    }

    @Test
    fun pre_releases_build_metadata_labels_and_malformed_tags_do_not_parse() {
        assertNull(UpdateVersions.parse("v1.8.0-rc1"))
        assertNull(UpdateVersions.parse("1.8.0+build5"))
        assertNull(UpdateVersions.parse("dev"))
        assertNull(UpdateVersions.parse("1..0"))
        assertNull(UpdateVersions.parse("1.6.0 "))
        assertNull(UpdateVersions.parse(""))
        assertNull(UpdateVersions.parse(null))
    }

    @Test
    fun versions_compare_numerically_not_as_text() {
        assertTrue(UpdateVersions.isNewer("1.10.0", "1.9.0"))
        assertTrue(UpdateVersions.isNewer("v1.7.0", "1.6.9"))
        assertTrue(UpdateVersions.isNewer("1.6.1", "1.6"))
        assertFalse(UpdateVersions.isNewer("1.6.0", "1.10.0"))
    }

    @Test
    fun equal_versions_and_zero_padding_are_not_newer() {
        assertFalse(UpdateVersions.isNewer("1.6", "1.6.0"))
        assertFalse(UpdateVersions.isNewer("v1.6.0", "1.6.0"))
    }

    @Test
    fun an_unparseable_side_is_never_newer() {
        assertFalse(UpdateVersions.isNewer("1.8.0-rc1", "1.6.0"))
        assertFalse(UpdateVersions.isNewer("1.9.0", "dev"))
        assertFalse(UpdateVersions.isNewer(null, "1.6.0"))
    }

    @Test
    fun normalise_keeps_the_tag_spelling_leading_zeros_included() {
        assertEquals("1.01.0", UpdateVersions.normalise("v1.01.0"))
        assertEquals("1.6", UpdateVersions.normalise("1.6"))
    }

    @Test
    fun normalise_drops_the_v_and_refuses_what_it_cannot_compare() {
        assertEquals("1.6.0", UpdateVersions.normalise("v1.6.0"))
        assertNull(UpdateVersions.normalise("v1.6.0-rc2"))
    }

    @Test
    fun the_release_page_is_built_from_the_version_on_the_repository_releases_path() {
        assertEquals("https://github.com/juanjecilla/muviss-kmp/releases/tag/v1.6.0", UpdateNoticeLinks.releasePage("1.6.0"))
    }
}
