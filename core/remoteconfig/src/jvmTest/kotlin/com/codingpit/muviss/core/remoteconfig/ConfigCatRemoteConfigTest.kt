package com.codingpit.muviss.core.remoteconfig

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.remoteconfig.FeatureRequestProvider
import com.codingpit.muviss.core.common.remoteconfig.NEXT_PICK_DEFAULT_RESULT_MODE
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.configcat.ConfigCatClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Drives the real ConfigCat SDK against a [MockEngine], so what is checked is
 * what ships: the wire format it parses, the cache it writes through, and how
 * many requests a day of foregrounding makes. No network.
 */
class ConfigCatRemoteConfigTest {

    private val defaults = RemoteValues(byokEnabled = false)

    private companion object {
        /**
         * Shaped like a TMDB v4 read token (a JWT); nothing else replaces the built-in one.
         * Assembled at run time from JSON parts, so no JWT-shaped literal sits in source: the
         * value is the same string the regex and the token-shape checks below expect.
         */
        val ROTATED = jwtShaped("""{"alg":"HS256"}""", """{"aud":"rotated"}""", "signature")
        val ROTATED_AGAIN = jwtShaped("""{"alg":"HS256"}""", """{"aud":"rotatedAgain"}""", "signature2")

        private fun jwtShaped(header: String, payload: String, signature: String): String = listOf(header, payload, signature).joinToString(".") { part ->
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(part.toByteArray())
        }
    }
    private var requests = 0

    /** Runs inside the engine's handler before it answers: a test holds the SDK's fetch here. */
    private var beforeAnswering: suspend () -> Unit = {}
    private var body: String = served(byok = true, token = ROTATED)
    private var status = HttpStatusCode.OK

    private fun served(byok: Boolean, token: String): String = """
        {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
         "f":{"byokEnabled":{"t":0,"v":{"b":$byok}},
              "tmdbFallbackReadToken":{"t":1,"v":{"s":"$token"}}}}
    """.trimIndent()

    private val engine = MockEngine {
        requests++
        // Fixed when the request arrives, so a test can tell which of two fetches a stored answer came from.
        val answer = body
        beforeAnswering()
        respond(
            answer,
            status,
            Headers.build {
                append(HttpHeaders.ContentType, "application/json")
                append(HttpHeaders.ETag, "\"v$requests\"")
            },
        )
    }

    // The SDK keeps one client per SDK key per process, so each test gets its own key.
    // Its shape is validated: `configcat-sdk-1/` then two 22-character segments.
    private var keyCounter = 0
    private fun sdkKey() = "configcat-sdk-1/${"k${++keyCounter}x${System.nanoTime()}".padEnd(22, 'a').take(22)}/aaaaaaaaaaaaaaaaaaaaaa"

    private fun remote(key: String, db: MuvissDatabase, clock: FakeClock, erasures: DataEraseFence = DataEraseFence()) = ConfigCatRemoteConfig(
        sdkKey = key,
        engine = engine,
        cache = SqlDelightConfigCache(db.remoteConfigCacheQueries),
        defaults = defaults,
        clock = clock,
        erasures = erasures,
    )

    private fun SqlDriver.rowCount(): Long = executeQuery(
        identifier = null,
        sql = "SELECT COUNT(*) FROM remoteConfigCache",
        mapper = { cursor ->
            check(cursor.next().value)
            QueryResult.Value(cursor.getLong(0)!!)
        },
        parameters = 0,
    ).value

    @Test
    fun a_refresh_in_flight_during_delete_all_data_stores_no_config() = runTest {
        val driver = inMemoryDriver()
        val db = MuvissDatabase(driver)
        val fence = DataEraseFence()
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeAnswering = {
            arrived.complete(Unit)
            release.await()
        }
        val config = remote(sdkKey(), db, FakeClock(0), fence)

        val refreshing = async { config.refreshIfStale() }
        arrived.await() // the SDK has asked TMDB's CDN; its answer is held here
        fence.erase { db.remoteConfigCacheQueries.deleteAll() }
        release.complete(Unit)
        refreshing.await()

        assertEquals(0L, driver.rowCount(), "a config fetched before Delete all data is not stored after it")
    }

    @Test
    fun a_cancelled_refresh_whose_fetch_is_still_in_flight_stores_nothing_after_delete_all_data() = runTest {
        // #1080: the SDK runs the fetch in its own coroutine. Cancelling the refresh must not leave that fetch
        // running unfenced while a second refresh, started after the erase, joins it and passes the check.
        val driver = inMemoryDriver()
        val db = MuvissDatabase(driver)
        val fence = DataEraseFence()
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeAnswering = {
            arrived.complete(Unit)
            release.await()
        }
        val config = remote(sdkKey(), db, FakeClock(0), fence)

        val first = async { config.refreshIfStale() }
        arrived.await() // the SDK has asked TMDB's CDN; its answer is held here
        first.cancel()
        fence.erase { db.remoteConfigCacheQueries.deleteAll() }
        // The erased refresh did not complete (#1091), so this one fetches again and its answer is the one stored.
        body = served(byok = true, token = ROTATED_AGAIN)
        val second = async { config.refreshIfStale() }
        release.complete(Unit)
        first.join()
        second.join()

        assertEquals(ROTATED_AGAIN, storedToken(driver), "a config fetched before Delete all data is not stored after it")
    }

    private fun storedToken(driver: SqlDriver): String? = driver.executeQuery(
        identifier = null,
        sql = "SELECT value FROM remoteConfigCache",
        mapper = { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
        },
        parameters = 0,
    ).value?.let { stored -> Regex("""eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""").find(stored)?.value }

    @Test
    fun a_refresh_that_starts_after_delete_all_data_stores_the_config() = runTest {
        // The positive control: the fence drops only writes requested before an erase, never all of them.
        val driver = inMemoryDriver()
        val db = MuvissDatabase(driver)
        val fence = DataEraseFence()
        fence.erase { db.remoteConfigCacheQueries.deleteAll() }

        remote(sdkKey(), db, FakeClock(0), fence).refreshIfStale()

        assertEquals(1L, driver.rowCount())
    }

    @Test
    fun nothing_is_fetched_until_a_refresh_is_asked_for() = runTest {
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        assertEquals(defaults, config.awaitStored())
        assertEquals(0, requests)
    }

    @Test
    fun a_refresh_serves_the_remote_values() = runTest {
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(RemoteValues(byokEnabled = true, tmdbFallbackReadToken = ROTATED), config.values.value)
    }

    @Test
    fun the_sync_switches_are_off_until_served_on() = runTest {
        // The body served by default carries neither setting.
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(false to false, config.values.value.let { it.syncEnabled to it.coWatchEnabled })
    }

    @Test
    fun a_served_sync_switch_replaces_the_compiled_default() = runTest {
        // Different values for the two keys, so one read from the other's key cannot pass.
        assertEquals(true to false, servedSwitches(sync = true, coWatch = false))
        ConfigCatClient.closeAll()
        assertEquals(false to true, servedSwitches(sync = false, coWatch = true))
    }

    @Test
    fun the_paywall_switch_is_off_until_served_on_and_is_not_read_from_a_sync_key() = runTest {
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(false, config.values.value.paywallEnabled)
        ConfigCatClient.closeAll()

        // Sync and co-watch on, paywall off: the paywall must not borrow either's key.
        body = """
            {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
             "f":{"syncEnabled":{"t":0,"v":{"b":true}},"coWatchEnabled":{"t":0,"v":{"b":true}},"paywallEnabled":{"t":0,"v":{"b":false}}}}
        """.trimIndent()
        val offConfig = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        offConfig.refreshIfStale()
        assertEquals(false, offConfig.values.value.paywallEnabled)
        ConfigCatClient.closeAll()

        body = """
            {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
             "f":{"paywallEnabled":{"t":0,"v":{"b":true}}}}
        """.trimIndent()
        val onConfig = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        onConfig.refreshIfStale()
        assertEquals(true, onConfig.values.value.paywallEnabled)
    }

    private suspend fun servedSwitches(sync: Boolean, coWatch: Boolean): Pair<Boolean, Boolean> {
        body = """
            {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
             "f":{"syncEnabled":{"t":0,"v":{"b":$sync}},"coWatchEnabled":{"t":0,"v":{"b":$coWatch}}}}
        """.trimIndent()
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        return config.values.value.let { it.syncEnabled to it.coWatchEnabled }
    }

    private fun servedForm(provider: String, url: String, bug: String = "none-yet"): String = """
        {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
         "f":{"featureRequestProvider":{"t":1,"v":{"s":"$provider"}},
              "featureRequestUrl":{"t":1,"v":{"s":"$url"}},
              "bugReportUrl":{"t":1,"v":{"s":"$bug"}}}}
    """.trimIndent()

    @Test
    fun a_served_form_replaces_the_compiled_default() = runTest {
        body = servedForm(provider = "typeform", url = " https://x.typeform.com/to/abc ", bug = "https://x.typeform.com/to/bug")
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(FeatureRequestProvider.Typeform, config.values.value.featureRequestProvider)
        assertEquals("https://x.typeform.com/to/abc", config.values.value.featureRequestUrl)
        assertEquals("https://x.typeform.com/to/bug", config.values.value.bugReportUrl)
    }

    @Test
    fun a_blank_served_url_hides_the_row_and_an_unknown_provider_reads_as_tally() = runTest {
        body = servedForm(provider = "jotform", url = "  ", bug = "  ")
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(FeatureRequestProvider.Tally, config.values.value.featureRequestProvider)
        assertNull(config.values.value.featureRequestUrl)
        assertNull(config.values.value.bugReportUrl)
    }

    @Test
    fun a_config_without_the_form_keys_keeps_the_compiled_defaults() = runTest {
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(FeatureRequestProvider.Tally, config.values.value.featureRequestProvider)
        assertNull(config.values.value.featureRequestUrl)
    }

    @Test
    fun a_served_lineup_url_replaces_the_compiled_one() = runTest {
        body = """
            {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
             "f":{"lineupUrl":{"t":1,"v":{"s":" https://example.org/v1.json "}}}}
        """.trimIndent()
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals("https://example.org/v1.json", config.values.value.lineupUrl)
    }

    @Test
    fun a_served_lineup_url_is_off_https_or_the_compiled_default() {
        val default = "https://muvissapp.com/lineup/v1.json"
        assertNull(ConfigCatRemoteConfig.servedLineupUrl(" OFF ", default))
        assertEquals(default, ConfigCatRemoteConfig.servedLineupUrl("", default))
        assertEquals(default, ConfigCatRemoteConfig.servedLineupUrl("none", default))
        assertEquals(default, ConfigCatRemoteConfig.servedLineupUrl("http://example.org/v1.json", default))
    }

    @Test
    fun a_served_next_pick_default_replaces_the_compiled_one() = runTest {
        body = """
            {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
             "f":{"nextPickDefaultResultMode":{"t":1,"v":{"s":"TOP_PICKS"}}}}
        """.trimIndent()
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals("TOP_PICKS", config.values.value.nextPickDefaultResultMode)
    }

    @Test
    fun a_blank_served_next_pick_default_keeps_the_compiled_one() = runTest {
        body = """
            {"p":{"u":"https://cdn-eu.configcat.com","r":0,"s":"salt"},
             "f":{"nextPickDefaultResultMode":{"t":1,"v":{"s":"  "}}}}
        """.trimIndent()
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(NEXT_PICK_DEFAULT_RESULT_MODE, config.values.value.nextPickDefaultResultMode)
    }

    @Test
    fun a_config_without_the_next_pick_key_keeps_the_compiled_default() = runTest {
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(NEXT_PICK_DEFAULT_RESULT_MODE, config.values.value.nextPickDefaultResultMode)
    }

    @Test
    fun a_second_refresh_inside_the_hour_makes_no_request() = runTest {
        val clock = FakeClock(0)
        val config = remote(sdkKey(), inMemoryDatabase(), clock)
        config.refreshIfStale()
        clock.epochMs = 59 * 60 * 1000L
        config.refreshIfStale()
        assertEquals(1, requests)
        clock.epochMs = 61 * 60 * 1000L
        config.refreshIfStale()
        assertEquals(2, requests)
    }

    @Test
    fun a_refresh_whose_write_was_fenced_does_not_throttle_the_next_one() = runTest {
        // #1091: the erase drops the write, so that fetch did not complete; the next foreground refresh, inside the
        // hour, must fetch again rather than serve defaults for the rest of it.
        val clock = FakeClock(0)
        val fence = DataEraseFence()
        val driver = inMemoryDriver()
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeAnswering = {
            arrived.complete(Unit)
            release.await()
        }
        val config = remote(sdkKey(), MuvissDatabase(driver), clock, fence)

        val refreshing = async { config.refreshIfStale() }
        arrived.await()
        fence.erase {}
        release.complete(Unit)
        refreshing.await()
        beforeAnswering = {}

        body = served(byok = true, token = ROTATED_AGAIN)
        clock.epochMs = 1_000L
        config.refreshIfStale()

        assertEquals(2, requests)
        assertEquals(ROTATED_AGAIN, storedToken(driver), "the fetch after the erase is what is stored")
    }

    @Test
    fun the_last_good_config_survives_a_restart_without_the_network() = runTest {
        val db = inMemoryDatabase()
        val key = sdkKey()
        remote(key, db, FakeClock(0)).refreshIfStale()
        val requestsBefore = requests

        // A new process: the SDK's cache entry is keyed by the SDK key, so the key stays; the
        // client (kept per key per process) is closed, the database stays, and the engine is down.
        ConfigCatClient.closeAll()
        status = HttpStatusCode.InternalServerError
        val restarted = remote(key, db, FakeClock(0))
        val stored = restarted.awaitStored()

        assertEquals(ROTATED, stored.tmdbFallbackReadToken)
        assertEquals(true, stored.byokEnabled)
        assertEquals(requestsBefore, requests, "reading the stored copy must not touch the network")
    }

    @Test
    fun a_failed_fetch_keeps_the_defaults_and_does_not_throw() = runTest {
        status = HttpStatusCode.InternalServerError
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertEquals(defaults, config.values.value)
        assertNull(config.values.value.tmdbFallbackReadToken)
    }

    @Test
    fun a_placeholder_served_token_means_use_the_built_in_one() = runTest {
        // ConfigCat cannot save an empty text setting, so the owner types a placeholder.
        for (placeholder in listOf("\"\"", "none", "-", "  ", "not-a-token")) {
            assertNull(ConfigCatRemoteConfig.tmdbReadTokenOrNull(placeholder), placeholder)
        }
        assertEquals(ROTATED, ConfigCatRemoteConfig.tmdbReadTokenOrNull("  $ROTATED\n"))
    }

    @Test
    fun two_quote_characters_served_mean_use_the_built_in_one() = runTest {
        body = served(byok = false, token = "\\\"\\\"") // JSON for the two-character string ""
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertNull(config.values.value.tmdbFallbackReadToken)
        assertTrue(requests >= 1)
    }

    @Test
    fun an_empty_served_token_means_use_the_built_in_one() = runTest {
        body = served(byok = false, token = "")
        val config = remote(sdkKey(), inMemoryDatabase(), FakeClock(0))
        config.refreshIfStale()
        assertNull(config.values.value.tmdbFallbackReadToken)
        assertTrue(requests >= 1)
    }
}
