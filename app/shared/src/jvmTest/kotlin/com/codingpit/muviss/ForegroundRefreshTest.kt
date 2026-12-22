@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.codingpit.muviss.core.sync.SyncCoordinator
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.sync.SyncRunner
import com.codingpit.muviss.core.sync.SyncTrigger
import com.codingpit.muviss.core.testing.FakeClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The ON_START wiring in `MuvissApp` (#1454): the entitlement is re-read once per foreground, and the foreground sync
 * runs after the Remote Config refresh that serves its switch (#1244), with that switch on.
 */
class ForegroundRefreshTest {

    private class Owner : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun on_start_refreshes_the_entitlement_once_and_on_resume_does_not() = runComposeUiTest {
        val owner = Owner()
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        var refreshes = 0
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                EntitlementOnForeground { refreshes++ }
            }
        }
        waitForIdle()
        assertEquals(0, refreshes, "nothing before the app comes to the foreground")

        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        waitForIdle()
        assertEquals(1, refreshes)

        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        waitForIdle()
        assertEquals(1, refreshes, "a return that is only a resume reads the stored entitlement, as before")
    }

    @Test
    fun on_start_refreshes_the_config_before_the_sync_run_and_the_run_sees_the_switch_it_served() = runComposeUiTest {
        val owner = Owner()
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        val events = mutableListOf<String>()
        var switchServed = false
        val runner = object : SyncRunner {
            override val lastFinishedAtEpochMs: Long? = null

            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                events += "sync($trigger, switch=${if (switchServed) "on" else "off"})"
                return SyncOutcome.Disabled
            }
        }
        val coordinator = SyncCoordinator(
            runner = runner,
            pendingChanges = emptyFlow(),
            automaticEnabled = flowOf(false),
            clock = FakeClock(0L),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                SyncForegroundEvents(coordinator) {
                    events += "config"
                    switchServed = true
                }
            }
        }
        waitForIdle()
        assertEquals(emptyList(), events, "nothing runs before the app comes to the foreground")

        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        waitForIdle()

        assertEquals(listOf("config", "sync(Foreground, switch=on)"), events)
    }
}
