package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Applying a pulled Display Preferences group to a device (ADR 0036, #801). Driven through [RemoteApplier]
 * directly: a full sync cycle pulls before it pushes, so its end state cannot tell a merge from a replacement.
 */
class DisplayPreferencesApplyTest {

    private val database = inMemoryDatabase()
    private val applier = RemoteApplier(database, FakeClock(10_000L))

    private fun settings() = database.appSettingsQueries.selectSettings().executeAsOne()

    private suspend fun apply(change: DisplayPreferencesChange) {
        applier.applyPage(SyncPage(SyncTable.DISPLAY_PREFERENCES, SyncChangeSet(displayPreferences = listOf(change)), SyncCursor(1L)))
    }

    @Test
    fun `a dirty group older than the account's copy is replaced whole and clean, not merged`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000)

        apply(change(theme = "LIGHT", language = "fr", updatedAtEpochMs = 2_000))

        val row = settings()
        assertEquals("LIGHT", row.theme)
        assertEquals("fr", row.language)
        assertEquals(2_000L, row.displayPreferencesUpdatedAtEpochMs)
        assertFalse(row.displayPreferencesDirty)
    }

    @Test
    fun `a dirty group whose stamp ties the account's copy keeps its own changed member`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000)

        apply(change(theme = "LIGHT", language = "fr", updatedAtEpochMs = 1_000))

        val row = settings()
        assertEquals("DARK", row.theme)
        assertEquals("fr", row.language)
        assertEquals(1_000L, row.displayPreferencesUpdatedAtEpochMs)
        assertTrue(row.displayPreferencesDirty)
    }

    @Test
    fun `a value this build does not know is applied as its default, never stored`() = runTest {
        database.appSettingsQueries.ensureRow()

        apply(
            change(theme = "NEON", updatedAtEpochMs = 2_000).copy(
                triageControlScheme = "FIVE_WAY",
                triageSnoozePeriod = "FOREVER",
                triageSnoozePlacement = "ANYWHERE",
            ),
        )

        val row = settings()
        assertEquals(DisplayPreferenceDefaults.THEME, row.theme)
        assertEquals(DisplayPreferenceDefaults.TRIAGE_CONTROL_SCHEME, row.triageControlScheme)
        assertEquals(DisplayPreferenceDefaults.TRIAGE_SNOOZE_PERIOD, row.triageSnoozePeriod)
        assertEquals(DisplayPreferenceDefaults.TRIAGE_SNOOZE_PLACEMENT, row.triageSnoozePlacement)
    }

    @Test
    fun `every theme the settings screen offers is kept as sent`() = runTest {
        database.appSettingsQueries.ensureRow()
        for (theme in listOf("LIGHT", "DARK", "SYSTEM")) {
            apply(change(theme = theme, updatedAtEpochMs = 2_000))
            assertEquals(theme, settings().theme)
        }
    }

    @Test
    fun `an edit stamped while its push is in flight keeps the group dirty after the pushed stamp is cleared`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000)
        // The push carries 1000; the person changes another member before it returns, in the same millisecond.
        database.appSettingsQueries.updateLanguageStamped("fr", 1_000)

        database.appSettingsQueries.clearDisplayPreferencesDirty(1_000)

        val row = settings()
        assertTrue(row.displayPreferencesDirty)
        assertEquals(1_001L, row.displayPreferencesUpdatedAtEpochMs)
    }

    @Test
    fun `stamps never move backwards, even when the clock does`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 5_000)
        database.appSettingsQueries.updateThemeStamped("LIGHT", 3_000)

        assertEquals(5_001L, settings().displayPreferencesUpdatedAtEpochMs)
    }

    private fun change(
        theme: String = DisplayPreferenceDefaults.THEME,
        language: String = DisplayPreferenceDefaults.LANGUAGE,
        updatedAtEpochMs: Long,
    ) = DisplayPreferencesChange(
        theme = theme,
        language = language,
        region = DisplayPreferenceDefaults.REGION,
        animationsEnabled = DisplayPreferenceDefaults.ANIMATIONS_ENABLED,
        triageDeckAnimations = DisplayPreferenceDefaults.TRIAGE_DECK_ANIMATIONS,
        tickAnimations = DisplayPreferenceDefaults.TICK_ANIMATIONS,
        triageControlScheme = DisplayPreferenceDefaults.TRIAGE_CONTROL_SCHEME,
        triageSnoozePeriod = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PERIOD,
        triageSnoozePlacement = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PLACEMENT,
        mutedGenresInSearch = DisplayPreferenceDefaults.MUTED_GENRES_IN_SEARCH,
        updatedAtEpochMs = updatedAtEpochMs,
    )
}
