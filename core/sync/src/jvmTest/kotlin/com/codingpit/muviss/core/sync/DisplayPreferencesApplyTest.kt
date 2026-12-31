package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Applying a pulled Display Preferences group to a device, and marking a pushed one sent (ADR 0036, #801).
 * Driven through [RemoteApplier] and [LocalChangeLog] directly: a full sync cycle pulls before it pushes, so
 * its end state cannot tell a merge from a replacement, nor show what happens while a push is in flight.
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
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()

        apply(change(theme = "LIGHT", language = "fr", updatedAtEpochMs = 2_000))

        val row = settings()
        assertEquals("LIGHT", row.theme)
        assertEquals("fr", row.language)
        assertEquals(2_000L, row.displayPreferencesUpdatedAtEpochMs)
        assertFalse(row.displayPreferencesDirty)
    }

    @Test
    fun `a pulled copy no newer than the unsent edits leaves the dirty row as it is`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()

        apply(change(theme = "LIGHT", language = "fr", updatedAtEpochMs = 1_000))

        val row = settings()
        assertEquals("DARK", row.theme)
        assertEquals("", row.language, "a value borrowed from the account is never stored in the dirty row (#801)")
        assertEquals(1_000L, row.displayPreferencesUpdatedAtEpochMs)
        assertTrue(row.displayPreferencesDirty)
    }

    @Test
    fun `a dirty group whose stamp ties the account's copy is sent with its own changed member and the account's others`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()

        val sent = plan(change(theme = "LIGHT", language = "fr", updatedAtEpochMs = 1_000))

        assertEquals("DARK", sent?.theme)
        assertEquals("fr", sent?.language)
        assertEquals(1_000L, sent?.updatedAtEpochMs)
        assertEquals("", settings().language, "planning the push writes nothing")
    }

    @Test
    fun `a newer account copy is applied whole and clean and nothing is sent`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()

        val sent = plan(change(theme = "LIGHT", language = "fr", updatedAtEpochMs = 2_000))

        assertNull(sent)
        assertEquals("LIGHT", settings().theme)
        assertEquals("fr", settings().language)
        assertFalse(settings().displayPreferencesDirty)
    }

    @Test
    fun `a landed push writes the merged group and marks it clean`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group.copy(language = "fr"), expected = null)) { Result.success(true) }

        val row = settings()
        assertEquals("DARK", row.theme)
        assertEquals("fr", row.language)
        assertEquals(1_000L, row.displayPreferencesUpdatedAtEpochMs)
        assertFalse(row.displayPreferencesDirty)
    }

    @Test
    fun `a push the account refused because its copy moved leaves the group dirty and unmerged`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()

        val landed = LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group.copy(language = "fr"), expected = SyncCursor(7))) { Result.success(false) }

        assertFalse(landed)
        val row = settings()
        assertEquals("", row.language, "the value borrowed from the old account copy is never stored")
        assertTrue(row.displayPreferencesDirty)
    }

    @Test
    fun `a legacy restore that keeps the stamp while the push is in flight stays dirty`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group, expected = null)) {
            // A legacy backup carries no group stamp, so the restore keeps the one the push was made from.
            restoreGroup(theme = "DARK", region = "ES", stamp = 1_000)
            Result.success(true)
        }

        val row = settings()
        assertEquals("ES", row.region, "the restored value is not overwritten by what was sent")
        assertTrue(row.displayPreferencesDirty, "the restored value stays pending until a push carries it")
    }

    @Test
    fun `an OS motion default written while the push is in flight is kept and does not hold the group dirty when animations were not marked`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group.copy(language = "fr"), expected = null)) {
            database.appSettingsQueries.updateAnimationsEnabled(false)
            Result.success(true)
        }

        val row = settings()
        assertFalse(row.animationsEnabled)
        assertEquals("fr", row.language)
        assertFalse(row.displayPreferencesDirty)
    }

    @Test
    fun `a legacy restore that changes only animations while the push is in flight stays dirty`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group, expected = null)) {
            // Keeps the stamp and changes animations alone: the member the ack does not compare by value (#801).
            database.appSettingsQueries.restoreDisplayPreferences(
                theme = "DARK",
                language = DisplayPreferenceDefaults.LANGUAGE,
                region = DisplayPreferenceDefaults.REGION,
                animationsEnabled = false,
                triageDeckAnimations = DisplayPreferenceDefaults.TRIAGE_DECK_ANIMATIONS,
                tickAnimations = DisplayPreferenceDefaults.TICK_ANIMATIONS,
                triageControlScheme = DisplayPreferenceDefaults.TRIAGE_CONTROL_SCHEME,
                triageSnoozePeriod = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PERIOD,
                triageSnoozePlacement = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PLACEMENT,
                mutedGenresInSearch = DisplayPreferenceDefaults.MUTED_GENRES_IN_SEARCH,
                stampEpochMs = 1_000L,
                isDirty = true,
                regionSupplied = false,
            ).await()
            Result.success(true)
        }

        val row = settings()
        assertFalse(row.animationsEnabled)
        assertTrue(row.displayPreferencesDirty, "the restored animation choice waits for a push to carry it")
        assertEquals(DisplayPreferenceMembers.ANIMATIONS_ENABLED, read().changedMembers, "the theme the account received is no longer marked")
    }

    @Test
    fun `an OS motion default written while the push is in flight does not hold the group dirty when animations were already marked`() = runTest {
        database.appSettingsQueries.ensureRow()
        // The person chose animations on explicitly, so the member is marked in what is sent (#801).
        database.appSettingsQueries.updateAnimationsEnabledStamped(true, 1_000).await()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()
        assertEquals(DisplayPreferenceMembers.THEME or DisplayPreferenceMembers.ANIMATIONS_ENABLED, read.changedMembers)

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group.copy(language = "fr"), expected = null)) {
            database.appSettingsQueries.updateAnimationsEnabled(false)
            Result.success(true)
        }

        val row = settings()
        assertFalse(row.animationsEnabled, "the OS default is kept, not overwritten by the value sent")
        assertEquals("fr", row.language)
        assertFalse(row.displayPreferencesDirty, "an OS default is not a change, the upload is acknowledged")
    }

    @Test
    fun `a legacy restore that changes animations while the push is in flight stays dirty when animations were already marked`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateAnimationsEnabledStamped(true, 1_000).await()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()
        val stamp = checkNotNull(settings().displayPreferencesUpdatedAtEpochMs)

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group, expected = null)) {
            // Same stamp, same member mask: only the value and the mark made since the read tell it apart.
            database.appSettingsQueries.restoreDisplayPreferences(
                theme = "DARK",
                language = DisplayPreferenceDefaults.LANGUAGE,
                region = DisplayPreferenceDefaults.REGION,
                animationsEnabled = false,
                triageDeckAnimations = DisplayPreferenceDefaults.TRIAGE_DECK_ANIMATIONS,
                tickAnimations = DisplayPreferenceDefaults.TICK_ANIMATIONS,
                triageControlScheme = DisplayPreferenceDefaults.TRIAGE_CONTROL_SCHEME,
                triageSnoozePeriod = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PERIOD,
                triageSnoozePlacement = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PLACEMENT,
                mutedGenresInSearch = DisplayPreferenceDefaults.MUTED_GENRES_IN_SEARCH,
                stampEpochMs = stamp,
                isDirty = true,
                regionSupplied = false,
            ).await()
            Result.success(true)
        }

        val row = settings()
        assertFalse(row.animationsEnabled)
        assertEquals(stamp, row.displayPreferencesUpdatedAtEpochMs)
        assertTrue(row.displayPreferencesDirty, "the restored animation choice waits for a push to carry it")
        assertEquals(DisplayPreferenceMembers.ANIMATIONS_ENABLED, read().changedMembers, "only the member restored during the upload stays marked")
    }

    @Test
    fun `an OS motion default written while the push is in flight does not hold a group dirtied before members were tracked`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        // No stored mask: the marks are derived from values, so the OS write moves the derived animations bit.
        database.syncCursorQueries.deleteAll()
        val read = read()
        assertEquals(DisplayPreferenceMembers.THEME, read.changedMembers)

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group, expected = null)) {
            database.appSettingsQueries.updateAnimationsEnabled(false)
            Result.success(true)
        }

        val row = settings()
        assertFalse(row.animationsEnabled)
        assertFalse(row.displayPreferencesDirty)
    }

    @Test
    fun `an edit to one member does not send a stale copy of another the account changed since`() = runTest {
        database.appSettingsQueries.ensureRow()
        // Pulled once: the account's language, clean.
        apply(change(language = "fr", updatedAtEpochMs = 1_000))
        // The account moves to "de" (not pulled here); then the person changes the theme alone.
        database.appSettingsQueries.updateThemeStamped("DARK", 3_000).await()

        val sent = plan(change(language = "de", updatedAtEpochMs = 2_000))

        assertEquals("DARK", sent?.theme, "the member this device changed is sent")
        assertEquals("de", sent?.language, "a member it never changed takes the account's, even when it is not the default")
    }

    @Test
    fun `a member the person set back to its default is still sent over the account's`() = runTest {
        database.appSettingsQueries.ensureRow()
        apply(change(language = "fr", updatedAtEpochMs = 1_000))
        database.appSettingsQueries.updateLanguageStamped(DisplayPreferenceDefaults.LANGUAGE, 2_000).await()

        val sent = plan(change(language = "fr", updatedAtEpochMs = 1_000))

        assertEquals(DisplayPreferenceDefaults.LANGUAGE, sent?.language)
    }

    @Test
    fun `a group dirtied before members were tracked sends every member that differs from its default`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        database.appSettingsQueries.updateLanguage("es-ES")
        database.syncCursorQueries.deleteAll()

        assertEquals(DisplayPreferenceMembers.THEME or DisplayPreferenceMembers.LANGUAGE, read().changedMembers)
        val sent = plan(change(language = "fr", region = "ES", updatedAtEpochMs = 500))
        assertEquals("DARK", sent?.theme)
        assertEquals("es-ES", sent?.language)
        assertEquals("ES", sent?.region)
    }

    @Test
    fun `a cursor reset keeps the member marks, a clean group has none`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateRegionStamped("ES", 1_000).await()
        val log = LocalChangeLog(database)
        log.recordFullPull(5L)

        log.resetCursors()

        assertEquals(DisplayPreferenceMembers.REGION, read().changedMembers)
        assertNull(log.lastFullPullAt())
        assertTrue(log.loadCursors().isEmpty(), "the reserved row is never read as a cursor")

        val now = read()
        log.pushDisplayPreferences(DisplayPreferencesPush(now.group, now.changedMembers, now.group, expected = null)) { Result.success(true) }
        assertEquals(0L, database.appSettingsQueries.selectDisplayPreferencesDirtyMembers().executeAsOne())
        database.appSettingsQueries.updateThemeStamped("DARK", 2_000).await()
        assertEquals(DisplayPreferenceMembers.THEME, read().changedMembers, "marks restart from the last push")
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
    fun `an edit stamped while its push is in flight keeps the group dirty after the push lands`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val read = read()

        LocalChangeLog(database).pushDisplayPreferences(DisplayPreferencesPush(read.group, read.changedMembers, read.group, expected = null)) {
            // The push carries 1000; the person changes another member before it returns, in the same millisecond.
            database.appSettingsQueries.updateLanguageStamped("fr", 1_000).await()
            Result.success(true)
        }

        val row = settings()
        assertTrue(row.displayPreferencesDirty)
        assertEquals("fr", row.language)
        assertEquals(1_001L, row.displayPreferencesUpdatedAtEpochMs)
    }

    @Test
    fun `a group that turns dirty after the pre-push read is not sent by that push`() = runTest {
        database.appSettingsQueries.ensureRow()
        val pushed = mutableListOf<SyncChangeSet>()

        // Clean at the read, so the engine has nothing to hand over; the first edit lands mid-cycle.
        database.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        LocalChangeLog(database).pushDirty(mutedGenreChoiceStamp = null) {
            pushed += it
            Result.success(Unit)
        }

        assertTrue(pushed.none { it.displayPreferences.isNotEmpty() }, "a group the account's copy never reached waits for the next cycle")
        assertTrue(settings().displayPreferencesDirty)
    }

    @Test
    fun `stamps never move backwards, even when the clock does`() = runTest {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 5_000).await()
        database.appSettingsQueries.updateThemeStamped("LIGHT", 3_000).await()

        assertEquals(5_001L, settings().displayPreferencesUpdatedAtEpochMs)
    }

    private suspend fun read(): DirtyDisplayPreferences = checkNotNull(LocalChangeLog(database).dirtyDisplayPreferences())

    private suspend fun plan(remote: DisplayPreferencesChange?): DisplayPreferencesChange? = read().let { applier.planDisplayPreferencesPush(it.group, it.changedMembers, remote) }

    private suspend fun restoreGroup(theme: String, region: String, stamp: Long) {
        database.appSettingsQueries.restoreDisplayPreferences(
            theme = theme,
            language = DisplayPreferenceDefaults.LANGUAGE,
            region = region,
            animationsEnabled = DisplayPreferenceDefaults.ANIMATIONS_ENABLED,
            triageDeckAnimations = DisplayPreferenceDefaults.TRIAGE_DECK_ANIMATIONS,
            tickAnimations = DisplayPreferenceDefaults.TICK_ANIMATIONS,
            triageControlScheme = DisplayPreferenceDefaults.TRIAGE_CONTROL_SCHEME,
            triageSnoozePeriod = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PERIOD,
            triageSnoozePlacement = DisplayPreferenceDefaults.TRIAGE_SNOOZE_PLACEMENT,
            mutedGenresInSearch = DisplayPreferenceDefaults.MUTED_GENRES_IN_SEARCH,
            stampEpochMs = stamp,
            isDirty = true,
            regionSupplied = false,
        ).await()
    }

    private fun change(
        theme: String = DisplayPreferenceDefaults.THEME,
        language: String = DisplayPreferenceDefaults.LANGUAGE,
        region: String = DisplayPreferenceDefaults.REGION,
        updatedAtEpochMs: Long,
    ) = DisplayPreferencesChange(
        theme = theme,
        language = language,
        region = region,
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

/** Each setter marks exactly its own member, with the bit `DisplayPreferenceMembers` names (#801). */
class DisplayPreferenceMembersTest {

    @Test
    fun `each stamped setter marks its own member`() = runTest {
        val setters: List<Pair<Long, suspend (com.codingpit.muviss.core.database.MuvissDatabase) -> Unit>> = listOf(
            DisplayPreferenceMembers.THEME to { it.appSettingsQueries.updateThemeStamped("DARK", 1).await() },
            DisplayPreferenceMembers.LANGUAGE to { it.appSettingsQueries.updateLanguageStamped("fr", 1).await() },
            DisplayPreferenceMembers.REGION to { it.appSettingsQueries.updateRegionStamped("ES", 1).await() },
            DisplayPreferenceMembers.ANIMATIONS_ENABLED to { it.appSettingsQueries.updateAnimationsEnabledStamped(false, 1).await() },
            DisplayPreferenceMembers.TRIAGE_DECK_ANIMATIONS to { it.appSettingsQueries.updateTriageDeckAnimationsStamped(false, 1).await() },
            DisplayPreferenceMembers.TICK_ANIMATIONS to { it.appSettingsQueries.updateTickAnimationsStamped(false, 1).await() },
            DisplayPreferenceMembers.TRIAGE_CONTROL_SCHEME to { it.appSettingsQueries.updateTriageControlSchemeStamped("TWO_WAY", 1).await() },
            DisplayPreferenceMembers.TRIAGE_SNOOZE_PERIOD to { it.appSettingsQueries.updateTriageSnoozePeriodStamped("ONE_MONTH", 1).await() },
            DisplayPreferenceMembers.TRIAGE_SNOOZE_PLACEMENT to { it.appSettingsQueries.updateTriageSnoozePlacementStamped("AT_END", 1).await() },
            DisplayPreferenceMembers.MUTED_GENRES_IN_SEARCH to { it.appSettingsQueries.updateMutedGenresInSearchStamped(true, 1).await() },
        )
        for ((bit, set) in setters) {
            val database = inMemoryDatabase()
            database.appSettingsQueries.ensureRow()
            set(database)
            assertEquals(bit, database.appSettingsQueries.selectDisplayPreferencesDirtyMembers().executeAsOne())
        }
    }

    @Test
    fun `the OS motion default marks nothing`() = runTest {
        val database = inMemoryDatabase()
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped("DARK", 1).await()
        database.appSettingsQueries.updateAnimationsEnabled(false)

        assertEquals(DisplayPreferenceMembers.THEME, database.appSettingsQueries.selectDisplayPreferencesDirtyMembers().executeAsOne())
    }
}
