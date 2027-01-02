@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A backup restore of the Display Preferences group meeting sync (ADR 0036, #801), beside [DisplayPreferencesSyncTest].
 * A stamped restore that wins replaces the group as a unit, so it reaches an older account group whole, members it
 * left at the local value included; a newer account group still replaces it whole.
 */
class DisplayPreferencesRestoreSyncTest {

    private val server = FakeSupabaseServer()

    private fun device() = TestDevice(server, userId = ACCOUNT)

    private suspend fun TestDevice.setTheme(theme: String, at: Long) {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateThemeStamped(theme, at).await()
    }

    private suspend fun TestDevice.setLanguage(language: String, at: Long) {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateLanguageStamped(language, at).await()
    }

    private fun TestDevice.dirtyMembers() = database.appSettingsQueries.selectDisplayPreferencesDirtyMembers().executeAsOne()

    private fun TestDevice.settings() = database.appSettingsQueries.selectSettings().executeAsOne()

    private fun accountRow() = server.rows("display_preferences", ACCOUNT).singleOrNull()

    private fun accountText(column: String): String? = accountRow()?.get(column)?.jsonPrimitive?.content

    /**
     * What `DisplayPreferencesRestorer` writes for a backup group stamped [at] that is newer than the local one: the
     * backup's group whole, dirty, then every member marked (#801). Members not named keep the device's value.
     */
    private suspend fun TestDevice.stampedRestore(at: Long, theme: String? = null, language: String? = null, region: String? = null) {
        database.appSettingsQueries.ensureRow()
        val now = settings()
        database.appSettingsQueries.restoreDisplayPreferences(
            theme = theme ?: now.theme,
            language = language ?: now.language,
            region = region ?: now.region,
            animationsEnabled = now.animationsEnabled,
            triageDeckAnimations = now.triageDeckAnimations,
            tickAnimations = now.tickAnimations,
            triageControlScheme = now.triageControlScheme,
            triageSnoozePeriod = now.triageSnoozePeriod,
            triageSnoozePlacement = now.triageSnoozePlacement,
            mutedGenresInSearch = now.mutedGenresInSearch,
            stampEpochMs = at,
            isDirty = true,
            regionSupplied = false,
        ).await()
        database.appSettingsQueries.markEveryDisplayPreferencesMember().await()
    }

    @Test
    fun `a newer stamped restore keeps a value it shares with the local group over an older account group`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 100)
        a.sync()
        val b = device()
        b.setTheme("SYSTEM", at = 200)
        b.sync()
        assertEquals("SYSTEM", accountText("theme"))

        // A sees nothing of B's change, then restores a backup whose group is DARK@300: the theme does not move.
        a.stampedRestore(at = 300, theme = "DARK")
        a.sync()

        assertEquals("DARK", accountText("theme"), "the restored group is newer than the account's, whole")
        assertEquals(300L, accountRow()?.get("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
        assertEquals("DARK", a.settings().theme)
        assertFalse(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `a stamped restore older than the account's group is still replaced by it`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 100)
        a.sync()
        val b = device()
        b.setTheme("LIGHT", at = 400)
        b.sync()

        a.stampedRestore(at = 300, theme = "DARK")
        a.sync()

        assertEquals("LIGHT", accountText("theme"))
        assertEquals("LIGHT", a.settings().theme)
        assertEquals(400L, a.settings().displayPreferencesUpdatedAtEpochMs)
        assertFalse(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `a stamped restore that lands while the group is pushed keeps every mark for the next sync`() = runTest {
        val b = device()
        b.setLanguage("de", at = 50)
        b.sync()

        val a = device()
        a.setTheme("LIGHT", at = 100)
        var restored = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "display_preferences" && !restored) {
                restored = true
                // The backup's language is the one this device holds, so the restore changes no value.
                a.stampedRestore(at = 300, theme = "LIGHT", language = "")
            }
        }
        a.sync()
        server.onRequest = null
        assertEquals("de", accountText("language"), "the push in flight carried the merge it read")
        assertTrue(a.settings().displayPreferencesDirty, "the restore moved the stamp, so the push was not taken as its own")
        assertEquals(ALL_MEMBERS, a.dirtyMembers(), "the acknowledgement retired no mark of the restored group")

        a.sync()

        assertEquals("", accountText("language"), "the restored group reaches the account whole")
        assertEquals("LIGHT", accountText("theme"))
        assertEquals("", a.settings().language)
        assertFalse(a.settings().displayPreferencesDirty)
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val ALL_MEMBERS = 1023L
    }
}
