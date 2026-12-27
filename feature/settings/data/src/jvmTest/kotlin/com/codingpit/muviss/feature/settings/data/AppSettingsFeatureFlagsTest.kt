@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import app.cash.turbine.test
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.flags.TriageControlScheme
import com.codingpit.muviss.core.common.flags.tickAnimationsActive
import com.codingpit.muviss.core.common.remoteconfig.DefaultsRemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The flag columns against real SQLite, so the defaults that a fresh install
 * gets are the ones the schema actually declares rather than the ones the
 * Kotlin side assumes.
 */
class AppSettingsFeatureFlagsTest {

    private lateinit var flags: AppSettingsFeatureFlags

    @BeforeTest
    fun setUp() {
        val dispatcher = UnconfinedTestDispatcher()
        flags = AppSettingsFeatureFlags(
            inMemoryDatabase().appSettingsQueries,
            object : AppDispatchers {
                override val default: CoroutineDispatcher = dispatcher
                override val io: CoroutineDispatcher = dispatcher
            },
            DefaultsRemoteConfig(RemoteValues(byokEnabled = false)),
            FakeClock(epochMs = 1_000L),
        )
    }

    @Test
    fun motion_is_on_by_default_on_a_fresh_install() = runTest {
        // Both default to on because that is exactly how the app behaved before
        // the toggles existed: nothing changes until the user asks.
        flags.animationsEnabled.test {
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        flags.triageDeckAnimations.test {
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        flags.tickAnimations.test {
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setTickAnimations_persists_and_the_active_value_is_the_AND_with_the_master() = runTest {
        flags.setTickAnimations(false)

        flags.tickAnimations.test {
            assertEquals(false, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        flags.setTickAnimations(true)
        flags.setAnimationsEnabled(false)
        flags.tickAnimationsActive.test {
            assertEquals(false, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setAnimationsEnabled_persists() = runTest {
        flags.setAnimationsEnabled(false)

        flags.animationsEnabled.test {
            assertEquals(false, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setTriageDeckAnimations_persists() = runTest {
        flags.setTriageDeckAnimations(false)

        flags.triageDeckAnimations.test {
            assertEquals(false, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun the_two_motion_flags_are_independent_of_each_other_and_of_the_scheme() = runTest {
        flags.setTriageDeckAnimations(false)
        flags.setTriageControlScheme(TriageControlScheme.THREE_WAY)

        // The master is deliberately untouched: turning the deck's own motion
        // off must not flatten the rest of the app.
        flags.animationsEnabled.test {
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        flags.triageControlScheme.test {
            assertEquals(TriageControlScheme.THREE_WAY, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun automatic_sync_is_off_by_default_on_a_fresh_install() = runTest {
        // Off because turning it on sends a library to a server without being
        // asked each time; the person has to say so (EPIC 40, ADR 0021).
        flags.syncAutomatically.test {
            assertEquals(false, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun specials_are_not_counted_on_a_fresh_install() = runTest {
        // Off until the person asks: an upgraded or fresh install reads progress without specials (#938, ADR 0038).
        assertEquals(false, flags.countSpecialsTowardProgress.first())
    }

    @Test
    fun setCountSpecialsTowardProgress_round_trips_and_leaves_the_motion_flags_alone() = runTest {
        flags.setCountSpecialsTowardProgress(true)
        assertEquals(true, flags.countSpecialsTowardProgress.first())
        assertEquals(true, flags.animationsEnabled.first())

        flags.setCountSpecialsTowardProgress(false)
        assertEquals(false, flags.countSpecialsTowardProgress.first())
    }

    @Test
    fun setSyncAutomatically_round_trips() = runTest {
        flags.setSyncAutomatically(true)
        assertEquals(true, flags.syncAutomatically.first())

        flags.setSyncAutomatically(false)
        assertEquals(false, flags.syncAutomatically.first())
    }

    @Test
    fun automatic_sync_is_independent_of_the_motion_flags() = runTest {
        flags.setSyncAutomatically(true)

        flags.animationsEnabled.test {
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        flags.syncAutomatically.test {
            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** #842 and #1459: both Watch Next switches default to what shipped, and round-trip independently. */
    @Test
    fun the_specials_left_switches_default_to_what_shipped_and_round_trip_independently() = runTest {
        assertEquals(true, flags.showSpecialsLeft.first())
        assertEquals(false, flags.specialsLeftInAssistant.first())

        flags.setSpecialsLeftInAssistant(true)
        assertEquals(true, flags.specialsLeftInAssistant.first())
        assertEquals(true, flags.showSpecialsLeft.first())

        flags.setShowSpecialsLeft(false)
        assertEquals(false, flags.showSpecialsLeft.first())
        assertEquals(true, flags.specialsLeftInAssistant.first())
    }

    /** Changing what the widgets show wakes them, so a live widget and a stopped one both show the new answer. */
    @Test
    fun setShowSpecialsLeft_wakes_the_widgets() = runTest {
        var refreshes = 0
        val dispatcher = UnconfinedTestDispatcher()
        val woken = AppSettingsFeatureFlags(
            inMemoryDatabase().appSettingsQueries,
            object : AppDispatchers {
                override val default: CoroutineDispatcher = dispatcher
                override val io: CoroutineDispatcher = dispatcher
            },
            DefaultsRemoteConfig(RemoteValues(byokEnabled = false)),
            FakeClock(epochMs = 1_000L),
            widgets = { refreshes++ },
        )

        woken.setShowSpecialsLeft(false)
        assertEquals(1, refreshes)
        woken.setSpecialsLeftInAssistant(true)
        assertEquals(1, refreshes)
    }

    /** A tap made before Delete all data must not turn the assistant on in the row the erase leaves behind (#2008). */
    @Test
    fun a_specials_assistant_tap_requested_before_an_erase_is_dropped() = runTest {
        // A dispatcher that queues the io hop, so the write can be overtaken by the erase.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val writes = DeviceBackupWrites()
        val fenced = AppSettingsFeatureFlags(
            inMemoryDatabase().appSettingsQueries,
            object : AppDispatchers {
                override val default: CoroutineDispatcher = dispatcher
                override val io: CoroutineDispatcher = dispatcher
            },
            DefaultsRemoteConfig(RemoteValues(byokEnabled = false)),
            FakeClock(epochMs = 1_000L),
            deviceBackupWrites = writes,
        )

        // The tap is made here; its choice is taken now and its write waits for the io hop.
        val tap = launch(start = CoroutineStart.UNDISPATCHED) { fenced.setSpecialsLeftInAssistant(true) }
        // Delete all data commits before that write runs.
        writes.erase { }
        tap.join()
        assertEquals(false, fenced.specialsLeftInAssistant.first())

        // A choice made after the erase is not fenced.
        fenced.setSpecialsLeftInAssistant(true)
        assertEquals(true, fenced.specialsLeftInAssistant.first())
    }

    private fun queuedFlags(writes: DeviceBackupWrites, dispatcher: CoroutineDispatcher) = AppSettingsFeatureFlags(
        inMemoryDatabase().appSettingsQueries,
        object : AppDispatchers {
            override val default: CoroutineDispatcher = dispatcher
            override val io: CoroutineDispatcher = dispatcher
        },
        DefaultsRemoteConfig(RemoteValues(byokEnabled = false)),
        FakeClock(epochMs = 1_000L),
        deviceBackupWrites = writes,
    )

    /** #2008: a tap made while Delete all data runs is a choice about the old library, so it is dropped too. */
    @Test
    fun a_specials_assistant_tap_made_while_an_erase_runs_is_dropped() = runTest {
        val writes = DeviceBackupWrites()
        val fenced = queuedFlags(writes, StandardTestDispatcher(testScheduler))

        writes.erase {
            // The tap lands mid-erase and waits for the erase's lock.
            launch(start = CoroutineStart.UNDISPATCHED) { fenced.setSpecialsLeftInAssistant(true) }
        }
        advanceUntilIdle()

        assertEquals(false, fenced.specialsLeftInAssistant.first())
    }

    /** #2008: an Off waits for the erase but is never dropped, so an erase that failed cannot leave the switch on. */
    @Test
    fun a_specials_assistant_off_made_before_a_failed_erase_is_still_written() = runTest {
        val writes = DeviceBackupWrites()
        val fenced = queuedFlags(writes, StandardTestDispatcher(testScheduler))
        fenced.setSpecialsLeftInAssistant(true)
        assertEquals(true, fenced.specialsLeftInAssistant.first())

        val off = launch(start = CoroutineStart.UNDISPATCHED) { fenced.setSpecialsLeftInAssistant(false) }
        runCatching { writes.erase { error("disk full") } }
        off.join()
        assertEquals(false, fenced.specialsLeftInAssistant.first())

        // The failed erase has ended, so a new choice is not fenced off.
        fenced.setSpecialsLeftInAssistant(true)
        assertEquals(true, fenced.specialsLeftInAssistant.first())
    }
}
