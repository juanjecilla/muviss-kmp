package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.database.AppSettingsQueries
import com.codingpit.muviss.core.database.CollectionEntryQueries
import com.codingpit.muviss.core.database.DeviceBackupExclusion
import com.codingpit.muviss.core.database.EpisodePlayQueries
import com.codingpit.muviss.core.database.EpisodeProgressQueries
import com.codingpit.muviss.core.database.MediaListQueries
import com.codingpit.muviss.core.database.MutedGenreChoiceQueries
import com.codingpit.muviss.core.database.MutedGenreQueries
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.database.ProfileQueries
import com.codingpit.muviss.core.database.TasteProfileQueries
import com.codingpit.muviss.core.database.TriageDecisionQueries
import com.codingpit.muviss.core.database.TriageSnoozeQueries
import com.codingpit.muviss.feature.settings.domain.AppSettings
import com.codingpit.muviss.feature.settings.domain.AppTheme
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.feature.settings.domain.MutedGenresCodec
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.ShelfCategory
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import com.codingpit.muviss.core.database.AppSettings as AppSettingsRow
import com.codingpit.muviss.core.database.CollectionEntry as CollectionEntryRow
import com.codingpit.muviss.core.database.EpisodePlay as EpisodePlayRow
import com.codingpit.muviss.core.database.EpisodeProgress as EpisodeProgressRow
import com.codingpit.muviss.core.database.ListEntry as ListEntryRow
import com.codingpit.muviss.core.database.MediaList as MediaListRow
import com.codingpit.muviss.core.database.MutedGenre as MutedGenreRow
import com.codingpit.muviss.core.database.MutedGenreChoice as MutedGenreChoiceRow
import com.codingpit.muviss.core.database.Profile as ProfileRow
import com.codingpit.muviss.core.database.TasteProfile as TasteProfileRow
import com.codingpit.muviss.core.database.TriageDecision as TriageDecisionRow
import com.codingpit.muviss.core.database.TriageSnooze as TriageSnoozeRow

/**
 * SQLDelight-backed [SettingsRepository] over `AppSettings.sq`. The table is
 * a permanent singleton row (`id = 0`). [ensureRow] (`INSERT OR IGNORE`, so
 * idempotent) runs before every read via [observeSettings]'s `onStart` and
 * at the top of every mutation — see `SqlDelightProfileRepository`'s KDoc for
 * why this can no longer run once from `init` now that `generateAsync`
 * (EPIC 13) made it a `suspend fun`.
 *
 * [exportData] reaches into `collectionEntry`/`episodeProgress`/`episodePlay` directly
 * (both are `:core:database` infrastructure, not collection/progress's own —
 * no cross-feature dependency needed) rather than through those features'
 * `:api`, because the export is a literal table dump, not a domain view. It
 * uses `awaitAsList()` (from `async-extensions`) rather than
 * `executeAsList()` because the latter assumes a synchronous driver and
 * throws on web's async one — see `DatabaseFactory.web.kt`.
 *
 * [database] is here for the Muted Genres writes, which must run in one transaction with the marker they gate
 * (ADR 0036, #644), and for the settings flow, which combines the marker and the decisions with the row.
 */
@Suppress("LongParameterList") // a composition root: the settings table, its export, and Muted Genres
class SqlDelightSettingsRepository(
    private val settingsQueries: AppSettingsQueries,
    private val exportQueries: ExportQueries,
    private val dispatchers: AppDispatchers,
    private val clock: AppClock,
    private val appVersion: AppVersion,
    private val database: MuvissDatabase,
    private val deviceBackupWrites: DeviceBackupWrites = DeviceBackupWrites(),
) : SettingsRepository {

    private val json = Json { prettyPrint = true }
    private val mutedGenresLock = Mutex()
    private val mutedGenres = MutedGenresStore(database)

    /**
     * The settings, with the Muted Genres as the person sees them: the marker and its decisions, not the legacy
     * string (ADR 0036). The legacy string is converted before the first read, so a device with a custom list
     * never shows the defaults for a moment.
     */
    override fun observeSettings(): Flow<AppSettings> = combine(
        settingsQueries.selectSettings().asFlow().mapToOneOrNull(dispatchers.io),
        database.mutedGenreChoiceQueries.select().asFlow().mapToOneOrNull(dispatchers.io),
        database.mutedGenreQueries.selectAll().asFlow().mapToList(dispatchers.io),
    ) { row, choice, rows -> row?.toDomain(MutedGenresStore.effectiveOf(choice, rows)) ?: AppSettings() }
        .onStart { convertLegacyMutedGenres() }

    // A Display Preference (ADR 0036): the value and the group's stamp are one statement, so they commit together.
    override suspend fun setTheme(theme: AppTheme) = withContext(dispatchers.io) {
        ensureRow()
        settingsQueries.updateThemeStamped(theme.name, clock.nowEpochMs())
        Unit
    }

    override suspend fun setLanguage(language: String) = withContext(dispatchers.io) {
        ensureRow()
        settingsQueries.updateLanguageStamped(language, clock.nowEpochMs())
        Unit
    }

    override suspend fun setRegion(region: String) = withContext(dispatchers.io) {
        ensureRow()
        settingsQueries.updateRegionStamped(region, clock.nowEpochMs())
        Unit
    }

    override suspend fun setNotificationsEnabled(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        settingsQueries.updateNotificationsEnabled(enabled)
        Unit
    }

    override suspend fun setCrashReportsEnabled(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        settingsQueries.updateCrashReportsEnabled(enabled)
        Unit
    }

    // The column and the OS exclusion change together, so two overlapping toggles (Settings, onboarding) never interleave.
    // NonCancellable: the caller is a view model's scope, and leaving Settings (or the introduction) clears it.
    // A backup choice the person made must still land, column and OS exclusion together, once it has started.
    override suspend fun setDeviceBackupEnabled(enabled: Boolean) {
        // Taken before the hop to io: a choice made before Delete all data must not land after it.
        val requestedAt = deviceBackupWrites.request()
        withContext(dispatchers.io + NonCancellable) {
            deviceBackupWrites.write(requestedAt) {
                ensureRow()
                // The column and the OS exclusion move together (ADR 0034), ordered so a failure on either side
                // leaves the library excluded and the switch reading what the OS does: off excludes first and
                // stores after; on stores first, and puts both back if the OS refuses to include it (a refusal can
                // come after some paths were already cleared, and a main file included without its -wal is the
                // failure to avoid, so the exclusion is re-applied too, best effort).
                if (enabled) {
                    settingsQueries.updateDeviceBackupEnabled(true)
                    runCatching { DeviceBackupExclusion.apply(true) }.onFailure { error ->
                        runCatching { DeviceBackupExclusion.apply(false) }
                        settingsQueries.updateDeviceBackupEnabled(false)
                        throw error
                    }
                } else {
                    DeviceBackupExclusion.apply(false)
                    settingsQueries.updateDeviceBackupEnabled(false)
                }
            }
        }
    }

    override suspend fun setGenreMuted(key: GenreKey, name: String, muted: Boolean) = withContext(dispatchers.io) {
        convertLegacyMutedGenres()
        // Two quick taps write two decisions; the lock keeps the marker check and its write from interleaving.
        mutedGenresLock.withLock {
            mutedGenres.choose(key, name, muted, clock.nowEpochMs())
        }
        Unit
    }

    override suspend fun setMutedGenresInSearch(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        settingsQueries.updateMutedGenresInSearchStamped(enabled, clock.nowEpochMs())
        Unit
    }

    override suspend fun setShelfCategoryShown(category: ShelfCategory, shown: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        val now = clock.nowEpochMs()
        when (category) {
            ShelfCategory.SEASONAL -> settingsQueries.updateDiscoverSeasonalStamped(shown, now)
            ShelfCategory.EDITORIAL -> settingsQueries.updateDiscoverEditorialStamped(shown, now)
            ShelfCategory.SPOTLIGHT -> settingsQueries.updateDiscoverSpotlightStamped(shown, now)
            ShelfCategory.CHARTS -> settingsQueries.updateDiscoverChartsStamped(shown, now)
            ShelfCategory.FOR_YOU -> settingsQueries.updateDiscoverForYouStamped(shown, now)
            ShelfCategory.GENRES -> settingsQueries.updateDiscoverGenresStamped(shown, now)
            ShelfCategory.POPULAR -> settingsQueries.updateDiscoverPopularStamped(shown, now)
        }
        Unit
    }

    override suspend fun exportData(): String = withContext(dispatchers.io) {
        // The legacy string is derived from the effective set, not read, so a device that has not converted yet
        // must convert first or its export would show the defaults over its own list.
        convertLegacyMutedGenres()
        val effective = mutedGenres.effective()
        val export = MuvissDataExport(
            formatVersion = MuvissDataExport.CURRENT_FORMAT_VERSION,
            appVersion = appVersion.versionName,
            exportedAtEpochMs = clock.nowEpochMs(),
            collection = exportQueries.collection.selectAllIncludingDeleted().awaitAsList().map { it.toExport() },
            progress = exportQueries.progress.selectAll().awaitAsList().map { it.toExport() },
            triage = exportQueries.triage.selectAllIncludingDeleted().awaitAsList().map { it.toExport() },
            plays = exportQueries.plays.selectAllIncludingDeleted().awaitAsList().map { it.toExport() },
            snoozes = exportQueries.snoozes.selectAllIncludingDeleted().awaitAsList().map { it.toExport() },
            lists = exportQueries.lists.selectAllListsForExport().awaitAsList().map { it.toExport() },
            listEntries = exportQueries.lists.selectAllEntriesForExport().awaitAsList().map { it.toExport() },
            profile = exportQueries.profile.selectProfile().awaitAsOneOrNull()?.toExport(),
            settings = settingsQueries.selectSettings().awaitAsOneOrNull()?.toExport(effective),
            tasteProfile = exportQueries.tasteProfile.selectAllIncludingDeleted().awaitAsList().map { it.toExport() },
            mutedGenreChoice = exportQueries.mutedGenreChoice.select().awaitAsOneOrNull()?.toExport(),
            mutedGenres = exportQueries.mutedGenres.selectAll().awaitAsList().map { it.toExport() },
        )
        json.encodeToString(export)
    }

    // `observeSettings()` calls this from `onStart`, which runs in the collector's context. A main-dispatcher
    // collector therefore needs the IO boundary here, not only on the upstream query.
    private suspend fun ensureRow() = withContext(dispatchers.io) { settingsQueries.ensureRow() }

    /** Converts this device's legacy Muted Genres string once (ADR 0036). Idempotent, so every entry point may call it. */
    private suspend fun convertLegacyMutedGenres() = withContext(dispatchers.io) {
        mutedGenresLock.withLock {
            ensureRow()
            mutedGenres.convertLegacy(settingsQueries.selectSettings().awaitAsOne().mutedGenres)
        }
    }

    // A restored backup from a newer build can store a theme this one does not know; it is kept
    // as is (a later build reads it again) and shown as the system theme meanwhile, never thrown.
    private fun AppSettingsRow.toDomain(effectiveMutedGenres: List<MutedGenreEntry>): AppSettings = AppSettings(
        theme = AppTheme.entries.firstOrNull { it.name == theme } ?: AppTheme.SYSTEM,
        language = language,
        region = region,
        notificationsEnabled = notificationsEnabled,
        crashReportsEnabled = crashReportsEnabled,
        mutedGenres = effectiveMutedGenres,
        mutedGenresInSearch = mutedGenresInSearch,
        deviceBackupEnabled = deviceBackupEnabled,
        hiddenShelfCategories = ShelfCategory.entries.filterNotTo(mutableSetOf()) { shows(it) },
    )

    private fun AppSettingsRow.shows(category: ShelfCategory): Boolean = when (category) {
        ShelfCategory.SEASONAL -> discoverSeasonal
        ShelfCategory.EDITORIAL -> discoverEditorial
        ShelfCategory.SPOTLIGHT -> discoverSpotlight
        ShelfCategory.CHARTS -> discoverCharts
        ShelfCategory.FOR_YOU -> discoverForYou
        ShelfCategory.GENRES -> discoverGenres
        ShelfCategory.POPULAR -> discoverPopular
    }

    private fun CollectionEntryRow.toExport(): CollectionEntryExport = CollectionEntryExport(
        mediaId = mediaId,
        mediaType = mediaType,
        title = title,
        posterUrl = posterUrl,
        releaseYear = releaseYear?.toInt(),
        productionStatus = productionStatus,
        totalEpisodes = totalEpisodes.toInt(),
        airedEpisodes = airedEpisodes.toInt(),
        favorite = favorite,
        addedAtEpochMs = addedAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        revisitWillingness = revisitWillingness,
        coWatchPinned = coWatchPinned,
        genres = genres,
        runtimeMinutes = runtimeMinutes?.toInt(),
        notificationsMuted = notificationsMuted,
        rating = rating?.toInt(),
        note = note,
        deleted = deleted,
    )

    private fun TriageDecisionRow.toExport(): TriageDecisionExport = TriageDecisionExport(
        mediaId = mediaId,
        mediaType = mediaType,
        verdict = verdict,
        title = title,
        posterUrl = posterUrl,
        decidedAtEpochMs = decidedAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        resolved = resolved,
        createdEntry = createdEntry,
        entryAddedAtEpochMs = entryAddedAtEpochMs,
        tickedEpisodeIds = tickedEpisodeIds,
        deleted = deleted,
    )

    private fun EpisodeProgressRow.toExport(): EpisodeProgressExport = EpisodeProgressExport(
        episodeId = episodeId,
        mediaId = mediaId,
        seasonNumber = seasonNumber.toInt(),
        episodeNumber = episodeNumber.toInt(),
        seen = seen,
        updatedAtEpochMs = updatedAtEpochMs,
    )

    private fun TasteProfileRow.toExport(): TasteProfileItemExport = TasteProfileItemExport(
        id = id,
        kind = kind,
        value = itemValue,
        label = label,
        updatedAtEpochMs = updatedAtEpochMs,
        deleted = deleted,
    )

    private fun EpisodePlayRow.toExport(): EpisodePlayExport = EpisodePlayExport(
        episodeId = episodeId,
        mediaId = mediaId,
        watchedAtEpochMs = watchedAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        deleted = deleted,
    )

    private fun TriageSnoozeRow.toExport(): TriageSnoozeExport = TriageSnoozeExport(
        mediaId = mediaId,
        mediaType = mediaType,
        title = title,
        year = year?.toInt(),
        posterUrl = posterUrl,
        overview = overview,
        snoozedAtEpochMs = snoozedAtEpochMs,
        dueAtEpochDay = dueAtEpochDay,
        updatedAtEpochMs = updatedAtEpochMs,
        deleted = deleted,
    )

    private fun MediaListRow.toExport(): MediaListExport = MediaListExport(
        id = id,
        name = name,
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        deleted = deleted,
    )

    private fun ListEntryRow.toExport(): ListEntryExport = ListEntryExport(
        listId = listId,
        mediaId = mediaId,
        addedAtEpochMs = addedAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        deleted = deleted,
    )

    /** The legacy string a build without decisions reads, derived from the effective set (ADR 0036): the column itself is dead. */
    private fun AppSettingsRow.toExport(effectiveMutedGenres: List<MutedGenreEntry>): SettingsExport = SettingsExport(
        theme = theme,
        language = language,
        region = region,
        animationsEnabled = animationsEnabled,
        triageDeckAnimations = triageDeckAnimations,
        tickAnimations = tickAnimations,
        triageControlScheme = triageControlScheme,
        triageSnoozePeriod = triageSnoozePeriod,
        triageSnoozePlacement = triageSnoozePlacement,
        mutedGenres = MutedGenresCodec.encode(effectiveMutedGenres),
        mutedGenresInSearch = mutedGenresInSearch,
        displayPreferencesUpdatedAtEpochMs = displayPreferencesUpdatedAtEpochMs,
        discoverSeasonal = discoverSeasonal,
        discoverEditorial = discoverEditorial,
        discoverSpotlight = discoverSpotlight,
        discoverCharts = discoverCharts,
        discoverForYou = discoverForYou,
        discoverGenres = discoverGenres,
        discoverPopular = discoverPopular,
    )

    private fun MutedGenreChoiceRow.toExport(): MutedGenreChoiceExport = MutedGenreChoiceExport(
        defaultsAtChoice = defaultsAtChoice,
        updatedAtEpochMs = updatedAtEpochMs,
    )

    private fun MutedGenreRow.toExport(): MutedGenreExport = MutedGenreExport(
        mediaType = mediaType,
        genreId = genreId.toInt(),
        name = name,
        deleted = deleted,
        updatedAtEpochMs = updatedAtEpochMs,
    )

    private fun ProfileRow.toExport(): ProfileExport = ProfileExport(displayName = displayName, avatarId = avatarId)
}

/**
 * The tables [SqlDelightSettingsRepository.exportData] dumps, read off one
 * [MuvissDatabase] so the repository's constructor stays inside detekt's
 * `LongParameterList` budget however many tables the export grows to.
 */
class ExportQueries(database: MuvissDatabase) {
    val collection: CollectionEntryQueries = database.collectionEntryQueries
    val progress: EpisodeProgressQueries = database.episodeProgressQueries
    val plays: EpisodePlayQueries = database.episodePlayQueries
    val triage: TriageDecisionQueries = database.triageDecisionQueries
    val snoozes: TriageSnoozeQueries = database.triageSnoozeQueries
    val lists: MediaListQueries = database.mediaListQueries
    val profile: ProfileQueries = database.profileQueries
    val tasteProfile: TasteProfileQueries = database.tasteProfileQueries
    val mutedGenres: MutedGenreQueries = database.mutedGenreQueries
    val mutedGenreChoice: MutedGenreChoiceQueries = database.mutedGenreChoiceQueries
}
