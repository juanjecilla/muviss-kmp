package com.codingpit.muviss.feature.settings.domain

/** How About > Licenses orders its rows. Name sorts by the library's name, License by its license name. */
enum class LicenseSort { NAME_ASC, NAME_DESC, LICENSE_ASC, LICENSE_DESC }

/**
 * What the user asked About > Licenses to show: free text, an optional license, and an order. The default shows
 * every entry in name order.
 */
data class LicenseQuery(
    val text: String = "",
    /** An exact license name, canonical (see [licenseNames]) or raw, matched against both records of each entry. Null is no filter. */
    val license: String? = null,
    val sort: LicenseSort = LicenseSort.NAME_ASC,
) {
    val isFiltered: Boolean get() = text.isNotBlank() || license != null
}

/**
 * Applies [query] to this list: keeps the entries that match every word of the search text (case-insensitive, against
 * name, group id and artifact id), that carry the chosen license as either of their records, and orders what is left.
 * Pure, so the screen and its tests share one definition of "matches".
 */
fun List<OssLicense>.applyLicenseQuery(query: LicenseQuery): List<OssLicense> {
    val words = query.text.trim().lowercase().split(WHITESPACE).filter { it.isNotEmpty() }
    // Both sides are canonical, so a choice from licenseNames() matches a raw "MIT" record and a raw query matches too.
    val wanted = query.license?.let(::canonicalLicenseName)
    val matching = asSequence()
        .filter { entry ->
            wanted == null ||
                canonicalLicenseName(entry.licenseName) == wanted ||
                entry.secondLicenseName?.let(::canonicalLicenseName) == wanted
        }
        .filter { entry ->
            if (words.isEmpty()) {
                true
            } else {
                val haystack = "${entry.name} ${entry.groupId} ${entry.artifactId}".lowercase()
                words.all { haystack.contains(it) }
            }
        }
        .toList()
    return matching.sortedWith(comparatorFor(query.sort))
}

/** Every canonical license name any entry carries, once each, in name order: the choices the license filter offers. */
fun List<OssLicense>.licenseNames(): List<String> = flatMap { listOfNotNull(it.licenseName, it.secondLicenseName) }
    .map(::canonicalLicenseName)
    .distinct()
    .sortedBy { it.lowercase() }

private fun comparatorFor(sort: LicenseSort): Comparator<OssLicense> {
    val byName = compareBy<OssLicense> { it.name.lowercase() }.thenBy { "${it.groupId}:${it.artifactId}" }
    val byLicense = compareBy<OssLicense> { it.licenseName.lowercase() }.then(byName)
    return when (sort) {
        LicenseSort.NAME_ASC -> byName
        LicenseSort.NAME_DESC -> byName.reversed()
        LicenseSort.LICENSE_ASC -> byLicense
        LicenseSort.LICENSE_DESC -> byLicense.reversed()
    }
}

private val WHITESPACE = Regex("\\s+")
