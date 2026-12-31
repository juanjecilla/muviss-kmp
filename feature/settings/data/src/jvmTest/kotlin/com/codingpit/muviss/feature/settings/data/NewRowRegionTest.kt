package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.locale.SystemLocale
import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.database.NewRowSeedingDriver
import com.codingpit.muviss.core.network.tmdb.OwnTmdbKey
import com.codingpit.muviss.core.sync.NoOpSyncBackend
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.core.testing.inMemoryDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** #1304: a brand-new `appSettings` row starts on the device's region, and nothing that already exists is rewritten. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewRowRegionTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    private class Locale(override val languageTag: String?) : SystemLocale

    private fun repository(database: MuvissDatabase, tag: String?) = SqlDelightSettingsRepository(
        database.appSettingsQueries,
        ExportQueries(database),
        dispatchers,
        FakeClock(1L),
        AppVersion("1", 1L),
        database,
        newRowRegion = { NewRowRegion(Locale(tag)).region() },
    )

    /**
     * The real fresh-install order (#1304): the first thing that touches the database is a bare `ensureRow` from a
     * reader that is not Settings (Onboarding's `observeCompleted` runs before Settings reads anything). The driver
     * seeds before that statement, so the row it creates carries the device region, not US.
     */
    @Test
    fun a_bare_ensureRow_as_the_first_statement_of_a_fresh_install_gets_the_device_region() = runTest {
        val database = MuvissDatabase(NewRowSeedingDriver(inMemoryDriver()) { NewRowRegion(Locale("es-ES")).region() })

        database.appSettingsQueries.ensureRow()

        assertEquals("ES", database.appSettingsQueries.selectSettings().awaitAsOne().region)
    }

    @Test
    fun without_a_supplier_a_fresh_row_is_US_as_it_always_was() = runTest {
        val database = MuvissDatabase(NewRowSeedingDriver(inMemoryDriver()))

        database.appSettingsQueries.ensureRow()

        assertEquals("US", database.appSettingsQueries.selectSettings().awaitAsOne().region)
    }

    @Test
    fun a_later_seed_never_rewrites_a_row_that_already_exists() = runTest {
        val driver = inMemoryDriver()
        MuvissDatabase(NewRowSeedingDriver(driver) { "GB" }).appSettingsQueries.ensureRow()

        MuvissDatabase(NewRowSeedingDriver(driver) { "ES" }).appSettingsQueries.ensureRow()

        assertEquals("GB", MuvissDatabase(driver).appSettingsQueries.selectSettings().awaitAsOne().region)
    }

    @Test
    fun a_new_row_takes_a_supported_device_region() = runTest {
        val database = inMemoryDatabase()
        val settings = repository(database, "es-ES").observeSettings().first()

        assertEquals("ES", settings.region)
    }

    @Test
    fun a_new_row_keeps_US_when_the_device_region_is_not_one_the_app_supports_or_is_missing() = runTest {
        for (tag in listOf("en-CA", "es", null)) {
            val database = inMemoryDatabase()
            assertEquals("US", repository(database, tag).observeSettings().first().region, "for $tag")
        }
    }

    @Test
    fun the_seeded_region_is_not_a_display_preference_choice_so_it_cannot_beat_another_device() = runTest {
        val database = inMemoryDatabase()
        repository(database, "fr-FR").observeSettings().first()

        val row = database.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("FR", row.region)
        assertNull(row.displayPreferencesUpdatedAtEpochMs, "no stamp: a backup or another device's stamped choice always wins")
        assertFalse(row.displayPreferencesDirty, "not dirty: nothing is pushed as if the person had picked it")
    }

    @Test
    fun an_existing_row_is_never_rewritten_by_the_device_region() = runTest {
        val database = inMemoryDatabase()
        repository(database, "es-ES").setRegion("GB")

        val settings = repository(database, "es-ES").observeSettings().first()

        assertEquals("GB", settings.region)
    }

    @Test
    fun delete_all_data_leaves_a_fresh_row_seeded_with_the_device_region() = runTest {
        val database = inMemoryDatabase()
        repository(database, "de-DE").setRegion("JP")
        val secrets = InMemorySecretStore()
        val erasures = DataEraseFence()
        val ownKey = OwnTmdbKey(secrets, HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), erasures)

        SqlDelightLocalDataEraser(
            database,
            dispatchers,
            ownKey,
            secrets,
            widgetRefresher = WidgetRefresher { },
            syncBackend = NoOpSyncBackend(),
            erasures = erasures,
            newRowRegion = { NewRowRegion(Locale("de-DE")).region() },
        ).deleteAllData()

        val row = database.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals("DE", row.region, "a fresh install's region, not the one the person had")
        assertNull(row.displayPreferencesUpdatedAtEpochMs)
    }
}
