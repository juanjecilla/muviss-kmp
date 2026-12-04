package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.OssLicense
import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_clear
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_clear_all
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_empty
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_filter_all
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_filter_format
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_results
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_search_label
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_format
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_license_asc
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_license_desc
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_name_asc
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_name_desc
import kotlinx.serialization.Serializable
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Type-safe navigation route for the OSS licenses list, reached from Settings > About. */
@Serializable
data object LicensesRoute

const val LICENSES_SEARCH_TAG = "licensesSearch"
const val LICENSES_LIST_TAG = "licensesList"
const val LICENSES_EMPTY_TAG = "licensesEmpty"
const val LICENSES_LICENSE_MENU_TAG = "licensesLicenseMenu"
const val LICENSES_SORT_MENU_TAG = "licensesSortMenu"

/** Test tag of a license menu entry; null is the "All" entry. */
fun licenseOptionTag(license: String?): String = "licenseOption-${license ?: "all"}"

/** Test tag of a sort menu entry. */
fun sortOptionTag(sort: LicenseSort): String = "sortOption-${sort.name}"

/**
 * Every OSS dependency this app ships and its license (see `OssLicenses.kt`), with a search, a license filter and a
 * sort. The list is lazy; only the controls above it are fixed.
 */
@Composable
fun LicensesScreen(viewModel: LicensesViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LicensesContent(
        state = state,
        onSearch = viewModel::onSearch,
        onLicense = viewModel::onLicense,
        onSort = viewModel::onSort,
        onClearFilters = viewModel::onClearFilters,
    )
}

/** Stateless so the tests and the screenshot render exactly what ships. */
@Composable
fun LicensesContent(
    state: LicensesUiState,
    onSearch: (String) -> Unit,
    onLicense: (String?) -> Unit,
    onSort: (LicenseSort) -> Unit,
    onClearFilters: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = MuvissSpacing.l)) {
        OutlinedTextField(
            value = state.query.text,
            onValueChange = onSearch,
            label = { Text(stringResource(Res.string.licenses_search_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = MuvissSpacing.s).testTag(LICENSES_SEARCH_TAG),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = MuvissSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
        ) {
            val all = stringResource(Res.string.licenses_filter_all)
            ChoiceMenu(
                text = stringResource(Res.string.licenses_filter_format, state.query.license ?: all),
                options = listOf<Pair<String?, String>>(null to all) + state.licenses.map { it to it },
                onChoose = onLicense,
                optionTag = ::licenseOptionTag,
                triggerTag = LICENSES_LICENSE_MENU_TAG,
                modifier = Modifier.weight(1f),
            )
            ChoiceMenu(
                text = stringResource(Res.string.licenses_sort_format, sortLabel(state.query.sort)),
                options = LicenseSort.entries.map { it to sortLabel(it) },
                onChoose = onSort,
                optionTag = ::sortOptionTag,
                triggerTag = LICENSES_SORT_MENU_TAG,
                modifier = Modifier.weight(1f),
            )
        }
        ResultBar(state, onClearFilters)
        if (state.shown.isEmpty()) {
            EmptyResult(onClearFilters)
        } else {
            LazyColumn(Modifier.fillMaxSize().testTag(LICENSES_LIST_TAG)) {
                items(state.shown, key = { "${it.groupId}:${it.artifactId}" }) { license ->
                    LicenseRow(license)
                    HorizontalDivider(Modifier.padding(vertical = MuvissSpacing.xs))
                }
            }
        }
    }
}

/** A text button that opens a menu of [options]; the menu closes on a choice. */
@Composable
private fun <T> ChoiceMenu(
    text: String,
    options: List<Pair<T, String>>,
    onChoose: (T) -> Unit,
    optionTag: (T) -> String,
    triggerTag: String,
    modifier: Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag(triggerTag)) {
            Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        open = false
                        onChoose(value)
                    },
                    modifier = Modifier.testTag(optionTag(value)),
                )
            }
        }
    }
}

/** The count of rows shown, and the clear action while anything is filtered. */
@Composable
private fun ResultBar(state: LicensesUiState, onClearFilters: () -> Unit) {
    val count = state.shown.size
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            pluralStringResource(Res.plurals.licenses_results, count, count),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.query.isFiltered) {
            TextButton(onClick = onClearFilters) { Text(stringResource(Res.string.licenses_clear)) }
        }
    }
}

@Composable
private fun EmptyResult(onClearFilters: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = MuvissSpacing.xl).testTag(LICENSES_EMPTY_TAG),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
    ) {
        Text(stringResource(Res.string.licenses_empty), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onClearFilters) { Text(stringResource(Res.string.licenses_clear_all)) }
    }
}

@Composable
private fun sortLabel(sort: LicenseSort): String = stringResource(
    when (sort) {
        LicenseSort.NAME_ASC -> Res.string.licenses_sort_name_asc
        LicenseSort.NAME_DESC -> Res.string.licenses_sort_name_desc
        LicenseSort.LICENSE_ASC -> Res.string.licenses_sort_license_asc
        LicenseSort.LICENSE_DESC -> Res.string.licenses_sort_license_desc
    },
)

@Composable
internal fun LicenseRow(license: OssLicense) {
    Column(Modifier.padding(vertical = MuvissSpacing.xs), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(license.name, style = MaterialTheme.typography.titleSmall)
        Text(
            "${license.groupId}:${license.artifactId}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            license.licenseName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // A second record (#615) is shown under the first, not hidden: an artifact can be dual-licensed.
        license.secondLicenseName?.let { second ->
            Text(
                second,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
