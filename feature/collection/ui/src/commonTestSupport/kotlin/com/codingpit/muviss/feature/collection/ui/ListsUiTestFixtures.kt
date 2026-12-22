@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.ui

import com.codingpit.muviss.feature.collection.domain.ListsRepository
import com.codingpit.muviss.feature.collection.domain.MediaList
import com.codingpit.muviss.feature.collection.domain.MediaListItem
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** Test double for [ListsRepository]: [createList]/[renameList]/[deleteList] just record their calls and mutate [lists] so [observeLists] reflects them. */
internal class FakeListsRepository(initial: List<MediaList> = emptyList(), var failure: Throwable? = null) : ListsRepository {
    private val flow = MutableStateFlow(initial)
    val deleteCalls = mutableListOf<String>()

    /** Makes [createList] and [renameList] throw (#73). */
    var writeFailure: Throwable? = null

    override fun observeLists(): Flow<List<MediaList>> = failure?.let { kotlinx.coroutines.flow.flow { throw it } } ?: flow
    override fun observeListContents(listId: String): Flow<List<MediaListItem>> = error("not used")
    override fun observeListIdsContaining(mediaId: MediaId): Flow<Set<String>> = error("not used")

    override suspend fun createList(name: String): MediaList {
        writeFailure?.let { throw it }
        val list = MediaList(id = "id-${flow.value.size}", name = name, createdAtEpochMs = 0L, updatedAtEpochMs = 0L)
        flow.value = flow.value + list
        return list
    }

    override suspend fun renameList(listId: String, name: String) {
        writeFailure?.let { throw it }
        flow.value = flow.value.map { if (it.id == listId) it.copy(name = name) else it }
    }

    val restoreCalls = mutableListOf<Pair<String, Long>>()
    private val deleted = mutableMapOf<String, MediaList>()

    /** Makes [deleteList] and [restoreList] throw (#73). */
    var deleteFailure: Throwable? = null

    override suspend fun deleteList(listId: String): Long {
        deleteFailure?.let { throw it }
        deleteCalls += listId
        flow.value.firstOrNull { it.id == listId }?.let { deleted[listId] = it }
        flow.value = flow.value.filterNot { it.id == listId }
        return DELETED_AT
    }

    override suspend fun restoreList(listId: String, deletedAtEpochMs: Long) {
        deleteFailure?.let { throw it }
        restoreCalls += listId to deletedAtEpochMs
        deleted.remove(listId)?.let { flow.value = flow.value + it }
    }

    companion object {
        const val DELETED_AT = 42L
    }

    override suspend fun addEntry(listId: String, mediaId: MediaId) = error("not used")
    override suspend fun removeEntry(listId: String, mediaId: MediaId) = error("not used")
}
