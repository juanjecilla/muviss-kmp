package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.database.SelectDisplayPreferencesIfDirty
import com.codingpit.muviss.core.database.CollectionEntry as CollectionEntryRow
import com.codingpit.muviss.core.database.EpisodePlay as EpisodePlayRow
import com.codingpit.muviss.core.database.EpisodeProgress as EpisodeProgressRow
import com.codingpit.muviss.core.database.ListEntry as ListEntryRow
import com.codingpit.muviss.core.database.MediaList as MediaListRow
import com.codingpit.muviss.core.database.MutedGenre as MutedGenreRow
import com.codingpit.muviss.core.database.MutedGenreChoice as MutedGenreChoiceRow
import com.codingpit.muviss.core.database.TasteProfile as TasteProfileRow
import com.codingpit.muviss.core.database.TriageDecision as TriageDecisionRow
import com.codingpit.muviss.core.database.TriageSnooze as TriageSnoozeRow

private const val FULL_PULL_KEY = "_lastFullPullAt"

/**
 * The local half of the change-log: reading what is dirty, marking it sent,
 * and the bulk operations (everything back on the log, everything gone) that
 * account handling and "resync everything" are made of.
 *
 * Split from [SyncEngine] because none of it involves the network or a policy
 * decision — it is what the database says, in the shape the backend takes.
 */
internal class LocalChangeLog(private val database: MuvissDatabase) {

    /**
     * Sends every dirty row through [push], one table at a time in
     * [SyncTable] order and at most [PUSH_CHUNK_ROWS] rows per call, and
     * returns how many rows it sent.
     *
     * A chunk is marked clean only after its own push succeeded, and only if
     * the row is still the version that was sent: see `clearDirty` in the
     * `.sq` files. So a failure at chunk seven leaves chunks one to six
     * cleared, and an edit made while a chunk was in flight stays dirty.
     *
     * The Display Preferences group is the exception: it is not read here. It is sent only by
     * [pushDisplayPreferences], as the version the engine read and merged with the account's copy before
     * this push (ADR 0036). A group that became dirty after that read waits for the next cycle, so no
     * group reaches the account without having been reconciled with it first.
     *
     * The Muted Genres marker is sent only as the version the engine read before the push, stamped
     * [mutedGenreChoiceStamp] (null: none was dirty then). A marker written after that read has not been
     * through it, so it stays dirty for the next cycle (#644). The server keeps the earliest choice (#813), so a
     * later marker sent here is discarded there and the pull brings the account's back.
     */
    suspend fun pushDirty(mutedGenreChoiceStamp: Long?, push: suspend (SyncChangeSet) -> Result<Unit>): Int = SyncTable.entries.sumOf { table -> pushTable(table, mutedGenreChoiceStamp, push) }

    private suspend fun pushTable(table: SyncTable, mutedGenreChoiceStamp: Long?, push: suspend (SyncChangeSet) -> Result<Unit>): Int = when (table) {
        SyncTable.COLLECTION_ENTRY -> send(
            rows = database.collectionEntryQueries.selectDirty().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(collectionEntries = it) },
            push = push,
        ) { chunk -> chunk.forEach { database.collectionEntryQueries.clearDirty(it.mediaId, it.updatedAtEpochMs) } }

        SyncTable.EPISODE_PROGRESS -> send(
            rows = database.episodeProgressQueries.selectDirty().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(episodeProgress = it) },
            push = push,
        ) { chunk -> chunk.forEach { database.episodeProgressQueries.clearDirty(it.episodeId, it.updatedAtEpochMs) } }

        SyncTable.MEDIA_LIST -> send(
            rows = database.mediaListQueries.selectDirtyLists().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(mediaLists = it) },
            push = push,
        ) { chunk -> chunk.forEach { database.mediaListQueries.clearDirtyList(it.id, it.updatedAtEpochMs) } }

        SyncTable.LIST_ENTRY -> send(
            rows = database.mediaListQueries.selectDirtyEntries().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(listEntries = it) },
            push = push,
        ) { chunk -> chunk.forEach { database.mediaListQueries.clearDirtyEntry(it.listId, it.mediaId, it.updatedAtEpochMs) } }

        SyncTable.TRIAGE_DECISION -> send(
            rows = database.triageDecisionQueries.selectDirty().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(triageDecisions = it) },
            push = push,
        ) { chunk -> chunk.forEach { database.triageDecisionQueries.clearDirty(it.mediaId, it.updatedAtEpochMs) } }

        SyncTable.TRIAGE_SNOOZE -> send(
            rows = database.triageSnoozeQueries.selectDirty().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(triageSnoozes = it) },
            push = push,
        ) { chunk -> chunk.forEach { database.triageSnoozeQueries.clearDirty(it.mediaId, it.updatedAtEpochMs) } }

        SyncTable.EPISODE_PLAY -> send(
            rows = database.episodePlayQueries.selectDirty().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(episodePlays = it) },
            push = push,
        ) { chunk ->
            chunk.forEach { database.episodePlayQueries.clearDirty(it.id, it.updatedAtEpochMs, it.rewatch, it.deleted, it.merged, it.removedAtEpochMs) }
        }

        SyncTable.TASTE_PROFILE -> send(
            rows = database.tasteProfileQueries.selectDirty().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(tasteProfileItems = it) },
            push = push,
        ) { chunk -> chunk.forEach { database.tasteProfileQueries.clearDirty(it.id, it.updatedAtEpochMs) } }

        // Sent apart, conditionally: see pushDisplayPreferences.
        SyncTable.DISPLAY_PREFERENCES -> 0

        // The marker goes before its decisions, as the table order says, and only as the version the pre-push read
        // saw (see pushDirty). A deferred marker's decisions still go now: each is its own row, the server has no
        // key between the two tables, and a decision means the same under any marker.
        SyncTable.MUTED_GENRE_CHOICE -> send(
            rows = database.mutedGenreChoiceQueries.selectDirty().awaitAsList()
                .filter { mutedGenreChoiceStamp != null && it.updatedAtEpochMs == mutedGenreChoiceStamp }
                .map { it.toChange() },
            wrap = { SyncChangeSet(mutedGenreChoices = it) },
            push = push,
            deferWhenMissing = true,
        ) { chunk -> chunk.forEach { database.mutedGenreChoiceQueries.clearDirty(it.updatedAtEpochMs, it.defaultsAtChoice) } }

        SyncTable.MUTED_GENRE -> send(
            rows = database.mutedGenreQueries.selectDirty().awaitAsList().map { it.toChange() },
            wrap = { SyncChangeSet(mutedGenres = it) },
            push = push,
            deferWhenMissing = true,
        ) { chunk -> chunk.forEach { database.mutedGenreQueries.clearDirty(it.mediaType, it.genreId, it.updatedAtEpochMs) } }
    }

    /**
     * The stamp of a dirty Muted Genres marker, or null when it has nothing to send. The engine reads it before
     * the push to decide whether the account's marker must be pulled first (ADR 0036, #644). The Display
     * Preferences group has its own read, [dirtyDisplayPreferences].
     */
    suspend fun dirtyMutedGenreChoiceStamp(): Long? = database.mutedGenreChoiceQueries.selectDirty().awaitAsOneOrNull()?.updatedAtEpochMs

    /**
     * Sends [sent] through [push], a write made only over the account copy it was merged with
     * ([SyncBackend.pushDisplayPreferencesAs]), and marks the group pushed when it lands. False when the
     * account's copy had moved: nothing was written, and the group stays dirty for the next cycle's read.
     */
    suspend fun pushDisplayPreferences(sent: DisplayPreferencesPush, push: suspend (DisplayPreferencesPush) -> Result<Boolean>): Boolean {
        // Before the send, added to the stamps already sent: an upload of the seed stays this device's even when its
        // acknowledgement is lost, and a send that fails never replaces the record of one that landed (#1304).
        if (!sent.regionFromAccount) {
            database.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = sent.read.updatedAtEpochMs, region = sent.payload.region).await()
        }
        if (!push(sent).getOrThrow()) return false
        database.transaction {
            markDisplayPreferencesPushed(sent)
            // An edit during the upload refuses the ack above; the account still has every member sent, so only
            // the marks made since the read stay (#801).
            database.appSettingsQueries.retireAcknowledgedDisplayPreferencesMembers()
        }
        return true
    }

    /**
     * The dirty Display Preferences group as this device holds it, or null when there is nothing to send.
     * The engine reads it before the cycle's push and reconciles it with the account's copy (ADR 0036).
     */
    suspend fun dirtyDisplayPreferences(): DirtyDisplayPreferences? {
        // First, so a member marked from here on counts as an edit made after this read (see
        // `retireAcknowledgedDisplayPreferencesMembers`).
        database.appSettingsQueries.resetDisplayPreferencesMarkedSinceRead()
        return database.appSettingsQueries.selectDisplayPreferencesIfDirty().awaitAsOneOrNull()?.let { row ->
            DirtyDisplayPreferences(
                row.toDisplayPreferencesChange(),
                changedMembers = row.dirtyMembers,
                seedUploadsAtEpochMs = database.appSettingsQueries.selectRegionSeedUploads().awaitAsList().toSet(),
            )
        }
    }

    /**
     * Writes what was sent and marks the group clean, only if the group is still [DisplayPreferencesPush.read]:
     * see `markDisplayPreferencesPushed`. Until then the merged values exist only in the push, never in the
     * dirty row, so an interrupted cycle cannot leave a value borrowed from the account looking like a choice
     * this device made (#801).
     */
    private suspend fun markDisplayPreferencesPushed(sent: DisplayPreferencesPush) {
        val payload = sent.payload
        val read = sent.read
        database.appSettingsQueries.markDisplayPreferencesPushed(
            theme = payload.theme,
            language = payload.language,
            region = payload.region,
            readAnimationsEnabled = read.animationsEnabled,
            readDirtyMembers = sent.changedMembers,
            animationsEnabled = payload.animationsEnabled,
            triageDeckAnimations = payload.triageDeckAnimations,
            tickAnimations = payload.tickAnimations,
            triageControlScheme = payload.triageControlScheme,
            triageSnoozePeriod = payload.triageSnoozePeriod,
            triageSnoozePlacement = payload.triageSnoozePlacement,
            mutedGenresInSearch = payload.mutedGenresInSearch,
            pushedAtEpochMs = read.updatedAtEpochMs,
            readTheme = read.theme,
            readLanguage = read.language,
            readRegion = read.region,
            readTriageDeckAnimations = read.triageDeckAnimations,
            readTickAnimations = read.tickAnimations,
            readTriageControlScheme = read.triageControlScheme,
            readTriageSnoozePeriod = read.triageSnoozePeriod,
            readTriageSnoozePlacement = read.triageSnoozePlacement,
            readMutedGenresInSearch = read.mutedGenresInSearch,
            regionFromAccount = sent.regionFromAccount,
        ).await()
    }

    private suspend fun <T> send(
        rows: List<T>,
        wrap: (List<T>) -> SyncChangeSet,
        push: suspend (SyncChangeSet) -> Result<Unit>,
        deferWhenMissing: Boolean = false,
        markPushed: suspend (List<T>) -> Unit,
    ): Int {
        var sent = 0
        for (chunk in rows.chunked(PUSH_CHUNK_ROWS)) {
            val result = push(wrap(chunk))
            // A table the server does not have yet (#814): this chunk and the rest stay dirty for a later cycle,
            // and the cycle goes on. Never marked pushed, since nothing reached the server.
            if (deferWhenMissing && result.exceptionOrNull() is SyncTableMissingException) break
            result.getOrThrow()
            database.transaction { markPushed(chunk) }
            sent += chunk.size
        }
        return sent
    }

    // --- cursors --------------------------------------------------------------

    suspend fun loadCursors(): Map<SyncTable, SyncCursor> {
        val stored = database.syncCursorQueries.selectAll().awaitAsList().associate { it.tableName to it.seq }
        return SyncTable.entries.mapNotNull { table -> stored[table.cursorKey]?.let { table to SyncCursor(it) } }.toMap()
    }

    // The three below, and the two bulk operations after them, do not open a
    // transaction of their own: each is one step of something the caller must
    // make atomic, and a nested transaction is a second `newTransaction()` for
    // no extra safety.

    suspend fun saveCursors(cursors: Map<SyncTable, SyncCursor>) {
        cursors.forEach { (table, cursor) -> database.syncCursorQueries.upsert(table.cursorKey, cursor.position) }
    }

    /** Every cursor and `_lastFullPullAt`; never the Display Preferences member marks, which are local edits (see `deleteCursors`). */
    suspend fun resetCursors() {
        database.syncCursorQueries.deleteCursors()
    }

    /** When this device last pulled from the beginning, or null if it has no record of one. Stored under a reserved name in `syncCursor`; see that file. */
    suspend fun lastFullPullAt(): Long? = database.syncCursorQueries.selectByName(FULL_PULL_KEY).awaitAsOneOrNull()?.seq

    suspend fun recordFullPull(atEpochMs: Long) {
        database.syncCursorQueries.upsert(FULL_PULL_KEY, atEpochMs)
    }

    // --- bulk operations ------------------------------------------------------

    /** Puts every user-owned row back on the change-log, so the next push sends the whole library. */
    suspend fun markAllDirty() {
        database.collectionEntryQueries.markAllDirty()
        database.episodeProgressQueries.markAllDirty()
        database.mediaListQueries.markAllListsDirty()
        database.mediaListQueries.markAllEntriesDirty()
        database.triageDecisionQueries.markAllDirty()
        database.triageSnoozeQueries.markAllDirty()
        database.episodePlayQueries.markAllDirty()
        database.tasteProfileQueries.markAllDirty()
        // Only a group that has been changed; a never-stamped one is defaults, and defaults are never data (ADR 0036).
        // Two statements, the marks first: they read whether the group was already dirty (AppSettings.sq).
        database.appSettingsQueries.markDisplayPreferencesMembersIfStamped()
        database.appSettingsQueries.markDisplayPreferencesDirtyIfStamped()
        // The muted marker and decisions exist only once the person has chosen, so they are dirty as any row is.
        database.mutedGenreChoiceQueries.markAllDirty()
        database.mutedGenreQueries.markAllDirty()
    }

    /**
     * Deletes every user-owned row. The `episode` catalog is not among them: it
     * is TMDB's data rather than the user's (ADR 0015), and is not what an
     * account switch is about.
     */
    suspend fun deleteAllUserData() {
        database.collectionEntryQueries.deleteAll()
        database.episodeProgressQueries.deleteAll()
        database.mediaListQueries.deleteAllLists()
        database.mediaListQueries.deleteAllEntries()
        database.triageDecisionQueries.deleteAll()
        database.triageSnoozeQueries.deleteAll()
        database.episodePlayQueries.deleteAll()
        database.tasteProfileQueries.deleteAll()
        // The group belongs to the account being left, so the next pull is the only thing that fills it.
        database.appSettingsQueries.resetDisplayPreferences().await()
        // Muted Genres are the account's choices too: the marker and every decision go, and the account's copy is pulled.
        database.mutedGenreQueries.deleteAll()
        // The legacy string is dead, but a discarded choice must not be converted again from it (#644).
        database.appSettingsQueries.resetMutedGenres()
        database.mutedGenreChoiceQueries.deleteAll()
    }
}

/**
 * The Display Preferences group one cycle sends (ADR 0036, #801): [read] is the dirty group as this device
 * held it when the engine read the account's copy, [payload] is what goes on the wire, [read] merged with
 * that copy. Both carry [read]'s stamp. [changedMembers] are the members marked changed when [read] was taken. [expected] is where the read of the account's copy ended (null: the
 * account had none), so the write lands only if that copy is still the account's.
 */
internal data class DisplayPreferencesPush(
    val read: DisplayPreferencesChange,
    val changedMembers: Long,
    val payload: DisplayPreferencesChange,
    val expected: SyncCursor?,
    /** The payload was merged with an account copy whose region is not this device's own uploaded seed (#1304). */
    val mergedWithAccountCopy: Boolean = false,
) {
    /** The region sent is the account's: an account copy supplied it and this device did not change it (#1304). */
    val regionFromAccount: Boolean get() = mergedWithAccountCopy && (changedMembers and DisplayPreferenceMembers.REGION) == 0L
}

/**
 * The dirty group as this device holds it, and which of its members this device changed since the account last
 * saw it ([DisplayPreferenceMembers] bits, `selectDisplayPreferencesDirtyMembers`): read in one statement.
 */
internal data class DirtyDisplayPreferences(
    val group: DisplayPreferencesChange,
    val changedMembers: Long,
    /** The group stamps of this device's pushes that sent its seeded region and may be on the account (`selectRegionSeedUploads`, #1304). */
    val seedUploadsAtEpochMs: Set<Long> = emptySet(),
)

internal fun MutedGenreRow.toChange() = MutedGenreChange(
    mediaType = mediaType,
    genreId = genreId,
    name = name,
    deleted = deleted,
    updatedAtEpochMs = updatedAtEpochMs,
)

internal fun MutedGenreChoiceRow.toChange() = MutedGenreChoiceChange(
    defaultsAtChoice = defaultsAtChoice,
    updatedAtEpochMs = updatedAtEpochMs,
)

internal fun SelectDisplayPreferencesIfDirty.toDisplayPreferencesChange() = DisplayPreferencesChange(
    theme = theme,
    language = language,
    region = region,
    animationsEnabled = animationsEnabled,
    triageDeckAnimations = triageDeckAnimations,
    tickAnimations = tickAnimations,
    triageControlScheme = triageControlScheme,
    triageSnoozePeriod = triageSnoozePeriod,
    triageSnoozePlacement = triageSnoozePlacement,
    mutedGenresInSearch = mutedGenresInSearch,
    // Only ever called on a dirty group, which is stamped (selectDisplayPreferencesIfDirty).
    updatedAtEpochMs = checkNotNull(displayPreferencesUpdatedAtEpochMs),
)

internal fun CollectionEntryRow.toChange() = CollectionEntryChange(
    mediaId = mediaId,
    mediaType = mediaType,
    title = title,
    posterUrl = posterUrl,
    releaseYear = releaseYear?.toInt(),
    productionStatus = productionStatus,
    totalEpisodes = totalEpisodes.toInt(),
    airedEpisodes = airedEpisodes.toInt(),
    favorite = favorite,
    genres = genres,
    runtimeMinutes = runtimeMinutes?.toInt(),
    addedAtEpochMs = addedAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    deleted = deleted,
    rating = rating?.toInt(),
    note = note,
    revisitWillingness = revisitWillingness,
    coWatchPinned = coWatchPinned,
    genreIds = genreIds,
)

internal fun EpisodeProgressRow.toChange() = EpisodeProgressChange(
    episodeId = episodeId,
    mediaId = mediaId,
    seasonNumber = seasonNumber.toInt(),
    episodeNumber = episodeNumber.toInt(),
    seen = seen,
    updatedAtEpochMs = updatedAtEpochMs,
)

internal fun MediaListRow.toChange() = MediaListChange(
    id = id,
    name = name,
    createdAtEpochMs = createdAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    deleted = deleted,
)

internal fun ListEntryRow.toChange() = ListEntryChange(
    listId = listId,
    mediaId = mediaId,
    addedAtEpochMs = addedAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    deleted = deleted,
)

internal fun EpisodePlayRow.toChange() = EpisodePlayChange(
    id = id,
    episodeId = episodeId,
    mediaId = mediaId,
    watchedAtEpochMs = watchedAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    deleted = deleted,
    rewatch = rewatch,
    merged = merged,
    removedAtEpochMs = removedAtEpochMs,
)

internal fun TriageDecisionRow.toChange() = TriageDecisionChange(
    mediaId = mediaId,
    mediaType = mediaType,
    verdict = verdict,
    title = title,
    posterUrl = posterUrl,
    decidedAtEpochMs = decidedAtEpochMs,
    resolved = resolved,
    updatedAtEpochMs = updatedAtEpochMs,
    deleted = deleted,
    createdEntry = createdEntry,
    entryAddedAtEpochMs = entryAddedAtEpochMs,
    tickedEpisodeIds = tickedEpisodeIds,
)

internal fun TriageSnoozeRow.toChange() = TriageSnoozeChange(
    mediaId = mediaId,
    mediaType = mediaType,
    title = title,
    year = year,
    posterUrl = posterUrl,
    overview = overview,
    snoozedAtEpochMs = snoozedAtEpochMs,
    dueAtEpochDay = dueAtEpochDay,
    updatedAtEpochMs = updatedAtEpochMs,
    deleted = deleted,
)

internal fun TasteProfileRow.toChange() = TasteProfileItemChange(
    id = id,
    kind = kind,
    value = itemValue,
    label = label,
    updatedAtEpochMs = updatedAtEpochMs,
    deleted = deleted,
)
