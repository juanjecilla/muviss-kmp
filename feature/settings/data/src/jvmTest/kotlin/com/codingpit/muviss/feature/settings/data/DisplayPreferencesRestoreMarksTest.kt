@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which Display Preferences members a restore marks changed for sync (ADR 0036, #801), beside [BackupRestoreTest]:
 * a stamped restore that wins marks the whole group, a legacy fill only what it filled.
 */
class DisplayPreferencesRestoreMarksTest {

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

    private fun restorer(database: MuvissDatabase) = SqlDelightBackupRestorer(database, dispatchers, NoOpWidgetRefresher)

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
        updateMutedGenresInSearch(true)
        markDisplayPreferencesChanged(nowEpochMs = 9_000L).await()
    }

    private fun legacy(backup: String): String {
        val decoded = Json.decodeFromString<MuvissDataExport>(backup)
        return Json.encodeToString(MuvissDataExport.serializer(), decoded.copy(settings = decoded.settings?.copy(displayPreferencesUpdatedAtEpochMs = null)))
    }

    /**
     * A clean local DARK@100 and a backup DARK@300: the theme does not move, but the restored group replaces the local
     * one as a unit, so sync must send it whole over an older account group (SYSTEM@200), not hand it the theme (#801).
     */
    @Test
    fun `a newer stamped restore marks every member, even one whose value it leaves as it was`() = runTest {
        val source = newDatabase()
        source.appSettingsQueries.run {
            ensureRow()
            updateThemeStamped("DARK", nowEpochMs = 300L).await()
        }
        val backup = exporter(source).exportData()

        val local = newDatabase()
        local.appSettingsQueries.run {
            ensureRow()
            updateThemeStamped("DARK", nowEpochMs = 100L).await()
            // What a landed push leaves: the group clean, so it has no changed member.
            restoreDisplayPreferences(
                theme = "DARK",
                language = "",
                region = "US",
                animationsEnabled = true,
                triageDeckAnimations = true,
                tickAnimations = true,
                triageControlScheme = "FOUR_WAY",
                triageSnoozePeriod = "ONE_WEEK",
                triageSnoozePlacement = "MIXED_IN",
                mutedGenresInSearch = false,
                stampEpochMs = 100L,
                isDirty = false,
                regionSupplied = false,
            ).await()
        }
        assertEquals(0L, local.appSettingsQueries.selectDisplayPreferencesDirtyMembers().awaitAsOne())

        restorer(local).restore(backup)

        val row = local.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DARK", row.theme)
        assertEquals(300L, row.displayPreferencesUpdatedAtEpochMs)
        assertEquals(true, row.displayPreferencesDirty)
        assertEquals(ALL_MEMBERS, local.appSettingsQueries.selectDisplayPreferencesDirtyMembers().awaitAsOne(), "the whole restored group is offered")
    }

    @Test
    fun `a legacy fill still marks only the members it changed`() = runTest {
        val source = newDatabase()
        changePreferences(source)
        val backup = legacy(exporter(source).exportData())

        val local = newDatabase()
        local.appSettingsQueries.run {
            ensureRow()
            updateLanguage("fr")
            updateRegion("FR")
            updateAnimationsEnabled(false)
            updateTriageDeckAnimations(false)
            updateTickAnimations(false)
            updateTriageControlScheme("TWO_WAY")
            updateTriageSnoozePeriod("ONE_MONTH")
            updateTriageSnoozePlacement("FIRST")
            updateMutedGenresInSearch(true)
            // Clean and stamped, as a landed push leaves it: no member marked.
            markDisplayPreferencesChanged(nowEpochMs = 4_000L).await()
            restoreDisplayPreferences(
                theme = "SYSTEM",
                language = "fr",
                region = "FR",
                animationsEnabled = false,
                triageDeckAnimations = false,
                tickAnimations = false,
                triageControlScheme = "TWO_WAY",
                triageSnoozePeriod = "ONE_MONTH",
                triageSnoozePlacement = "FIRST",
                mutedGenresInSearch = true,
                stampEpochMs = 4_000L,
                isDirty = false,
                regionSupplied = false,
            ).await()
        }

        restorer(local).restore(backup)

        val row = local.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DARK", row.theme, "the one member still at its default is filled")
        assertEquals(true, row.displayPreferencesDirty)
        assertEquals(THEME_MEMBER, local.appSettingsQueries.selectDisplayPreferencesDirtyMembers().awaitAsOne(), "a fill is member by member")
    }

    private companion object {
        // `DisplayPreferenceMembers`' bits (AppSettings.sq): theme is 1, the ten members together 1023.
        const val THEME_MEMBER = 1L
        const val ALL_MEMBERS = 1023L
    }
}
