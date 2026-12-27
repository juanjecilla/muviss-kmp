package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.testing.FakeSupabaseServer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #812: a sync cycle runs every [SyncPreparation] before it pulls or pushes, so a feature's local state exists before
 * the account's copy of a singleton can land on top of it. Two real [TestDevice]s share one [FakeSupabaseServer].
 */
class SyncPreparationTest {

    private val server = FakeSupabaseServer()

    @Test
    fun a_preparation_runs_before_the_account_singleton_is_pulled() = runTest {
        // Device A chose: its marker is on the account.
        val chosen = TestDevice(server, userId = ACCOUNT)
        chosen.database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = DEFAULTS, updatedAtEpochMs = 1_000L, isDirty = true)
        chosen.sync()

        // Device B has a dirty local marker, older than the account's, so the cycle's pre-push pull does run for it.
        // The preparation records the stamp it sees: 500 means it ran before the pull, 1_000 means the pull came first.
        var stampWhenPrepared: Long? = null
        lateinit var fresh: TestDevice
        fresh = TestDevice(
            server,
            userId = ACCOUNT,
            preparations = listOf(
                SyncPreparation {
                    stampWhenPrepared = fresh.database.mutedGenreChoiceQueries.select().executeAsOneOrNull()?.updatedAtEpochMs
                },
            ),
        )
        fresh.database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = DEFAULTS, updatedAtEpochMs = 500L, isDirty = true)

        fresh.sync()

        assertEquals(500L, stampWhenPrepared, "the preparation ran before the account's marker was pulled over this device's")
        assertEquals(1_000L, fresh.database.mutedGenreChoiceQueries.select().executeAsOne().updatedAtEpochMs)
    }

    @Test
    fun a_preparation_runs_once_per_cycle_before_anything_is_pushed() = runTest {
        var runs = 0
        val device = TestDevice(server, userId = ACCOUNT, preparations = listOf(SyncPreparation { runs++ }))

        device.sync()
        device.sync()

        assertEquals(2, runs)
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val DEFAULTS = "tv:10767:Talk;tv:10763:News;tv:10764:Reality"
    }
}
