package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.sync.PendingLocalConversion
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncEngine
import com.codingpit.muviss.core.sync.SyncOutcome
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSessionStore
import com.codingpit.muviss.core.sync.supabase.createSupabaseSyncBackend
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * #1435, the end-to-end half of #812: a device whose custom list is still the legacy `appSettings.mutedGenres` string
 * syncs with an account that already has a marker. The real settings repository, sync engine and Supabase backend run
 * against [FakeSupabaseServer]. The settings flow is never opened before the sync, so only the repository's
 * `SyncPreparation` can convert the list before the account's marker lands.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MutedGenresLegacySyncTest {

    private val server = FakeSupabaseServer()

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    private val talk = MutedGenreEntry(GenreKey(MediaType.TV, "10767"), "Talk")
    private val news = MutedGenreEntry(GenreKey(MediaType.TV, "10763"), "News")
    private val horror = MutedGenreEntry(GenreKey(MediaType.MOVIE, "27"), "Horror")

    /** One signed-in installation, wired as the app graph wires it: the settings repository converts the legacy list. */
    private inner class Device(startMillis: Long) {
        val database = inMemoryDatabase()
        private val clock = FakeClock(startMillis)
        val settings = SqlDelightSettingsRepository(
            database.appSettingsQueries,
            ExportQueries(database),
            dispatchers,
            clock,
            AppVersion("1", 1L),
            database,
        )
        private val engine = SyncEngine(
            backend = createSupabaseSyncBackend(
                client = HttpClient(server.engine) {
                    install(ContentNegotiation) {
                        json(
                            Json {
                                ignoreUnknownKeys = true
                                isLenient = true
                                explicitNulls = false
                            },
                        )
                    }
                },
                baseUrl = "https://project.supabase.co",
                anonKey = "anon-key",
                sessionStore = StoredSession(
                    SyncSession(SyncBackendId.SUPABASE, ACCOUNT, "$ACCOUNT@example.com", server.signUp(ACCOUNT), "refresh-$ACCOUNT", null),
                ),
                clock = clock,
            ),
            database = database,
            dispatchers = dispatchers,
            clock = clock,
            localConversion = PendingLocalConversion { settings.convertLegacyMutedGenres() },
        )

        suspend fun sync() {
            assertIs<SyncOutcome.Success>(engine.syncNow())
        }

        suspend fun mutedGenres(): Set<MutedGenreEntry> = settings.observeSettings().first().mutedGenres.toSet()
    }

    @Test
    fun `a legacy custom list survives a first sync with an account that already has a marker`() = runTest {
        // Another device chose first: it unmuted Talk, so the account holds its marker and that one decision.
        val chosen = Device(startMillis = 1_000L)
        MutedGenresStore(chosen.database).choose(talk.key, talk.name, muted = false, nowEpochMs = 1_000L)
        chosen.sync()
        assertEquals("1000", accountMarkerStamp())

        // This device muted Horror and unmuted Reality in a build that only had the string.
        val legacy = Device(startMillis = 2_000L)
        legacy.database.appSettingsQueries.ensureRow()
        legacy.database.appSettingsQueries.updateMutedGenres("movie:27:Horror;tv:10767:Talk;tv:10763:News")

        legacy.sync()

        // Talk follows the other device's dated decision. The rest of the list is this device's own.
        assertEquals(setOf(horror, news), legacy.mutedGenres())
        assertEquals("1000", accountMarkerStamp(), "a dated choice beats a legacy conversion (rule A), so the marker stays the account's")

        chosen.sync()
        assertEquals(setOf(horror, news), chosen.mutedGenres(), "and the other device receives the list")
    }

    private fun accountMarkerStamp(): String = server.rows("muted_genre_choice", ACCOUNT).single().getValue("updated_at_epoch_ms").jsonPrimitive.content

    private class StoredSession(private var session: SyncSession?) : SyncSessionStore {
        override suspend fun load(): SyncSession? = session

        override suspend fun save(session: SyncSession) {
            this.session = session
        }

        override suspend fun clear() {
            session = null
        }
    }

    private companion object {
        const val ACCOUNT = "alice"
    }
}
