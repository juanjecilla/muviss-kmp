package com.codingpit.muviss.feature.search.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.collection.api.ListSummary
import com.codingpit.muviss.feature.collection.api.ListsApi
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

data class AddToListUiState(
    val loading: Boolean = true,
    val lists: List<ListSummary> = emptyList(),
    /** Ids of [lists] that already contain the title being edited — drives the checkmark rows. */
    val memberListIds: Set<String> = emptySet(),
)

/**
 * Drives the Detail screen's "Add to list" affordance (EPIC 17) via
 * [ListsApi] — collection's public contract, never its domain/data/ui, per
 * ADR 0004 — the same way [DetailViewModel] uses `CollectionApi`. A
 * separate `ViewModel` rather than folded into [DetailViewModel]: the
 * sheet is its own semi-independent UI surface, and adding [ListsApi] as a
 * seventh [DetailViewModel] constructor parameter would push it past
 * detekt's `LongParameterList` threshold (it's already at six).
 */
class AddToListViewModel(
    private val mediaId: MediaId,
    private val listsApi: ListsApi,
) : ViewModel() {

    private val _state = MutableStateFlow(AddToListUiState())
    val state: StateFlow<AddToListUiState> = _state.asStateFlow()

    init {
        combine(listsApi.observeLists(), listsApi.observeListMembership(mediaId)) { lists, memberIds ->
            AddToListUiState(loading = false, lists = lists, memberListIds = memberIds)
        }.onEach { _state.value = it }.launchInReporting(viewModelScope)
    }

    /** Runs a list write in this view model's scope, reporting a failure: what [toggle] and [createAndAdd] use alone. */
    private val launchOwn: (suspend () -> Unit) -> Unit = { write -> viewModelScope.launchReporting { write() } }

    /**
     * Adds the title to [listId], or removes it if already a member. The write runs through [run]: Detail passes its
     * edit runner, which takes the write and the Undo release that follows it in one step under its write lock
     * (#1212); null runs it here. The write throws when it fails, so a runner never releases an Undo for a change
     * that did not happen.
     */
    fun toggle(listId: String, run: ((suspend () -> Unit) -> Unit)? = null) {
        val member = listId in _state.value.memberListIds
        (run ?: launchOwn) {
            if (member) listsApi.removeFromList(listId, mediaId) else listsApi.addToList(listId, mediaId)
        }
    }

    /**
     * Creates a new list named [name] and immediately adds the title to it — the "create-new-list inline" flow. Runs
     * through [run] as [toggle] does; a list created but not filled throws, so the Undo is left alone.
     */
    fun createAndAdd(name: String, run: ((suspend () -> Unit) -> Unit)? = null) {
        (run ?: launchOwn) { listsApi.addToList(listsApi.createList(name), mediaId) }
    }
}
