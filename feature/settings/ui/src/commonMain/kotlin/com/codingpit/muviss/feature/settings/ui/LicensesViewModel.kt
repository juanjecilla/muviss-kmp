package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import com.codingpit.muviss.feature.settings.domain.LicenseQuery
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.OssLicense
import com.codingpit.muviss.feature.settings.domain.applyLicenseQuery
import com.codingpit.muviss.feature.settings.domain.licenseNames
import com.codingpit.muviss.feature.settings.domain.withCanonicalLicenses
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What About > Licenses shows for one [LicenseQuery]: the query itself, the rows it keeps, and the filter's choices. */
data class LicensesUiState(
    val query: LicenseQuery,
    val shown: List<OssLicense>,
    /** Every license name the list carries, for the filter row. */
    val licenses: List<String>,
)

/** The list every query is applied to, with the filter choices worked out once. */
internal fun licensesStateFor(all: List<OssLicense>, query: LicenseQuery, licenses: List<String>): LicensesUiState = LicensesUiState(query = query, shown = all.applyLicenseQuery(query), licenses = licenses)

/**
 * Holds the search, license filter and sort for About > Licenses. Each change re-derives the list synchronously: the
 * list is a few hundred static entries, so this is a few milliseconds of string matching on the main thread, and no
 * coroutine is involved.
 */
class LicensesViewModel(source: List<OssLicense>) : ViewModel() {

    /** The list with each license under its one canonical name, so "MIT" and "MIT License" are one choice (#1219). */
    private val all: List<OssLicense> = source.map { it.withCanonicalLicenses() }

    private val licenses: List<String> = all.licenseNames()

    private val _state = MutableStateFlow(licensesStateFor(all, LicenseQuery(), licenses))
    val state: StateFlow<LicensesUiState> = _state.asStateFlow()

    fun onSearch(text: String) = changeQuery { query -> query.copy(text = text) }

    /** Null clears the license filter. */
    fun onLicense(license: String?) = changeQuery { query -> query.copy(license = license) }

    fun onSort(sort: LicenseSort) = changeQuery { query -> query.copy(sort = sort) }

    /** Clears the search and the license filter, and keeps the chosen order. */
    fun onClearFilters() = changeQuery { query -> LicenseQuery(sort = query.sort) }

    private inline fun changeQuery(transform: (LicenseQuery) -> LicenseQuery) {
        val next = transform(_state.value.query)
        _state.value = licensesStateFor(all, next, licenses)
    }
}
