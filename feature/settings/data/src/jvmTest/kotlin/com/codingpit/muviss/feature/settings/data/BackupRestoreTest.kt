@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.settings.domain.ImportFileError
import com.codingpit.muviss.feature.settings.domain.ImportFileException
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** EPIC 29 (#72): a backup you can restore. */
@Suppress("LargeClass") // one restore suite: every case shares its database, exporter and legacy-file helpers
class BackupRestoreTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    private fun newDatabase(): MuvissDatabase = inMemoryDatabase()

    private fun exporter(database: MuvissDatabase) = SqlDelightSettingsRepository(
        database.appSettingsQueries,
        ExportQueries(database),
        dispatchers,
        FakeClock(9_000L),
        AppVersion("1.2.3", 42L),
        database,
    )

    private fun restorer(database: MuvissDatabase, widgets: WidgetRefresher = NoOpWidgetRefresher) = SqlDelightBackupRestorer(database, dispatchers, widgets)

    /** A restore can add or remove a Watch next title, so it wakes the widgets once it has committed (#1375). */
    @Test
    fun `a restore that writes a title refreshes the widgets after it commits`() = runTest {
        val widgets = object : WidgetRefresher {
            var refreshes = 0
            override suspend fun refresh() {
                refreshes++
            }
        }
        val backup = exportOf { seedEntry(it, updatedAt = 1_000L, note = "from the backup") }

        restorer(newDatabase(), widgets).restore(backup)

        assertEquals(1, widgets.refreshes)
    }

    @Test
    fun `export, wipe, restore, export again gives the same backup`() = runTest {
        val source = newDatabase()
        seedEverything(source)
        val first = exporter(source).exportData()
        // The seeded undo metadata reaches the backup itself, so the comparison below is not two defaults agreeing.
        val exportedVerdict = Json.decodeFromString<MuvissDataExport>(first).triage.single { it.mediaId == "tmdb:movie:550" }
        assertEquals(1_234L, exportedVerdict.entryAddedAtEpochMs)
        assertEquals("$SHOW/1/1@1100,$SHOW/1/2@1200", exportedVerdict.tickedEpisodeIds)

        val fresh = newDatabase()
        restorer(fresh).restore(first)
        val second = exporter(fresh).exportData()

        assertEquals(Json.decodeFromString<MuvissDataExport>(first), Json.decodeFromString<MuvissDataExport>(second))
    }

    @Test
    fun `a verdict that did not create its entry keeps that claim through a backup`() = runTest {
        val source = newDatabase()
        source.triageDecisionQueries.upsert("tmdb:movie:603", "MOVIE", "LATER", "The Matrix", null, 3_000L, true, 3_000L, false, false, false, null, "")
        val exported = exporter(source).exportData()

        val fresh = newDatabase()
        restorer(fresh).restore(exported)

        assertEquals(false, fresh.triageDecisionQueries.selectById("tmdb:movie:603").executeAsOne().createdEntry)
    }

    @Test
    fun `a decision from a backup before the claim existed restores as having created its entry`() {
        val legacy = Json.decodeFromString<TriageDecisionExport>(
            """{"mediaId":"tmdb:movie:603","mediaType":"MOVIE","verdict":"LATER","title":"The Matrix","posterUrl":null,"decidedAtEpochMs":3000,"updatedAtEpochMs":3000}""",
        )

        assertEquals(true, legacy.createdEntry)
    }

    // ---- display preferences (#392) -----------------------------------------------------------

    private suspend fun changePreferences(database: MuvissDatabase) = database.appSettingsQueries.run {
        ensureRow()
        updateTheme("DARK")
        updateLanguage("es-ES")
        updateRegion("ES")
        updateAnimationsEnabled(false)
        updateTriageDeckAnimations(false)
        updateTickAnimations(false)
        updateTriageControlScheme("TWO_WAY")
        updateTriageSnoozePeriod("ONE_MONTH")
        updateTriageSnoozePlacement("FIRST")
        updateMutedGenres("movie:27:Horror")
        updateMutedGenresInSearch(true)
        // The person changed the group, so it carries a stamp (ADR 0036). Device-bound and one-time flags
        // below are not part of a backup.
        markDisplayPreferencesChanged(nowEpochMs = 9_000L).await()
        // Device-bound and one-time flags are not part of a backup.
        updateNotificationsEnabled(true)
        updateSyncAutomatically(true)
        updateCrashReportsEnabled(false)
        updateDiscoverIntroSeen(true)
    }

    @Test
    fun `a restore on a clean database brings the display preferences back`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = exporter(source).exportData()

        val fresh = newDatabase()
        restorer(fresh).restore(backup)

        val row = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DARK", row.theme)
        assertEquals("es-ES", row.language)
        assertEquals("ES", row.region)
        assertEquals(false, row.animationsEnabled)
        assertEquals(false, row.triageDeckAnimations)
        assertEquals(false, row.tickAnimations)
        assertEquals("TWO_WAY", row.triageControlScheme)
        assertEquals("ONE_MONTH", row.triageSnoozePeriod)
        assertEquals("FIRST", row.triageSnoozePlacement)
        // The list is decisions now (ADR 0036): the effective set is what a restore must bring back.
        assertEquals(listOf(HORROR), MutedGenresStore(fresh).effective())
        assertEquals(true, row.mutedGenresInSearch)
    }

    @Test
    fun `device-bound settings and one-time hints stay out of the backup and the restore`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = exporter(source).exportData()

        val fresh = newDatabase()
        restorer(fresh).restore(backup)

        val row = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals(false, row.notificationsEnabled, "a fresh install is asked, never opted in")
        assertEquals(false, row.syncAutomatically)
        assertEquals(true, row.crashReportsEnabled)
        assertEquals(false, row.discoverIntroSeen)
    }

    /** A file as a build from before ADR 0036 wrote it: the same preferences, with no group stamp. */
    private fun legacy(backup: String): String {
        val decoded = Json.decodeFromString<MuvissDataExport>(backup)
        return Json.encodeToString(MuvissDataExport.serializer(), decoded.copy(settings = decoded.settings?.copy(displayPreferencesUpdatedAtEpochMs = null)))
    }

    @Test
    fun `a legacy file's preference already chosen on this device is kept over the backup's`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = legacy(exporter(source).exportData())

        val local = newDatabase()
        local.appSettingsQueries.ensureRow()
        local.appSettingsQueries.updateTheme("LIGHT")

        restorer(local).restore(backup)

        val row = local.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("LIGHT", row.theme, "chosen here, so the backup does not replace it")
        assertEquals("es-ES", row.language, "still at its default, so the backup fills it")
    }

    @Test
    fun `a newer backup group replaces the local group as a unit`() = runTest {
        val source = newDatabase()
        changePreferences(source) // stamped 9_000
        val backup = exporter(source).exportData()

        val local = newDatabase()
        local.appSettingsQueries.run {
            ensureRow()
            updateTheme("LIGHT")
            updateTickAnimations(true)
            markDisplayPreferencesChanged(nowEpochMs = 1_000L).await()
        }

        restorer(local).restore(backup)

        val row = local.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DARK", row.theme, "the group is one unit, so the newer backup replaces every member")
        assertEquals(false, row.tickAnimations)
        assertEquals(9_000L, row.displayPreferencesUpdatedAtEpochMs, "the restored group keeps the backup's stamp")
        assertEquals(true, row.displayPreferencesDirty, "a restored group is a change the account has not seen")
    }

    @Test
    fun `a losing group stamp still restores the muted genres, which sit outside the group`() = runTest {
        val source = newDatabase()
        changePreferences(source) // group stamped 9_000, legacy list "movie:27:Horror"
        val backup = exporter(source).exportData()

        // A newer local group keeps its own values, but a list still at its default takes the backup's.
        val newerLocal = newDatabase()
        newerLocal.appSettingsQueries.run {
            ensureRow()
            updateTheme("LIGHT")
            markDisplayPreferencesChanged(nowEpochMs = 20_000L).await()
        }
        restorer(newerLocal).restore(backup)
        val kept = newerLocal.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("LIGHT", kept.theme, "the newer local group is kept")
        assertEquals(listOf(HORROR), MutedGenresStore(newerLocal).effective(), "the list sits outside the group, so the losing stamp does not skip it")

        // A tied stamp: the group still keeps local, and a list the person already changed is kept as well.
        val tiedLocal = newDatabase()
        tiedLocal.appSettingsQueries.run {
            ensureRow()
            updateTheme("LIGHT")
            updateMutedGenres("tv:99:Custom")
            markDisplayPreferencesChanged(nowEpochMs = 9_000L).await()
        }
        restorer(tiedLocal).restore(backup)
        val tied = tiedLocal.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("LIGHT", tied.theme, "a tie keeps local")
        // The device's own list is kept, and the backup's decision for Horror merges in per row (ADR 0036).
        val custom = MutedGenreEntry(GenreKey(MediaType.TV, "99"), "Custom")
        assertEquals(setOf(custom, HORROR), MutedGenresStore(tiedLocal).effective().toSet(), "a list chosen here is never replaced, only added to")
    }

    @Test
    fun `an older or equal backup group never replaces a newer or equal local one`() = runTest {
        val source = newDatabase()
        changePreferences(source) // stamped 9_000
        val backup = exporter(source).exportData()

        listOf(9_000L, 20_000L).forEach { localStamp ->
            val local = newDatabase()
            local.appSettingsQueries.run {
                ensureRow()
                updateTheme("LIGHT")
                markDisplayPreferencesChanged(nowEpochMs = localStamp).await()
            }

            restorer(local).restore(backup)

            val row = local.appSettingsQueries.selectSettings().awaitAsOne()
            assertEquals("LIGHT", row.theme, "local stamp $localStamp is not older than the backup's 9000, so local keeps")
            assertEquals(localStamp, row.displayPreferencesUpdatedAtEpochMs)
        }
    }

    @Test
    fun `a legacy file that changes a default stamps the group 1 and marks it dirty`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = legacy(exporter(source).exportData())

        val fresh = newDatabase()
        restorer(fresh).restore(backup)

        val row = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DARK", row.theme)
        assertEquals(
            DisplayPreferencesRestorer.LEGACY_RESTORE_STAMP,
            row.displayPreferencesUpdatedAtEpochMs,
            "older than any real change, so it never beats one on the account; never 0, which is the backfill's",
        )
        assertEquals(true, row.displayPreferencesDirty)
    }

    @Test
    fun `a legacy fill onto a backfilled group stamped 0 raises it to 1, so sync cannot take it for the backfill`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = legacy(exporter(source).exportData())

        val local = newDatabase()
        local.appSettingsQueries.run {
            ensureRow()
            updateRegion("FR")
            // What 26.sqm's backfill leaves on an upgraded install that had changed a preference.
            restoreDisplayPreferences(
                theme = "SYSTEM",
                language = "",
                region = "FR",
                animationsEnabled = true,
                triageDeckAnimations = true,
                tickAnimations = true,
                triageControlScheme = "FOUR_WAY",
                triageSnoozePeriod = "ONE_WEEK",
                triageSnoozePlacement = "MIXED_IN",
                mutedGenresInSearch = false,
                stampEpochMs = 0L,
                isDirty = true,
                regionSupplied = false,
            ).await()
        }

        restorer(local).restore(backup)

        val row = local.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DARK", row.theme)
        assertEquals(DisplayPreferencesRestorer.LEGACY_RESTORE_STAMP, row.displayPreferencesUpdatedAtEpochMs)
        assertEquals(true, row.displayPreferencesDirty)
    }

    @Test
    fun `a legacy fill onto a device with its own stamp keeps that stamp and marks the group dirty`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = legacy(exporter(source).exportData())

        val local = newDatabase()
        local.appSettingsQueries.run {
            ensureRow()
            updateRegion("FR")
            markDisplayPreferencesChanged(nowEpochMs = 4_000L).await()
        }

        restorer(local).restore(backup)

        val row = local.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DARK", row.theme, "still at its default here, so the legacy file fills it")
        assertEquals("FR", row.region, "chosen here, so the legacy file keeps it")
        assertEquals(4_000L, row.displayPreferencesUpdatedAtEpochMs, "a real stamp is never lowered to 0")
        assertEquals(true, row.displayPreferencesDirty)
    }

    /** A legacy file (no group stamp) from a device whose region was [region]. */
    private suspend fun legacyFileWithRegion(region: String): String {
        val source = newDatabase()
        source.appSettingsQueries.ensureRow()
        source.appSettingsQueries.updateRegion(region)
        return legacy(exporter(source).exportData())
    }

    @Test
    fun `a legacy file replaces a region that was only seeded from the device`() = runTest {
        val backup = legacyFileWithRegion("FR")
        val fresh = newDatabase()
        fresh.appSettingsQueries.ensureRowForRegion("ES").await()

        restorer(fresh).restore(backup)

        val row = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("FR", row.region)
        assertEquals(DisplayPreferencesRestorer.LEGACY_RESTORE_STAMP, row.displayPreferencesUpdatedAtEpochMs)
    }

    @Test
    fun `a legacy file keeps a region chosen on this device`() = runTest {
        val backup = legacyFileWithRegion("FR")
        val local = newDatabase()
        local.appSettingsQueries.ensureRowForRegion("ES").await()
        local.appSettingsQueries.updateRegionStamped("ES", 4_000L).await()

        restorer(local).restore(backup)

        assertEquals("ES", local.appSettingsQueries.selectSettings().awaitAsOne().region)
    }

    /** The theme moves the group stamp, but it is not a region choice: the seed still yields (#1304). */
    @Test
    fun `a legacy file replaces a seeded region after only the theme changed`() = runTest {
        val backup = legacyFileWithRegion("FR")
        val fresh = newDatabase()
        fresh.appSettingsQueries.ensureRowForRegion("ES").await()
        fresh.appSettingsQueries.updateThemeStamped("DARK", 4_000L).await()

        restorer(fresh).restore(backup)

        val row = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("FR", row.region)
        assertEquals("DARK", row.theme)
        assertFalse(fresh.appSettingsQueries.selectRegionSeeded().awaitAsOne(), "a restored region is no longer the seed")
    }

    /** `US` in a legacy file is what every older install started on, so it says nothing about a choice. */
    @Test
    fun `a legacy file on the old default region leaves the device's seeded region`() = runTest {
        val backup = legacyFileWithRegion("US")
        val fresh = newDatabase()
        fresh.appSettingsQueries.ensureRowForRegion("ES").await()

        restorer(fresh).restore(backup)

        val row = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("ES", row.region)
        assertEquals(null, row.displayPreferencesUpdatedAtEpochMs)
    }

    @Test
    fun `a legacy file that changes nothing leaves the group clean and unstamped`() = runTest {
        val source = newDatabase()
        source.appSettingsQueries.ensureRow()
        val backup = legacy(exporter(source).exportData())

        val fresh = newDatabase()
        restorer(fresh).restore(backup)

        val row = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals(null, row.displayPreferencesUpdatedAtEpochMs)
        assertEquals(false, row.displayPreferencesDirty)
    }

    @Test
    fun `a restored muted list merges per row, and a tombstone keeps its unmute`() = runTest {
        val source = newDatabase()
        source.mutedGenreQueries.upsert("tv", 10767L, "Talk", deleted = true, isDirty = false, updatedAtEpochMs = 5_000L) // unmuted
        source.mutedGenreQueries.upsert("movie", 27L, "Horror", deleted = false, isDirty = false, updatedAtEpochMs = 3_000L) // muted
        source.mutedGenreQueries.upsert("tv", 10763L, "News", deleted = false, isDirty = false, updatedAtEpochMs = 2_000L)
        val backup = exporter(source).exportData()

        val local = newDatabase()
        local.mutedGenreQueries.upsert("movie", 27L, "Horror", deleted = true, isDirty = false, updatedAtEpochMs = 4_000L) // unmuted later here
        local.mutedGenreQueries.upsert("tv", 10767L, "Talk", deleted = false, isDirty = false, updatedAtEpochMs = 1_000L) // muted, older

        restorer(local).restore(backup)

        val rows = local.mutedGenreQueries.selectAll().awaitAsList().associateBy { it.mediaType to it.genreId }
        assertEquals(true, rows.getValue("movie" to 27L).deleted, "the local unmute is newer than the backup's mute")
        assertEquals(true, rows.getValue("tv" to 10767L).deleted, "the backup's unmute is newer than the local mute")
        assertEquals(false, rows.getValue("tv" to 10763L).deleted, "a decision this device never made is inserted")
        assertEquals(true, rows.getValue("tv" to 10763L).isDirty, "a restored decision reaches the account")
    }

    @Test
    fun `the choice marker is taken when the device has none, and the earlier choice wins otherwise`() = runTest {
        val source = newDatabase()
        source.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "tv:10767:Talk", updatedAtEpochMs = 5_000L, isDirty = false)
        val backup = exporter(source).exportData()

        val fresh = newDatabase()
        restorer(fresh).restore(backup)
        val taken = fresh.mutedGenreChoiceQueries.select().awaitAsOne()
        assertEquals("tv:10767:Talk", taken.defaultsAtChoice)
        assertEquals(true, taken.isDirty, "the restored marker is dirty with the backup's stamp")

        // ADR 0036, #813: the device that chose first keeps its snapshot. The backup's 5_000 is earlier than 9_000, so it wins...
        val later = newDatabase()
        later.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "", updatedAtEpochMs = 9_000L, isDirty = false)
        restorer(later).restore(backup)
        assertEquals("tv:10767:Talk", later.mutedGenreChoiceQueries.select().awaitAsOne().defaultsAtChoice, "the backup's earlier choice replaces a later local one")

        // ...and an earlier local choice stays, whatever the backup's stamp is.
        val earlier = newDatabase()
        earlier.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "", updatedAtEpochMs = 1_000L, isDirty = false)
        restorer(earlier).restore(backup)
        assertEquals("", earlier.mutedGenreChoiceQueries.select().awaitAsOne().defaultsAtChoice, "the local marker is the earlier choice, so it stays")
    }

    @Test
    fun `an export carries the group stamp, the choice marker and the decisions`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        source.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "tv:10767:Talk", updatedAtEpochMs = 6_000L, isDirty = true)
        source.mutedGenreQueries.upsert("movie", 27L, "Horror", deleted = false, isDirty = true, updatedAtEpochMs = 7_000L)

        val decoded = Json.decodeFromString<MuvissDataExport>(exporter(source).exportData())

        assertEquals(9_000L, decoded.settings?.displayPreferencesUpdatedAtEpochMs)
        assertEquals(MutedGenreChoiceExport(defaultsAtChoice = "tv:10767:Talk", updatedAtEpochMs = 6_000L), decoded.mutedGenreChoice)
        assertEquals(listOf(MutedGenreExport("movie", 27, "Horror", deleted = false, updatedAtEpochMs = 7_000L)), decoded.mutedGenres)
    }

    @Test
    fun `restoring the same backup twice changes nothing the second time`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = exporter(source).exportData()
        val fresh = newDatabase()

        restorer(fresh).restore(backup)
        val first = fresh.appSettingsQueries.selectSettings().awaitAsOne()
        restorer(fresh).restore(backup)

        assertEquals(first, fresh.appSettingsQueries.selectSettings().awaitAsOne())
    }

    @Test
    fun `a v1 export still restores`() = runTest {
        val v1 = javaClass.getResource("/backups/v1-export.json")!!.readText()
        val database = newDatabase()

        val summary = restorer(database).summarize(v1)
        val result = restorer(database).restore(v1)

        assertEquals(1, summary.formatVersion)
        assertEquals(2, summary.titleCount)
        assertEquals(2, summary.episodeCount)
        assertEquals(0, result.kept)
        assertEquals(listOf("Game of Thrones", "The Matrix"), database.collectionEntryQueries.selectAll().awaitAsList().map { it.title }.sorted())
        assertEquals(2L, database.episodeProgressQueries.countSeenForMedia("tmdb:tv:1399").awaitAsOne())
        assertEquals(2, database.episodePlayQueries.selectAll().awaitAsList().size)
        assertEquals("SKIP", database.triageDecisionQueries.selectById("tmdb:movie:550").awaitAsOne().verdict)
    }

    @Test
    fun `an older backup never overwrites a newer local row`() = runTest {
        val database = newDatabase()
        val backup = exportOf { seedEntry(it, updatedAt = 1_000L, note = "from the backup") }
        seedEntry(database, updatedAt = 5_000L, note = "edited since")

        val result = restorer(database).restore(backup)

        assertEquals("edited since", database.collectionEntryQueries.selectById(MATRIX).awaitAsOne().note)
        assertEquals(1, result.kept)
    }

    /** #1975: only the provider is trusted to say which genres a title has. The names cover the row until a refresh. */
    @Test
    fun `a restore on a clean device leaves the backup genre ids out and keeps the names`() = runTest {
        val backup = exportOf { seedEntry(it, updatedAt = 1_000L, genreIds = "18") }
        val fresh = newDatabase()

        val result = restorer(fresh).restore(backup)

        val row = fresh.collectionEntryQueries.selectById(MATRIX).awaitAsOne()
        assertEquals("", row.genreIds, "ids from a file are not trusted")
        assertEquals("Action", row.genres, "the names are what Next Pick maps until a refresh")
        assertTrue(row.isDirty, "the row is still queued to sync")
        assertEquals(1, result.restored)
    }

    @Test
    fun `a winning backup row with other genre ids keeps the ids this device already holds`() = runTest {
        val backup = exportOf { seedEntry(it, updatedAt = 2_000L, note = "from the backup", genreIds = "18") }
        val local = newDatabase()
        seedEntry(local, updatedAt = 1_000L, note = "stale", genreIds = "878,28")

        restorer(local).restore(backup)

        val row = local.collectionEntryQueries.selectById(MATRIX).awaitAsOne()
        assertEquals("878,28", row.genreIds, "the file neither replaces nor erases them")
        assertEquals("from the backup", row.note, "the rest of the row still merges")
        assertEquals(2_000L, row.updatedAtEpochMs)
    }

    @Test
    fun `a backup from before genre ids restores, and keeps the ids this device already holds for the row`() = runTest {
        // A v2 file written before #565: the collection rows carry no `genreIds` key at all.
        val backup = withoutGenreIds(exportOf { seedEntry(it, updatedAt = 2_000L) })
        val local = newDatabase()
        seedEntry(local, updatedAt = 1_000L, genreIds = "878,28")

        val result = restorer(local).restore(backup)

        val row = local.collectionEntryQueries.selectById(MATRIX).awaitAsOne()
        assertEquals("878,28", row.genreIds, "an empty id must not erase the ids this device holds")
        assertEquals(2_000L, row.updatedAtEpochMs, "the backup row still wins on its stamp, so the restore did take it")
        assertEquals(1, result.restored)
    }

    @Test
    fun `a newer backup row replaces an older local one, and is left to sync`() = runTest {
        val database = newDatabase()
        val backup = exportOf { seedEntry(it, updatedAt = 5_000L, note = "from the backup") }
        seedEntry(database, updatedAt = 1_000L, note = "stale")

        restorer(database).restore(backup)

        val row = database.collectionEntryQueries.selectById(MATRIX).awaitAsOne()
        assertEquals("from the backup", row.note)
        assertTrue(row.isDirty, "a restored row is a change the server has not seen")
    }

    @Test
    fun `restoring the same file twice changes nothing the second time`() = runTest {
        val source = newDatabase()
        seedEverything(source)
        val backup = exporter(source).exportData()
        val database = newDatabase()

        restorer(database).restore(backup)
        val second = restorer(database).restore(backup)

        assertEquals(0, second.restored)
    }

    @Test
    fun `an older backup without the rewatch mark does not clear it`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf { it.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 2_000L, false, false, false, false) }
        val database = newDatabase()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 1_100L, false, false, true, false)

        restorer(database).restore(backup)

        val restored = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertEquals(2_000L, restored.updatedAtEpochMs)
        assertTrue(restored.rewatch)
    }

    @Test
    fun `a backup's rewatch mark lands even when the local viewing wins`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf { it.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 1_100L, false, false, true, false) }
        val database = newDatabase()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 3_000L, false, false, false, false)

        restorer(database).restore(backup)

        val local = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertTrue(local.rewatch)
        assertEquals(3_000L, local.updatedAtEpochMs, "the rest of the newer local row stays")
        assertTrue(local.isDirty, "the server may not have the mark yet")
    }

    @Test
    fun `a newer merge tombstone in a backup does not hide a marked viewing`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf { it.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 3_000L, false, true, false, true) }
        val database = newDatabase()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 1_100L, false, false, true, false)

        restorer(database).restore(backup)

        val local = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertFalse(local.deleted)
        assertTrue(local.rewatch)
        assertTrue(local.isDirty)
        assertTrue(local.merged, "a merge's revival, so the server refuses it over a removal by the person")
    }

    @Test
    fun `a marked backup row that loses to a local merge tombstone brings the viewing back`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf { it.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 1_100L, false, false, true, false) }
        val database = newDatabase()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 3_000L, false, true, false, true)

        restorer(database).restore(backup)

        val local = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertFalse(local.deleted)
        assertTrue(local.rewatch)
        assertTrue(local.merged)
    }

    /** Seen, with a later viewing that keeps it seen whatever happens to the one at 1100 (#1709). */
    private suspend fun seenWithARewatch(): MuvissDatabase = newDatabase().also { database ->
        seedTick(database, "$SHOW/1/1", 1)
        database.episodePlayQueries.upsert("$SHOW/1/1@9000", "$SHOW/1/1", SHOW, 9_000L, 9_000L, false, false, true, false)
    }

    @Test
    fun `a newer merge revival in a backup does not replace a removal by the person`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf { it.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 3_000L, false, false, false, true) }
        val database = seenWithARewatch()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 2_000L, false, true, false, false)

        restorer(database).restore(backup)

        val local = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertTrue(local.deleted)
        assertFalse(local.merged)
        assertEquals(2_000L, local.updatedAtEpochMs)
    }

    @Test
    fun `an older marked removal by the person in a backup beats a local merge tombstone`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf { it.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 1_500L, false, true, true, false) }
        val database = seenWithARewatch()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 3_000L, false, true, false, true)

        restorer(database).restore(backup)

        val local = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertTrue(local.deleted, "the marked merge tombstone is not revived: the person removed it")
        assertFalse(local.merged)
        assertTrue(local.rewatch)
        assertTrue(local.isDirty)
        assertEquals(3_000L, local.updatedAtEpochMs)
        assertEquals(1_500L, local.removedAtEpochMs, "when the person removed it, which the merge compares later viewings with")
        assertEquals(0, restorer(database).restore(backup).restored, "a second restore of the same file is a no-op")
    }

    /** #1709 r5 (5068009384): the file's inferred removal outranks the device's unmarked merge revival, as on the server. */
    @Test
    fun `an older inferred removal in a backup beats a newer unmarked merge revival`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf {
            it.episodePlayQueries.upsertFromElsewhere(play, "$SHOW/1/1", SHOW, 1_100L, 4_000L, false, true, false, true, 3_000L)
        }
        val database = seenWithARewatch()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 5_000L, false, false, false, true)

        restorer(database).restore(backup)

        val local = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertTrue(local.deleted)
        assertTrue(local.merged, "still inferred: a marked copy may bring it back")
        assertEquals(3_000L, local.removedAtEpochMs)
        assertEquals(5_000L, local.updatedAtEpochMs)
        assertEquals(0, restorer(database).restore(backup).restored, "a second restore of the same file is a no-op")
    }

    @Test
    fun `an inferred removal in a backup does not beat a marked revival`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf {
            it.episodePlayQueries.upsertFromElsewhere(play, "$SHOW/1/1", SHOW, 1_100L, 4_000L, false, true, false, true, 3_000L)
        }
        val database = seenWithARewatch()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 5_000L, false, false, true, true)

        restorer(database).restore(backup)

        assertFalse(database.episodePlayQueries.selectById(play).awaitAsOne().deleted)
    }

    @Test
    fun `a newer merge tombstone in a backup does not replace a marked removal by the person`() = runTest {
        val play = "$SHOW/1/1@1100"
        val backup = exportOf { it.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 3_000L, false, true, false, true) }
        val database = seenWithARewatch()
        database.episodePlayQueries.upsert(play, "$SHOW/1/1", SHOW, 1_100L, 1_500L, false, true, true, false)

        restorer(database).restore(backup)

        val local = database.episodePlayQueries.selectById(play).awaitAsOne()
        assertTrue(local.deleted)
        assertFalse(local.merged)
        assertEquals(1_500L, local.updatedAtEpochMs)
    }

    @Test
    fun `ticks that outnumber the restored snapshot's aired count raise it`() = runTest {
        // A local snapshot newer than the backup's, but older in what it knows has aired.
        val database = newDatabase()
        val backup = exportOf { db ->
            seedEntry(db, mediaId = SHOW, mediaType = "TV", updatedAt = 1_000L, aired = 2L)
            seedTick(db, "$SHOW/1/1", 1)
            seedTick(db, "$SHOW/1/2", 2)
        }
        seedEntry(database, mediaId = SHOW, mediaType = "TV", updatedAt = 5_000L, aired = 1L)

        restorer(database).restore(backup)

        assertEquals(2L, database.collectionEntryQueries.selectById(SHOW).awaitAsOne().airedEpisodes)
    }

    @Test
    fun `a backup from a newer version is refused, not half-read`() = runTest {
        val future = """{"formatVersion": 99, "exportedAtEpochMs": 1, "collection": [], "progress": []}"""

        val e = assertFailsWith<ImportFileException> { restorer(newDatabase()).restore(future) }
        assertEquals(ImportFileError.NewerBackupVersion, e.kind)
    }

    @Test
    fun `a malformed backup is reported, not thrown raw`() = runTest {
        val e = assertFailsWith<ImportFileException> { restorer(newDatabase()).restore("""{"exportedAtEpochMs": "yesterday"}""") }
        assertEquals(ImportFileError.UnreadableBackup, e.kind)
    }

    @Test
    fun `the profile is restored only over an untouched one`() = runTest {
        val backup = exportOf { db ->
            db.profileQueries.ensureRow()
            db.profileQueries.updateDisplayName("From backup")
        }
        val untouched = newDatabase()
        val renamed = newDatabase().also {
            it.profileQueries.ensureRow()
            it.profileQueries.updateDisplayName("Chosen here")
        }

        restorer(untouched).restore(backup)
        restorer(renamed).restore(backup)

        assertEquals("From backup", untouched.profileQueries.selectProfile().awaitAsOne().displayName)
        assertEquals("Chosen here", renamed.profileQueries.selectProfile().awaitAsOne().displayName)
    }

    /** The same backup with the `genreIds` key dropped from every collection row, as a file from before #565 has it. */
    private fun withoutGenreIds(backup: String): String {
        val root = Json.parseToJsonElement(backup).jsonObject
        val rows = root.getValue("collection").jsonArray.map { JsonObject(it.jsonObject - "genreIds") }
        return JsonObject(root + ("collection" to JsonArray(rows))).toString()
    }

    private suspend fun exportOf(seed: suspend (MuvissDatabase) -> Unit): String {
        val database = newDatabase()
        seed(database)
        return exporter(database).exportData()
    }

    private suspend fun seedEverything(database: MuvissDatabase) {
        seedEntry(database, updatedAt = 1_000L, note = "Watch with popcorn", rating = 9L)
        seedEntry(database, mediaId = SHOW, mediaType = "TV", updatedAt = 1_000L, aired = 2L)
        seedTick(database, "$SHOW/1/1", 1)
        seedTick(database, "$SHOW/1/2", 2)
        database.episodePlayQueries.upsert("$SHOW/1/1@1100", "$SHOW/1/1", SHOW, 1_100L, 1_100L, false, false, false, false)
        database.episodePlayQueries.upsert("$SHOW/1/2@1200", "$SHOW/1/2", SHOW, 1_200L, 1_200L, false, false, true, false)
        database.mediaListQueries.upsertList("list-1", "Rainy day", 1_000L, 1_000L, false, false)
        database.mediaListQueries.upsertEntry("list-1", MATRIX, 1_500L, 1_500L, false, false)
        // Undo metadata that is not the default on any field: a stamp, and two viewing ids (#902, #790). The round trip
        // must carry both, and the first-export assertion below would fail if a mapping dropped either.
        database.triageDecisionQueries.upsert(
            "tmdb:movie:550", "MOVIE", "SKIP", "Fight Club", null, 2_000L, true, 2_000L, false, false, true, 1_234L,
            "$SHOW/1/1@1100,$SHOW/1/2@1200",
        )
        database.triageSnoozeQueries.upsert("tmdb:movie:1", "MOVIE", "Later", 2020L, null, null, 3_000L, 20_100L, 3_000L, false, false)
        database.profileQueries.ensureRow()
        database.profileQueries.updateDisplayName("Juanje")
    }

    @Suppress("LongParameterList") // one row, named at each call site
    private suspend fun seedEntry(
        database: MuvissDatabase,
        mediaId: String = MATRIX,
        mediaType: String = "MOVIE",
        updatedAt: Long,
        note: String? = null,
        rating: Long? = null,
        aired: Long = 1L,
        genreIds: String = "",
    ) {
        database.collectionEntryQueries.upsert(
            mediaId = mediaId,
            mediaType = mediaType,
            title = mediaId,
            posterUrl = null,
            releaseYear = 1999L,
            productionStatus = "RELEASED",
            totalEpisodes = aired,
            airedEpisodes = aired,
            favorite = false,
            genres = "Action",
            runtimeMinutes = 136L,
            addedAtEpochMs = 1_000L,
            updatedAtEpochMs = updatedAt,
            isDirty = false,
            deleted = false,
            notificationsMuted = false,
            rating = rating,
            note = note,
            revisitWillingness = null,
            coWatchPinned = false,
            genreIds = genreIds,
        )
    }

    private suspend fun seedTick(database: MuvissDatabase, episodeId: String, episode: Long) {
        database.episodeProgressQueries.upsert(episodeId, SHOW, 1L, episode, true, 1_000L + episode * 100, false)
    }

    private companion object {
        const val MATRIX = "tmdb:movie:603"
        const val SHOW = "tmdb:tv:1399"
    }
}

private val HORROR = MutedGenreEntry(GenreKey(MediaType.MOVIE, "27"), "Horror")
