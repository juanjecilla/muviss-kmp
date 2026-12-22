package com.codingpit.muviss.sync

import com.codingpit.muviss.core.sync.SyncTrigger
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.di.SlowSettings
import com.codingpit.muviss.di.recordingTmdbClient
import com.codingpit.muviss.feature.settings.domain.AppSettings
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.dsl.module
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #1762: a sync that runs as soon as the process starts re-fetches the titles it pulled. It must not ask TMDB before the
 * stored language has applied. The settings read is held back to stand for a slow first read.
 */
class ColdStartSyncLocaleTest {

    private val apps = mutableListOf<SyncApp>()
    private val server = FakeSupabaseServer()
    private val storedSettings = CompletableDeferred<AppSettings>()

    /** The `language` of every TMDB request the second device makes. */
    private val asked = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() = apps.forEach { it.close() }

    @Test
    fun the_periodic_worker_run_asks_in_the_stored_language() = runBlocking {
        val app = coldStartedDeviceWithATitleToPull()

        assertAsksInTheStoredLanguage { app.engine.syncNow(SyncTrigger.Periodic) }
    }

    @Test
    fun the_coordinator_run_asks_in_the_stored_language() = runBlocking {
        val app = coldStartedDeviceWithATitleToPull()

        assertAsksInTheStoredLanguage {
            app.start()
            app.coordinator.onForeground()
        }
    }

    private suspend fun CoroutineScope.assertAsksInTheStoredLanguage(run: suspend () -> Unit) {
        val running = async(Dispatchers.Default) { run() }
        delay(SETTLE_MS)
        assertEquals(emptyList(), asked.toList())

        storedSettings.complete(AppSettings(language = "es-ES"))
        withTimeout(TIMEOUT_MS) { while (asked.isEmpty()) delay(10) }
        running.await()

        assertEquals(setOf("es-ES"), asked.toSet())
    }

    /** Another device pushed a title; this one has just started, signed in, with automatic sync on. */
    private suspend fun coldStartedDeviceWithATitleToPull(): SyncApp {
        val other = newApp()
        other.signIn()
        other.addMovie()
        other.engine.syncNow()

        val app = newApp(
            stubTitleRefresher = false,
            overrides = module {
                single<SettingsRepository> { SlowSettings(storedSettings) }
                single { recordingTmdbClient(asked) }
            },
        )
        app.signIn()
        app.flags.setSyncAutomatically(true)
        return app
    }

    private fun newApp(
        stubTitleRefresher: Boolean = true,
        overrides: org.koin.core.module.Module = module {},
    ) = SyncApp(
        server = server,
        dispatcher = Dispatchers.Default,
        clock = LambdaClock { System.currentTimeMillis() },
        stubTitleRefresher = stubTitleRefresher,
        overrides = overrides,
    ).also { apps += it }

    private companion object {
        const val SETTLE_MS = 1_000L
        const val TIMEOUT_MS = 10_000L
    }
}
