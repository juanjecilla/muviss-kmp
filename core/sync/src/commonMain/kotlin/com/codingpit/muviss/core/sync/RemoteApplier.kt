package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.database.EpisodePlay as EpisodePlayRow

/**
 * Merges pulled rows into the local database (ADR 0020).
 *
 * Every page is applied in **one transaction**: the Library, the widgets and
 * every other `Flow` over these tables re-emit once per page instead of once
 * per row, and no half-applied page is ever visible — which matters because
 * some half-applied states (ticks pulled before the snapshot that covers them)
 * are ones the rest of the app throws on.
 *
 * ## Who wins
 *
 * A pulled row replaces a local one when the local row is **clean**, or when
 * the pulled row's `updatedAtEpochMs` is strictly newer than a local row with
 * unsent edits. Last-write-wins is a contest between two unsent-or-newer
 * edits; a clean local row is not one, it is a copy of something the server
 * already holds, so the server's current version is simply the truth. That
 * distinction is what lets the server clamp a fast device's timestamp without
 * stranding that device on a stamp nobody else will ever beat.
 *
 * ## User fields and snapshot fields
 *
 * `collectionEntry` mixes what the user said (favorite, rating, note, the
 * tombstone, the add date) with what the provider said (title, poster, episode
 * counts). A pulled row that wins takes the user fields only. The snapshot
 * fields it carries are only as fresh as whichever device last edited the row,
 * and would overwrite a newer snapshot taken here; they are used only when
 * there is no local row to keep.
 *
 * ## Reconciliation
 *
 * Merging `episodeProgress` and `episodePlay` independently can leave them
 * disagreeing, and merging `collectionEntry` and `episodeProgress`
 * independently can leave more episodes seen than aired. [reconcile] puts
 * both back in step for the titles a pull touched, and also merges
 * near-duplicate plays two devices produced by ticking the same episode
 * while unsynced (#87/#97, ADR 0013's amendment) — see [mergeDuplicatePlays].
 */
internal class RemoteApplier(private val database: MuvissDatabase, private val clock: AppClock) {

    /** Applies [page] in one transaction and returns the ids of the titles it touched. */
    suspend fun applyPage(page: SyncPage): Set<String> = database.transactionWithResult {
        val changes = page.changes
        changes.collectionEntries.forEach { applyCollectionEntry(it) }
        changes.episodeProgress.forEach { applyEpisodeProgress(it) }
        changes.mediaLists.forEach { applyMediaList(it) }
        changes.listEntries.forEach { applyListEntry(it) }
        changes.triageDecisions.forEach { applyTriageDecision(it) }
        changes.triageSnoozes.forEach { applyTriageSnooze(it) }
        changes.episodePlays.forEach { applyEpisodePlay(it) }
        changes.tasteProfileItems.forEach { applyTasteProfileItem(it) }

        val touched = buildSet {
            changes.collectionEntries.mapTo(this) { it.mediaId }
            changes.episodeProgress.mapTo(this) { it.mediaId }
            changes.episodePlays.mapTo(this) { it.mediaId }
        }
        // Inside the page's own transaction, so there is no moment at which the
        // ticks are in and the count that covers them is not.
        if (changes.episodeProgress.isNotEmpty() || changes.collectionEntries.isNotEmpty()) raiseAiredToSeen(touched)
        touched
    }

    /**
     * Runs after every table has been drained, over the titles any page
     * touched, and then [finish] — in the last transaction, so the cursors move
     * only once the reconciliation they rest on has committed. If the process
     * dies before then nothing has advanced, and the retry re-applies the same
     * rows to the same result.
     *
     * It cannot run per page: `episodeProgress` and `episodePlay` arrive in
     * different tables at different times, and reconciling after the first
     * would see ticks with no plays only because the plays had not arrived yet.
     */
    suspend fun reconcile(touched: Set<String>, finish: suspend () -> Unit) {
        val chunks = touched.chunked(SQL_ID_CHUNK).ifEmpty { listOf(emptyList()) }
        chunks.forEachIndexed { index, mediaIds ->
            database.transaction {
                if (mediaIds.isNotEmpty()) {
                    // An un-tick wins over a play that outlived it; then a stand-in gives way
                    // to the viewing it stood in for; then near-simultaneous duplicates
                    // collapse; then a tick with no play gets a stand-in.
                    database.episodePlayQueries.tombstonePlaysForUnseen(mediaIds)
                    database.episodePlayQueries.tombstoneStandInPlays(
                        updatedAtEpochMs = clock.nowEpochMs(),
                        mediaIds = mediaIds,
                        mergeWindowMs = MERGE_WINDOW_MS,
                    )
                    mergeDuplicatePlays(mediaIds)
                    database.episodePlayQueries.insertMissingPlaysForSeen(mediaIds)
                    database.collectionEntryQueries.raiseAiredToSeen(mediaIds)
                }
                if (index == chunks.lastIndex) finish()
            }
        }
    }

    /**
     * Merges near-simultaneous duplicate plays of the same episode from
     * different devices (#87/#97): two devices that each tick an episode
     * while unsynced write two live rows a few milliseconds apart — the id is
     * the derived `episodeId@watchedAtEpochMs` (ADR 0013), so the millisecond
     * difference is enough to keep both — and without this step
     * `rewatchCountsByMedia` (ADR 0012) counts the second arrival as a
     * rewatch and inflates the profile watch-streak.
     *
     * Not plain SQL: the clustering below needs a window function's "compare
     * to the previous row" shape, and ADR 0012 already ruled those out for
     * this table — `minSdk 24` ships SQLite 3.9, and window functions need
     * 3.25. So it reads the candidates and decides in Kotlin instead.
     *
     * Each episode's live plays are walked in `watchedAtEpochMs` order (ties
     * broken by `id`, the same tiebreak `rewatchCountsByMedia` uses), and each
     * is compared with the plays already *kept* within [MERGE_WINDOW_MS]
     * before it. Kept ones only, so the window does not chain past 5 minutes
     * one duplicate at a time. See [repeatsOneOf] for what is a duplicate.
     *
     * Both devices sort the same live rows the same way, so they tombstone
     * the same duplicates independently. Convergence comes from that
     * determinism, not from a race over whose stamp is newer — see
     * `tombstoneDuplicatePlay`'s KDoc in `EpisodePlay.sq`.
     */
    private suspend fun mergeDuplicatePlays(mediaIds: List<String>) {
        val live = database.episodePlayQueries.selectLiveForMediaIds(mediaIds).awaitAsList()
        val now = clock.nowEpochMs()
        live.groupBy { it.episodeId }.values.forEach { plays ->
            val sorted = plays.sortedWith(compareBy({ it.watchedAtEpochMs }, { it.id }))
            val kept = mutableListOf<EpisodePlayRow>()
            sorted.forEach { play ->
                if (play.repeatsOneOf(kept)) {
                    database.episodePlayQueries.tombstoneDuplicatePlay(id = play.id, updatedAtEpochMs = now)
                } else {
                    kept += play
                }
            }
        }
    }

    /**
     * Whether this play is the same viewing as one of [kept], the earlier plays that stay.
     *
     * A play marked `rewatch` never is, however close: the person said it was
     * another viewing (#1680). An unmarked one is, when an unmarked one is
     * near. Near a marked one only, it is another device's tick of that
     * rewatch, or the viewing the rewatch repeats, dated later because the
     * rewatch came from a slow clock. Two things say it is the second, and
     * keep it: nothing unmarked comes before it, or the rewatch carries the
     * later stamp (#1801). A rewatch is stamped after every viewing its device
     * held, so it was recorded with this one in view.
     */
    private fun EpisodePlayRow.repeatsOneOf(kept: List<EpisodePlayRow>): Boolean {
        val near = kept.filter { watchedAtEpochMs - it.watchedAtEpochMs <= MERGE_WINDOW_MS }
        return when {
            rewatch || near.isEmpty() -> false
            near.any { !it.rewatch } -> true
            kept.none { !it.rewatch } -> false
            else -> near.none { it.updatedAtEpochMs >= updatedAtEpochMs }
        }
    }

    private suspend fun raiseAiredToSeen(mediaIds: Set<String>) {
        mediaIds.chunked(SQL_ID_CHUNK).forEach { database.collectionEntryQueries.raiseAiredToSeen(it) }
    }

    private fun remoteWins(localUpdatedAt: Long, localIsDirty: Boolean, remoteUpdatedAt: Long): Boolean = !localIsDirty || remoteUpdatedAt > localUpdatedAt

    private suspend fun applyCollectionEntry(change: CollectionEntryChange) {
        val queries = database.collectionEntryQueries
        val local = queries.selectById(change.mediaId).awaitAsOneOrNull()
        when {
            local == null -> queries.upsert(
                mediaId = change.mediaId,
                mediaType = change.mediaType,
                title = change.title,
                posterUrl = change.posterUrl,
                releaseYear = change.releaseYear?.toLong(),
                productionStatus = change.productionStatus,
                totalEpisodes = change.totalEpisodes.toLong(),
                airedEpisodes = change.airedEpisodes.toLong(),
                favorite = change.favorite,
                genres = change.genres,
                runtimeMinutes = change.runtimeMinutes?.toLong(),
                addedAtEpochMs = change.addedAtEpochMs,
                updatedAtEpochMs = change.updatedAtEpochMs,
                isDirty = false,
                deleted = change.deleted,
                // A per-device notification preference, not user library data — never overwritten by a remote row (see `SyncChangeSet.CollectionEntryChange`'s KDoc).
                notificationsMuted = false,
                rating = change.rating?.toLong(),
                note = change.note,
                revisitWillingness = change.revisitWillingness,
                coWatchPinned = change.coWatchPinned,
            )

            remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs) -> queries.applyRemoteUserFields(
                favorite = change.favorite,
                rating = change.rating?.toLong(),
                note = change.note,
                revisitWillingness = change.revisitWillingness,
                coWatchPinned = change.coWatchPinned,
                deleted = change.deleted,
                addedAtEpochMs = change.addedAtEpochMs,
                updatedAtEpochMs = change.updatedAtEpochMs,
                mediaId = change.mediaId,
            )
        }
    }

    private suspend fun applyEpisodeProgress(change: EpisodeProgressChange) {
        val local = database.episodeProgressQueries.selectByEpisodeId(change.episodeId).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        // A tick this device already sent, back with an earlier stamp: the server capped it, because this clock is fast.
        val stillSeen = local?.seen == true && change.seen
        if (stillSeen && change.updatedAtEpochMs < local.updatedAtEpochMs) {
            database.episodePlayQueries.carryCappedStamp(
                cappedStamp = change.updatedAtEpochMs,
                episodeId = change.episodeId,
                heldStamp = local.updatedAtEpochMs,
            )
        }
        database.episodeProgressQueries.upsert(
            episodeId = change.episodeId,
            mediaId = change.mediaId,
            seasonNumber = change.seasonNumber.toLong(),
            episodeNumber = change.episodeNumber.toLong(),
            seen = change.seen,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
        )
    }

    private suspend fun applyMediaList(change: MediaListChange) {
        val local = database.mediaListQueries.selectListById(change.id).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        database.mediaListQueries.upsertList(
            id = change.id,
            name = change.name,
            createdAtEpochMs = change.createdAtEpochMs,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
            deleted = change.deleted,
        )
    }

    private suspend fun applyListEntry(change: ListEntryChange) {
        val local = database.mediaListQueries.selectEntry(change.listId, change.mediaId).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        database.mediaListQueries.upsertEntry(
            listId = change.listId,
            mediaId = change.mediaId,
            addedAtEpochMs = change.addedAtEpochMs,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
            deleted = change.deleted,
        )
    }

    private suspend fun applyTriageDecision(change: TriageDecisionChange) {
        val local = database.triageDecisionQueries.selectById(change.mediaId).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        database.triageDecisionQueries.upsert(
            mediaId = change.mediaId,
            mediaType = change.mediaType,
            verdict = change.verdict,
            title = change.title,
            posterUrl = change.posterUrl,
            decidedAtEpochMs = change.decidedAtEpochMs,
            resolved = change.resolved,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
            deleted = change.deleted,
            createdEntry = change.createdEntry,
            entryAddedAtEpochMs = change.entryAddedAtEpochMs,
            tickedEpisodeIds = change.tickedEpisodeIds,
        )
    }

    private suspend fun applyTriageSnooze(change: TriageSnoozeChange) {
        val local = database.triageSnoozeQueries.selectById(change.mediaId).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        database.triageSnoozeQueries.upsert(
            mediaId = change.mediaId,
            mediaType = change.mediaType,
            title = change.title,
            year = change.year,
            posterUrl = change.posterUrl,
            overview = change.overview,
            snoozedAtEpochMs = change.snoozedAtEpochMs,
            dueAtEpochDay = change.dueAtEpochDay,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
            deleted = change.deleted,
        )
    }

    private suspend fun applyTasteProfileItem(change: TasteProfileItemChange) {
        val local = database.tasteProfileQueries.selectById(change.id).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        database.tasteProfileQueries.upsert(
            id = change.id,
            kind = change.kind,
            itemValue = change.value,
            label = change.label,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
            deleted = change.deleted,
        )
    }

    private suspend fun applyEpisodePlay(change: EpisodePlayChange) {
        val local = database.episodePlayQueries.selectById(change.id).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        if (local != null && change.onlyRestamps(local)) return
        database.episodePlayQueries.upsert(
            id = change.id,
            episodeId = change.episodeId,
            mediaId = change.mediaId,
            watchedAtEpochMs = change.watchedAtEpochMs,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
            deleted = change.deleted,
            // Only ever set: a device that rebuilt this row from the tick alone does not know, and must not say no.
            rewatch = change.rewatch || local?.rewatch == true,
        )
    }

    /**
     * Whether this is a viewing already held, unchanged except for a later stamp. The earlier stamp is then kept: it can
     * be the one its tick was capped to (`carryCappedStamp`), which a stand-in that has not arrived yet is dated at.
     * Only while this device's clock is past the later stamp, so that a later edit here still wins on the server.
     */
    private fun EpisodePlayChange.onlyRestamps(local: EpisodePlayRow): Boolean = !local.isDirty &&
        local.updatedAtEpochMs < updatedAtEpochMs &&
        updatedAtEpochMs < clock.nowEpochMs() &&
        local.deleted == deleted &&
        (local.rewatch || !rewatch)

    private companion object {
        /** How close two devices' plays of the same episode have to land to be treated as one viewing — see [mergeDuplicatePlays]. */
        const val MERGE_WINDOW_MS = 5 * 60 * 1000L
    }
}
