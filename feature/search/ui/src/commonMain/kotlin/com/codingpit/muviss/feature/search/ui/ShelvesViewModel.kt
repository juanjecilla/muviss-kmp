package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.connectivity.reconnections
import com.codingpit.muviss.core.common.crash.CrashReporter
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.common.localTodayEpochDay
import com.codingpit.muviss.feature.search.domain.BuiltinShelf
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverShelves
import com.codingpit.muviss.feature.search.domain.Shelf
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PersonId
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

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
        val BUILTIN: List<DiscoverRow> = BuiltinShelf.entries.map { Builtin(it.key, it) }
    }
}

/** The one event a failed shelf load reports: a fixed message, so no exception text or URL reaches the report (EPIC 27). */
private class ShelfLoadFailure : Exception("Discover shelves failed to load")

/**
 * Discover's rows, as the Lineup orders them (EPIC 54), and the titles of the shelves only the Lineup has. Apart from
 * [SearchViewModel], which keeps filling the built-in sections: a shelf that fails is simply not there, and must not
 * touch Discover's own error, banner or refresh rules.
 *
 * The rows never move under the person: a Lineup that was just fetched is read by the next load, which is a new screen,
 * their own refresh, or coming back after [DiscoverFeed.TTL_MS].
 */
class ShelvesViewModel(
    private val shelves: DiscoverShelves,
    settings: SettingsApi,
    private val clock: AppClock,
    connectivity: ConnectivityMonitor,
) : ViewModel() {

    private val _rows = MutableStateFlow(DiscoverRow.BUILTIN)
    val rows: StateFlow<List<DiscoverRow>> = _rows.asStateFlow()

    /** Null until Settings answers: no shelf is loaded unmuted and then replaced. */
    private var muted: MutedGenres? = null
    private var onShow: List<Shelf> = emptyList()
    private var readAtEpochMs = 0L

    /** The language, region and local day the shelves were last read for: a new one reads them again. */
    private var readFor: Triple<String, String, Long>? = null
    private var failed = false

    /** The failures already reported, so one failure is one event for the life of this view model. */
    private var reportedFailures: String? = null

    /** What a load still owes: a cancelled one leaves its debt to the load that replaced it. */
    private var owesRead = true
    private var owesRequest = false

    /** The rows' load in flight. A newer one cancels it, so a late answer never replaces a newer row. */
    private var loadJob: Job? = null

    init {
        settings.observeMuting()
            .map { it.effective }
            .distinctUntilChanged()
            .onEach { next ->
                muted = next
                load()
            }
            .launchInReporting(viewModelScope)
        connectivity.reconnections()
            .onEach { if (failed) load() }
            .launchInReporting(viewModelScope)
    }

    /**
     * Discover came to the foreground: fetch a newer Lineup if one is due, then read the Lineup again if the last reading is
     * old or the day changed. The fetch comes first, so the read sees a save that was in flight.
     */
    fun onForeground() {
        viewModelScope.launchReporting {
            shelves.refreshLineup()
            val today = clock.localTodayEpochDay()
            val old = clock.nowEpochMs() - readAtEpochMs !in 0..DiscoverFeed.TTL_MS || readFor != Triple(shelves.language(), shelves.region(), today)
            if (old) {
                owesRead = true
                load()
            }
        }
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
            if (forced) shelves.refreshLineup(force = true)
            if (owesRead) read()
            failed = false
            val titled = onShow.filter { it.source !is ShelfSource.Builtin }
            // Every stored copy first, so the rows are in place before any request answers.
            titled.forEach { shelf ->
                val stored = shelves.stored(shelf, muted)
                show(shelf) { it.copy(items = stored, loading = true) }
            }
            val failures = coroutineScope {
                titled.map { shelf ->
                    async {
                        val loaded = shelves.load(shelf, muted, forced)
                        show(shelf) { it.copy(items = loaded.getOrDefault(it.items), loading = false) }
                        shelf.id.takeIf { loaded.isFailure }
                    }
                }.awaitAll().filterNotNull()
            }
            failed = failures.isNotEmpty()
            if (failed) reportFailures(failures)
            owesRequest = false
        }
    }

    /** One event for the whole load, not one per shelf, and none again for the same set of failed shelves. */
    private fun reportFailures(ids: List<String>) {
        val signature = ids.sorted().joinToString(",")
        if (signature == reportedFailures) return
        reportedFailures = signature
        CrashReporter.recordException(ShelfLoadFailure())
    }

    private suspend fun read() {
        val language = shelves.language()
        val region = shelves.region()
        val today = clock.localTodayEpochDay()
        val previous = readFor
        val previousShelves = onShow.associateBy { it.id }
        onShow = shelves.onShow()
        owesRead = false
        readFor = Triple(language, region, today)
        readAtEpochMs = clock.nowEpochMs()
        val before = _rows.value.filterIsInstance<DiscoverRow.Titles>().associateBy { it.id }
        _rows.value = onShow.map { shelf ->
            when (val source = shelf.source) {
                is ShelfSource.Builtin -> DiscoverRow.Builtin(shelf.id, source.section)

                // The parser keeps no such shelf without a title. Titles carry over only for the same source, language and region.
                else -> {
                    val same = previous != null && previous.first == language && previous.second == region && previousShelves[shelf.id]?.source == source
                    DiscoverRow.Titles(
                        id = shelf.id,
                        title = shelf.title(language).orEmpty(),
                        items = if (same) before[shelf.id]?.items.orEmpty() else emptyList(),
                        person = (source as? ShelfSource.Person)?.id,
                    )
                }
            }
        }
    }

    private fun show(shelf: Shelf, change: (DiscoverRow.Titles) -> DiscoverRow.Titles) = _rows.update { rows ->
        rows.map { if (it is DiscoverRow.Titles && it.id == shelf.id) change(it) else it }
    }
}
