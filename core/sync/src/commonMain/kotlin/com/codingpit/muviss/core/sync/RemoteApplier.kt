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
                    // An un-tick wins over a play that outlived it; then near-simultaneous
                    // duplicates collapse; then a tick with no play gets one.
                    database.episodePlayQueries.tombstonePlaysForUnseen(mediaIds)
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
     * For each episode among [mediaIds]'s live plays, sorted by
     * `watchedAtEpochMs` (ties broken by `id`, the same tiebreak
     * `rewatchCountsByMedia` uses), a play starts a new anchor unless it
     * lands within [MERGE_WINDOW_MS] of the *current* anchor — not the
     * previous play — so the window does not chain past 5 minutes one
     * duplicate at a time. A genuine rewatch days later starts its own anchor
     * and is left alone; only the anchor of each cluster survives. A play
     * marked `rewatch` always starts its own anchor, however close it is to
     * the one before: the person said it was another viewing (#1680).
     *
     * The earliest unmarked play is never merged away either. A marked play
     * repeats an earlier viewing, so one that sorts first was dated by a slow
     * clock, and the first unmarked play after it is the viewing it repeats.
     *
     * The plays decided over are every one the person has not removed: the
     * live ones and the merge's own earlier tombstones (`merged`, #1709). A
     * merge tombstone is provisional, so a play folded into an anchor that a
     * later arrival displaced comes back when it no longer falls in a window,
     * and one the merge would now keep is revived. The answer therefore
     * depends on which plays exist, never on the order they arrived in. A
     * removal by the person is final and outside the set, and it makes the
     * episode's merge tombstones final too (`finalizeMergedForEpisode`).
     *
     * That only reaches the tombstones the removing device already had. So the
     * person's removals also take part in the clustering, and a cluster that
     * holds one is the viewing the person removed: its other unmarked plays
     * recorded no later than the removal (live, or the merge's tombstones,
     * however late they arrived here) become inferred removals, and do not
     * take part in the merge after it. A play recorded after the removal is
     * a new viewing, such as ticking an episode again a minute after
     * un-ticking it, and is left to the merge. A marked play is never removed
     * this way (#1709).
     *
     * "The removal" is when the person removed the viewing
     * (`removedAtEpochMs`, else the stamp), never when a later write moved the
     * stamp: an inferred removal keeps the time of the one it was inferred
     * from, so a later regrouping that makes it an anchor of its own still
     * compares with the person's removal. An inferred removal that a marked
     * copy reaches is a candidate again, and the merge brings it back: the
     * person recorded that rewatch on another device, and never removed it.
     *
     * An episode whose plays are all merge tombstones still goes through the
     * merge, so the play it now keeps comes back. An un-tick has already made
     * an unseen episode's tombstones final (`tombstonePlaysForUnseen` runs
     * first), and an episode with no tick row is left alone.
     *
     * Both devices sort the same rows the same way, so they reach the same
     * answer independently. Convergence comes from that determinism, not from
     * a race over whose stamp is newer — see `tombstoneDuplicatePlay`'s KDoc
     * in `EpisodePlay.sq`.
     */
    private suspend fun mergeDuplicatePlays(mediaIds: List<String>) {
        val candidates = database.episodePlayQueries.selectMergeCandidatesForMediaIds(mediaIds).awaitAsList()
        val removals = database.episodePlayQueries.selectPersonRemovalsForMediaIds(mediaIds).awaitAsList().groupBy { it.episodeId }
        val now = clock.nowEpochMs()
        candidates.groupBy { it.episodeId }.forEach { (episodeId, episodePlays) ->
            val removed = removedWithPersonRemoval(episodePlays, removals[episodeId].orEmpty())
            removed.forEach { (id, removedAt) ->
                database.episodePlayQueries.finalizeRemovedPlay(removedAtEpochMs = removedAt, updatedAtEpochMs = now, id = id)
            }
            val plays = episodePlays.filter { it.id !in removed }
            // Only merge tombstones left: the merge still decides which one it keeps, on an episode that is seen.
            if (plays.isEmpty() || (plays.all { it.deleted } && !isSeen(episodeId))) return@forEach
            val kept = keptPlays(plays.sortedWith(MERGE_ORDER))
            plays.forEach { play ->
                when {
                    play.id in kept && play.deleted -> database.episodePlayQueries.reviveMergedPlay(updatedAtEpochMs = now, id = play.id)
                    play.id !in kept && !play.deleted -> database.episodePlayQueries.tombstoneDuplicatePlay(id = play.id, updatedAtEpochMs = now)
                }
            }
        }
    }

    /**
     * The plays among [candidates] (one episode's) that belong to a viewing the person removed, by id, each with the
     * time of that removal: unmarked plays in the same cluster as one of [removals], recorded no later than the earliest
     * of them was removed. See [mergeDuplicatePlays].
     */
    private fun removedWithPersonRemoval(candidates: List<EpisodePlayRow>, removals: List<EpisodePlayRow>): Map<String, Long> {
        if (removals.isEmpty()) return emptyMap()
        val anchors = anchorsOf((candidates + removals).sortedWith(MERGE_ORDER))
        // When the person removed it, not the stamp: a restore, the server or this step may have moved that since.
        val removedAt = removals.groupBy { anchors.getValue(it.id) }.mapValues { (_, rows) -> rows.minOf { it.removalTime() } }
        return candidates.mapNotNull { play ->
            removedAt[anchors.getValue(play.id)]?.takeIf { !play.rewatch && play.watchedAtEpochMs <= it }?.let { play.id to it }
        }.toMap()
    }

    private suspend fun isSeen(episodeId: String): Boolean = database.episodeProgressQueries.selectByEpisodeId(episodeId).awaitAsOneOrNull()?.seen == true

    private fun EpisodePlayRow.removalTime(): Long = removedAtEpochMs ?: updatedAtEpochMs

    /** The ids of [sorted] (one episode's plays, in merge order) that survive the merge; see [mergeDuplicatePlays]. */
    private fun keptPlays(sorted: List<EpisodePlayRow>): Set<String> = anchorsOf(sorted).filter { (id, anchor) -> id == anchor }.keys

    /** Each of [sorted]'s ids (one episode's plays, in merge order) to the id of the anchor of its cluster. */
    private fun anchorsOf(sorted: List<EpisodePlayRow>): Map<String, String> {
        val anchors = mutableMapOf<String, String>()
        var anchor = sorted.first()
        var unmarkedKept = !anchor.rewatch
        sorted.forEach { play ->
            if (play.rewatch || !unmarkedKept || play.watchedAtEpochMs - anchor.watchedAtEpochMs > MERGE_WINDOW_MS) {
                anchor = play
                unmarkedKept = unmarkedKept || !play.rewatch
            }
            anchors[play.id] = anchor.id
        }
        return anchors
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
                genreIds = change.genreIds,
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
        if (local != null && !episodePlayRemoteWins(local, change)) {
            // The mark still lands (#1680): left off, the merge after this pull could tombstone the rewatch it names.
            if (change.rewatch && !local.rewatch) database.episodePlayQueries.markRewatch(change.id)
            return
        }
        // Only ever set: a device that rebuilt this row from the tick alone does not know, and must not say no. A mark
        // only this device has (a restore's) is one the server has never seen, so the row stays queued to send it.
        val localOnlyMark = local?.rewatch == true && !change.rewatch
        database.episodePlayQueries.upsertFromElsewhere(
            id = change.id,
            episodeId = change.episodeId,
            mediaId = change.mediaId,
            watchedAtEpochMs = change.watchedAtEpochMs,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = localOnlyMark,
            deleted = change.deleted,
            rewatch = change.rewatch || localOnlyMark,
            merged = change.merged,
            removedAtEpochMs = change.removedAtEpochMs,
        )
    }

    /**
     * [remoteWins], after the precedence the server enforces (#1709): a removal by the person beats a row the merge
     * wrote, whichever stamp is newer. So a pending local removal survives a pulled merge revival (a sent one is on the
     * server already, which then holds no merge write over it), and a removal the server kept over this device's own
     * revival is adopted even though its stamp is older. An unmarked inferred removal outranks the merge the same way,
     * and a marked write does not lose to one. A restore applies the same precedence
     * (`SqlDelightBackupRestorer.playWins`).
     */
    private fun episodePlayRemoteWins(local: EpisodePlayRow, change: EpisodePlayChange): Boolean = when {
        local.isDirty && local.deleted && !local.merged && change.merged -> false
        local.isDirty && local.isInferredRemoval() && change.merged && !change.rewatch -> false
        change.deleted && !change.merged && local.merged -> true
        else -> remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)
    }

    private fun EpisodePlayRow.isInferredRemoval(): Boolean = deleted && merged && removedAtEpochMs != null && !rewatch

    private companion object {
        /** How close two devices' plays of the same episode have to land to be treated as one viewing — see [mergeDuplicatePlays]. */
        const val MERGE_WINDOW_MS = 5 * 60 * 1000L

        /** The merge's order: by time, ties broken by `id`, as `rewatchCountsByMedia` does. */
        val MERGE_ORDER = compareBy<EpisodePlayRow>({ it.watchedAtEpochMs }, { it.id })
    }
}
