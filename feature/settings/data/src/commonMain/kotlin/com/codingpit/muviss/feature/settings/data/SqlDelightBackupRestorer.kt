package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.widget.AppWidgets
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.common.widget.refreshingAfter
import com.codingpit.muviss.core.database.EpisodePlay
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.database.PlayState
import com.codingpit.muviss.core.database.playState
import com.codingpit.muviss.feature.settings.domain.BackupRestorer
import com.codingpit.muviss.feature.settings.domain.BackupSummary
import com.codingpit.muviss.feature.settings.domain.ImportFileError
import com.codingpit.muviss.feature.settings.domain.ImportFileException
import com.codingpit.muviss.feature.settings.domain.RestoreResult
import kotlinx.serialization.json.Json

/**
 * Restores a [MuvissDataExport] of any version up to the current one (EPIC 29, #72).
 *
 * Every row merges by `updatedAtEpochMs`, last write wins — the rule sync
 * applies (ADR 0020) — so restoring last month's backup over a library in use
 * keeps every edit made since. A restored row is written dirty: it is a change
 * the sync server has not seen. Ties keep the local row, so restoring the same
 * file twice changes nothing the second time.
 *
 * A tombstone in the file is restored as one (#1074): a removal made on another device
 * removes the row here too, unless this device changed it more recently.
 *
 * After the rows, the same reconciliation a sync pull runs (`RemoteApplier`):
 * plays for un-ticked episodes are tombstoned, a tick with no play gets one,
 * and `airedEpisodes` is raised to the ticked count. A backup's ticks and its
 * snapshot can disagree once merged with newer local rows, and
 * `WatchProgress`'s `require(seen <= aired)` throws when the Library next
 * derives that title's status.
 *
 * All of it is one transaction: a file that fails halfway leaves nothing behind.
 */
class SqlDelightBackupRestorer(
    private val database: MuvissDatabase,
    private val dispatchers: AppDispatchers,
    // A restore adds and removes Watch next titles, and nothing else refreshes the widgets for it (#1375).
    private val widgetRefresher: WidgetRefresher = AppWidgets,
) : BackupRestorer {

    private val json = Json { ignoreUnknownKeys = true }
    private val displayPreferences = DisplayPreferencesRestorer(database)

    override suspend fun summarize(content: String): BackupSummary {
        val backup = decode(content)
        return BackupSummary(
            formatVersion = backup.formatVersion,
            exportedAtEpochMs = backup.exportedAtEpochMs,
            titleCount = backup.collection.count { !it.deleted },
            episodeCount = backup.progress.count { it.seen },
            listCount = backup.lists.count { !it.deleted },
        )
    }

    override suspend fun restore(content: String): RestoreResult {
        val backup = decode(content)
        // The refresh comes after the commit: the transaction is the whole restore, so a widget never reads half of it.
        return widgetRefresher.refreshingAfter(dispatchers.io) {
            database.transactionWithResult {
                // The device's own legacy list converts before any muted choice from the backup lands, whether or not
                // the backup carries settings: a marker taken first would hide that list from the effective set, and the
                // conversion would then skip it. Idempotent, so a device that already converted is a no-op (ADR 0036, #814).
                MutedGenresStore(database).convertLegacy()
                val tally = Tally()
                backup.collection.forEach { tally.count(restoreCollectionEntry(it)) }
                backup.progress.forEach { tally.count(restoreProgress(it)) }
                backup.plays.forEach { tally.count(restorePlay(it)) }
                backup.triage.forEach { tally.count(restoreTriageDecision(it)) }
                backup.snoozes.forEach { tally.count(restoreSnooze(it)) }
                backup.tasteProfile.forEach { tally.count(restoreTasteProfileItem(it)) }
                backup.lists.forEach { tally.count(restoreList(it)) }
                backup.listEntries.forEach { tally.count(restoreListEntry(it)) }
                backup.profile?.let { restoreProfile(it) }
                backup.settings?.let { displayPreferences.restoreGroup(it) }
                backup.mutedGenreChoice?.let { displayPreferences.restoreChoice(it) }
                backup.mutedGenres.forEach { tally.count(displayPreferences.restoreDecision(it)) }
                // A file with no marker and no decisions predates them: its list is the legacy string alone.
                if (backup.mutedGenreChoice == null && backup.mutedGenres.isEmpty()) {
                    backup.settings?.let { displayPreferences.restoreLegacyMutedGenres(it.mutedGenres) }
                }

                val mediaIds = buildSet {
                    backup.collection.mapTo(this) { it.mediaId }
                    backup.progress.mapTo(this) { it.mediaId }
                    backup.plays.mapTo(this) { it.mediaId }
                }
                mediaIds.chunked(SQL_ID_CHUNK).forEach { chunk ->
                    database.episodePlayQueries.tombstonePlaysForUnseen(chunk)
                    // A marked viewing is never the merge's to delete (#1709); a restore runs no merge to put it back.
                    database.episodePlayQueries.reviveMarkedMergeTombstones(chunk)
                    database.episodePlayQueries.insertMissingPlaysForSeen(chunk)
                    database.collectionEntryQueries.raiseAiredToSeen(chunk)
                }
                RestoreResult(restored = tally.restored, kept = tally.kept)
            }
        }
    }

    private fun decode(content: String): MuvissDataExport {
        // SerializationException extends IllegalArgumentException, which the
        // decoder also throws directly for a value of the wrong shape. The
        // parser's own message is not copy, so it stays out of the UI.
        val backup = try {
            json.decodeFromString<MuvissDataExport>(content)
        } catch (@Suppress("SwallowedException") e: IllegalArgumentException) {
            null
        }
        return when {
            backup == null -> throw ImportFileException(ImportFileError.UnreadableBackup)

            backup.formatVersion > MuvissDataExport.CURRENT_FORMAT_VERSION ->
                throw ImportFileException(ImportFileError.NewerBackupVersion)

            else -> backup
        }
    }

    private suspend fun restoreCollectionEntry(row: CollectionEntryExport): Boolean {
        val local = database.collectionEntryQueries.selectById(row.mediaId).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        database.collectionEntryQueries.upsert(
            mediaId = row.mediaId,
            mediaType = row.mediaType,
            title = row.title,
            posterUrl = row.posterUrl,
            releaseYear = row.releaseYear?.toLong(),
            productionStatus = row.productionStatus,
            totalEpisodes = row.totalEpisodes.toLong(),
            airedEpisodes = row.airedEpisodes.toLong(),
            favorite = row.favorite,
            genres = row.genres,
            // An older backup carries no ids. Keep the ids this device already holds for the row rather than write
            // an empty one over them (the names are restored either way, so the row still maps).
            genreIds = row.genreIds.ifEmpty { local?.genreIds.orEmpty() },
            runtimeMinutes = row.runtimeMinutes?.toLong(),
            addedAtEpochMs = row.addedAtEpochMs,
            updatedAtEpochMs = row.updatedAtEpochMs,
            isDirty = true,
            deleted = row.deleted,
            notificationsMuted = row.notificationsMuted,
            rating = row.rating?.toLong(),
            note = row.note,
            revisitWillingness = row.revisitWillingness,
            coWatchPinned = row.coWatchPinned,
        )
        return true
    }

    private suspend fun restoreProgress(row: EpisodeProgressExport): Boolean {
        val local = database.episodeProgressQueries.selectByEpisodeId(row.episodeId).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        database.episodeProgressQueries.upsert(
            episodeId = row.episodeId,
            mediaId = row.mediaId,
            seasonNumber = row.seasonNumber.toLong(),
            episodeNumber = row.episodeNumber.toLong(),
            seen = row.seen,
            updatedAtEpochMs = row.updatedAtEpochMs,
            isDirty = true,
        )
        return true
    }

    /**
     * [wins], after the precedence the server and a pull enforce (#1709, `PlayState.dominates`): a removal by the person
     * beats a row the merge wrote, and an unmarked inferred removal an unmarked merge write, whichever stamp is newer,
     * in either direction: the file's version over the device's, or the device's over the file's. Unlike a pull's, this
     * holds for a local removal already sent too: with sync off there is no server to restore it.
     */
    private fun playWins(row: EpisodePlayExport, stamp: Long, local: EpisodePlay?): Boolean {
        if (local == null) return true
        val incoming = PlayState(row.deleted, row.merged, row.rewatch, row.removedAtEpochMs)
        return when {
            local.playState.dominates(incoming) -> false
            incoming.dominates(local.playState) -> true
            else -> wins(stamp, local.updatedAtEpochMs)
        }
    }

    /** The id is derived (ADR 0013), so the same viewing restored twice lands on the same row. */
    private suspend fun restorePlay(row: EpisodePlayExport): Boolean {
        val id = "${row.episodeId}@${row.watchedAtEpochMs}"
        val stamp = row.updatedAtEpochMs ?: row.watchedAtEpochMs
        val local = database.episodePlayQueries.selectById(id).awaitAsOneOrNull()
        if (!playWins(row, stamp, local)) {
            // The mark still lands, dirty, as on the server (#1680): the reconciliation below could otherwise merge the
            // rewatch away, and the server may not have it yet. Not counted as restored: only the mark changed.
            if (row.rewatch && local?.rewatch == false) database.episodePlayQueries.markRewatchDirty(id)
            return false
        }
        val updatedAt = maxOf(stamp, local?.updatedAtEpochMs ?: stamp)
        database.episodePlayQueries.upsertFromElsewhere(
            id = id,
            episodeId = row.episodeId,
            mediaId = row.mediaId,
            watchedAtEpochMs = row.watchedAtEpochMs,
            // A removal that won on precedence alone keeps the newer stamp, so a second restore of this file is a no-op.
            updatedAtEpochMs = updatedAt,
            isDirty = true,
            deleted = row.deleted,
            // Only ever set, as in a pull: an older file does not carry the mark and must not clear it (#1680).
            rewatch = row.rewatch || local?.rewatch == true,
            merged = row.merged,
            // When the person removed it, which that newer stamp is not: the merge compares later viewings with this.
            removedAtEpochMs = when {
                !row.deleted -> null
                row.removedAtEpochMs != null -> row.removedAtEpochMs
                !row.merged && updatedAt != stamp -> stamp
                else -> null
            },
        )
        return true
    }

    private suspend fun restoreTriageDecision(row: TriageDecisionExport): Boolean {
        val local = database.triageDecisionQueries.selectById(row.mediaId).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        database.triageDecisionQueries.upsert(
            mediaId = row.mediaId,
            mediaType = row.mediaType,
            verdict = row.verdict,
            title = row.title,
            posterUrl = row.posterUrl,
            decidedAtEpochMs = row.decidedAtEpochMs,
            resolved = row.resolved,
            updatedAtEpochMs = row.updatedAtEpochMs,
            isDirty = true,
            deleted = row.deleted,
            createdEntry = row.createdEntry,
            entryAddedAtEpochMs = row.entryAddedAtEpochMs,
            tickedEpisodeIds = row.tickedEpisodeIds,
        )
        return true
    }

    private suspend fun restoreSnooze(row: TriageSnoozeExport): Boolean {
        val local = database.triageSnoozeQueries.selectById(row.mediaId).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        database.triageSnoozeQueries.upsert(
            mediaId = row.mediaId,
            mediaType = row.mediaType,
            title = row.title,
            year = row.year?.toLong(),
            posterUrl = row.posterUrl,
            overview = row.overview,
            snoozedAtEpochMs = row.snoozedAtEpochMs,
            dueAtEpochDay = row.dueAtEpochDay,
            updatedAtEpochMs = row.updatedAtEpochMs,
            isDirty = true,
            deleted = row.deleted,
        )
        return true
    }

    /**
     * Per-row last-write-wins on the item's stamp, like every other row here. A
     * restored item is written dirty so the next sync carries it to the account, and
     * a local tombstone newer than the file keeps the item removed, and a tombstone
     * in the file removes an older live item here (#1070).
     */
    private suspend fun restoreTasteProfileItem(row: TasteProfileItemExport): Boolean {
        val local = database.tasteProfileQueries.selectById(row.id).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        database.tasteProfileQueries.upsert(
            id = row.id,
            kind = row.kind,
            itemValue = row.value,
            label = row.label,
            updatedAtEpochMs = row.updatedAtEpochMs,
            isDirty = true,
            deleted = row.deleted,
        )
        return true
    }

    private suspend fun restoreList(row: MediaListExport): Boolean {
        val local = database.mediaListQueries.selectListById(row.id).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        database.mediaListQueries.upsertList(
            id = row.id,
            name = row.name,
            createdAtEpochMs = row.createdAtEpochMs,
            updatedAtEpochMs = row.updatedAtEpochMs,
            isDirty = true,
            deleted = row.deleted,
        )
        return true
    }

    private suspend fun restoreListEntry(row: ListEntryExport): Boolean {
        val local = database.mediaListQueries.selectEntry(row.listId, row.mediaId).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        database.mediaListQueries.upsertEntry(
            listId = row.listId,
            mediaId = row.mediaId,
            addedAtEpochMs = row.addedAtEpochMs,
            updatedAtEpochMs = row.updatedAtEpochMs,
            isDirty = true,
            deleted = row.deleted,
        )
        return true
    }

    /**
     * The profile carries no timestamp, so it cannot merge: it is restored only
     * over an untouched one, never over a name the person has already chosen
     * on this device.
     */
    private suspend fun restoreProfile(profile: ProfileExport) {
        database.profileQueries.ensureRow()
        val local = database.profileQueries.selectProfile().awaitAsOneOrNull() ?: return
        if (local.displayName == DEFAULT_DISPLAY_NAME && local.avatarId == DEFAULT_AVATAR) {
            database.profileQueries.updateDisplayName(profile.displayName)
            database.profileQueries.updateAvatar(profile.avatarId)
        }
    }

    private class Tally {
        var restored = 0
            private set
        var kept = 0
            private set

        fun count(wasRestored: Boolean) {
            if (wasRestored) restored++ else kept++
        }
    }

    private companion object {
        /** Under SQLite's 999 bound-parameter ceiling on older Androids; `:core:sync`'s `SQL_ID_CHUNK`. */
        const val SQL_ID_CHUNK = 400

        // Profile.sq's `ensureRow` defaults.
        const val DEFAULT_DISPLAY_NAME = "You"
        const val DEFAULT_AVATAR = "indigo"
    }
}
