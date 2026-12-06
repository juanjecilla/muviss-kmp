package com.codingpit.muviss.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.layout.LocalNavigationBarBottomInset
import com.codingpit.muviss.core.designsystem.layout.MuvissModalBottomSheet
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.OssLicense
import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_back
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_clear
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_clear_all
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_empty
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_filter_all
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_filter_button
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_filter_sheet_title
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_results
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_search_label
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_button
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_license_asc
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_license_desc
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_name_asc
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_name_desc
import com.codingpit.muviss.feature.settings.ui.generated.resources.licenses_sort_sheet_title
import kotlinx.serialization.Serializable
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Type-safe navigation route for the OSS licenses list, reached from Settings > About. */
@Serializable
data object LicensesRoute

const val LICENSES_SEARCH_TAG = "licensesSearch"
const val LICENSES_LIST_TAG = "licensesList"
const val LICENSES_EMPTY_TAG = "licensesEmpty"
const val LICENSES_FILTER_BUTTON_TAG = "licensesFilterButton"
const val LICENSES_SORT_BUTTON_TAG = "licensesSortButton"
const val LICENSES_SHEET_LIST_TAG = "licensesSheetList"

/** Test tag of a license option in the filter sheet; null is the "All" option. */
fun licenseOptionTag(license: String?): String = "licenseOption-${license ?: "all"}"

/** Test tag of a sort option in the sort sheet. */
fun sortOptionTag(sort: LicenseSort): String = "sortOption-${sort.name}"

/**
 * Every OSS dependency this app ships and its license (see `OssLicenses.kt`), with a search, and two icon buttons that
 * open the license filter and the sort in a bottom sheet. The list is lazy; only the controls above it are fixed.
 */
@Composable
fun LicensesScreen(viewModel: LicensesViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LicensesPage(
        state = state,
        onBack = onBack,
        onSearch = viewModel::onSearch,
        onLicense = viewModel::onLicense,
        onSort = viewModel::onSort,
        onClearFilters = viewModel::onClearFilters,
    )
}

/**
 * The screen with its top bar and back action. Its own function so the golden frames what ships, top bar included.
 * Back leaves the screen; an open sheet is dismissed by the modal first, and a search is discarded with the screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicensesPage(
    state: LicensesUiState,
    onBack: () -> Unit,
    onSearch: (String) -> Unit,
    onLicense: (String?) -> Unit,
    onSort: (LicenseSort) -> Unit,
    onClearFilters: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.licenses)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(MuvissIcons.Back, contentDescription = stringResource(Res.string.licenses_back))
                    }
                },
            )
        },
    ) { padding ->
        LicensesContent(
            state = state,
            onSearch = onSearch,
            onLicense = onLicense,
            onSort = onSort,
            onClearFilters = onClearFilters,
            modifier = Modifier.padding(padding),
        )
    }
}

/** Stateless so the tests and the screenshot render exactly what ships. Only which sheet is open is kept here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicensesContent(
    state: LicensesUiState,
    onSearch: (String) -> Unit,
    onLicense: (String?) -> Unit,
    onSort: (LicenseSort) -> Unit,
    onClearFilters: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var filterSheetOpen by remember { mutableStateOf(false) }
    var sortSheetOpen by remember { mutableStateOf(false) }
    val allLabel = stringResource(Res.string.licenses_filter_all)
    val searchLabel = stringResource(Res.string.licenses_search_label)
    val licenseLabel = state.query.license ?: allLabel
    val sortName = sortLabel(state.query.sort)

    Column(
        modifier.fillMaxSize().padding(horizontal = MuvissSpacing.l),
        verticalArrangement = Arrangement.spacedBy(MuvissSpacing.s),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(top = MuvissSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = state.query.text,
                onValueChange = onSearch,
                // A placeholder, not a label: a floating label wraps inside the narrow field on a phone (#1219 review).
                placeholder = {
                    Text(
                        searchLabel,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge,
                // The placeholder vanishes once text is typed; the accessible name must outlive it (#1219 review).
                modifier = Modifier.weight(1f).testTag(LICENSES_SEARCH_TAG).semantics { contentDescription = searchLabel },
            )
            ControlIconButton(
                icon = MuvissIcons.Filter,
                description = stringResource(Res.string.licenses_filter_button, licenseLabel),
                active = state.query.license != null,
                tag = LICENSES_FILTER_BUTTON_TAG,
                onClick = { filterSheetOpen = true },
            )
            ControlIconButton(
                icon = MuvissIcons.Sort,
                description = stringResource(Res.string.licenses_sort_button, sortName),
                active = state.query.sort != LicenseSort.NAME_ASC,
                tag = LICENSES_SORT_BUTTON_TAG,
                onClick = { sortSheetOpen = true },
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

    if (filterSheetOpen) {
        MuvissModalBottomSheet(onDismissRequest = { filterSheetOpen = false }, skipPartiallyExpanded = true) {
            LicenseFilterSheetContent(
                licenses = state.licenses,
                selected = state.query.license,
                onDismiss = { filterSheetOpen = false },
                onChoose = {
                    onLicense(it)
                    filterSheetOpen = false
                },
            )
        }
    }
    if (sortSheetOpen) {
        MuvissModalBottomSheet(onDismissRequest = { sortSheetOpen = false }, skipPartiallyExpanded = true) {
            LicenseSortSheetContent(
                selected = state.query.sort,
                onDismiss = { sortSheetOpen = false },
                onChoose = {
                    onSort(it)
                    sortSheetOpen = false
                },
            )
        }
    }
}

/**
 * The license filter sheet's content, without the modal chrome: the golden frames this directly, since a modal's window
 * is laid out outside a test frame.
 */
@Composable
internal fun LicenseFilterSheetContent(licenses: List<String>, selected: String?, onDismiss: () -> Unit, onChoose: (String?) -> Unit) {
    val all = stringResource(Res.string.licenses_filter_all)
    SheetOptions(
        title = stringResource(Res.string.licenses_filter_sheet_title),
        options = listOf<Pair<String?, String>>(null to all) + licenses.map { it to it },
        selected = selected,
        onDismiss = onDismiss,
        onChoose = onChoose,
        optionTag = ::licenseOptionTag,
    )
}

/** The sort sheet's content, without the modal chrome (see [LicenseFilterSheetContent]). */
@Composable
internal fun LicenseSortSheetContent(selected: LicenseSort, onDismiss: () -> Unit, onChoose: (LicenseSort) -> Unit) {
    SheetOptions(
        title = stringResource(Res.string.licenses_sort_sheet_title),
        options = LicenseSort.entries.map { it to sortLabel(it) },
        selected = selected,
        onDismiss = onDismiss,
        onChoose = onChoose,
        optionTag = ::sortOptionTag,
    )
}

/**
 * A heading and one single-select group of options. The selected option carries `selected` in its semantics through
 * `selectable`, and choosing one applies it; the caller closes the sheet.
 */
@Composable
private fun <T> SheetOptions(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onDismiss: () -> Unit,
    onChoose: (T) -> Unit,
    optionTag: (T) -> String,
) {
    // Wraps its options and scrolls once the sheet runs out of height. The sheet's window reaches under the system
    // navigation bar, so the list stops one bar's height short of its maximum (#1219 review, S10).
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        LazyColumn(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight - LocalNavigationBarBottomInset.current)
                .selectableGroup()
                .testTag(LICENSES_SHEET_LIST_TAG)
                // The sheet's own Escape, for a keyboard or desktop user whose focus is in the list. The modal also
                // dismisses on Escape where the platform routes it; this makes the answer the same either way.
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onDismiss()
                        true
                    } else {
                        false
                    }
                },
            contentPadding = PaddingValues(horizontal = MuvissSpacing.l, vertical = MuvissSpacing.s),
        ) {
            item(key = "title") {
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = MuvissSpacing.s).semantics { heading() },
                )
            }
            items(options, key = { optionTag(it.first) }) { (value, label) ->
                val isSelected = value == selected
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(selected = isSelected, onClick = { onChoose(value) }, role = Role.RadioButton)
                        .testTag(optionTag(value)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = isSelected, onClick = null)
                    // Wraps rather than truncates: a dual-license name or a long library name must stay whole.
                    Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).padding(start = MuvissSpacing.s))
                }
            }
        }
    }
}

/**
 * A 48dp icon button whose current choice is in its description. [active] adds a badge dot, so a filter or a
 * non-default sort reads without colour: the dot is a shape, and the tint changes too.
 */
@Composable
private fun ControlIconButton(icon: ImageVector, description: String, active: Boolean, tag: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp).testTag(tag)) {
        // The badge anchors to the glyph, not to the 48dp touch target around it.
        BadgedBox(badge = { if (active) Badge() }) {
            Icon(
                icon,
                contentDescription = description,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
