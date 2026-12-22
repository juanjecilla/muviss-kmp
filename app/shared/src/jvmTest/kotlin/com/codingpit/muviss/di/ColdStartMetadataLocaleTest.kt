package com.codingpit.muviss.di

import com.codingpit.muviss.awaitMetadataLocale
import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.settings.domain.AppSettings
import com.codingpit.muviss.feature.settings.domain.AppTheme
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.Season
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #1762: on a cold start, the paths a background refresh and the Android widget take through the real graph ask TMDB in
 * the default language unless they wait for the stored one. The settings read is held back to stand for a slow first
 * read; the graph runs on real threads, so this uses [runBlocking], not virtual time.
 */
class ColdStartMetadataLocaleTest {

    private val storedSettings = CompletableDeferred<AppSettings>()

    /** The `language` of every TMDB request. */
    private val asked = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() = stopKoin()

    @Test
    fun a_catalog_refresh_that_does_not_wait_asks_in_the_default_language() = runBlocking {
        val koin = graphWithAWatchingShow()

        koin.get<ProgressApi>().refreshWatchNextCatalogs()

        assertEquals(setOf("en-US"), asked.toSet())
    }

    @Test
    fun watch_next_that_does_not_wait_asks_in_the_default_language() = runBlocking {
        val koin = graphWithAWatchingShow()

        val collecting = launch(Dispatchers.Default) { koin.get<ProgressApi>().observeWatchNext().collect {} }
        awaitRequest()
        collecting.cancelAndJoin()

        assertEquals(setOf("en-US"), asked.toSet())
    }

    @Test
    fun a_catalog_refresh_that_waits_asks_in_the_stored_language() = runBlocking {
        val koin = graphWithAWatchingShow()

        assertAsksInTheStoredLanguage { koin.get<ProgressApi>().refreshWatchNextCatalogs() }
    }

    @Test
    fun watch_next_that_waits_asks_in_the_stored_language() = runBlocking {
        val koin = graphWithAWatchingShow()

        assertAsksInTheStoredLanguage { koin.get<ProgressApi>().observeWatchNext().collect {} }
    }

    private suspend fun CoroutineScope.assertAsksInTheStoredLanguage(path: suspend () -> Unit) {
        val running = launch(Dispatchers.Default) {
            awaitMetadataLocale()
            path()
        }
        delay(SETTLE_MS)
        assertEquals(emptyList(), asked.toList())

        storedSettings.complete(AppSettings(language = "es-ES"))
        awaitRequest()
        running.cancelAndJoin()

        assertEquals(setOf("es-ES"), asked.toSet())
    }

    private suspend fun awaitRequest() = withTimeout(TIMEOUT_MS) { while (asked.isEmpty()) delay(10) }

    /** One show being watched whose episode catalog is not stored, so both paths have to ask TMDB for it. */
    private suspend fun graphWithAWatchingShow(): Koin {
        dropSharedSingletons()
        val directory = createTempDirectory("muviss-cold-start-locale").toFile()
        val koin = startKoin {
            modules(
                appModules + module {
                    single { DatabaseDriverFactory(directory) }
                    single<SecretStore> { InMemorySecretStore() }
                    single<SettingsRepository> { SlowSettings(storedSettings) }
                    single { recordingTmdbClient(asked) }
                },
            )
        }.koin
        val show = MediaId.tmdbTv("1399")
        val episodes = (1..2).map { Episode(EpisodeId(show, 1, it), 1, it, "Episode $it", airDateEpochDay = 1L) }
        koin.get<CollectionApi>().add(
            MediaDetails(MediaSummary(show, "Show"), seasons = listOf(Season(1, "Season 1", episodes))),
        )
        koin.get<ProgressApi>().setEpisodeSeen(episodes.first().id, seen = true)
        assertNull(koin.get<MuvissDatabase>().episodeQueries.selectForMedia(show.toString()).executeAsList().firstOrNull())
        asked.clear()
        return koin
    }

    private companion object {
        const val SETTLE_MS = 300L
        const val TIMEOUT_MS = 10_000L
    }
}

/** A client for TMDB that notes the `language` of each request and answers 404. */
internal fun recordingTmdbClient(asked: MutableList<String>) = HttpClient(
    MockEngine { request ->
        request.url.parameters["language"]?.let { asked += it }
        respond("", HttpStatusCode.NotFound)
    },
) { install(ContentNegotiation) { json() } }

/** Settings whose first read has not come back yet, as on a cold start. */
internal class SlowSettings(private val stored: CompletableDeferred<AppSettings>) : SettingsRepository {
    override fun observeSettings(): Flow<AppSettings> = flow { emit(stored.await()) }
    override suspend fun setTheme(theme: AppTheme) = error("not used")
    override suspend fun setLanguage(language: String) = error("not used")
    override suspend fun setRegion(region: String) = error("not used")
    override suspend fun setNotificationsEnabled(enabled: Boolean) = error("not used")
    override suspend fun setCrashReportsEnabled(enabled: Boolean) = error("not used")
    override suspend fun setGenreMuted(key: GenreKey, name: String, muted: Boolean) = error("not used")
    override suspend fun setDeviceBackupEnabled(enabled: Boolean) = error("not used")
    override suspend fun setMutedGenresInSearch(enabled: Boolean) = error("not used")
    override suspend fun exportData(): String = error("not used")
}
