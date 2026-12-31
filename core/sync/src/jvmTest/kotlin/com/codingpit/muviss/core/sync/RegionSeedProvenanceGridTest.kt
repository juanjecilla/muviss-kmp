@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The seeded region's provenance (#1304) over the whole grid of sync events, not one reported sequence: a seed, its
 * uploads, theme-only edits after an upload, a lost acknowledgement, account pulls with and without a group, an equal
 * or newer account copy, "resync everything" and an account change either way. Each cell states where the region
 * ends (on the device and on the account) and whether it is still the device's seed (`_regionSeeded`).
 *
 * Every cell also checks the invariant the marker exists for: while the region is a seed, owner adoption
 * (`markAllDirty`) never marks it changed, so it is never offered over the account's region.
 *
 * Restores and the legacy adoption read the marker this grid pins; they are covered writer by writer in
 * `:feature:settings:data`'s `RegionSeedProvenanceTest`.
 */
class RegionSeedProvenanceGridTest {

    private class Cell(
        val name: String,
        val region: String,
        val accountRegion: String?,
        val seeded: Boolean,
        val account: String = ALICE,
        val steps: suspend Scenario.() -> Unit,
    )

    private class Scenario(val server: FakeSupabaseServer) {
        val device = TestDevice(server, userId = ALICE)

        suspend fun seed(region: String = "ES") = device.database.appSettingsQueries.ensureRowForRegion(region).await()

        suspend fun theme(theme: String, at: Long) = device.database.appSettingsQueries.updateThemeStamped(theme, at).await()

        suspend fun chooseRegion(region: String, at: Long) = device.database.appSettingsQueries.updateRegionStamped(region, at).await()

        suspend fun sync() = device.sync()

        /** Another device's group on [account], every member at its first-run value but [theme] and [region]. */
        fun accountGroup(region: String, at: Long, account: String = ALICE, theme: String = "SYSTEM") {
            server.seed(
                "display_preferences",
                account,
                buildJsonObject {
                    put("theme", theme)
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
        }

        /** The last push landed but its acknowledgement was lost: the group is dirty again at the stamp it sent. */
        suspend fun loseAcknowledgement() {
            device.database.transaction {
                device.database.appSettingsQueries.markDisplayPreferencesMembersIfStamped()
                device.database.appSettingsQueries.markDisplayPreferencesDirtyIfStamped()
            }
        }

        /** The next [times] pushes of the group fail before they land; the cycle that tries one fails. */
        suspend fun syncWithFailedPush(times: Int = 1) {
            server.failWith(500, times = times) { it.isUpsert && it.table == "display_preferences" }
            repeat(times) { assertIs<SyncOutcome.Failed>(device.sync()) }
        }

        /**
         * What a restore writes when it keeps the seed but changes another preference at [at]: a legacy file on `US`
         * with a theme of its own is written at `DisplayPreferencesRestorer.LEGACY_RESTORE_STAMP`, the fixed stamp `1`
         * every legacy restore uses, so two devices can reach it independently. `:core:sync` cannot call the
         * restorer; this is its `writeGroup`.
         */
        suspend fun restoreKeepingSeed(theme: String, at: Long = LEGACY_RESTORE_STAMP, region: String = "ES") {
            device.database.appSettingsQueries.restoreDisplayPreferences(
                theme = theme,
                language = "",
                region = region,
                animationsEnabled = true,
                triageDeckAnimations = true,
                tickAnimations = true,
                triageControlScheme = "FOUR_WAY",
                triageSnoozePeriod = "ONE_WEEK",
                triageSnoozePlacement = "MIXED_IN",
                mutedGenresInSearch = false,
                stampEpochMs = at,
                isDirty = true,
                regionSupplied = false,
            ).await()
        }

        /** The app is killed and started again: a new engine over the same database. */
        fun restart() = device.restart()

        suspend fun resyncEverything() {
            LocalChangeLog(device.database).markAllDirty()
            LocalChangeLog(device.database).resetCursors()
        }

        suspend fun switchAccount(to: String, resolution: AccountChangeResolution) {
            device.signInAs(to)
            assertIs<SyncOutcome.AccountChanged>(device.sync())
            device.engine.resolveAccountChange(resolution)
        }
    }

    private val cells = listOf(
        // Seed and uploads.
        Cell("a seed alone is never sent and stays a seed", region = "ES", accountRegion = null, seeded = true) {
            seed()
            sync()
        },
        Cell("a theme edit uploads the seed with no account copy and keeps it a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
        },
        Cell("a second theme-only upload keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
        },
        Cell("a third theme-only upload keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            theme("DARK", at = 400)
            sync()
        },
        Cell("the device's own upload pulled back keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            sync()
        },
        // Lost acknowledgements.
        Cell("a lost acknowledgement of the seed's upload keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            loseAcknowledgement()
            sync()
        },
        Cell("a theme edit after a lost acknowledgement keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            loseAcknowledgement()
            theme("LIGHT", at = 300)
            sync()
        },
        // Failed sends (#1304, round 4): a send that never lands must not drop the record of one that did.
        Cell("a send that fails after an upload, then retried, keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            syncWithFailedPush()
            sync()
        },
        Cell("a send that fails twice after an upload, then lands, keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            syncWithFailedPush(times = 2)
            sync()
        },
        Cell("a newer edit after a failed send keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            syncWithFailedPush()
            theme("DARK", at = 400)
            sync()
        },
        Cell("a failed first upload, then a newer edit, keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            syncWithFailedPush()
            theme("LIGHT", at = 300)
            sync()
            theme("DARK", at = 400)
            sync()
        },
        Cell("a lost acknowledgement, then a failed newer send, keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            loseAcknowledgement()
            theme("DARK", at = 400)
            syncWithFailedPush()
            sync()
        },
        Cell("a lost acknowledgement, then two failed newer sends, keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            loseAcknowledgement()
            theme("LIGHT", at = 300)
            syncWithFailedPush()
            theme("DARK", at = 400)
            syncWithFailedPush()
            sync()
        },
        Cell("a restart between a failed send and its retry keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            syncWithFailedPush()
            restart()
            sync()
        },
        Cell("a failed send is no claim on an independent account region at its stamp", region = "FR", accountRegion = "FR", seeded = false) {
            seed()
            theme("DARK", at = 200)
            syncWithFailedPush()
            accountGroup("FR", at = 200)
            sync()
        },
        // Stamp collisions (#1304, round 5): a stamp is this device's upload only when a send of the seed recorded it.
        // Equal stamps alone prove nothing, and the legacy restore's fixed stamp makes them common.
        Cell("an account region at the legacy restore stamp that this device never sent is the account's", region = "ES", accountRegion = "ES", seeded = false) {
            accountGroup("ES", at = LEGACY_RESTORE_STAMP)
            seed()
            restoreKeepingSeed("DARK")
            sync()
        },
        Cell("an account region at the read's stamp that this device never sent is the account's", region = "ES", accountRegion = "ES", seeded = false) {
            accountGroup("ES", at = 200)
            seed()
            theme("DARK", at = 200)
            sync()
        },
        Cell("an upload at the legacy restore stamp keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            restoreKeepingSeed("DARK")
            sync()
        },
        Cell("a lost acknowledgement of an upload at the legacy restore stamp keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            restoreKeepingSeed("DARK")
            sync()
            loseAcknowledgement()
            sync()
        },
        Cell("an upload at the legacy restore stamp, then a theme edit, keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            restoreKeepingSeed("DARK")
            sync()
            theme("LIGHT", at = 300)
            sync()
        },
        Cell("a group stamped 0 takes the account's copy and ends the seed", region = "FR", accountRegion = "FR", seeded = false) {
            accountGroup("FR", at = 100)
            seed()
            restoreKeepingSeed("DARK", at = 0L)
            sync()
        },
        Cell("a group stamped 0 with no account copy uploads the seed and keeps it a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            restoreKeepingSeed("DARK", at = 0L)
            sync()
        },
        // Accepted (docs/SYNC.md, #2050): a send that may have landed is recorded before it goes, so a send that failed
        // leaves its stamp recorded, and an independent copy of the same region at that very stamp reads as this
        // device's. Telling them apart needs the sender on the wire.
        Cell("a failed send at the legacy restore stamp claims an independent equal region at it", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            restoreKeepingSeed("DARK")
            syncWithFailedPush()
            accountGroup("ES", at = LEGACY_RESTORE_STAMP)
            sync()
        },
        // The account supplies a region.
        Cell("an older account region beats the seed and ends it", region = "FR", accountRegion = "FR", seeded = false) {
            accountGroup("FR", at = 100)
            seed()
            theme("DARK", at = 200)
            sync()
        },
        Cell("an independent account region at the seed upload's stamp is the account's", region = "FR", accountRegion = "FR", seeded = false) {
            accountGroup("FR", at = 200)
            seed()
            theme("DARK", at = 200)
            sync()
        },
        Cell("a pulled account region equal to the seed ends the seed", region = "ES", accountRegion = "ES", seeded = false) {
            accountGroup("ES", at = 100)
            seed()
            sync()
        },
        Cell("a merge that took an account region equal to the seed ends the seed", region = "ES", accountRegion = "ES", seeded = false) {
            accountGroup("ES", at = 100)
            seed()
            theme("DARK", at = 200)
            sync()
        },
        Cell("a newer account region pulled after two uploads ends the seed", region = "FR", accountRegion = "FR", seeded = false) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            accountGroup("FR", at = 500)
            sync()
        },
        // Accepted (docs/SYNC.md): another device's later copy carries no provenance, so its region is the account's.
        Cell("another device's later copy of the uploaded seed is the account's", region = "ES", accountRegion = "ES", seeded = false) {
            seed()
            theme("DARK", at = 200)
            sync()
            accountGroup("ES", at = 500, theme = "LIGHT")
            sync()
        },
        // A choice on this device.
        Cell("a region chosen equal to the seed beats an older account region", region = "ES", accountRegion = "ES", seeded = false) {
            accountGroup("FR", at = 100)
            seed()
            chooseRegion("ES", at = 200)
            sync()
        },
        Cell("a region chosen after two uploads is sent and ends the seed", region = "DE", accountRegion = "DE", seeded = false) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            chooseRegion("DE", at = 400)
            sync()
        },
        // Resync everything and account changes.
        Cell("resync everything after two uploads keeps the seed a seed", region = "ES", accountRegion = "ES", seeded = true) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            resyncEverything()
            sync()
        },
        Cell(
            "a merge into an account with a region after two uploads takes the account's",
            region = "FR",
            accountRegion = "FR",
            seeded = false,
            account = BOB,
        ) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            accountGroup("FR", at = 100, account = BOB)
            switchAccount(BOB, AccountChangeResolution.MergeLocalDataIntoAccount)
        },
        Cell(
            "a merge into an account with no group after two uploads keeps the seed a seed",
            region = "ES",
            accountRegion = "ES",
            seeded = true,
            account = BOB,
        ) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            switchAccount(BOB, AccountChangeResolution.MergeLocalDataIntoAccount)
        },
        Cell(
            "a failed send, then a merge into an account with no group, keeps the seed a seed",
            region = "ES",
            accountRegion = "ES",
            seeded = true,
            account = BOB,
        ) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            syncWithFailedPush()
            switchAccount(BOB, AccountChangeResolution.MergeLocalDataIntoAccount)
        },
        Cell(
            "a failed send, then a merge into an account with a region, takes the account's",
            region = "FR",
            accountRegion = "FR",
            seeded = false,
            account = BOB,
        ) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            syncWithFailedPush()
            accountGroup("FR", at = 100, account = BOB)
            switchAccount(BOB, AccountChangeResolution.MergeLocalDataIntoAccount)
        },
        Cell(
            "a return to the first account after uploads on another keeps the seed a seed",
            region = "ES",
            accountRegion = "ES",
            seeded = true,
        ) {
            seed()
            theme("DARK", at = 200)
            sync()
            switchAccount(BOB, AccountChangeResolution.MergeLocalDataIntoAccount)
            theme("LIGHT", at = 300)
            sync()
            switchAccount(ALICE, AccountChangeResolution.MergeLocalDataIntoAccount)
        },
        Cell(
            "discarding local data for another account takes its region and ends the seed",
            region = "FR",
            accountRegion = "FR",
            seeded = false,
            account = BOB,
        ) {
            seed()
            theme("DARK", at = 200)
            sync()
            theme("LIGHT", at = 300)
            sync()
            accountGroup("FR", at = 100, account = BOB)
            switchAccount(BOB, AccountChangeResolution.DiscardLocalData)
        },
    )

    @Test
    fun `every cell of the seed provenance grid holds`() = runTest {
        val wrong = cells.mapNotNull { cell ->
            val server = FakeSupabaseServer()
            val scenario = Scenario(server)
            runCatching { cell.steps(scenario) }.exceptionOrNull()?.let { return@mapNotNull "${cell.name}: threw $it" }
            val database = scenario.device.database
            val region = database.appSettingsQueries.selectSettings().executeAsOne().region
            val accountRegion = server.rows("display_preferences", cell.account).singleOrNull()?.get("region")?.jsonPrimitive?.content
            val seeded = database.appSettingsQueries.selectRegionSeeded().executeAsOne()
            // Read raw, so an upload record that outlived the seed shows up even though the gated query hides it.
            val uploads = database.syncCursorQueries.selectAll().executeAsList().filter { it.tableName.startsWith("_regionSeedSent:") }
            // Owner adoption last, as it rewrites the marks: a seed is never offered over the account's region.
            LocalChangeLog(database).markAllDirty()
            val adoptedRegion = database.appSettingsQueries.selectDisplayPreferencesDirtyMembers().executeAsOneOrNull()
                ?.let { it and DisplayPreferenceMembers.REGION != 0L } ?: false
            val actual = "region=$region account=$accountRegion seeded=$seeded"
            val expected = "region=${cell.region} account=${cell.accountRegion} seeded=${cell.seeded}"
            when {
                actual != expected -> "${cell.name}: expected $expected, was $actual"
                seeded && adoptedRegion -> "${cell.name}: adoption marked the seeded region changed"
                !seeded && uploads.isNotEmpty() -> "${cell.name}: upload records outlived the seed: $uploads"
                uploads.size > MAX_UPLOAD_RECORDS -> "${cell.name}: ${uploads.size} upload records, the set keeps $MAX_UPLOAD_RECORDS"
                else -> null
            }
        }
        assertTrue(wrong.isEmpty(), "wrong cells:\n" + wrong.joinToString("\n"))
    }

    private companion object {
        const val ALICE = "alice"
        const val BOB = "bob"

        // `DisplayPreferencesRestorer.LEGACY_RESTORE_STAMP`, out of reach from `:core:sync`.
        const val LEGACY_RESTORE_STAMP = 1L

        // `recordRegionSeedUpload` keeps the newest eight.
        const val MAX_UPLOAD_RECORDS = 8
    }
}
