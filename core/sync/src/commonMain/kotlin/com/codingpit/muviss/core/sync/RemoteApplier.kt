package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.flags.SnoozePeriod
import com.codingpit.muviss.core.common.flags.SnoozePlacement
import com.codingpit.muviss.core.common.flags.TriageControlScheme
import com.codingpit.muviss.core.database.MuvissDatabase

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
        changes.displayPreferences.forEach { applyDisplayPreferences(it) }
        // The marker before its decisions, as the table order says; neither touches a title, so neither is in `touched`.
        changes.mutedGenreChoices.forEach { applyMutedGenreChoice(it) }
        changes.mutedGenres.forEach { applyMutedGenre(it) }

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
     * duplicate at a time. A genuine rewatch minutes or days later starts its
     * own anchor and is left alone; only the anchor of each cluster survives.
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
            var anchorTime = sorted.first().watchedAtEpochMs
            sorted.drop(1).forEach { play ->
                if (play.watchedAtEpochMs - anchorTime <= MERGE_WINDOW_MS) {
                    database.episodePlayQueries.tombstoneDuplicatePlay(id = play.id, updatedAtEpochMs = now)
                } else {
                    anchorTime = play.watchedAtEpochMs
                }
            }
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

    /**
     * The Display Preferences group (ADR 0036, #643). Writes the group's members and its stamp, never a
     * device switch.
     *
     * - A clean group takes the account's copy whole.
     * - A group stamped `0` (a backfill or a legacy restore) takes it whole too, and never merges:
     *   `0` means older than anything on the account.
     * - A dirty group whose unsent edits are older than the account's copy takes that copy whole and
     *   clean, as a pulled row replaces a local one that is clean or older (ADR 0020). A tie keeps local.
     * - A dirty group whose unsent edits are newer merges. A member still at its first-run value yields
     *   to the account's value; a member the person changed keeps this device's. The merged group keeps
     *   the local stamp and stays dirty, so it is pushed with it. Only a pulled copy newer than the last
     *   one applied reaches here: a pre-push read resumes from the cursor, and the main pull delivers
     *   nothing older. That is what makes the merge idempotent when the same copy is read twice in one cycle.
     *
     * A value this build does not know is applied as its default, never stored (see [toGroup]).
     */
    private suspend fun applyDisplayPreferences(change: DisplayPreferencesChange) {
        val queries = database.appSettingsQueries
        queries.ensureRow()
        val local = queries.selectSettings().awaitAsOneOrNull() ?: return
        // The stamp of unsent edits: null when the group is clean, never stamped, or stamped 0 (a backfill).
        val unsentStamp = local.displayPreferencesUpdatedAtEpochMs?.takeIf { local.displayPreferencesDirty && it != 0L }
        if (unsentStamp == null || change.updatedAtEpochMs > unsentStamp) {
            writeDisplayPreferences(change.toGroup(), stamp = change.updatedAtEpochMs, isDirty = false)
            return
        }
        val remote = change.toGroup()
        val merged = DisplayPreferencesGroup(
            theme = if (local.theme == DisplayPreferenceDefaults.THEME) remote.theme else local.theme,
            language = if (local.language == DisplayPreferenceDefaults.LANGUAGE) remote.language else local.language,
            region = if (local.region == DisplayPreferenceDefaults.REGION) remote.region else local.region,
            animationsEnabled = if (local.animationsEnabled == DisplayPreferenceDefaults.ANIMATIONS_ENABLED) remote.animationsEnabled else local.animationsEnabled,
            triageDeckAnimations = if (local.triageDeckAnimations == DisplayPreferenceDefaults.TRIAGE_DECK_ANIMATIONS) remote.triageDeckAnimations else local.triageDeckAnimations,
            tickAnimations = if (local.tickAnimations == DisplayPreferenceDefaults.TICK_ANIMATIONS) remote.tickAnimations else local.tickAnimations,
            triageControlScheme = if (local.triageControlScheme == DisplayPreferenceDefaults.TRIAGE_CONTROL_SCHEME) remote.triageControlScheme else local.triageControlScheme,
            triageSnoozePeriod = if (local.triageSnoozePeriod == DisplayPreferenceDefaults.TRIAGE_SNOOZE_PERIOD) remote.triageSnoozePeriod else local.triageSnoozePeriod,
            triageSnoozePlacement = if (local.triageSnoozePlacement == DisplayPreferenceDefaults.TRIAGE_SNOOZE_PLACEMENT) remote.triageSnoozePlacement else local.triageSnoozePlacement,
            mutedGenresInSearch = if (local.mutedGenresInSearch == DisplayPreferenceDefaults.MUTED_GENRES_IN_SEARCH) remote.mutedGenresInSearch else local.mutedGenresInSearch,
        )
        writeDisplayPreferences(merged, stamp = unsentStamp, isDirty = true)
    }

    private suspend fun writeDisplayPreferences(group: DisplayPreferencesGroup, stamp: Long, isDirty: Boolean) {
        database.appSettingsQueries.restoreDisplayPreferences(
            theme = group.theme,
            language = group.language,
            region = group.region,
            animationsEnabled = group.animationsEnabled,
            triageDeckAnimations = group.triageDeckAnimations,
            tickAnimations = group.tickAnimations,
            triageControlScheme = group.triageControlScheme,
            triageSnoozePeriod = group.triageSnoozePeriod,
            triageSnoozePlacement = group.triageSnoozePlacement,
            mutedGenresInSearch = group.mutedGenresInSearch,
            stampEpochMs = stamp,
            isDirty = isDirty,
        )
    }

    /**
     * The Muted Genres marker (ADR 0036, #644). It is a snapshot, not a set to merge, so the plain rule applies: a
     * clean local marker takes the account's, and a dirty one is kept unless the account's stamp is newer.
     */
    private suspend fun applyMutedGenreChoice(change: MutedGenreChoiceChange) {
        val queries = database.mutedGenreChoiceQueries
        val local = queries.select().awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        queries.upsert(defaultsAtChoice = change.defaultsAtChoice, updatedAtEpochMs = change.updatedAtEpochMs, isDirty = false)
    }

    /** One Muted Genres decision, last-write-wins per genre like every other row. A tombstone arrives as a tombstone. */
    private suspend fun applyMutedGenre(change: MutedGenreChange) {
        val local = database.mutedGenreQueries.selectOne(change.mediaType, change.genreId).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        database.mutedGenreQueries.upsert(
            mediaType = change.mediaType,
            genreId = change.genreId,
            name = change.name,
            deleted = change.deleted,
            isDirty = false,
            updatedAtEpochMs = change.updatedAtEpochMs,
        )
    }

    /**
     * A value this build does not recognise (written by a newer build, or by a client that skipped the
     * app) becomes the first-run default, as the reading side already does for these enums
     * (`TriageControlScheme.fromStored` and friends; `AppTheme` falls back to SYSTEM). `language` and
     * `region` are free text, not enumerations, so they are taken as sent.
     */
    private fun DisplayPreferencesChange.toGroup() = DisplayPreferencesGroup(
        theme = theme.takeIf { it in DisplayPreferenceDefaults.THEMES } ?: DisplayPreferenceDefaults.THEME,
        language = language,
        region = region,
        animationsEnabled = animationsEnabled,
        triageDeckAnimations = triageDeckAnimations,
        tickAnimations = tickAnimations,
        triageControlScheme = TriageControlScheme.fromStored(triageControlScheme).name,
        triageSnoozePeriod = SnoozePeriod.fromStored(triageSnoozePeriod).name,
        triageSnoozePlacement = SnoozePlacement.fromStored(triageSnoozePlacement).name,
        mutedGenresInSearch = mutedGenresInSearch,
    )

    private suspend fun applyEpisodePlay(change: EpisodePlayChange) {
        val local = database.episodePlayQueries.selectById(change.id).awaitAsOneOrNull()
        if (local != null && !remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)) return
        database.episodePlayQueries.upsert(
            id = change.id,
            episodeId = change.episodeId,
            mediaId = change.mediaId,
            watchedAtEpochMs = change.watchedAtEpochMs,
            updatedAtEpochMs = change.updatedAtEpochMs,
            isDirty = false,
            deleted = change.deleted,
        )
    }

    private companion object {
        /** How close two devices' plays of the same episode have to land to be treated as one viewing — see [mergeDuplicatePlays]. */
        const val MERGE_WINDOW_MS = 5 * 60 * 1000L
    }
}
