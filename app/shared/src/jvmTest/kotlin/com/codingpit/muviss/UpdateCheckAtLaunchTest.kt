@file:OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.SystemClock
import com.codingpit.muviss.core.common.remoteconfig.DefaultsRemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.di.appModules
import com.codingpit.muviss.di.dropSharedSingletons
import com.codingpit.muviss.feature.settings.data.SqlDelightUpdateNoticeStore
import com.codingpit.muviss.feature.settings.domain.LatestReleaseSource
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val ONE_DAY_MS = 24L * 60 * 60 * 1000

/**
 * #1463 (ADR 0041's amendment): the desktop update check also runs when the app starts, under the same switch and
 * the same once-a-day claim. Drives the real `MuvissApp()` over the real graph and store, with GitHub and the clock
 * replaced. Koin is started first, over a temporary database: without a running instance `MuvissApp()` would open
 * the real one.
 */
class UpdateCheckAtLaunchTest {

    private var nowMs = 1_800_000_000_000L
    private val requests = AtomicInteger()

    /** The real store, recording what each claim answered. */
    private class RecordingStore(private val real: UpdateNoticeStore, private val fail: () -> Boolean) : UpdateNoticeStore by real {
        val claims = CopyOnWriteArrayList<Long?>()
        val attempts = AtomicInteger()

        override suspend fun claimAttempt(intervalMs: Long): Long? {
            if (fail()) {
                attempts.incrementAndGet()
                error("database is locked")
            }
            return real.claimAttempt(intervalMs).also {
                claims += it
                attempts.incrementAndGet()
            }
        }
    }

    private var claimFails = false
    private lateinit var store: RecordingStore
    private lateinit var koin: Koin

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dropSharedSingletons()
        val directory = createTempDirectory("muviss-launch-check").toFile()
        koin = startKoin {
            modules(
                appModules + module {
                    single { DatabaseDriverFactory(directory) }
                    single<SecretStore> { InMemorySecretStore() }
                    // A checkout or CI job with keys set must reach no real service from here.
                    single<RemoteConfig> { DefaultsRemoteConfig(RemoteValues(byokEnabled = false)) }
                    single<AppClock> {
                        object : AppClock by SystemClock() {
                            override fun nowEpochMs(): Long = nowMs
                        }
                    }
                    single<UpdateNoticeStore> { RecordingStore(SqlDelightUpdateNoticeStore(get(), get(), get(), get())) { claimFails } }
                    single<LatestReleaseSource> {
                        object : LatestReleaseSource {
                            override suspend fun latestStableVersion(): String {
                                requests.incrementAndGet()
                                return "v99.0.0"
                            }
                        }
                    }
                },
            )
        }.koin
        store = koin.get<UpdateNoticeStore>() as RecordingStore
        // Same reason: the failed check is reported, and a build with a DSN would send it.
        runBlocking { koin.get<SettingsRepository>().setCrashReportsEnabled(false) }
    }

    @AfterTest
    fun tearDown() {
        stopKoin()
        Dispatchers.resetMain()
    }

    private fun turnSwitchOn() = runBlocking { store.setEnabled(true, store.switchRequest()) }

    /** One app start, held open until its check has asked for the claim and [until] holds. */
    private fun launchApp(until: () -> Boolean = { true }) {
        val before = store.attempts.get()
        runComposeUiTest {
            setContent { MuvissApp() }
            awaitCondition { store.attempts.get() > before && until() }
            waitForIdle()
            onAllNodes(isRoot()).fetchSemanticsNodes()
        }
    }

    private fun ComposeUiTest.awaitCondition(condition: () -> Boolean) = waitUntil(timeoutMillis = 20_000) { condition() }

    @Test
    fun a_launch_with_the_switch_off_makes_no_request() {
        launchApp()

        assertNull(store.claims.single())
        assertEquals(0, requests.get())
    }

    @Test
    fun a_launch_with_the_switch_on_checks_at_most_once_a_day() {
        turnSwitchOn()

        launchApp { requests.get() == 1 }

        nowMs += ONE_DAY_MS - 1
        launchApp()
        assertNull(store.claims.last())
        assertEquals(1, requests.get())

        nowMs += 1
        launchApp { requests.get() == 2 }
        assertEquals(2, requests.get())
    }

    @Test
    fun a_check_that_cannot_write_its_claim_does_not_take_the_app_down() {
        turnSwitchOn()
        claimFails = true

        launchApp()

        assertEquals(0, requests.get())
    }
}
