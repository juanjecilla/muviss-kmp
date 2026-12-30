package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The restore of a file from before the Muted Genres decisions (ADR 0036, #814): no marker, no decisions, no group
 * stamp, only the legacy string. The exporter converts before it writes, so such a file is built by stripping those
 * fields from an export; restoring an ordinary export would never reach the legacy branch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LegacyMutedGenresRestoreTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    private val horror = MutedGenreEntry(GenreKey(MediaType.MOVIE, "27"), "Horror")

    private fun exporter(database: MuvissDatabase) = SqlDelightSettingsRepository(
        database.appSettingsQueries,
        ExportQueries(database),
        dispatchers,
        FakeClock(9_000L),
        AppVersion("1.2.3", 42L),
        database,
    )

    private fun restorer(database: MuvissDatabase) = SqlDelightBackupRestorer(database, dispatchers, NoOpWidgetRefresher)

    private suspend fun legacyBackup(mutedGenres: String): String {
        val exported = Json.parseToJsonElement(exporter(inMemoryDatabase()).exportData()).jsonObject
        val settings = exported.getValue("settings").jsonObject
        val legacySettings = JsonObject(settings - "displayPreferencesUpdatedAtEpochMs" + ("mutedGenres" to JsonPrimitive(mutedGenres)))
        return JsonObject(exported - "mutedGenreChoice" - "mutedGenres" + ("settings" to legacySettings)).toString()
    }

    @Test
    fun `a genre id beyond Int survives a legacy conversion through export and restore`() = runTest {
        // A 64-bit id the legacy string accepts: it must come back out of the export as the same id, not 27 or any other.
        val big = 4_294_967_323L
        val source = inMemoryDatabase()
        source.appSettingsQueries.run {
            ensureRow()
            updateMutedGenres("movie:$big:Large")
        }
        val backup = exporter(source).exportData()

        val decoded = Json.decodeFromString<MuvissDataExport>(backup)
        assertEquals(listOf(big), decoded.mutedGenres.filter { it.mediaType == "movie" }.map { it.genreId })

        val fresh = inMemoryDatabase()
        restorer(fresh).restore(backup)
        assertTrue(MutedGenreEntry(GenreKey(MediaType.MOVIE, big.toString()), "Large") in MutedGenresStore(fresh).effective())
    }

    @Test
    fun `a decision with a genre id beyond Int round-trips through export and restore unchanged`() = runTest {
        val big = 4_294_967_323L
        val source = inMemoryDatabase()
        source.mutedGenreQueries.upsert("movie", big, "Large", deleted = false, isDirty = false, updatedAtEpochMs = 5_000L)

        val fresh = inMemoryDatabase()
        restorer(fresh).restore(exporter(source).exportData())

        assertTrue(MutedGenreEntry(GenreKey(MediaType.MOVIE, big.toString()), "Large") in MutedGenresStore(fresh).effective())
        assertEquals(big, fresh.mutedGenreQueries.selectOne("movie", big).executeAsOne().genreId)
    }

    @Test
    fun `a legacy backup's muted list restores onto a device that never chose`() = runTest {
        val fresh = inMemoryDatabase()

        restorer(fresh).restore(legacyBackup("movie:27:Horror"))

        assertEquals(listOf(horror), MutedGenresStore(fresh).effective())
    }

    @Test
    fun `a legacy backup's muted list never replaces a list chosen on this device`() = runTest {
        val chosen = inMemoryDatabase()
        chosen.appSettingsQueries.run {
            ensureRow()
            updateMutedGenres("tv:99:Custom")
        }

        restorer(chosen).restore(legacyBackup("movie:27:Horror"))

        // The device's own list converts first, so the backup's finds a choice already made and adds nothing.
        val custom = MutedGenreEntry(GenreKey(MediaType.TV, "99"), "Custom")
        assertEquals(listOf(custom), MutedGenresStore(chosen).effective())
    }

    @Test
    fun `a backup marker that replaces a converted list keeps the defaults that list muted`() = runTest {
        // The device's legacy list is News alone: conversion leaves News to the snapshot and tombstones Talk and
        // Reality. A backup's Talk-only marker, newer and with no decisions, must not unmute News (#814).
        val source = inMemoryDatabase()
        source.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "tv:10767:Talk", updatedAtEpochMs = 5_000L, isDirty = false)
        val backup = exporter(source).exportData()

        val device = inMemoryDatabase()
        device.appSettingsQueries.run {
            ensureRow()
            updateMutedGenres("tv:10763:News")
        }

        restorer(device).restore(backup)

        val news = MutedGenreEntry(GenreKey(MediaType.TV, "10763"), "News")
        assertEquals(listOf(news), MutedGenresStore(device).effective(), "News stays muted, Talk stays unmuted")
        assertEquals(5_000L, device.mutedGenreChoiceQueries.select().executeAsOne().updatedAtEpochMs, "the backup's marker is taken")
        val pinned = device.mutedGenreQueries.selectOne("tv", 10763L).executeAsOne()
        assertEquals(false, pinned.deleted)
        assertEquals(0L, pinned.updatedAtEpochMs, "older than any real decision, so a newer one still wins")
        assertEquals(true, pinned.isDirty, "it reaches the account with the marker")
    }

    /** A source whose decisions are newer than any legacy conversion: Talk live, Horror tombstoned, both at stamp 5000. */
    private suspend fun decisionsOnlyBackup(): String {
        val source = inMemoryDatabase()
        source.mutedGenreQueries.upsert("tv", 10767L, "Talk", deleted = false, isDirty = false, updatedAtEpochMs = 5_000L)
        source.mutedGenreQueries.upsert("movie", 27L, "Horror", deleted = true, isDirty = false, updatedAtEpochMs = 5_000L)
        return exporter(source).exportData()
    }

    @Test
    fun `a legacy restore after a decisions-only backup keeps a newer live decision the empty list would tombstone`() = runTest {
        // A decisions-only backup carries no marker, so a legacy restore on the same device still converts. Its empty
        // list would tombstone every default, Talk included, at stamp 0; the newer live Talk decision must survive.
        val device = inMemoryDatabase()
        restorer(device).restore(decisionsOnlyBackup())

        restorer(device).restore(legacyBackup(""))

        val talk = device.mutedGenreQueries.selectOne("tv", 10767L).executeAsOne()
        assertEquals(false, talk.deleted, "the newer live decision wins over stamp 0")
        assertEquals(5_000L, talk.updatedAtEpochMs)
        assertTrue(MutedGenreEntry(GenreKey(MediaType.TV, "10767"), "Talk") in MutedGenresStore(device).effective())
    }

    @Test
    fun `a legacy restore after a decisions-only backup keeps a newer tombstone the legacy list would revive`() = runTest {
        // The legacy list names Horror, but the newer tombstone the decisions-only backup carried must keep it unmuted.
        val device = inMemoryDatabase()
        restorer(device).restore(decisionsOnlyBackup())

        restorer(device).restore(legacyBackup("movie:27:Horror"))

        val horrorRow = device.mutedGenreQueries.selectOne("movie", 27L).executeAsOne()
        assertEquals(true, horrorRow.deleted, "the newer tombstone wins over the legacy list's stamp 0")
        assertEquals(5_000L, horrorRow.updatedAtEpochMs)
        assertTrue(horror !in MutedGenresStore(device).effective())
    }

    @Test
    fun `a partial backup without settings that supplies a marker keeps the custom list this device converts`() = runTest {
        // A partial backup carries a marker and no settings group, so restoreGroup never runs. The device's own
        // custom list must still convert before the marker lands; otherwise the marker hides it and the later
        // conversion skips it because the marker already exists (#814).
        val source = inMemoryDatabase()
        source.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "tv:10767:Talk", updatedAtEpochMs = 5_000L, isDirty = false)
        val exported = Json.parseToJsonElement(exporter(source).exportData()).jsonObject
        val partial = JsonObject(exported - "settings" - "mutedGenres").toString()

        val device = inMemoryDatabase()
        device.appSettingsQueries.run {
            ensureRow()
            updateMutedGenres("tv:99:Custom")
        }

        restorer(device).restore(partial)

        val custom = MutedGenreEntry(GenreKey(MediaType.TV, "99"), "Custom")
        assertTrue(custom in MutedGenresStore(device).effective(), "the device's custom mute survives the restore")
        assertEquals(5_000L, device.mutedGenreChoiceQueries.select().executeAsOne().updatedAtEpochMs, "the backup's marker is taken")
    }

    @Test
    fun `a restored marker with a non-numeric genre id never lists that genre`() = runTest {
        val source = inMemoryDatabase()
        source.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "tv:abc:Broken;tv:10767:Talk", updatedAtEpochMs = 5_000L, isDirty = false)
        val backup = exporter(source).exportData()

        val fresh = inMemoryDatabase()
        restorer(fresh).restore(backup)

        val listed = MutedGenresStore(fresh).effective()
        assertEquals(listOf(GenreKey(MediaType.TV, "10767")), listed.map { it.key }, "Broken could never be unmuted, so it is not offered")
    }
}
