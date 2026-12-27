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
    fun valid_tag_keeps_the_spelling_GitHub_used_including_leading_zeros() {
        assertEquals("v1.01.0", UpdateVersions.validTag("v1.01.0"))
        assertEquals("1.6", UpdateVersions.validTag("1.6"))
        assertEquals("1.6.0", UpdateVersions.validTag("1.6.0"))
    }

    @Test
    fun valid_tag_refuses_what_it_cannot_compare() {
        assertNull(UpdateVersions.validTag("v1.6.0-rc2"))
        assertNull(UpdateVersions.validTag(null))
    }

    @Test
    fun the_release_page_links_the_tag_exactly_as_GitHub_spelled_it() {
        assertEquals("https://github.com/juanjecilla/muviss-kmp/releases/tag/v1.6.0", UpdateNoticeLinks.releasePage("v1.6.0"))
        assertEquals("https://github.com/juanjecilla/muviss-kmp/releases/tag/1.6.0", UpdateNoticeLinks.releasePage("1.6.0"))
        assertEquals("https://github.com/juanjecilla/muviss-kmp/releases/tag/v1.01.0", UpdateNoticeLinks.releasePage("v1.01.0"))
    }
}
