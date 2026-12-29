package com.codingpit.muviss.feature.settings.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LicenseQueryTest {

    private val apache = "Apache License 2.0"
    private val mit = "MIT License"

    private val entries = listOf(
        OssLicense("io.ktor", "ktor-client-core", "Ktor Client Core", apache, null),
        OssLicense("androidx.compose.ui", "ui", "Compose UI", apache, null),
        OssLicense("org.slf4j", "slf4j-api", "SLF4J API Module", mit, null),
        OssLicense(
            "net.java.dev.jna",
            "jna",
            "Java Native Access",
            apache,
            null,
            secondLicenseName = "LGPL-2.1-or-later",
            secondLicenseUrl = null,
        ),
        OssLicense("app.cash.sqldelight", "runtime", "SQLDelight Runtime", mit, null),
    )

    private fun List<OssLicense>.artifacts() = map { "${it.groupId}:${it.artifactId}" }

    @Test
    fun default_query_keeps_every_entry_in_name_order() {
        val shown = entries.applyLicenseQuery(LicenseQuery())
        assertEquals(entries.size, shown.size)
        assertEquals(
            listOf("Compose UI", "Java Native Access", "Ktor Client Core", "SLF4J API Module", "SQLDelight Runtime"),
            shown.map { it.name },
        )
    }

    @Test
    fun search_matches_name_group_and_artifact_case_insensitively() {
        assertEquals(listOf("io.ktor:ktor-client-core"), entries.applyLicenseQuery(LicenseQuery(text = "KTOR")).artifacts())
        assertEquals(listOf("org.slf4j:slf4j-api"), entries.applyLicenseQuery(LicenseQuery(text = "slf4j")).artifacts())
        assertEquals(listOf("androidx.compose.ui:ui"), entries.applyLicenseQuery(LicenseQuery(text = "compose.ui")).artifacts())
    }

    @Test
    fun search_words_must_all_match_in_any_field() {
        val shown = entries.applyLicenseQuery(LicenseQuery(text = "  net.java   access "))
        assertEquals(listOf("net.java.dev.jna:jna"), shown.artifacts())
        assertTrue(entries.applyLicenseQuery(LicenseQuery(text = "ktor mit")).isEmpty())
    }

    @Test
    fun blank_search_is_no_filter() {
        assertEquals(entries.size, entries.applyLicenseQuery(LicenseQuery(text = "   ")).size)
        assertFalse(LicenseQuery(text = "   ").isFiltered)
    }

    @Test
    fun license_filter_matches_either_record_of_a_dual_licensed_entry() {
        val lgpl = entries.applyLicenseQuery(LicenseQuery(license = "LGPL-2.1-or-later"))
        assertEquals(listOf("net.java.dev.jna:jna"), lgpl.artifacts())

        val apacheOnly = entries.applyLicenseQuery(LicenseQuery(license = apache)).artifacts()
        assertTrue("net.java.dev.jna:jna" in apacheOnly, "a dual-licensed entry matches its first license")
    }

    @Test
    fun search_and_license_filter_combine() {
        val shown = entries.applyLicenseQuery(LicenseQuery(text = "a", license = mit))
        assertEquals(listOf("app.cash.sqldelight:runtime", "org.slf4j:slf4j-api"), shown.artifacts().sorted())
    }

    @Test
    fun license_sort_orders_by_license_then_name_and_descending_reverses_it() {
        val asc = entries.applyLicenseQuery(LicenseQuery(sort = LicenseSort.LICENSE_ASC)).map { it.licenseName }
        assertEquals(listOf(apache, apache, apache, mit, mit), asc)

        val desc = entries.applyLicenseQuery(LicenseQuery(sort = LicenseSort.LICENSE_DESC))
        assertEquals("SQLDelight Runtime", desc.first().name)
        assertEquals(apache, desc.last().licenseName)
    }

    @Test
    fun name_descending_reverses_name_order() {
        val desc = entries.applyLicenseQuery(LicenseQuery(sort = LicenseSort.NAME_DESC)).map { it.name }
        assertEquals("SQLDelight Runtime", desc.first())
        assertEquals("Compose UI", desc.last())
    }

    @Test
    fun license_names_are_distinct_including_second_records_in_name_order() {
        assertEquals(listOf(apache, "LGPL-2.1-or-later", mit), entries.licenseNames())
    }

    @Test
    fun canonical_license_choice_matches_a_raw_spelling_in_the_list() {
        // The generated list carries slf4j's license as "MIT"; the filter offers "MIT License" (#1219 review).
        val raw = entries + OssLicense("org.example", "raw-mit", "Raw MIT", "MIT", null)
        val shown = raw.applyLicenseQuery(LicenseQuery(license = canonicalLicenseName("MIT")))
        assertEquals(listOf("app.cash.sqldelight:runtime", "org.example:raw-mit", "org.slf4j:slf4j-api"), shown.artifacts().sorted())
    }

    @Test
    fun a_raw_license_query_matches_the_canonical_entries() {
        val canonical = entries.map { it.withCanonicalLicenses() }
        val shown = canonical.applyLicenseQuery(LicenseQuery(license = "MIT"))
        assertEquals(listOf("app.cash.sqldelight:runtime", "org.slf4j:slf4j-api"), shown.artifacts().sorted())
    }

    @Test
    fun a_query_with_no_matches_is_empty() {
        assertTrue(entries.applyLicenseQuery(LicenseQuery(text = "nothing-like-this")).isEmpty())
    }
}
