package com.codingpit.muviss.feature.collection.domain

import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.flow.Flow

/**
 * Domain-owned contract for the saved library. The implementation lives in
 * the data layer over SQLDelight (`CollectionEntry.sq`).
 */
interface CollectionRepository {
    /** All non-deleted entries, newest-saved first; recomputed whenever the table changes. */
    fun observeAll(): Flow<List<CollectionEntry>>

    /** The entry for [mediaId], or null while it is not saved (or has been removed). */
    fun observeEntry(mediaId: MediaId): Flow<CollectionEntry?>

    /**
     * "Add to library": saves the denormalized snapshot for [details] as a user
     * action. Merges into any existing row — re-saving a removed title
     * un-deletes it and keeps its favorite flag, rating, note, revisit answer and
     * co-watch pin, but takes a new add date (a new stamp, #902) and rebuilds the
     * Snapshot counts from [details], floored at the ticked episodes. A title that
     * is already in the library is left as it was apart from a snapshot refresh,
     * since saving it again says nothing new.
     *
     * A new or revived entry is a synced write. To keep a saved title's
     * provider data current, use [refreshSnapshot].
     */
    suspend fun upsertSnapshot(details: MediaDetails)

    /**
     * Undoes a [remove]: brings the row back with everything it had (favorite, rating, note, add date, the
     * stored Snapshot). A no-op for a title that is not removed. Defaulted so the fakes that never exercise
     * it keep compiling; the SQLDelight repository overrides it.
     */
    suspend fun restore(mediaId: MediaId) = Unit

    /**
     * Soft-deletes the row only while it is the entry added at [addedAtEpochMs] and live (#1213), in one statement.
     * Returns `true` when the row's stamp matched [addedAtEpochMs] when it was read, on every driver. That is not proof
     * this call removed the row: a concurrent remove and re-add between the read and the UPDATE gives the entry a new
     * stamp, so the UPDATE leaves it and the answer is still `true`. A re-add that gets the same stamp (same millisecond,
     * or a clock stepped back) is indistinguishable and is removed (ADR 0037, #1405). Defaulted so fakes that never
     * exercise it fail loudly.
     */
    suspend fun removeIfAddedAt(mediaId: MediaId, addedAtEpochMs: Long): Boolean = throw UnsupportedOperationException("removeIfAddedAt")

    /**
     * Brings a saved title's provider data (poster, title, episode counts,
     * production status...) up to date — and nothing else. **Not a synced
     * write**: it does not bump the row's timestamp, mark it dirty or touch a
     * user field, and it does nothing to a title that is not currently in the
     * library, so a device that merely looked at a title can neither beat
     * another device's newer edit nor un-delete something removed elsewhere.
     * Episode counts are floored at what has already been ticked.
     */
    suspend fun refreshSnapshot(details: MediaDetails)

    /**
     * [details] with its [MediaDetails.unavailableSeasons] filled from the stored episode catalog, where it has them
     * (#1781, ADR 0015). Defaulted for the fakes, which store no catalog.
     */
    suspend fun withCachedSeasons(details: MediaDetails): MediaDetails = details

    /**
     * [refreshSnapshot], returning the details it counted: [withCachedSeasons] applied once, in the same read that
     * decides the stored counts. A caller that diffs against what was stored must use these, not a second
     * [withCachedSeasons] call, because a catalog write between two reads can change the seasons the diff sees (the
     * details then disagree with the counts stored, and a new episode goes unreported). Defaulted for the fakes, which
     * store no catalog and so have nothing to fill.
     */
    suspend fun refreshSnapshotCounted(details: MediaDetails): MediaDetails = withCachedSeasons(details).also { refreshSnapshot(it) }

    /** Soft-deletes the entry (the row is kept for a future sync change-log). */
    suspend fun remove(mediaId: MediaId)

    /**
     * What the library holds for [mediaId] right now, as a single read that suspends without a Flow, so it may run
     * inside a database transaction (ADR 0010, #1076). Defaulted so fakes that never need it fail loudly.
     */
    suspend fun presence(mediaId: MediaId): Presence = throw UnsupportedOperationException("presence")

    /** The snapshot of a soft-deleted entry for [mediaId] (#1256), or null when no removed row exists. One-shot, like [presence]. */
    suspend fun removedDetails(mediaId: MediaId): MediaDetails? = null

    suspend fun setFavorite(mediaId: MediaId, favorite: Boolean)

    /** Per-show opt-out from EPIC 5's new-episode notifications, independent of the global toggle (see [CollectionEntry.notificationsMuted]). */
    suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean)

    /** Sets or clears (via null) the personal 1-10 rating (EPIC 15). Range validation lives in [SetRatingUseCase], not here. */
    suspend fun setRating(mediaId: MediaId, rating: Int?)

    /** Sets or clears (via null) the personal free-text note (EPIC 15). */
    suspend fun setNote(mediaId: MediaId, note: String?)

    /** EPIC 41 (ADR 0022). Null clears the answer back to "never asked". */
    suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?)

    suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean)
}

/** Whether the library holds a live entry, a removed one (its row is kept for undo and sync), or nothing. */
enum class MembershipState { SAVED, REMOVED, ABSENT }

/** [state], with the added-at stamp of the row when there is one (a removed row keeps its stamp). */
data class Presence(val state: MembershipState, val addedAtEpochMs: Long?)
