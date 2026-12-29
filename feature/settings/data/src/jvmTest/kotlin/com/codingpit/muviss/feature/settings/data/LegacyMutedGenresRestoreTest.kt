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
}
