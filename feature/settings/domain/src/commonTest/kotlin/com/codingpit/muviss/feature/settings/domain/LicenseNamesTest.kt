package com.codingpit.muviss.feature.settings.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LicenseNamesTest {

    @Test
    fun mit_spelt_short_is_the_same_license_as_mit_license() {
        assertEquals("MIT License", canonicalLicenseName("MIT"))
        assertEquals("MIT License", canonicalLicenseName("MIT License"))
    }

    @Test
    fun unknown_names_are_returned_unchanged() {
        assertEquals("BSD 3-Clause \"New\" or \"Revised\" License", canonicalLicenseName("BSD 3-Clause \"New\" or \"Revised\" License"))
    }

    @Test
    fun an_entry_is_normalised_in_both_of_its_license_records() {
        val entry = OssLicense("g", "a", "A", "MIT", null, secondLicenseName = "Apache-2.0", secondLicenseUrl = null)
        val canonical = entry.withCanonicalLicenses()
        assertEquals("MIT License", canonical.licenseName)
        assertEquals("Apache License 2.0", canonical.secondLicenseName)
    }

    @Test
    fun the_generated_list_has_one_mit_name_once_normalised() {
        val names = ossLicenses.map { it.withCanonicalLicenses() }.licenseNames()
        assertEquals(1, names.count { it.startsWith("MIT") })
        assertFalse("MIT" in names)
    }
}
