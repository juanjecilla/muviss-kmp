package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.flags.SnoozePeriod
import com.codingpit.muviss.core.common.flags.SnoozePlacement
import com.codingpit.muviss.core.common.flags.TriageControlScheme
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.database.PlayState
import com.codingpit.muviss.core.database.playFacts
import com.codingpit.muviss.core.database.playState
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
     * removal by the person is final and outside the set.
     *
     * A removal by the person also takes with it the unmarked plays recorded
     * within [MERGE_WINDOW_MS] of the viewing removed and no later than it was
     * removed: live ones, or the merge's tombstones, however late they arrived
     * here. They become inferred removals and leave the set
     * (`PlayState.inferredRemovals`). The rule is pairwise against the
     * person's removals, never against an earlier inference or a cluster, so
     * a play that arrives later cannot change which ones it took, and an
     * inferred removal never has to be taken back (#1709 r5). A play recorded
     * after the removal is a new viewing, such as ticking an episode again a
     * minute after un-ticking it, and is left to the merge. A marked play is
     * never removed this way, and a marked removal removes nothing: near a
     * rewatch is the viewing it repeats, which removing the rewatch must not
     * take. Removing one viewing writes that viewing alone: the merge
     * tombstones folded into it follow here, on every device.
     *
     * "The removal" is when the person removed the viewing
     * (`removedAtEpochMs`, else the stamp), never when a later write moved the
     * stamp. An inferred removal that a marked copy reaches is a candidate
     * again, and the merge brings it back: the person recorded that rewatch on
     * another device, and never removed it.
     *
     * An episode whose plays are all merge tombstones still goes through the
     * merge, so the play it now keeps comes back. An unseen episode's merge
     * tombstones are already inferred removals (`tombstonePlaysForUnseen` runs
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
            val removed = PlayState.inferredRemovals(
                candidates = episodePlays.map { it.playFacts },
                removals = removals[episodeId].orEmpty().map { it.playFacts },
                windowMs = MERGE_WINDOW_MS,
            )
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

    private suspend fun isSeen(episodeId: String): Boolean = database.episodeProgressQueries.selectByEpisodeId(episodeId).awaitAsOneOrNull()?.seen == true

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
                // Only the provider is trusted to set the ids (#1975): the names cover the row until a refresh.
                genreIds = "",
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
     * The Display Preferences group as a pull delivers it (ADR 0036, #643). Writes the group's members and
     * its stamp, never a device switch.
     *
     * - A clean group takes the account's copy whole.
     * - A group stamped `0` (the `26.sqm` backfill) takes it whole too: `0` means older than anything on
     *   the account. A legacy restore writes `1`, never `0`, so it is kept as an unsent edit (#801).
     * - A dirty group whose unsent edits are older than the account's copy takes that copy whole and
     *   clean, as a pulled row replaces a local one that is clean or older (ADR 0020).
     * - A dirty group whose unsent edits are as new or newer is left as it is. It is merged with the
     *   account's copy only on its way out ([planDisplayPreferencesPush]), never in the row: a value
     *   borrowed from the account and stored in the dirty row would look like a choice this device made
     *   to every later cycle, and a retry after an interruption would push it over a newer one (#801).
     *
     * A value this build does not know is applied as its default, never stored (see [toGroup]).
     *
     * The account's region ends a seeded region's provenance even when it equals the seed (#1304), except when the
     * copy is this device's own group coming back (clean, same stamp): a push made with no account copy sent the seed
     * itself, and its echo vouches for nothing.
     */
    private suspend fun applyDisplayPreferences(change: DisplayPreferencesChange) {
        val queries = database.appSettingsQueries
        queries.ensureRow()
        val local = queries.selectSettings().awaitAsOneOrNull() ?: return
        // The stamp of unsent edits: null when the group is clean, never stamped, or stamped 0 (a backfill).
        val unsentStamp = local.displayPreferencesUpdatedAtEpochMs?.takeIf { local.displayPreferencesDirty && it != 0L }
        if (unsentStamp == null || change.updatedAtEpochMs > unsentStamp) {
            val echo = !local.displayPreferencesDirty && local.displayPreferencesUpdatedAtEpochMs == change.updatedAtEpochMs
            writeDisplayPreferences(change.toGroup(), stamp = change.updatedAtEpochMs, isDirty = false, regionSupplied = !echo)
        }
    }

    /**
     * What this cycle sends for the dirty group [read], given the account's copy [remote] (null when the
     * account has none), read just before the push (ADR 0036, #801). Null when nothing is to be sent.
     *
     * - No account copy: [read] as it is.
     * - An account copy newer than [read], or [read] stamped `0`: the copy is applied as a pull would apply
     *   it ([applyDisplayPreferences], whole and clean), and nothing is sent.
     * - Otherwise [read] merged with the copy: a member this device changed since the account last saw the group
     *   ([changedMembers]) keeps this device's value, every other member takes the account's, with [read]'s stamp.
     *   A member is never kept for differing from its first-run value alone: a device that missed the account's
     *   later change to it would send its stale copy back (#801). Computed here and written to the row only once
     *   the push has landed (`LocalChangeLog.markDisplayPreferencesPushed`).
     */
    suspend fun planDisplayPreferencesPush(read: DisplayPreferencesChange, changedMembers: Long, remote: DisplayPreferencesChange?): DisplayPreferencesChange? {
        if (remote == null) return read
        if (read.updatedAtEpochMs == 0L || remote.updatedAtEpochMs > read.updatedAtEpochMs) {
            // One transaction, as a page is applied: a setter cannot land between the read and the write.
            database.transaction { applyDisplayPreferences(remote) }
            return null
        }
        val account = remote.toGroup()

        fun <T> pick(member: Long, mine: T, theirs: T): T = if (changedMembers and member != 0L) mine else theirs
        return read.copy(
            theme = pick(DisplayPreferenceMembers.THEME, read.theme, account.theme),
            language = pick(DisplayPreferenceMembers.LANGUAGE, read.language, account.language),
            region = pick(DisplayPreferenceMembers.REGION, read.region, account.region),
            animationsEnabled = pick(DisplayPreferenceMembers.ANIMATIONS_ENABLED, read.animationsEnabled, account.animationsEnabled),
            triageDeckAnimations = pick(DisplayPreferenceMembers.TRIAGE_DECK_ANIMATIONS, read.triageDeckAnimations, account.triageDeckAnimations),
            tickAnimations = pick(DisplayPreferenceMembers.TICK_ANIMATIONS, read.tickAnimations, account.tickAnimations),
            triageControlScheme = pick(DisplayPreferenceMembers.TRIAGE_CONTROL_SCHEME, read.triageControlScheme, account.triageControlScheme),
            triageSnoozePeriod = pick(DisplayPreferenceMembers.TRIAGE_SNOOZE_PERIOD, read.triageSnoozePeriod, account.triageSnoozePeriod),
            triageSnoozePlacement = pick(DisplayPreferenceMembers.TRIAGE_SNOOZE_PLACEMENT, read.triageSnoozePlacement, account.triageSnoozePlacement),
            mutedGenresInSearch = pick(DisplayPreferenceMembers.MUTED_GENRES_IN_SEARCH, read.mutedGenresInSearch, account.mutedGenresInSearch),
        )
    }

    private suspend fun writeDisplayPreferences(group: DisplayPreferencesGroup, stamp: Long, isDirty: Boolean, regionSupplied: Boolean) {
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
            regionSupplied = regionSupplied,
        ).await()
    }

    /**
     * The Muted Genres marker (ADR 0036, #644, #813). It is a snapshot, not a set to merge, and the earliest choice
     * wins: the pulled marker replaces the local one only when it is the earlier choice, dirty or clean. A dirty
     * local marker that is earlier is kept, and is pushed, where the server keeps it for the same reason.
     *
     * A clean local marker that is strictly earlier than the account's is kept too, but marked dirty: the account
     * holds a later one only because a write under the previous last-write-wins rule replaced it, and nothing else
     * would ever send it back. An equal marker is not marked, which would loop.
     */
    private suspend fun applyMutedGenreChoice(change: MutedGenreChoiceChange) {
        val queries = database.mutedGenreChoiceQueries
        val local = queries.select().awaitAsOneOrNull()
        if (local != null && !MutedGenreChoiceOrder.isEarlier(change.updatedAtEpochMs, change.defaultsAtChoice, local.updatedAtEpochMs, local.defaultsAtChoice)) {
            val localIsEarlier = MutedGenreChoiceOrder.isEarlier(local.updatedAtEpochMs, local.defaultsAtChoice, change.updatedAtEpochMs, change.defaultsAtChoice)
            if (localIsEarlier && !local.isDirty) {
                queries.upsert(defaultsAtChoice = local.defaultsAtChoice, updatedAtEpochMs = local.updatedAtEpochMs, isDirty = true)
            }
            return
        }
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
     * [remoteWins], after the precedence the server enforces (#1709, `PlayState.dominates`): a removal by the person
     * beats a row the merge wrote, and an unmarked inferred removal an unmarked merge write, whichever stamp is newer.
     * So a pending local removal survives a pulled merge revival, and a removal the server kept over this device's own
     * pending revival is adopted now, even though its stamp is older. A clean row takes whatever the server holds. A
     * restore applies the same rule (`SqlDelightBackupRestorer.playWins`).
     */
    private fun episodePlayRemoteWins(local: EpisodePlayRow, change: EpisodePlayChange): Boolean {
        val incoming = PlayState(change.deleted, change.merged, change.rewatch, change.removedAtEpochMs)
        return when {
            !local.isDirty -> true
            local.playState.dominates(incoming) -> false
            incoming.dominates(local.playState) -> true
            else -> remoteWins(local.updatedAtEpochMs, local.isDirty, change.updatedAtEpochMs)
        }
    }

    private companion object {
        /** How close two devices' plays of the same episode have to land to be treated as one viewing — see [mergeDuplicatePlays]. */
        const val MERGE_WINDOW_MS = 5 * 60 * 1000L

        /** The merge's order: by time, ties broken by `id`, as `rewatchCountsByMedia` does. */
        val MERGE_ORDER = compareBy<EpisodePlayRow>({ it.watchedAtEpochMs }, { it.id })
    }
}
