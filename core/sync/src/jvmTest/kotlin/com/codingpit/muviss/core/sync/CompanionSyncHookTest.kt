@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.core.sync

import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Records each call and optionally runs [onRun], which is how a test reaches into the engine while the hook runs. */
private class RecordingCompanionSync(
    private val onRun: suspend () -> Unit = {},
) : CompanionSync {
    var runs = 0
        private set

    override val pendingChanges: Flow<Long> = flowOf(0L)

    override suspend fun afterLibraryCycle() {
        runs++
        onRun()
    }
}

/**
 * #1437: co-watch's transport is run by the same triggers as the library, and only after the engine's own
 * policy has let a library cycle run. Every assertion is about what the engine did, not what a caller asked for.
 */
class CompanionSyncHookTest {

    private lateinit var database: MuvissDatabase
    private lateinit var clock: FakeClock
    private lateinit var backend: FakeSyncBackend
    private val automaticSwitch = MutableStateFlow(true)
    private val companion = RecordingCompanionSync()

    @BeforeTest
    fun setUp() {
        database = inMemoryDatabase()
        clock = FakeClock(1_000L)
        backend = FakeSyncBackend()
    }

    private fun engine(hook: RecordingCompanionSync = companion, configured: Boolean = true): SyncEngine = SyncEngine(
        backend = backend,
        database = database,
        dispatchers = ImmediateDispatchers(UnconfinedTestDispatcher()),
        clock = clock,
        automatic = AutomaticSyncSettings(
            availability = object : SyncAvailability {
                override fun isConfigured() = configured
                override fun isBackgroundAvailable() = configured
            },
            switch = automaticSwitch,
        ),
        companion = { hook },
    )

    @Test
    fun every_trigger_that_completes_a_library_cycle_runs_the_companion_once() = runTest {
        val engine = engine()

        SyncTrigger.entries.forEach { trigger ->
            assertEquals(SyncOutcome.Success::class, engine.syncNow(trigger)::class, "$trigger")
        }

        assertEquals(SyncTrigger.entries.size, companion.runs)
    }

    @Test
    fun an_automatic_trigger_the_policy_stops_does_not_run_the_companion() = runTest {
        automaticSwitch.value = false
        val engine = engine()

        SyncTrigger.entries.filter { it.isAutomatic }.forEach { trigger ->
            assertEquals(SyncOutcome.Disabled, engine.syncNow(trigger), "$trigger")
        }
        assertEquals(0, companion.runs, "no automatic trigger may reach co-watch past a switched-off automatic sync")

        // Manual skips the automatic switch, so it is the one trigger that still reaches the companion.
        assertEquals(SyncOutcome.Success::class, engine.syncNow(SyncTrigger.Manual)::class)
        assertEquals(1, companion.runs)
    }

    @Test
    fun a_build_without_sync_configured_never_runs_the_companion() = runTest {
        // The build gate (SyncAvailability.isConfigured) is the first of the gates co-watch follows, so it holds
        // even for a manual cycle, which skips the automatic switch.
        assertEquals(SyncOutcome.Success::class, engine(configured = false).syncNow(SyncTrigger.Manual)::class)

        assertEquals(0, companion.runs)
    }

    @Test
    fun no_session_means_no_companion_run() = runTest {
        backend.setSession(null)

        assertEquals(SyncOutcome.NotSignedIn, engine().syncNow(SyncTrigger.Manual))
        assertEquals(0, companion.runs)
    }

    @Test
    fun a_failed_library_cycle_does_not_run_the_companion() = runTest {
        backend.pullFailure = IllegalStateException("the server is unreachable")

        val outcome = engine().syncNow(SyncTrigger.Manual)

        assertTrue(outcome is SyncOutcome.Failed, "expected a failure, got $outcome")
        assertEquals(0, companion.runs)
    }

    @Test
    fun the_companion_runs_outside_the_engines_lock() = runTest {
        // The syncer takes SyncIdleLock (the engine's own mutex) when it runs. Inside the cycle that is a deadlock,
        // which under runTest's virtual time surfaces as a timeout, not a hang.
        lateinit var subject: SyncEngine
        val reentrant = RecordingCompanionSync(onRun = { subject.runIdle {} })
        subject = engine(reentrant)

        withTimeout(5.seconds) { subject.syncNow(SyncTrigger.Manual) }

        assertEquals(1, reentrant.runs)
    }
}
