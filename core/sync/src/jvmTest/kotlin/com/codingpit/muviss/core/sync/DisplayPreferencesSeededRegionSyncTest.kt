@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A fresh install's region is seeded from the device (#1304), and the seed is not a choice: it stays out of the
 * Display Preferences changed-member mask until a write of the region, even after the group stamp moves for another
 * preference (ADR 0036). Real [TestDevice]s against one [FakeSupabaseServer], as in [DisplayPreferencesSyncTest].
 */
class DisplayPreferencesSeededRegionSyncTest {

    private val server = FakeSupabaseServer()

    private fun device() = TestDevice(server, userId = ACCOUNT)

    /** A fresh install's row, as `NewRowSeedingDriver` and the settings path create it. */
    private suspend fun TestDevice.seedRegion(region: String) {
        database.appSettingsQueries.ensureRowForRegion(region).await()
    }

    private suspend fun TestDevice.setTheme(theme: String, at: Long) {
        database.appSettingsQueries.updateThemeStamped(theme, at).await()
    }

    private suspend fun TestDevice.setRegion(region: String, at: Long) {
        database.appSettingsQueries.updateRegionStamped(region, at).await()
    }

    private fun TestDevice.settings() = database.appSettingsQueries.selectSettings().executeAsOne()

    private fun TestDevice.regionSeeded() = database.appSettingsQueries.selectRegionSeeded().executeAsOne()

    /** Another device's group on the account, at [at], with every member at its first-run value but the region. */
    private fun seedAccountRegion(region: String, at: Long) = server.seed(
        "display_preferences",
        ACCOUNT,
        buildJsonObject {
            put("theme", "SYSTEM")
            put("language", "")
            put("region", region)
            put("animations_enabled", true)
            put("triage_deck_animations", true)
            put("tick_animations", true)
            put("triage_control_scheme", "FOUR_WAY")
            put("triage_snooze_period", "ONE_WEEK")
            put("triage_snooze_placement", "MIXED_IN")
            put("muted_genres_in_search", false)
            put("updated_at_epoch_ms", at)
        },
    )

    private fun accountText(column: String): String? = server.rows("display_preferences", ACCOUNT).singleOrNull()?.get(column)?.jsonPrimitive?.content

    @Test
    fun `a seeded region does not beat the account's region after another preference changed`() = runTest {
        seedAccountRegion("FR", at = 100)
        val device = device()
        device.seedRegion("ES")
        device.setTheme("DARK", at = 200)

        device.sync()

        assertEquals("FR", device.settings().region, "the device's seed was never a choice (#1304)")
        assertEquals("FR", accountText("region"))
        assertEquals("DARK", accountText("theme"), "the change the device did make still reaches the account")
        assertFalse(device.regionSeeded(), "the account's region is no longer a seed")
    }

    /** The account vouched for the region, even though it equals the seed: it is the account's now (#1304). */
    @Test
    fun `a pulled account region equal to the seed ends the seed`() = runTest {
        seedAccountRegion("ES", at = 100)
        val device = device()
        device.seedRegion("ES")

        device.sync()

        assertEquals("ES", device.settings().region)
        assertFalse(device.regionSeeded(), "a later legacy file must not replace the account's region")
    }

    /** The push took the account's region over the seed, and the two are equal: the region is the account's (#1304). */
    @Test
    fun `a landed push that took an account region equal to the seed ends the seed`() = runTest {
        seedAccountRegion("ES", at = 100)
        val device = device()
        device.seedRegion("ES")
        device.setTheme("DARK", at = 200)

        device.sync()

        assertEquals("ES", accountText("region"))
        assertEquals("DARK", accountText("theme"))
        assertFalse(device.settings().displayPreferencesDirty)
        assertFalse(device.regionSeeded(), "the region sent was the account's, not the device's seed")
    }

    /** With no account copy the seed itself went up, as an older device's untouched US does, and it stays a seed. */
    @Test
    fun `a landed push with no account copy keeps the seed a seed`() = runTest {
        val device = device()
        device.seedRegion("ES")
        device.setTheme("DARK", at = 200)

        device.sync()

        assertEquals("DARK", accountText("theme"))
        assertFalse(device.settings().displayPreferencesDirty)
        assertTrue(device.regionSeeded())
    }

    /** A push that landed but whose acknowledgement was lost leaves the account holding this device's own group (#1304). */
    @Test
    fun `merging with the account's copy of this device's own push keeps the seed a seed`() = runTest {
        val device = device()
        device.seedRegion("ES")
        device.setTheme("DARK", at = 200)
        device.sync()
        // The acknowledgement is lost: the group is dirty again at the stamp it sent, which the send recorded first.
        device.database.transaction {
            device.database.appSettingsQueries.markDisplayPreferencesMembersIfStamped()
            device.database.appSettingsQueries.markDisplayPreferencesDirtyIfStamped()
        }

        device.sync()

        assertFalse(device.settings().displayPreferencesDirty)
        assertTrue(device.regionSeeded(), "the account's copy was this device's own seed, which vouches for nothing")
    }

    /** The mirror: a copy this device never sent is the account's, even at the read's own stamp and region (#1304). */
    @Test
    fun `an account copy at the read's stamp that this device never sent ends the seed`() = runTest {
        val device = device()
        device.seedRegion("ES")
        device.setTheme("DARK", at = 200)
        seedAccountRegion("ES", at = 200)

        device.sync()

        assertFalse(device.settings().displayPreferencesDirty)
        assertEquals("ES", device.settings().region)
        assertFalse(device.regionSeeded(), "the account supplied ES; no send of this device's carried stamp 200")
    }

    @Test
    fun `a region chosen on this device beats an older account region even when it equals the seed`() = runTest {
        seedAccountRegion("FR", at = 100)
        val device = device()
        device.seedRegion("ES")
        device.setRegion("ES", at = 200)

        device.sync()

        assertEquals("ES", device.settings().region)
        assertEquals("ES", accountText("region"))
    }

    @Test
    fun `a region chosen on this device still beats an older account region`() = runTest {
        seedAccountRegion("FR", at = 100)
        val device = device()
        device.seedRegion("ES")
        device.setRegion("DE", at = 200)

        device.sync()

        assertEquals("DE", device.settings().region)
        assertEquals("DE", accountText("region"))
    }

    @Test
    fun `a seeded region alone is never sent`() = runTest {
        val device = device()
        device.seedRegion("ES")

        device.sync()

        assertNull(server.rows("display_preferences", ACCOUNT).singleOrNull(), "a seed is a default, and defaults are never data (ADR 0036)")
        assertEquals("ES", device.settings().region)
    }

    @Test
    fun `resync everything does not mark a seeded region as changed, and keeps it a seed`() = runTest {
        val seeded = inMemoryDatabase()
        seeded.appSettingsQueries.ensureRowForRegion("ES").await()
        seeded.appSettingsQueries.updateThemeStamped("DARK", 1_000).await()

        LocalChangeLog(seeded).markAllDirty()
        LocalChangeLog(seeded).resetCursors()

        assertEquals(DisplayPreferenceMembers.THEME, seeded.appSettingsQueries.selectDisplayPreferencesDirtyMembers().executeAsOne())
        assertTrue(seeded.appSettingsQueries.selectRegionSeeded().executeAsOne(), "the cursor reset keeps the seed's record (#1304)")
    }

    @Test
    fun `discarding local data ends the seed with the group`() = runTest {
        val database = inMemoryDatabase()
        database.appSettingsQueries.ensureRowForRegion("ES").await()

        LocalChangeLog(database).deleteAllUserData()

        assertEquals("US", database.appSettingsQueries.selectSettings().executeAsOne().region)
        assertFalse(database.appSettingsQueries.selectRegionSeeded().executeAsOne())
    }

    private companion object {
        const val ACCOUNT = "alice"
    }
}
