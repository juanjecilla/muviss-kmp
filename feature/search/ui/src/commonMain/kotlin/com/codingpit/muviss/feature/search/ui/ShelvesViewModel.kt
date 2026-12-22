package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.connectivity.reconnections
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.search.domain.BuiltinShelf
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverShelves
import com.codingpit.muviss.feature.search.domain.Shelf
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.ShelfCategory
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One row of Discover, in the Lineup's order. */
sealed interface DiscoverRow {
    val id: String

    /** A section Discover fills itself (see [SearchUiState]). */
    data class Builtin(override val id: String, val section: BuiltinShelf) : DiscoverRow

    /** A shelf of the Lineup. With no [items] it is a placeholder while [loading], and draws nothing after. */
    data class Titles(
        override val id: String,
        val title: String,
        val items: List<MediaSummary> = emptyList(),
        val loading: Boolean = true,
        /** The person whose work this is: "See all" opens their page. */
        val person: PersonId? = null,
    ) : DiscoverRow

    companion object {
        /** Discover before the Lineup has been read: the built-in Lineup's order. */
        val BUILTIN: List<Builtin> = BuiltinShelf.entries.map { Builtin(it.key, it) }
    }
}

/**
 * Discover's rows, as the Lineup orders them (EPIC 54), and the titles of the shelves only the Lineup has. Apart from
 * [SearchViewModel], which keeps filling the built-in sections: a shelf that fails is simply not there, and must not
 * touch Discover's own error, banner or refresh rules.
 *
 * The rows never move under the person: a Lineup that was just fetched is read by the next load, which is a new screen,
 * their own refresh, or coming back after [DiscoverFeed.TTL_MS]. A category the person switches off in Settings
 * (EPIC 56) leaves at once, and its shelves are not asked for.
 */
class ShelvesViewModel(
    private val shelves: DiscoverShelves,
    settings: SettingsApi,
    private val clock: AppClock,
    connectivity: ConnectivityMonitor,
) : ViewModel() {

    /** Empty until Settings answers, so a category that is off never flashes by. */
    private val _rows = MutableStateFlow(emptyList<DiscoverRow>())
    val rows: StateFlow<List<DiscoverRow>> = _rows.asStateFlow()

    /** Null until Settings answers: no shelf is loaded unmuted and then replaced. */
    private var muted: MutedGenres? = null
    private var hidden: Set<ShelfCategory> = emptySet()

    /** The Lineup's shelves on show today, the hidden ones included: switching a category back on reads nothing again. */
    private var onShow: List<Shelf> = emptyList()
    private var readAtEpochMs = 0L
    private var readFor: Pair<String, String>? = null
    private var failed = false

    /** What a load still owes: a cancelled one leaves its debt to the load that replaced it. */
    private var owesRead = true
    private var owesRequest = false

    /** The rows' load in flight. A newer one cancels it, so a late answer never replaces a newer row. */
    private var loadJob: Job? = null

    init {
        combine(settings.observeMuting().map { it.effective }, settings.observeHiddenShelfCategories(), ::Pair)
            .distinctUntilChanged()
            .onEach { (nextMuted, nextHidden) ->
                muted = nextMuted
                hidden = nextHidden
                if (readFor == null) _rows.value = DiscoverRow.BUILTIN.filterNot { it.section.category in nextHidden }
                load()
            }
            .launchInReporting(viewModelScope)
        connectivity.reconnections()
            .onEach { if (failed) load() }
            .launchInReporting(viewModelScope)
    }

    /** Discover came to the foreground: read the Lineup again if the last reading is old, then fetch a newer one for next time. */
    fun onForeground() {
        val old = clock.nowEpochMs() - readAtEpochMs !in 0..DiscoverFeed.TTL_MS || readFor != shelves.language() to shelves.region()
        if (old) {
            owesRead = true
            load()
        }
        viewModelScope.launchReporting { shelves.refreshLineup() }
    }

    /** The person's own refresh or Retry: a newer Lineup shows at once, and every shelf is asked for again. */
    fun refresh() {
        owesRead = true
        owesRequest = true
        load()
    }

    private fun load() {
        val muted = muted ?: return
        val forced = owesRequest
        loadJob?.cancel()
        loadJob = viewModelScope.launchReporting {
            if (forced) shelves.refreshLineup()
            if (owesRead) read()
            failed = false
            val visible = onShow.filterNot { it.isHiddenBy(hidden) }
            publish(visible)
            val titled = visible.filter { it.source !is ShelfSource.Builtin }
            // Every stored copy first, so the rows are in place before any request answers.
            titled.forEach { shelf ->
                val stored = shelves.stored(shelf, muted)
                show(shelf) { it.copy(items = stored, loading = true) }
            }
            coroutineScope {
                titled.forEach { shelf ->
                    launch {
                        val loaded = shelves.load(shelf, muted, forced)
                        if (loaded.isFailure) failed = true
                        show(shelf) { it.copy(items = loaded.getOrDefault(it.items), loading = false) }
                    }
                }
            }
            owesRequest = false
        }
    }

    private suspend fun read() {
        val language = shelves.language()
        val region = shelves.region()
        onShow = shelves.onShow()
        owesRead = false
        readFor = language to region
        readAtEpochMs = clock.nowEpochMs()
    }

    /** Puts [visible] on screen in its order. A shelf that was there keeps its titles until its load answers. */
    private fun publish(visible: List<Shelf>) {
        val language = readFor?.first ?: return
        val before = _rows.value.filterIsInstance<DiscoverRow.Titles>().associateBy { it.id }
        _rows.value = visible.map { shelf ->
            when (val source = shelf.source) {
                is ShelfSource.Builtin -> DiscoverRow.Builtin(shelf.id, source.section)

                // The parser keeps no such shelf without a title.
                else -> DiscoverRow.Titles(shelf.id, shelf.title(language).orEmpty(), before[shelf.id]?.items.orEmpty(), person = (source as? ShelfSource.Person)?.id)
            }
        }
    }

    private fun show(shelf: Shelf, change: (DiscoverRow.Titles) -> DiscoverRow.Titles) = _rows.update { rows ->
        rows.map { if (it is DiscoverRow.Titles && it.id == shelf.id) change(it) else it }
    }
}
