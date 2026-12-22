@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.di

import com.codingpit.muviss.core.common.remoteconfig.DefaultsRemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.core.network.tmdb.OwnTmdbKey
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import com.codingpit.muviss.feature.settings.ui.TmdbKeyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1374: the Settings TMDB row, resolved from the real graph. A key saved on an earlier run is
 * pre-seeded into the secret store (a restart without TMDB), and Remote Config serves the offer
 * as off. The row must stay: a key in use is never stranded by the switch (ADR 0027).
 */
class TmdbKeyRowGraphTest {

    private val v3 = "b".repeat(32)
    private var koin: Koin? = null

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() {
        koin?.let { stopKoin() }
        koin = null
        Dispatchers.resetMain()
    }

    private fun startGraph(store: SecretStore, byokEnabled: Boolean): Koin {
        // Before anything is resolved: a cached singleton belongs to whichever graph resolved it first (#1130).
        dropSharedSingletons()
        val directory = createTempDirectory("muviss-tmdb-row").toFile()
        val app = startKoin {
            modules(
                appModules + module {
                    single { DatabaseDriverFactory(directory) }
                    single<SecretStore> { store }
                    single<RemoteConfig> { DefaultsRemoteConfig(RemoteValues(byokEnabled = byokEnabled)) }
                },
            )
        }
        koin = app.koin
        return app.koin
    }

    @Test
    fun a_saved_own_key_keeps_the_row_when_the_offer_is_served_off() {
        val store = InMemorySecretStore()
        kotlinx.coroutines.runBlocking { store.put(OwnTmdbKey.STORE_NAME, v3) }
        val viewModel = startGraph(store, byokEnabled = false).get<TmdbKeyViewModel>()

        assertEquals(TmdbDataSource.YOURS, viewModel.state.value.source)
        assertTrue(viewModel.state.value.visible, "a key in use must keep the row")
    }

    @Test
    fun no_key_and_the_offer_served_off_hides_the_row() {
        val viewModel = startGraph(InMemorySecretStore(), byokEnabled = false).get<TmdbKeyViewModel>()

        assertEquals(false, viewModel.state.value.visible)
    }

    @Test
    fun no_key_and_the_offer_served_on_shows_the_row() {
        val viewModel = startGraph(InMemorySecretStore(), byokEnabled = true).get<TmdbKeyViewModel>()

        assertTrue(viewModel.state.value.visible)
    }
}
