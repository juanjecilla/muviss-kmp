package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import com.codingpit.muviss.core.database.MuvissDatabase

/**
 * Merges the titles a device and the account it is joining both hold (#1677,
 * ADR 0009's amendment). Runs once per join, before the device's first push.
 *
 * Everywhere else a row is decided whole, by last-write-wins. That is right
 * between two devices of one account, where an empty rating next to a filled one
 * means somebody cleared it. Between a library and an account that have never
 * met, it means nobody has set it yet, and the later row would erase the other
 * side's rating only because the title was added later.
 *
 * So here an empty value never beats a filled one, on either side. A value both
 * sides set is still the later row's, and so are the tombstone and the add date,
 * so a fill cannot bring back a removed title.
 *
 * What it cannot tell apart is a value cleared *before* joining from one never
 * set: neither is recorded, and both are filled.
 */
internal class AccountJoinMerge(private val database: MuvissDatabase) {

    suspend fun hasLocalRows(): Boolean = database.collectionEntryQueries.selectAllIncludingDeleted().awaitAsList().isNotEmpty()

    /** Merges [accountRows] into the local ones. The caller holds the transaction, so an edit made during the read is part of it. */
    suspend fun merge(accountRows: List<CollectionEntryChange>) {
        if (accountRows.isEmpty()) return
        val local = database.collectionEntryQueries.selectAllIncludingDeleted().awaitAsList().associateBy { it.mediaId }
        accountRows.forEach { account ->
            val device = local[account.mediaId]?.toChange() ?: return@forEach
            // The device wins a tie, as its push does: the server only discards a strictly older write.
            val (later, earlier) = if (account.updatedAtEpochMs > device.updatedAtEpochMs) account to device else device to account
            val merged = later.filledFrom(earlier)
            // Nothing to fill: the push and the pull that follow already settle on the later row.
            if (merged != later) write(merged)
        }
    }

    private suspend fun write(row: CollectionEntryChange) {
        database.collectionEntryQueries.applyJoinedUserFields(
            favorite = row.favorite,
            rating = row.rating?.toLong(),
            note = row.note,
            revisitWillingness = row.revisitWillingness,
            coWatchPinned = row.coWatchPinned,
            deleted = row.deleted,
            addedAtEpochMs = row.addedAtEpochMs,
            updatedAtEpochMs = row.updatedAtEpochMs,
            mediaId = row.mediaId,
        )
    }
}

/** This row, with each value nobody set in it taken from [other]. A revisit answer of "no" is an answer: only null is unset. */
private fun CollectionEntryChange.filledFrom(other: CollectionEntryChange): CollectionEntryChange = copy(
    favorite = favorite || other.favorite,
    rating = rating ?: other.rating,
    note = if (note.isNullOrBlank()) other.note ?: note else note,
    revisitWillingness = revisitWillingness ?: other.revisitWillingness,
    coWatchPinned = coWatchPinned || other.coWatchPinned,
)
