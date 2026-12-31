@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sync coverage for the Display Preferences group (ADR 0036, #643). Two real [TestDevice]s share one
 * [FakeSupabaseServer], so each assertion is about what a person sees across devices, through the real
 * backend's wire format and the real engine's order.
 *
 * Stamps are passed explicitly to the stamped writes, so each test states the order of its edits.
 */
class DisplayPreferencesSyncTest {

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

    private suspend fun TestDevice.setRegion(region: String, at: Long) {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateRegionStamped(region, at).await()
    }

    private fun TestDevice.dirtyMembers() = database.appSettingsQueries.selectDisplayPreferencesDirtyMembers().executeAsOne()

    /** A backfilled group (`26.sqm`): stamp 0, dirty, with the given values. A legacy restore writes 1 since #801. */
    private suspend fun TestDevice.restoreLegacyGroup(theme: String, language: String) {
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.restoreDisplayPreferences(
            theme = theme,
            language = language,
            region = "US",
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

    /** What a legacy restore writes since #801: the given region over the device's group, stamp 1, dirty. */
    private suspend fun TestDevice.legacyRestoreRegion(region: String) {
        val now = settings()
        database.appSettingsQueries.restoreDisplayPreferences(
            theme = now.theme,
            language = now.language,
            region = region,
            animationsEnabled = now.animationsEnabled,
            triageDeckAnimations = now.triageDeckAnimations,
            tickAnimations = now.tickAnimations,
            triageControlScheme = now.triageControlScheme,
            triageSnoozePeriod = now.triageSnoozePeriod,
            triageSnoozePlacement = now.triageSnoozePlacement,
            mutedGenresInSearch = now.mutedGenresInSearch,
            stampEpochMs = maxOf(now.displayPreferencesUpdatedAtEpochMs ?: 0L, 1L),
            isDirty = true,
            regionSupplied = false,
        ).await()
    }

    /** Another device's group reaching the account, written straight to the server as its push would land. */
    private fun seedAccountGroup(language: String, region: String, at: Long) = server.seed("display_preferences", ACCOUNT, accountGroup(language, region, at))

    private fun accountGroup(language: String, region: String, at: Long) = buildJsonObject {
        put("theme", "SYSTEM")
        put("language", language)
        put("region", region)
        put("animations_enabled", true)
        put("triage_deck_animations", true)
        put("tick_animations", true)
        put("triage_control_scheme", "FOUR_WAY")
        put("triage_snooze_period", "ONE_WEEK")
        put("triage_snooze_placement", "MIXED_IN")
        put("muted_genres_in_search", false)
        put("updated_at_epoch_ms", at)
    }

    private fun TestDevice.settings() = database.appSettingsQueries.selectSettings().executeAsOne()

    /** One account's stored group, as the server holds it, or null. */
    private fun accountRow() = server.rows("display_preferences", ACCOUNT).singleOrNull()

    private fun accountText(column: String): String? = accountRow()?.get(column)?.jsonPrimitive?.content

    @Test
    fun `a dirty group is pushed and then marked clean`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)

        a.sync()

        assertEquals("DARK", accountText("theme"))
        assertFalse(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `a device that never changed a preference pushes no group`() = runTest {
        val fresh = device()
        fresh.database.appSettingsQueries.ensureRow()

        fresh.sync()
        fresh.sync()

        assertTrue(server.requestsTo("display_preferences").none { it.isUpsert }, "defaults are never data (ADR 0036)")
        assertNull(accountRow())
    }

    @Test
    fun `a clean group on the account reaches a device that never changed it`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        a.sync()

        val b = device()
        b.sync()

        assertEquals("DARK", b.settings().theme)
        assertEquals(1_000L, b.settings().displayPreferencesUpdatedAtEpochMs)
        assertFalse(b.settings().displayPreferencesDirty, "a pulled group is the account's, not a change")
    }

    @Test
    fun `a first change on a new device does not carry its defaults over the account's values`() = runTest {
        val a = device()
        a.setLanguage("fr", at = 1_000)
        a.sync()

        val b = device()
        b.setTheme("DARK", at = 2_000)
        b.sync()

        assertEquals("DARK", b.settings().theme, "the device's own change is kept")
        assertEquals("fr", b.settings().language, "a member the device never changed yields to the account")
        assertEquals("fr", accountText("language"))
        assertEquals("DARK", accountText("theme"))
    }

    @Test
    fun `a pull onto a fresh device writes no device switch`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        a.database.appSettingsQueries.updateNotificationsEnabled(true)
        a.database.appSettingsQueries.updateDeviceBackupEnabled(true)
        a.database.appSettingsQueries.updateCrashReportsEnabled(false)
        a.database.appSettingsQueries.updateSyncAutomatically(true)
        a.database.appSettingsQueries.updateOnboardingCompleted(true)
        a.sync()

        val b = device()
        b.database.appSettingsQueries.ensureRow()
        b.sync()

        val settings = b.settings()
        assertEquals("DARK", settings.theme)
        assertFalse(settings.notificationsEnabled)
        assertFalse(settings.deviceBackupEnabled)
        assertTrue(settings.crashReportsEnabled, "crash consent is this install's own")
        assertFalse(settings.syncAutomatically)
        assertFalse(settings.onboardingCompleted)
    }

    @Test
    fun `an unsent local edit newer than the pulled group keeps its own value`() = runTest {
        val a = device()
        a.setTheme("LIGHT", at = 1_000)
        a.sync()

        val b = device()
        b.setLanguage("fr", at = 3_000)
        b.sync()

        a.setTheme("DARK", at = 5_000)
        a.sync()

        assertEquals("DARK", a.settings().theme)
        assertEquals("fr", a.settings().language)
        assertEquals("DARK", accountText("theme"))
    }

    @Test
    fun `concurrent edits to one member resolve by stamp, the later one winning`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 3_000)
        val b = device()
        b.setTheme("LIGHT", at = 2_000)
        b.sync()

        a.sync()

        assertEquals("DARK", a.settings().theme)
        assertEquals("DARK", accountText("theme"))
    }

    @Test
    fun `an unsent edit older than the account's group is replaced by it, the accepted cost of one row`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        val b = device()
        b.setTheme("LIGHT", at = 2_000)
        b.sync()

        a.sync()

        assertEquals("LIGHT", a.settings().theme)
        assertFalse(a.settings().displayPreferencesDirty)
        assertEquals("LIGHT", accountText("theme"))
    }

    @Test
    fun `an older unsent group the account does not take converges on the account's copy after the cycle`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        val b = device()
        b.setTheme("LIGHT", at = 2_000)
        b.sync()

        // The older group cannot overwrite the account's: whatever reaches the server, the account keeps 2000.
        a.sync()
        assertEquals("LIGHT", accountText("theme"))
        assertEquals(2_000L, accountRow()?.get("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())

        // A third device that has never changed anything reads the account's copy, so no device stays apart.
        val c = device()
        c.sync()
        assertEquals("LIGHT", c.settings().theme)
        assertFalse(c.settings().displayPreferencesDirty)
        assertFalse(a.settings().displayPreferencesDirty)
        assertEquals("LIGHT", a.settings().theme)
    }

    @Test
    fun `a group stamped 0 is replaced whole by the account's copy, never merged`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        a.sync()

        val b = device()
        b.restoreLegacyGroup(theme = "LIGHT", language = "de")

        b.sync()

        assertEquals("DARK", b.settings().theme)
        assertEquals("", b.settings().language, "the account's language, not the restored one")
        assertEquals(1_000L, b.settings().displayPreferencesUpdatedAtEpochMs)
        assertFalse(b.settings().displayPreferencesDirty)
    }

    @Test
    fun `a group stamped 0 is pushed when the account has none`() = runTest {
        val b = device()
        b.restoreLegacyGroup(theme = "LIGHT", language = "")

        b.sync()

        assertEquals("LIGHT", accountText("theme"))
        assertFalse(b.settings().displayPreferencesDirty)
    }

    @Test
    fun `a first edit made while an earlier table uploads is not sent until it has read the account's copy`() = runTest {
        val a = device()
        a.setLanguage("fr", at = 1_000)
        a.sync()

        val b = device()
        b.saveEntry("tmdb:movie:603")
        var edited = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "collection_entry" && !edited) {
                edited = true
                b.setTheme("DARK", at = 2_000)
            }
        }
        b.sync()
        server.onRequest = null

        assertEquals("fr", accountText("language"), "the account's language is not overwritten by this device's default")
        assertEquals("SYSTEM", accountText("theme"), "the group that missed the read waited")
        assertTrue(b.settings().displayPreferencesDirty)

        b.sync()

        assertEquals("DARK", accountText("theme"))
        assertEquals("fr", accountText("language"))
        assertEquals("fr", b.settings().language)
        assertFalse(b.settings().displayPreferencesDirty)
    }

    @Test
    fun `a legacy restore that lands while the group is pushed reaches the account on the next sync`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        var restored = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "display_preferences" && !restored) {
                restored = true
                // A legacy backup has no group stamp, so the restore keeps the one being pushed.
                a.database.appSettingsQueries.restoreDisplayPreferences(
                    theme = "DARK",
                    language = "",
                    region = "ES",
                    animationsEnabled = true,
                    triageDeckAnimations = true,
                    tickAnimations = true,
                    triageControlScheme = "FOUR_WAY",
                    triageSnoozePeriod = "ONE_WEEK",
                    triageSnoozePlacement = "MIXED_IN",
                    mutedGenresInSearch = false,
                    stampEpochMs = 1_000L,
                    isDirty = true,
                    regionSupplied = false,
                ).await()
            }
        }
        a.sync()
        server.onRequest = null
        assertEquals("US", accountText("region"))
        assertTrue(a.settings().displayPreferencesDirty, "the restored region is still pending")

        a.sync()

        assertEquals("ES", accountText("region"))
        assertEquals("ES", a.settings().region)
        assertFalse(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `a legacy restore that lands while a backfilled group is pushed survives the cycle`() = runTest {
        val a = device()
        a.restoreLegacyGroup(theme = "LIGHT", language = "")
        var restored = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "display_preferences" && !restored) {
                restored = true
                a.legacyRestoreRegion("ES")
            }
        }
        a.sync()
        server.onRequest = null

        assertEquals("US", accountText("region"), "the push carried the group as it was read")
        assertEquals("ES", a.settings().region, "the pull did not take the account's stamp-0 copy over the restore")
        assertTrue(a.settings().displayPreferencesDirty)

        a.sync()

        assertEquals("ES", accountText("region"))
        assertEquals("LIGHT", accountText("theme"))
        assertFalse(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `a legacy restore onto a group pulled at stamp 0 is merged with the account, not replaced by it`() = runTest {
        val first = device()
        first.restoreLegacyGroup(theme = "LIGHT", language = "")
        first.sync()

        val b = device()
        b.sync()
        assertEquals("LIGHT", b.settings().theme)
        b.legacyRestoreRegion("ES")

        b.sync()

        assertEquals("ES", b.settings().region)
        assertEquals("ES", accountText("region"))
        assertEquals("LIGHT", accountText("theme"))
    }

    @Test
    fun `another device's change landing between the read and the push is not overwritten with the read copy`() = runTest {
        seedAccountGroup(language = "fr", region = "US", at = 1_000)
        val b = device()
        b.saveEntry("tmdb:movie:603")
        b.setTheme("DARK", at = 5_000)
        var landed = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "collection_entry" && !landed) {
                landed = true
                // Older than b's edit, so the group's last-write-wins alone would let b's push replace it.
                seedAccountGroup(language = "fr", region = "ES", at = 3_000)
            }
        }

        val outcome = b.sync()
        server.onRequest = null

        assertIs<SyncOutcome.Success>(outcome)
        assertTrue(outcome.displayPreferencesDeferred)
        assertEquals("ES", accountText("region"), "the other device's saved region is still the account's")
        assertEquals("SYSTEM", accountText("theme"), "nothing was written over it")
        assertTrue(b.settings().displayPreferencesDirty, "b's edit waits for the next read")
        assertEquals("DARK", b.settings().theme)

        val next = b.sync()

        assertIs<SyncOutcome.Success>(next)
        assertFalse(next.displayPreferencesDeferred)
        assertEquals("DARK", accountText("theme"))
        assertEquals("ES", accountText("region"))
        assertEquals("fr", accountText("language"))
        assertEquals("ES", b.settings().region)
        assertFalse(b.settings().displayPreferencesDirty)
    }

    @Test
    fun `a group first created by another device after the read is not overwritten by a device that read none`() = runTest {
        val b = device()
        b.saveEntry("tmdb:movie:603")
        b.setTheme("DARK", at = 5_000)
        var landed = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "collection_entry" && !landed) {
                landed = true
                seedAccountGroup(language = "fr", region = "ES", at = 3_000)
            }
        }

        val outcome = b.sync()
        server.onRequest = null

        assertIs<SyncOutcome.Success>(outcome)
        assertTrue(outcome.displayPreferencesDeferred)
        assertEquals("ES", accountText("region"))
        assertEquals("fr", accountText("language"))

        b.sync()

        assertEquals("DARK", accountText("theme"))
        assertEquals("ES", accountText("region"))
        assertEquals("fr", accountText("language"))
        assertFalse(b.settings().displayPreferencesDirty)
    }

    @Test
    fun `a failed read of the account's group defers the group alone and the library is still pushed`() = runTest {
        val a = device()
        a.saveEntry("tmdb:movie:603")
        a.setTheme("DARK", at = 1_000)
        server.failWith(503, times = 1) { it.isSelect && it.table == "display_preferences" }

        val outcome = a.sync()

        assertIs<SyncOutcome.Success>(outcome)
        assertTrue(outcome.displayPreferencesDeferred)
        assertEquals(1, server.rows("collection_entry", ACCOUNT).size, "the library push does not wait on the group's read")
        assertNull(accountRow(), "the group is never sent without its read")
        assertTrue(a.settings().displayPreferencesDirty)

        val next = a.sync()

        assertIs<SyncOutcome.Success>(next)
        assertFalse(next.displayPreferencesDeferred)
        assertEquals("DARK", accountText("theme"))
        assertFalse(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `an interrupted push never leaves a borrowed value to overwrite a newer one on retry`() = runTest {
        val first = device()
        first.setLanguage("fr", at = 1_000)
        first.sync()

        val a = device()
        a.setTheme("DARK", at = 5_000)
        server.failWith(500, times = 1) { it.isUpsert && it.table == "display_preferences" }
        assertTrue(a.sync() is SyncOutcome.Failed)
        assertEquals("", a.settings().language, "the account's language was borrowed for the push only, never stored")
        assertTrue(a.settings().displayPreferencesDirty)

        // Meanwhile another device changes the language; its edit is older than a's, but a never chose one.
        val b = device()
        b.setLanguage("de", at = 3_000)
        b.sync()
        assertEquals("de", accountText("language"))

        a.sync()

        assertEquals("DARK", accountText("theme"))
        assertEquals("de", accountText("language"), "the retry borrows the account's current language, not the old one")
        assertEquals("de", a.settings().language)
    }

    @Test
    fun `a switch turned off during the pre-push read stops the cycle before anything is sent`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        a.saveEntry("tmdb:movie:603")
        // On until the group's read reaches the server, off from then on.
        val offOnceRead = object : SyncSwitch {
            override val enabled = MutableStateFlow(true)

            override suspend fun isOn() = server.requestsTo("display_preferences", "GET").isEmpty()
        }
        val engine = SyncEngine(a.backend, a.database, ImmediateDispatchers(UnconfinedTestDispatcher()), a.clock, syncSwitch = offOnceRead)

        assertEquals(SyncOutcome.Disabled, engine.syncNow(SyncTrigger.Manual))

        assertTrue(server.requests.none { it.isUpsert }, "nothing is pushed once the switch is off")
        assertTrue(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `an account that signs in during the pre-push read gets nothing of the previous one's`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        a.saveEntry("tmdb:movie:603")
        a.sync()
        a.setLanguage("fr", at = 2_000)
        server.signUp(OTHER)
        var signedIn = false
        server.onRequest = { request ->
            if (request.isSelect && request.table == "display_preferences" && !signedIn) {
                signedIn = true
                a.backend.beginOAuth(OAuthProvider.GITHUB, "muviss://auth-callback")
                a.backend.completeOAuth(server.issueOAuthCode(OTHER)).getOrThrow()
            }
        }

        val outcome = a.sync()

        assertIs<SyncOutcome.AccountChanged>(outcome)
        assertEquals(OTHER, outcome.currentAccountId)
        assertTrue(server.rows("display_preferences", OTHER).isEmpty(), "the other account was sent nothing")
        assertTrue(server.requests.filter { it.isUpsert }.none { it.headers.values.any { header -> header.contains(OTHER) } })
        assertTrue(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `an account that signs in during the final pull page is reported as a change, and no cursor of the previous one's moves`() = runTest {
        val a = device()
        a.saveEntry("tmdb:movie:603")
        a.sync()
        val cursorsBefore = LocalChangeLog(a.database).loadCursors()
        // Another device adds a row the next pull of this account would read and move its cursor past.
        device().also { it.saveEntry("tmdb:movie:604") }.sync()
        server.signUp(OTHER)
        var signedIn = false
        // The first display_preferences read of the main pull, the table drained last: the sign-in lands while
        // that request is in flight, so the request itself was bound to the previous account and succeeds.
        server.onRequest = { request ->
            if (request.isSelect && request.table == "display_preferences" && !signedIn) {
                signedIn = true
                a.backend.beginOAuth(OAuthProvider.GITHUB, "muviss://auth-callback")
                a.backend.completeOAuth(server.issueOAuthCode(OTHER)).getOrThrow()
            }
        }

        val outcome = a.sync()

        assertIs<SyncOutcome.AccountChanged>(outcome, "a success would report the previous account's pull as this one's")
        assertEquals(OTHER, outcome.currentAccountId)
        assertEquals(cursorsBefore, LocalChangeLog(a.database).loadCursors(), "the cursors of the pull that completed under the other session are not committed")
        assertTrue(server.rows("display_preferences", OTHER).isEmpty(), "the other account was sent nothing")
    }

    @Test
    fun `an edit to the theme does not send back a language the account changed since this device pulled it`() = runTest {
        val a = device()
        a.setLanguage("fr", at = 1_000)
        a.sync()
        val b = device()
        b.sync()
        assertEquals("fr", b.settings().language)

        // a changes the language; b has not pulled since, then changes only its theme, later.
        a.setLanguage("de", at = 2_000)
        a.sync()
        b.setTheme("DARK", at = 3_000)
        b.sync()

        assertEquals("de", accountText("language"), "b never chose a language, so it does not send its stale one")
        assertEquals("DARK", accountText("theme"))
        assertEquals("de", b.settings().language)
    }

    @Test
    fun `an edit during the upload does not keep the mark of a member the account received`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 10_000)
        var edited = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "display_preferences" && !edited) {
                edited = true
                a.setRegion("ES", at = 10_001)
            }
        }
        a.sync()
        server.onRequest = null
        assertEquals("DARK", accountText("theme"))
        assertTrue(a.settings().displayPreferencesDirty, "the region edit is still pending")
        assertEquals(DisplayPreferenceMembers.REGION, a.dirtyMembers(), "the theme the account received is no longer marked")

        // b takes the account's theme and changes it, before a sends its region.
        val b = device()
        b.sync()
        b.setTheme("LIGHT", at = 10_001)
        b.sync()
        assertEquals("LIGHT", accountText("theme"))

        a.sync()

        assertEquals("LIGHT", accountText("theme"), "a's acknowledged theme is not sent back over b's")
        assertEquals("ES", accountText("region"))
        assertEquals("LIGHT", a.settings().theme)
        assertFalse(a.settings().displayPreferencesDirty)
    }

    @Test
    fun `a member changed away and back during the upload keeps its mark`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 10_000)
        var edited = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "display_preferences" && !edited) {
                edited = true
                a.setTheme("LIGHT", at = 10_001)
                a.setTheme("DARK", at = 10_003)
            }
        }
        a.sync()
        server.onRequest = null
        assertTrue(a.settings().displayPreferencesDirty)
        assertEquals(DisplayPreferenceMembers.THEME, a.dirtyMembers(), "the theme chosen again after the read is a newer edit")

        // b changes the theme between a's two choices of DARK.
        val b = device()
        b.sync()
        b.setTheme("LIGHT", at = 10_002)
        b.sync()

        a.sync()

        assertEquals("DARK", accountText("theme"), "a's later choice wins, though it equals what a sent before")
        assertEquals("DARK", b.apply { sync() }.settings().theme)
    }

    @Test
    fun `a write the server discards as stale is not marked pushed`() = runTest {
        var serverNow = 200_000L
        val clocked = FakeSupabaseServer(serverClock = { serverNow })
        val b = TestDevice(clocked, userId = ACCOUNT)
        clocked.seed("display_preferences", ACCOUNT, accountGroup(language = "fr", region = "US", at = 160_000))
        b.database.appSettingsQueries.ensureRow()
        b.database.appSettingsQueries.updateThemeStamped("DARK", 170_000).await()
        // The server's clock now reads earlier than the stored stamp: the trigger clamps b's 170000 below 160000
        // and keeps the stored row, which a `return=representation` PATCH still returns.
        serverNow = 99_000L

        val outcome = b.sync()

        assertIs<SyncOutcome.Success>(outcome)
        assertTrue(outcome.displayPreferencesDeferred, "a discarded write is not a landed one")
        assertTrue(b.settings().displayPreferencesDirty, "the group stays pending for the next cycle")
        assertEquals("SYSTEM", clocked.rows("display_preferences", ACCOUNT).single()["theme"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a project without the display preferences table still completes the library's sync`() = runTest {
        server.missingTables = setOf("display_preferences")
        val a = device()
        a.saveEntry("tmdb:movie:603")
        a.setTheme("DARK", at = 1_000)

        val outcome = a.sync()

        assertIs<SyncOutcome.Success>(outcome)
        assertTrue(outcome.displayPreferencesDeferred)
        assertEquals(1, server.rows("collection_entry", ACCOUNT).size)
        val cursors = LocalChangeLog(a.database).loadCursors()
        assertTrue(SyncTable.COLLECTION_ENTRY in cursors, "the library's cursors advance")
        assertFalse(SyncTable.DISPLAY_PREFERENCES in cursors, "the missing table's cursor does not move")
        assertTrue(a.settings().displayPreferencesDirty)

        server.missingTables = emptySet()
        val next = a.sync()

        assertIs<SyncOutcome.Success>(next)
        assertFalse(next.displayPreferencesDeferred)
        assertEquals("DARK", accountText("theme"))
    }

    @Test
    fun `a pull of a missing display preferences table with nothing dirty is a plain success`() = runTest {
        server.missingTables = setOf("display_preferences")
        val a = device()
        a.saveEntry("tmdb:movie:603")

        val outcome = a.sync()

        assertIs<SyncOutcome.Success>(outcome)
        assertFalse(outcome.displayPreferencesDeferred)
    }

    @Test
    fun `a request that finds the session renewed for the same account is a failure to retry, not an account change`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)
        var raced = false
        val racing = object : SyncBackend by a.backend {
            override suspend fun pushAs(accountId: String, changes: SyncChangeSet): Result<Unit> = if (!raced) {
                raced = true
                Result.failure(SyncAccountMovedException(expectedAccountId = accountId, currentAccountId = accountId))
            } else {
                a.backend.pushAs(accountId, changes)
            }
        }
        a.saveEntry("tmdb:movie:603")
        val engine = SyncEngine(racing, a.database, ImmediateDispatchers(UnconfinedTestDispatcher()), a.clock)

        val outcome = engine.syncNow(SyncTrigger.Manual)

        assertIs<SyncOutcome.Failed>(outcome)
        assertIs<SyncOutcome.Success>(engine.syncNow(SyncTrigger.Manual))
    }

    @Test
    fun `resync everything marks a changed group dirty and leaves a never-changed one alone`() = runTest {
        val changed = inMemoryDatabase()
        changed.appSettingsQueries.ensureRow()
        changed.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()
        val untouched = inMemoryDatabase()
        untouched.appSettingsQueries.ensureRow()

        LocalChangeLog(changed).markAllDirty()
        LocalChangeLog(untouched).markAllDirty()

        assertTrue(changed.appSettingsQueries.selectSettings().executeAsOne().displayPreferencesDirty)
        assertFalse(untouched.appSettingsQueries.selectSettings().executeAsOne().displayPreferencesDirty)
    }

    @Test
    fun `discarding local data resets the group so the account's copy is the only one`() = runTest {
        val a = device()
        a.setTheme("DARK", at = 1_000)

        LocalChangeLog(a.database).deleteAllUserData()

        val settings = a.settings()
        assertEquals("SYSTEM", settings.theme)
        assertNull(settings.displayPreferencesUpdatedAtEpochMs)
        assertFalse(settings.displayPreferencesDirty)
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val OTHER = "bob"
    }
}

/**
 * The literals in `DisplayPreferenceDefaults` match the row `ensureRow` creates (ADR 0036). This checks that row only,
 * not the column defaults in `AppSettings.sq`. The merge does not compare against them (member marks decide it).
 */
class DisplayPreferenceDefaultsTest {

    @Test
    fun `a fresh row holds exactly the first-run values the sync compares against`() = runTest {
        val database = inMemoryDatabase()
        database.appSettingsQueries.ensureRow()

        val row = database.appSettingsQueries.selectSettings().executeAsOne()

        assertEquals(DisplayPreferenceDefaults.THEME, row.theme)
        assertEquals(DisplayPreferenceDefaults.LANGUAGE, row.language)
        assertEquals(DisplayPreferenceDefaults.REGION, row.region)
        assertEquals(DisplayPreferenceDefaults.ANIMATIONS_ENABLED, row.animationsEnabled)
        assertEquals(DisplayPreferenceDefaults.TRIAGE_DECK_ANIMATIONS, row.triageDeckAnimations)
        assertEquals(DisplayPreferenceDefaults.TICK_ANIMATIONS, row.tickAnimations)
        assertEquals(DisplayPreferenceDefaults.TRIAGE_CONTROL_SCHEME, row.triageControlScheme)
        assertEquals(DisplayPreferenceDefaults.TRIAGE_SNOOZE_PERIOD, row.triageSnoozePeriod)
        assertEquals(DisplayPreferenceDefaults.TRIAGE_SNOOZE_PLACEMENT, row.triageSnoozePlacement)
        assertEquals(DisplayPreferenceDefaults.MUTED_GENRES_IN_SEARCH, row.mutedGenresInSearch)
    }
}
