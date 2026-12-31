@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.network.tmdb.OwnTmdbKey
import com.codingpit.muviss.core.sync.NoOpSyncBackend
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The seeded region's provenance (#1304), writer by writer. The `_regionSeeded` marker says no person, backup or
 * account has supplied the region yet, so a seeded row answers "is the region chosen?" the way an old `US` row does.
 * Every write whose region someone supplied ends it, whatever the value, including one equal to the seed; a write that
 * leaves the device's own seed in place keeps it.
 *
 * Each case starts from a row on `ES` that is either the device's seed or a choice made here, runs one writer with a
 * region equal to (`ES`) or different from (`DE`) it, and checks the marker, then whether a later legacy file on `FR`
 * replaces the region: it may only while the region is a seed (or `US`). The landed push, which needs the engine, is
 * in `:core:sync`'s `DisplayPreferencesSeededRegionSyncTest`.
 */
class RegionSeedProvenanceTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    private fun exporter(database: MuvissDatabase) = SqlDelightSettingsRepository(
        database.appSettingsQueries,
        ExportQueries(database),
        dispatchers,
        FakeClock(9_000L),
        AppVersion("1.2.3", 42L),
        database,
    )

    private fun restorer(database: MuvissDatabase) = SqlDelightBackupRestorer(database, dispatchers, NoOpWidgetRefresher)

    /** A backup from a device whose region was chosen as [region] at [stamp]; a legacy file when [stamp] is null. */
    private suspend fun backupWithRegion(region: String, stamp: Long?): String {
        val source = inMemoryDatabase()
        source.appSettingsQueries.ensureRow()
        source.appSettingsQueries.updateRegionStamped(region, stamp ?: 1L).await()
        val exported = Json.decodeFromString<MuvissDataExport>(exporter(source).exportData())
        val file = if (stamp == null) exported.copy(settings = exported.settings?.copy(displayPreferencesUpdatedAtEpochMs = null)) else exported
        return Json.encodeToString(MuvissDataExport.serializer(), file)
    }

    private enum class Start { SEEDED, CHOSEN }

    /**
     * Who writes the region, what the marker is after it, given where it started and the value it wrote, and whether
     * the seed's recorded upload ([RECORDED_UPLOAD]) is still there: only a writer that keeps the existing seed keeps
     * it. [DELETE_ALL_DATA] seeds the row again, but a fresh install has sent nothing, so its records are gone.
     */
    private enum class Writer(val after: (start: Start, region: String) -> Boolean, val keepsUploads: (start: Start) -> Boolean = { false }) {
        SETTER({ _, _ -> false }),
        STAMPED_RESTORE_WINS({ _, _ -> false }),
        STAMPED_RESTORE_LOSES({ start, _ -> start == Start.SEEDED }, { it == Start.SEEDED }),
        STAMPED_RESTORE_TIES({ start, _ -> start == Start.SEEDED }, { it == Start.SEEDED }),
        STAMPED_RESTORE_AT_RECORDED_STAMP({ _, _ -> false }),
        LEGACY_RESTORE({ _, _ -> false }),
        LEGACY_RESTORE_OF_US({ start, _ -> start == Start.SEEDED }, { it == Start.SEEDED }),
        CLEAN_PULL({ _, _ -> false }),
        CLEAN_PULL_AT_RECORDED_STAMP({ _, _ -> false }),
        OTHER_PREFERENCE({ start, _ -> start == Start.SEEDED }, { it == Start.SEEDED }),
        ENSURE_ROW_AGAIN({ start, _ -> start == Start.SEEDED }, { it == Start.SEEDED }),
        RESET({ _, _ -> false }),
        DELETE_ALL_DATA({ _, region -> region != "US" }),
    }

    private suspend fun start(database: MuvissDatabase, start: Start) {
        database.appSettingsQueries.ensureRowForRegion("ES").await()
        // An upload of the seed already recorded: every writer that ends the seed must end its uploads with it.
        database.appSettingsQueries.recordRegionSeedUpload(pushedAtEpochMs = RECORDED_UPLOAD, region = "ES").await()
        if (start == Start.CHOSEN) database.appSettingsQueries.updateRegionStamped("ES", 50L).await()
    }

    /** The seed's recorded uploads (`_regionSeedSent:<stamp>`), read raw so an orphan the gated query hides shows up. */
    private suspend fun seedUploads(database: MuvissDatabase) = database.syncCursorQueries.selectAll().awaitAsList().filter { it.tableName.startsWith("_regionSeedSent:") }.map { it.seq }

    private suspend fun write(database: MuvissDatabase, writer: Writer, region: String) {
        val queries = database.appSettingsQueries
        when (writer) {
            Writer.SETTER -> queries.updateRegionStamped(region, 1_000L).await()

            Writer.STAMPED_RESTORE_WINS -> restorer(database).restore(backupWithRegion(region, stamp = 300L))

            Writer.STAMPED_RESTORE_LOSES -> {
                queries.updateThemeStamped("DARK", 5_000L).await()
                restorer(database).restore(backupWithRegion(region, stamp = 300L))
            }

            // A backup stamped exactly like the local group: ties keep local, so nothing is written.
            Writer.STAMPED_RESTORE_TIES -> {
                queries.updateThemeStamped("DARK", 300L).await()
                restorer(database).restore(backupWithRegion(region, stamp = 300L))
            }

            // A recorded upload's stamp vouches for nothing outside the engine's merge: a backup carrying it is a choice.
            Writer.STAMPED_RESTORE_AT_RECORDED_STAMP -> restorer(database).restore(backupWithRegion(region, stamp = RECORDED_UPLOAD))

            Writer.LEGACY_RESTORE -> restorer(database).restore(backupWithRegion(region, stamp = null))

            Writer.LEGACY_RESTORE_OF_US -> restorer(database).restore(backupWithRegion("US", stamp = null))

            // What `RemoteApplier` writes for an account group that wins: clean, the account's region.
            Writer.CLEAN_PULL -> queries.restoreDisplayPreferences(
                theme = "SYSTEM",
                language = "",
                region = region,
                animationsEnabled = true,
                triageDeckAnimations = true,
                tickAnimations = true,
                triageControlScheme = "FOUR_WAY",
                triageSnoozePeriod = "ONE_WEEK",
                triageSnoozePlacement = "MIXED_IN",
                mutedGenresInSearch = false,
                stampEpochMs = 300L,
                isDirty = false,
                regionSupplied = true,
            ).await()

            // The account's group pulled at the recorded upload's stamp: a pull supplies its region whatever the stamp.
            Writer.CLEAN_PULL_AT_RECORDED_STAMP -> queries.restoreDisplayPreferences(
                theme = "SYSTEM",
                language = "",
                region = region,
                animationsEnabled = true,
                triageDeckAnimations = true,
                tickAnimations = true,
                triageControlScheme = "FOUR_WAY",
                triageSnoozePeriod = "ONE_WEEK",
                triageSnoozePlacement = "MIXED_IN",
                mutedGenresInSearch = false,
                stampEpochMs = RECORDED_UPLOAD,
                isDirty = false,
                regionSupplied = true,
            ).await()

            Writer.OTHER_PREFERENCE -> queries.updateThemeStamped("DARK", 1_000L).await()

            Writer.ENSURE_ROW_AGAIN -> queries.ensureRowForRegion(region).await()

            Writer.RESET -> queries.resetDisplayPreferences().await()

            Writer.DELETE_ALL_DATA -> {
                val erasures = DataEraseFence()
                val secrets = InMemorySecretStore()
                SqlDelightLocalDataEraser(
                    database,
                    dispatchers,
                    OwnTmdbKey(secrets, HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), erasures),
                    secrets,
                    widgetRefresher = WidgetRefresher {},
                    syncBackend = NoOpSyncBackend(),
                    erasures = erasures,
                    newRowRegion = { region },
                ).deleteAllData()
            }
        }
    }

    @Test
    fun `every writer of the region sets or ends the seed's provenance deliberately`() = runTest {
        for (start in Start.entries) {
            for (writer in Writer.entries) {
                for (region in listOf("ES", "DE")) {
                    val case = "$start, $writer, $region"
                    val database = inMemoryDatabase()
                    start(database, start)

                    write(database, writer, region)

                    val queries = database.appSettingsQueries
                    val seeded = queries.selectRegionSeeded().awaitAsOne()
                    val regionAfter = queries.selectSettings().awaitAsOne().region
                    assertEquals(writer.after(start, region), seeded, "marker after $case")
                    assertFalse(seeded && regionAfter == "US", "a seed is never US ($case)")
                    val uploads = seedUploads(database)
                    assertEquals(if (writer.keepsUploads(start)) listOf(RECORDED_UPLOAD) else emptyList(), uploads, "uploads after $case")

                    restorer(database).restore(backupWithRegion("FR", stamp = null))

                    val takesFr = seeded || regionAfter == "US"
                    assertEquals(if (takesFr) "FR" else regionAfter, queries.selectSettings().awaitAsOne().region, "a later legacy FR after $case")
                }
            }
        }
    }

    /** A legacy file supplying the seeded value is a choice: the region is marked, so a push sends it (#1304). */
    @Test
    fun `a legacy file equal to the seed is recorded as the file's choice`() = runTest {
        val database = inMemoryDatabase()
        database.appSettingsQueries.ensureRowForRegion("ES").await()

        restorer(database).restore(backupWithRegion("ES", stamp = null))

        val row = database.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("ES", row.region)
        assertEquals(DisplayPreferencesRestorer.LEGACY_RESTORE_STAMP, row.displayPreferencesUpdatedAtEpochMs)
        assertTrue(row.displayPreferencesDirty)
        assertEquals(REGION_MEMBER, database.appSettingsQueries.selectDisplayPreferencesDirtyMembers().awaitAsOne() and REGION_MEMBER)
    }

    /** A legacy `US` leaves the seed a seed and writes nothing: every older install started there. */
    @Test
    fun `a legacy file on US over a seed writes nothing`() = runTest {
        val database = inMemoryDatabase()
        database.appSettingsQueries.ensureRowForRegion("ES").await()

        restorer(database).restore(backupWithRegion("US", stamp = null))

        val row = database.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("ES", row.region)
        assertEquals(null, row.displayPreferencesUpdatedAtEpochMs)
        assertFalse(row.displayPreferencesDirty)
    }

    private companion object {
        const val REGION_MEMBER = 4L

        /** The stamp of the seed upload every case starts with. */
        const val RECORDED_UPLOAD = 20L
    }
}
