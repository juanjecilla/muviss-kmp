package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.MutedGenreChoiceOrder
import com.codingpit.muviss.feature.settings.domain.MutedGenresCodec

/**
 * Restores the Display Preferences group and the Muted Genres rows (ADR 0036, #642). Kept apart from
 * [SqlDelightBackupRestorer], which is already the size its row-by-row merge needs.
 *
 * The group is one unit with one stamp. A file that carries the stamp takes the backup's group when that
 * stamp is newer than the local one (a null local stamp loses to any backup stamp; a tie keeps local), and
 * marks every member changed, not only those whose value moved: the restored group is newer than the local one
 * as a unit, so an older account group must not win back a member the restore left at the local value (#801).
 * A legacy file has no stamp, so the group fills field by field over first-run defaults, the way it always
 * did, and marks only the members the fill changed. When that fill changes something, the group becomes dirty with the stamp it has, or
 * [LEGACY_RESTORE_STAMP] when that is none or `0`: older than any edit a person makes, so the account's
 * group still wins, but never `0`, which is `26.sqm`'s backfill alone. Sync replaces a dirty group stamped
 * `0` whole, so a restore left at `0` would be lost to the account's copy of the same age, including the
 * one this device is pushing at that moment (ADR 0036, #801).
 *
 * The region is filled over `US`, which `ensureRow` seeds, and over the device's seeded region (#1304), told apart by
 * `selectRegionSeeded` and not by the group stamp, which any other preference moves. A legacy file's region that
 * replaces a seed is recorded as the file's even when it equals the seed: the seed's provenance goes and the region is
 * marked changed, so a later legacy file cannot replace it. A legacy `US` never replaces a seed, because every older
 * install started there whether or not anyone chose it, and it leaves the seed a seed.
 *
 * Device switches are never written here. Callers run this inside the restore's transaction.
 */
internal class DisplayPreferencesRestorer(private val database: MuvissDatabase) {

    /** The ten Display Preferences, as `appSettings` holds them. Equality is what "the fill changed nothing" means. */
    private data class Group(
        val theme: String,
        val language: String,
        val region: String,
        val animationsEnabled: Boolean,
        val triageDeckAnimations: Boolean,
        val tickAnimations: Boolean,
        val triageControlScheme: String,
        val triageSnoozePeriod: String,
        val triageSnoozePlacement: String,
        val mutedGenresInSearch: Boolean,
    )

    suspend fun restoreGroup(backup: SettingsExport) {
        val queries = database.appSettingsQueries
        queries.ensureRow()
        // This device's own legacy list is converted before the backup's choices land, or the backup's marker would
        // take the place of a list the person made here (ADR 0036). Idempotent, so an already-converted device is a no-op.
        MutedGenresStore(database).convertLegacy()
        val local = queries.selectSettings().awaitAsOneOrNull() ?: return
        val localGroup = Group(
            theme = local.theme,
            language = local.language,
            region = local.region,
            animationsEnabled = local.animationsEnabled,
            triageDeckAnimations = local.triageDeckAnimations,
            tickAnimations = local.tickAnimations,
            triageControlScheme = local.triageControlScheme,
            triageSnoozePeriod = local.triageSnoozePeriod,
            triageSnoozePlacement = local.triageSnoozePlacement,
            mutedGenresInSearch = local.mutedGenresInSearch,
        )
        val backupStamp = backup.displayPreferencesUpdatedAtEpochMs
        if (backupStamp != null) {
            // A losing or tied stamp keeps the local group, but it must not skip the legacy list below: that
            // list sits outside the group and has its own rule.
            if (wins(backupStamp, local.displayPreferencesUpdatedAtEpochMs)) {
                writeGroup(backup.toGroup(), stamp = backupStamp, regionSupplied = true)
                queries.markEveryDisplayPreferencesMember().await()
            }
        } else {
            // The file supplies the region over a seed (#1304): recorded even when it equals the seed (see the class KDoc).
            val adoptsRegion = queries.selectRegionSeeded().awaitAsOne() && backup.region != DEFAULT_REGION
            val merged = Group(
                theme = if (localGroup.theme == DEFAULT_THEME) backup.theme else localGroup.theme,
                language = if (localGroup.language == DEFAULT_LANGUAGE) backup.language else localGroup.language,
                region = if (localGroup.region == DEFAULT_REGION || adoptsRegion) backup.region else localGroup.region,
                animationsEnabled = if (localGroup.animationsEnabled) backup.animationsEnabled else localGroup.animationsEnabled,
                triageDeckAnimations = if (localGroup.triageDeckAnimations) backup.triageDeckAnimations else localGroup.triageDeckAnimations,
                tickAnimations = if (localGroup.tickAnimations) backup.tickAnimations else localGroup.tickAnimations,
                triageControlScheme = if (localGroup.triageControlScheme == DEFAULT_SCHEME) backup.triageControlScheme else localGroup.triageControlScheme,
                triageSnoozePeriod = if (localGroup.triageSnoozePeriod == DEFAULT_SNOOZE_PERIOD) backup.triageSnoozePeriod else localGroup.triageSnoozePeriod,
                triageSnoozePlacement = if (localGroup.triageSnoozePlacement == DEFAULT_SNOOZE_PLACEMENT) backup.triageSnoozePlacement else localGroup.triageSnoozePlacement,
                mutedGenresInSearch = if (!localGroup.mutedGenresInSearch) backup.mutedGenresInSearch else localGroup.mutedGenresInSearch,
            )
            if (merged != localGroup || adoptsRegion) {
                writeGroup(merged, stamp = (local.displayPreferencesUpdatedAtEpochMs ?: 0L).coerceAtLeast(LEGACY_RESTORE_STAMP), regionSupplied = adoptsRegion)
            }
        }
    }

    /**
     * A legacy file (no choice marker, no decisions) carries only the Muted Genres string. It restores through the
     * same conversion a device runs on its own string, and only onto a device that has never chosen (ADR 0036).
     */
    suspend fun restoreLegacyMutedGenres(legacy: String) {
        database.appSettingsQueries.selectSettings().awaitAsOneOrNull() ?: return
        MutedGenresStore(database).restoreLegacy(MutedGenresCodec.decode(legacy))
    }

    /**
     * The Muted Genres choice marker (ADR 0036, #813). Takes the backup's marker when the device has none, and
     * otherwise keeps whichever choice is earlier, the same order sync merges by. Written dirty with the backup's
     * stamp, never the clock.
     *
     * A local marker stamped `0` is a converted legacy list: the genres it kept from the defaults have no decision
     * row, only the snapshot mutes them. Before the backup's snapshot replaces it, those genres are written as live
     * decisions at stamp `0`, so the list the person made here survives (#814); any decision the backup carries for
     * the same genre is newer and still wins.
     */
    suspend fun restoreChoice(row: MutedGenreChoiceExport) {
        val queries = database.mutedGenreChoiceQueries
        val local = queries.select().awaitAsOneOrNull()
        if (local != null && !MutedGenreChoiceOrder.isEarlier(row.updatedAtEpochMs, row.defaultsAtChoice, local.updatedAtEpochMs, local.defaultsAtChoice)) return
        if (local?.updatedAtEpochMs == 0L) pinConvertedDefaults(local.defaultsAtChoice)
        queries.upsert(defaultsAtChoice = row.defaultsAtChoice, updatedAtEpochMs = row.updatedAtEpochMs, isDirty = true)
    }

    /** Writes each genre of a converted marker's snapshot that has no decision as a live one, dirty, at stamp `0`. */
    private suspend fun pinConvertedDefaults(defaultsAtChoice: String) {
        val decisions = database.mutedGenreQueries
        MutedGenresCodec.decode(defaultsAtChoice).forEach { entry ->
            val genreId = entry.key.id.toLongOrNull() ?: return@forEach
            val mediaType = entry.key.type.wireName
            if (decisions.selectOne(mediaType = mediaType, genreId = genreId).awaitAsOneOrNull() != null) return@forEach
            decisions.upsert(mediaType = mediaType, genreId = genreId, name = entry.name, deleted = false, isDirty = true, updatedAtEpochMs = 0L)
        }
    }

    /**
     * One Muted Genres decision, merged per row on its stamp like every other row (ties keep local). A
     * restored decision is dirty, so it reaches the account; a tombstone restores as a tombstone.
     */
    suspend fun restoreDecision(row: MutedGenreExport): Boolean {
        val queries = database.mutedGenreQueries
        val genreId = row.genreId
        val local = queries.selectOne(mediaType = row.mediaType, genreId = genreId).awaitAsOneOrNull()
        if (!wins(row.updatedAtEpochMs, local?.updatedAtEpochMs)) return false
        queries.upsert(
            mediaType = row.mediaType,
            genreId = genreId,
            name = row.name,
            deleted = row.deleted,
            isDirty = true,
            updatedAtEpochMs = row.updatedAtEpochMs,
        )
        return true
    }

    /**
     * Writes [group] dirty. [regionSupplied] says its region is the file's, not a seed this device kept (#1304): the
     * seed's provenance goes and the region is marked changed, even when the value equals the seed.
     */
    private suspend fun writeGroup(group: Group, stamp: Long, regionSupplied: Boolean) {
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
            isDirty = true,
            regionSupplied = regionSupplied,
        ).await()
    }

    private fun SettingsExport.toGroup() = Group(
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
    )

    internal companion object {
        /** The stamp a legacy restore writes over none or `0`: see the class KDoc. */
        const val LEGACY_RESTORE_STAMP = 1L

        // A fresh `appSettings` row, as `ensureRow` seeds it. Mirrors AppSettings.sq: a field equal to
        // its seed has not been chosen, so a legacy restore may fill it.
        const val DEFAULT_THEME = "SYSTEM"
        const val DEFAULT_LANGUAGE = ""
        const val DEFAULT_REGION = "US"
        const val DEFAULT_SCHEME = "FOUR_WAY"
        const val DEFAULT_SNOOZE_PERIOD = "ONE_WEEK"
        const val DEFAULT_SNOOZE_PLACEMENT = "MIXED_IN"
    }
}

/** True when [incoming] should replace a local row stamped [localUpdatedAt] (null: there is none). Ties keep local. */
internal fun wins(incoming: Long, localUpdatedAt: Long?): Boolean = localUpdatedAt == null || incoming > localUpdatedAt
