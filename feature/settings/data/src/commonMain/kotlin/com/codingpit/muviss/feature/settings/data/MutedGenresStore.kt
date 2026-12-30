package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.database.MutedGenre
import com.codingpit.muviss.core.database.MutedGenreChoice
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.feature.settings.domain.MutedGenreDecision
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.feature.settings.domain.MutedGenresCodec
import com.codingpit.muviss.feature.settings.domain.MutedGenresRule
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType

/**
 * The Muted Genres store (ADR 0036, #644): the choice marker, the decisions over its defaults, and the one-time
 * conversion from the legacy `appSettings.mutedGenres` string.
 *
 * The marker is what gates the conversion, so the marker and the rows it converts commit in one transaction. A
 * process that stopped after the marker alone would skip the conversion on the next open and lose the mutes the
 * string held. Parsing stays in [MutedGenresCodec]: genre names are free text, which a SQL split would mishandle.
 */
internal class MutedGenresStore(private val database: MuvissDatabase) {

    /** The effective set, as the person sees it, and as the export derives the legacy string from it. */
    suspend fun effective(): List<MutedGenreEntry> = snapshot().effective

    /**
     * The marker and its decisions read in one transaction, so no caller pairs a marker with rows from another
     * write (a backup restore commits both together). The settings flow reads them with the row in one statement
     * instead (`selectSettingsWithMutedGenres`), so it takes no transaction on an idle re-emission (#2030).
     */
    suspend fun snapshot(): Snapshot = database.transactionWithResult { readSnapshot() }

    /** The marker and the decisions, without opening a transaction: only for use inside one. */
    private suspend fun readSnapshot(): Snapshot = Snapshot(
        choice = database.mutedGenreChoiceQueries.select().awaitAsOneOrNull(),
        rows = database.mutedGenreQueries.selectAll().awaitAsList(),
    )

    /** One consistent read of the Muted Genres: the marker (null before any choice) and every decision row. */
    class Snapshot(val choice: MutedGenreChoice?, val rows: List<MutedGenre>) {
        val effective: List<MutedGenreEntry> get() = effectiveOf(choice, rows)
    }

    /**
     * One explicit choice (ADR 0036): the marker if the person has not chosen before, with the defaults in force,
     * and the decision for this genre. Nothing else is written, least of all the defaults themselves.
     */
    suspend fun choose(key: GenreKey, name: String, muted: Boolean, nowEpochMs: Long) = database.transaction {
        if (!hasChosen()) {
            database.mutedGenreChoiceQueries.upsert(
                defaultsAtChoice = MutedGenresCodec.encode(MutedGenresCodec.DEFAULTS),
                updatedAtEpochMs = nowEpochMs,
                isDirty = true,
            )
        }
        // A second write to the same genre must carry a later stamp than the first, or sync's clearDirty (which
        // matches on the stamp) would clear a newer edit that was made in the same millisecond.
        val previous = database.mutedGenreQueries.selectOne(key.type.wireName, key.id.toLong()).awaitAsOneOrNull()?.updatedAtEpochMs ?: 0L
        database.mutedGenreQueries.upsert(
            mediaType = key.type.wireName,
            genreId = key.id.toLong(),
            name = name,
            deleted = !muted,
            isDirty = true,
            updatedAtEpochMs = maxOf(nowEpochMs, previous + 1),
        )
    }

    /**
     * Converts a device's own legacy string, once: on the first open where there is no marker and the string is
     * not the default. A string equal to the default gets no marker, so the device keeps following the code's
     * defaults (ADR 0036).
     */
    suspend fun convertLegacy() {
        // A cheap read first, so a device at the default (every cycle sync runs this) opens no transaction.
        if (legacyEntries()?.let { sameKeys(it, MutedGenresCodec.DEFAULTS) } != false) return
        // The string is dead from here. Pinned to its default in the same transaction as the marker, so a process
        // that stopped between the two could not leave the string live for a later "Replace with <account>'s
        // library" to convert a second time. The marker and the string are read inside it too: a sync applying the
        // account's marker in between must not be overwritten by a converted one stamped `0`, and an account
        // discard that reset the string in between must not have the previous account's list converted back (#644).
        database.transaction {
            if (hasChosen()) return@transaction
            val entries = legacyEntries() ?: return@transaction
            if (sameKeys(entries, MutedGenresCodec.DEFAULTS)) return@transaction
            writeConverted(entries)
            database.appSettingsQueries.updateMutedGenres(MutedGenresCodec.encode(MutedGenresCodec.DEFAULTS))
        }
    }

    /**
     * A legacy backup's list, restored onto a device that has never chosen. The device's own string is converted
     * first, so its own list is never overwritten; a backup list equal to the defaults converts to nothing.
     */
    suspend fun restoreLegacy(backupList: List<MutedGenreEntry>) {
        convertLegacy()
        val entries = usable(backupList)
        if (hasChosen() || sameKeys(entries, MutedGenresCodec.DEFAULTS)) return
        writeConverted(entries)
    }

    /** The device's legacy string, parsed and filtered to what can be stored; null when there is no settings row. */
    private suspend fun legacyEntries(): List<MutedGenreEntry>? = database.appSettingsQueries.selectSettings().awaitAsOneOrNull()?.let { usable(MutedGenresCodec.decode(it.mutedGenres)) }

    private suspend fun hasChosen(): Boolean = database.mutedGenreChoiceQueries.select().awaitAsOneOrNull() != null

    /**
     * Writes the marker and the rows for [entries] at stamp `0`, dirty: older than any real change on the account (ADR 0036).
     * A row that already exists keeps its own stamp: a decisions-only backup has no marker, so a marker-less device can
     * hold decisions, and stamp `0` loses to any of them under last-write-wins (ties keep local).
     */
    private suspend fun writeConverted(entries: List<MutedGenreEntry>) = database.transaction {
        database.mutedGenreChoiceQueries.upsert(
            defaultsAtChoice = MutedGenresCodec.encode(MutedGenresCodec.DEFAULTS),
            updatedAtEpochMs = 0L,
            isDirty = true,
        )
        val listed = entries.map { it.key }.toSet()
        entries.filter { entry -> MutedGenresCodec.DEFAULTS.none { it.key == entry.key } }.forEach { entry ->
            insertConvertedDecision(entry.key, entry.name, deleted = false)
        }
        MutedGenresCodec.DEFAULTS.filter { it.key !in listed }.forEach { default ->
            insertConvertedDecision(default.key, default.name, deleted = true)
        }
    }

    /** Writes a converted decision only where none exists: an existing row, whatever its stamp, is never replaced by `0`. */
    private suspend fun insertConvertedDecision(key: GenreKey, name: String, deleted: Boolean) {
        val mediaType = key.type.wireName
        val genreId = key.id.toLong()
        if (database.mutedGenreQueries.selectOne(mediaType, genreId).awaitAsOneOrNull() != null) return
        database.mutedGenreQueries.upsert(
            mediaType = mediaType,
            genreId = genreId,
            name = name,
            deleted = deleted,
            isDirty = true,
            updatedAtEpochMs = 0L,
        )
    }

    companion object {
        /** The effective set from a stored marker and its decisions, for the flows that hold both (the settings flow, the export). */
        fun effectiveOf(choice: MutedGenreChoice?, rows: List<MutedGenre>): List<MutedGenreEntry> = effectiveOf(choice?.defaultsAtChoice, rows.toDecisions())

        /** The same, from the marker's stored defaults (null when there is no marker) and the decisions already parsed. */
        fun effectiveOf(defaultsAtChoice: String?, decisions: List<MutedGenreDecision>): List<MutedGenreEntry> = MutedGenresRule.effective(
            // Filtered as a legacy list is: a marker restored from a backup or pulled from the account is stored as
            // it came, and a non-numeric id would list a genre that no choice can ever write (#814).
            defaults = defaultsAtChoice?.let { usable(MutedGenresCodec.decode(it)) } ?: MutedGenresCodec.DEFAULTS,
            decisions = decisions,
        )

        /**
         * An entry whose genre id is not a number cannot be stored as a decision: it is skipped, not thrown on (ADR 0036).
         * A numeric id is taken in the form a decision is written in (`toLong().toString()`), so `010767` and `+10767`
         * name the genre a decision for `10767` unmutes, and the effective set compares equal to it (#814).
         */
        private fun usable(entries: List<MutedGenreEntry>): List<MutedGenreEntry> = entries
            .mapNotNull { entry -> entry.key.id.toLongOrNull()?.let { entry.copy(key = GenreKey(entry.key.type, it.toString())) } }
            .distinctBy { it.key }

        /** A row whose media type this build does not know is skipped rather than failing the list, as an unparsable entry is. */
        fun List<MutedGenre>.toDecisions(): List<MutedGenreDecision> = mapNotNull { row -> decisionOf(row.mediaType, row.genreId, row.name, row.deleted) }

        /** One decision from its stored columns, or null for a media type this build does not know. */
        fun decisionOf(mediaType: String, genreId: Long, name: String, deleted: Boolean): MutedGenreDecision? {
            val type = MediaType.entries.firstOrNull { it.wireName == mediaType } ?: return null
            return MutedGenreDecision(GenreKey(type, genreId.toString()), name, deleted = deleted)
        }

        private fun sameKeys(entries: List<MutedGenreEntry>, other: List<MutedGenreEntry>): Boolean = entries.map { it.key }.toSet() == other.map { it.key }.toSet()
    }
}
