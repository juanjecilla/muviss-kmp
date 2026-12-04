package com.codingpit.muviss.feature.collection.api

/** Whether a title is in the library, was removed from it, or was never added (see [CollectionApi.presence]). */
enum class LibraryState { SAVED, REMOVED, ABSENT }

/** [state], with the added-at stamp of the row when there is one. A removed row keeps its stamp. */
data class LibraryPresence(val state: LibraryState, val addedAtEpochMs: Long?)
