package com.codingpit.muviss.feature.search.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.designsystem.component.EmptyState
import com.codingpit.muviss.core.designsystem.component.ErrorState
import com.codingpit.muviss.core.designsystem.icon.MuvissIcons
import com.codingpit.muviss.core.designsystem.theme.MuvissSpacing
import com.codingpit.muviss.feature.search.domain.Decade
import com.codingpit.muviss.feature.search.domain.FoundEntities
import com.codingpit.muviss.feature.search.domain.SearchChips
import com.codingpit.muviss.feature.search.ui.generated.resources.Res
import com.codingpit.muviss.feature.search.ui.generated.resources.back_to_discover
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_any
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_decade
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_decade_value
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_genre
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_language
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_movies
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_rating
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_rating_value
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_remove
import com.codingpit.muviss.feature.search.ui.generated.resources.chip_tv
import com.codingpit.muviss.feature.search.ui.generated.resources.chips_empty_body
import com.codingpit.muviss.feature.search.ui.generated.resources.chips_filmography_note
import com.codingpit.muviss.feature.search.ui.generated.resources.chips_open_studio
import com.codingpit.muviss.feature.search.ui.generated.resources.chips_title
import com.codingpit.muviss.feature.search.ui.generated.resources.found_collections
import com.codingpit.muviss.feature.search.ui.generated.resources.found_keywords
import com.codingpit.muviss.feature.search.ui.generated.resources.found_people
import com.codingpit.muviss.feature.search.ui.generated.resources.found_studios
import com.codingpit.muviss.feature.search.ui.generated.resources.genre_empty_title
import com.codingpit.muviss.feature.search.ui.generated.resources.on_my_services
import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.FilmSeries
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import org.jetbrains.compose.resources.stringResource

/** What the person can do with the chips. */
internal class ChipActions(
    val onChange: (SearchChips) -> Unit,
    val onType: (MediaType) -> Unit,
    val onClose: () -> Unit,
    val onOpenStudio: (Company, MediaType) -> Unit,
    val titles: ChipTitleActions,
)

/** What they can do with the titles the chips list. */
internal class ChipTitleActions(val onLoadMore: () -> Unit, val onRetry: () -> Unit, val onOpenDetail: (MediaId) -> Unit)

/** The chips over the titles they list (EPIC 55). [decades] are the ones to offer, the current one first. */
@Composable
internal fun ChipSearch(state: ChipSearchUiState, decades: List<Decade>, actions: ChipActions) {
    val chips = state.chips
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.chips_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            TextButton(onClick = actions.onClose) { Text(stringResource(Res.string.back_to_discover)) }
        }
        EntityChips(chips, actions.onChange)
        FixedChips(state, decades, actions)
        if (chips.fromFilmography) {
            Text(
                stringResource(Res.string.chips_filmography_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = MuvissSpacing.s),
            )
        }
        chips.onlyStudio?.let { studio ->
            TextButton(onClick = { actions.onOpenStudio(studio, chips.type) }) { Text(stringResource(Res.string.chips_open_studio)) }
        }
        val results = state.results
        val error = results.error
        when {
            // Another set of chips is another list, so it starts at the top.
            results.items.isNotEmpty() -> key(chips) { ShelfGrid(results, actions.titles.onLoadMore, actions.titles.onRetry, actions.titles.onOpenDetail) }

            results.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

            error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { ErrorState(error, actions.titles.onRetry) }

            else -> EmptyState(MuvissIcons.SearchOff, stringResource(Res.string.genre_empty_title), stringResource(Res.string.chips_empty_body))
        }
    }
}

/** The chips made from typed text. A tap takes one away. One that does nothing here is off, and stays for when it does. */
@Composable
private fun EntityChips(chips: SearchChips, onChange: (SearchChips) -> Unit) {
    if (chips.people.isEmpty() && chips.keywords.isEmpty() && chips.studios.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
        chips.people.forEach { person ->
            EntityChip(person.name, enabled = true, avatar = { Avatar(person.name, person.profileUrl, AVATAR_DP) }) { onChange(chips.copy(people = chips.people - person)) }
        }
        chips.keywords.forEach { keyword ->
            EntityChip(keyword.name, enabled = !chips.fromFilmography) { onChange(chips.copy(keywords = chips.keywords - keyword)) }
        }
        chips.studios.forEach { studio ->
            EntityChip(studio.label(), enabled = !chips.fromFilmography) { onChange(chips.copy(studios = chips.studios - studio)) }
        }
    }
}

@Composable
private fun EntityChip(label: String, enabled: Boolean, avatar: (@Composable () -> Unit)? = null, onRemove: () -> Unit) {
    val remove = stringResource(Res.string.chip_remove, label)
    InputChip(
        selected = true,
        onClick = onRemove,
        enabled = enabled,
        label = { ChipLabel(label) },
        avatar = avatar,
        trailingIcon = { Icon(MuvissIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp)) },
        // The cross is drawn, not said; this says what the tap does.
        modifier = Modifier.semantics { contentDescription = remove },
    )
}

/** The chips that are always on offer, "On my services" last. */
@Composable
private fun FixedChips(state: ChipSearchUiState, decades: List<Decade>, actions: ChipActions) {
    val chips = state.chips
    val applies = !chips.fromFilmography
    val genres = state.genres[chips.type].orEmpty()
    LazyRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s), modifier = Modifier.padding(bottom = MuvissSpacing.s).testTag(CHIP_ROW_TAG)) {
        item { TypeChip(stringResource(Res.string.chip_movies), chips.type == MediaType.MOVIE) { actions.onType(MediaType.MOVIE) } }
        item { TypeChip(stringResource(Res.string.chip_tv), chips.type == MediaType.TV) { actions.onType(MediaType.TV) } }
        if (genres.isNotEmpty()) {
            item {
                val picked = chips.genres.map { it.id }.toSet()
                val label = chips.genres.joinToString { it.name }.ifEmpty { stringResource(Res.string.chip_genre) }
                MenuChip(label, isSet = picked.isNotEmpty(), enabled = true) { _ ->
                    // Stays open: several genres can be chosen.
                    genres.forEach { genre -> MenuItem(genre.name, genre.id in picked) { actions.onChange(chips.toggle(genre)) } }
                }
            }
        }
        item {
            OneOfChip(stringResource(Res.string.chip_decade), decades, chips.decade, label = { stringResource(Res.string.chip_decade_value, it.startYear) }) { actions.onChange(chips.copy(decade = it)) }
        }
        item {
            OneOfChip(stringResource(Res.string.chip_rating), SearchChips.RATINGS, chips.minRating, label = { stringResource(Res.string.chip_rating_value, it) }) { actions.onChange(chips.copy(minRating = it)) }
        }
        item {
            val names = TasteChoices.languages.associate { it.value to it.label }
            OneOfChip(stringResource(Res.string.chip_language), names.keys.toList(), chips.language, enabled = applies, label = { names[it] ?: it }) { actions.onChange(chips.copy(language = it)) }
        }
        if (state.servicesOffered) {
            item {
                FilterChip(
                    selected = chips.onMyServices,
                    onClick = { actions.onChange(chips.copy(onMyServices = !chips.onMyServices)) },
                    enabled = applies,
                    label = { Text(stringResource(Res.string.on_my_services)) },
                )
            }
        }
    }
}

@Composable
private fun TypeChip(label: String, selected: Boolean, onClick: () -> Unit) = FilterChip(selected = selected, onClick = onClick, label = { Text(label) })

/** A chip whose menu sets one value, or none. */
@Composable
private fun <T : Any> OneOfChip(name: String, options: List<T>, value: T?, enabled: Boolean = true, label: @Composable (T) -> String, onSelect: (T?) -> Unit) {
    MenuChip(value?.let { label(it) } ?: name, isSet = value != null, enabled = enabled) { close ->
        MenuItem(stringResource(Res.string.chip_any), value == null) {
            close()
            onSelect(null)
        }
        options.forEach { option ->
            MenuItem(label(option), option == value) {
                close()
                onSelect(option)
            }
        }
    }
}

@Composable
private fun MenuChip(label: String, isSet: Boolean, enabled: Boolean, menu: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = isSet,
            onClick = { open = true },
            enabled = enabled,
            label = { ChipLabel(label) },
            trailingIcon = { Icon(MuvissIcons.ChevronDown, contentDescription = null, modifier = Modifier.size(16.dp)) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) { menu { open = false } }
    }
}

@Composable
private fun MenuItem(label: String, isSelected: Boolean, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(label) },
    leadingIcon = { if (isSelected) Icon(MuvissIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
    onClick = onClick,
    // The check mark is drawn, not said; this says it.
    modifier = Modifier.semantics { selected = isSelected },
)

/** What can be done with what the typed text names. A series opens its page; the rest become chips. */
internal class FoundActions(val onAdd: (SearchChips.() -> SearchChips) -> Unit, val onOpenSeries: (FilmSeries) -> Unit)

/** What the typed text names besides titles, one row a kind, above the titles. */
@Composable
internal fun FoundEntitiesRows(found: FoundEntities, actions: FoundActions) {
    Column(Modifier.testTag(FOUND_ENTITIES_TAG)) {
        FoundRow(stringResource(Res.string.found_people), found.people, key = { it.id.toString() }) { person ->
            FoundChip(person.name, icon = { Avatar(person.name, person.profileUrl, AVATAR_DP) }) { actions.onAdd { plus(person) } }
        }
        FoundRow(stringResource(Res.string.found_keywords), found.keywords, key = { it.id }) { keyword -> FoundChip(keyword.name) { actions.onAdd { plus(keyword) } } }
        FoundRow(stringResource(Res.string.found_collections), found.series, key = { it.id }) { series -> FoundChip(series.name) { actions.onOpenSeries(series) } }
        FoundRow(stringResource(Res.string.found_studios), found.studios, key = { it.id }) { studio -> FoundChip(studio.label()) { actions.onAdd { plus(studio) } } }
    }
}

@Composable
private fun <T> FoundRow(title: String, items: List<T>, key: (T) -> Any, chip: @Composable (T) -> Unit) {
    if (items.isEmpty()) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) {
        Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.widthIn(min = 84.dp).semantics { heading() })
        LazyRow(horizontalArrangement = Arrangement.spacedBy(MuvissSpacing.s)) { items(items, key = key) { chip(it) } }
    }
}

@Composable
private fun FoundChip(label: String, icon: (@Composable () -> Unit)? = null, onClick: () -> Unit) = SuggestionChip(onClick = onClick, label = { ChipLabel(label) }, icon = icon)

@Composable
private fun ChipLabel(text: String) = Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))

/** TMDB has several companies of one name; the country tells them apart. */
private fun Company.label(): String = listOfNotNull(name, country).joinToString(" · ")

private const val AVATAR_DP = 24

/** Test tag of the row of chips that are always on offer. */
internal const val CHIP_ROW_TAG = "chipRow"

/** Test tag of what the typed text names besides titles. */
internal const val FOUND_ENTITIES_TAG = "foundEntities"

/** Test tag of the button that starts a chip search. */
internal const val FILTERS_BUTTON_TAG = "filtersButton"
