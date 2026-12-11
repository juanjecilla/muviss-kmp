package com.codingpit.muviss.feature.settings.domain

/**
 * Spellings of one license that the generated list carries under different names, keyed by the spelling to replace.
 * The generated list is regenerated from licensee's reports and is never hand-edited (#1219), so the aliases live here.
 * Today the only pair in the data is `MIT` (the SLF4J artifact) and `MIT License` (everything else); the Apache entry
 * is there for the spelling licensee uses in its SPDX form, so a regeneration cannot split that license in two.
 */
private val LICENSE_ALIASES: Map<String, String> = mapOf(
    "MIT" to "MIT License",
    "Apache-2.0" to "Apache License 2.0",
)

/** The name a license is shown and filtered under: its alias's canonical spelling, or the name unchanged. */
fun canonicalLicenseName(name: String): String = LICENSE_ALIASES[name.trim()] ?: name

/** This entry with both of its license records under their canonical names. */
fun OssLicense.withCanonicalLicenses(): OssLicense = copy(
    licenseName = canonicalLicenseName(licenseName),
    secondLicenseName = secondLicenseName?.let(::canonicalLicenseName),
)
