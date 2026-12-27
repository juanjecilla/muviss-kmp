@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.data

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import com.codingpit.muviss.core.network.MutableMetadataLocale
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.search.domain.BuiltinShelf
import com.codingpit.muviss.feature.search.domain.LineupParser
import com.codingpit.muviss.feature.search.domain.LineupResult
import com.codingpit.muviss.feature.search.domain.ShelfSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** EPIC 54: what the app does with each answer the Lineup's address can give. */
class HttpLineupRepositoryTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val dispatchers = object : AppDispatchers {
        override val default = dispatcher
        override val io = dispatcher
    }
    private val config = object : RemoteConfig {
        var url: String? = URL
        override val values = MutableStateFlow(RemoteValues(byokEnabled = false))
        override suspend fun awaitStored() = RemoteValues(byokEnabled = false, lineupUrl = url)
        override suspend fun refreshIfStale() = Unit
    }

    /** What each URL answers; a missing one is a 404. */
    private val served = mutableMapOf<String, Pair<String, String?>>()
    private var status: HttpStatusCode? = null
    private var onRequest: suspend () -> Unit = {}
    private val requests = mutableListOf<HttpRequestData>()
    private val client = HttpClient(
        MockEngine { request ->
            requests += request
            onRequest()
            val (text, etag) = served[request.url.toString()] ?: ("" to null)
            val answer = status ?: when {
                request.url.toString() !in served -> HttpStatusCode.NotFound
                etag != null && request.headers[HttpHeaders.IfNoneMatch] == etag -> HttpStatusCode.NotModified
                else -> HttpStatusCode.OK
            }
            respond(if (answer == HttpStatusCode.OK) text else "", answer, if (etag == null) headersOf() else headersOf(HttpHeaders.ETag, etag))
        },
    )

    private val database = inMemoryDatabase()
    private val clock = FakeClock(1_000 * HOUR)
    private val erasures = DataEraseFence()
    private val lineups = HttpLineupRepository(client, database.lineupCacheQueries, config, MutableMetadataLocale(), clock, dispatchers, erasures)

    private suspend fun ids() = lineups.lineup().shelves.map { it.id }

    private fun file(id: String, version: Int = 1, source: String = """{"kind":"tmdbList","id":1}""") = """{"schemaVersion":$version,"shelves":[{"id":"$id","category":"editorial","title":{"en":"A"},"source":$source}]}"""

    @Test
    fun the_built_in_lineup_reads_whole_and_is_todays_discover() = runTest {
        val bundled = (LineupParser.parse(BUNDLED_LINEUP) as LineupResult.Readable).lineup

        assertEquals(BuiltinShelf.entries, bundled.shelves.map { (it.source as ShelfSource.Builtin).section })
        assertEquals(bundled, lineups.lineup())
        assertEquals(0, requests.size)
    }

    @Test
    fun a_fetched_lineup_replaces_the_built_in_one_and_is_checked_once_in_six_hours() = runTest {
        served[URL] = file("one") to null

        lineups.refreshIfStale()
        assertEquals(listOf("one"), ids())

        clock.advanceBy(6 * HOUR - 1)
        lineups.refreshIfStale()
        assertEquals(1, requests.size)

        clock.advanceBy(1)
        lineups.refreshIfStale()
        assertEquals(2, requests.size)
    }

    @Test
    fun a_forced_refresh_asks_again_inside_the_six_hours() = runTest {
        served[URL] = file("one") to null
        lineups.refreshIfStale()
        assertEquals(1, requests.size)

        served[URL] = file("two") to null
        lineups.refreshIfStale(force = true)
        assertEquals(2, requests.size)
        assertEquals(listOf("two"), ids())
    }

    @Test
    fun the_request_says_nothing_about_the_person() = runTest {
        served[URL] = file("one") to null

        lineups.refreshIfStale()

        assertEquals(URL, requests.single().url.toString())
        assertNull(requests.single().headers[HttpHeaders.Authorization])
        assertNull(requests.single().headers[HttpHeaders.Cookie])
    }

    @Test
    fun an_unchanged_lineup_costs_a_304_and_counts_as_a_check() = runTest {
        served[URL] = file("one") to "\"v1\""
        lineups.refreshIfStale()
        clock.advanceBy(7 * HOUR)
        lineups.refreshIfStale()
        lineups.refreshIfStale()

        assertEquals(listOf(null, "\"v1\""), requests.map { it.headers[HttpHeaders.IfNoneMatch] })
        assertEquals(listOf("one"), ids())
    }

    @Test
    fun a_failed_or_useless_answer_keeps_the_last_copy_and_is_asked_again() = runTest {
        served[URL] = file("one") to null
        lineups.refreshIfStale()
        clock.advanceBy(7 * HOUR)

        status = HttpStatusCode.ServiceUnavailable
        lineups.refreshIfStale()
        status = null
        listOf("<html>Sign in to the Wi-Fi</html>", """{"schemaVersion":1,"shelves":[]}""").forEach {
            served[URL] = it to null
            lineups.refreshIfStale()
        }
        onRequest = { error("no network") }
        lineups.refreshIfStale()

        assertEquals(5, requests.size)
        assertEquals(listOf("one"), ids())
    }

    @Test
    fun a_later_format_keeps_the_last_copy_and_its_etag_and_counts_as_a_check() = runTest {
        served[URL] = file("one") to "\"v1\""
        lineups.refreshIfStale()
        clock.advanceBy(7 * HOUR)
        served[URL] = file("two", version = 2) to "\"v2\""
        lineups.refreshIfStale()
        lineups.refreshIfStale()

        assertEquals(2, requests.size)
        assertEquals(listOf("one"), ids())
        assertEquals("\"v1\"", database.lineupCacheQueries.selectByUrl(URL).awaitAsOneOrNull()?.etag)
    }

    @Test
    fun a_set_is_fetched_beside_the_lineup_and_dropped_with_the_shelf_that_named_it() = runTest {
        served[URL] = file("set", source = """{"kind":"titles","setRef":"sets/x.json"}""") to null
        served[SET_URL] = """{"schemaVersion":1,"items":[{"mediaType":"movie","tmdbId":7}]}""" to null
        lineups.refreshIfStale()
        assertEquals(listOf("set"), ids())

        clock.advanceBy(7 * HOUR)
        served[URL] = file("one") to null
        lineups.refreshIfStale()
        assertNull(database.lineupCacheQueries.selectByUrl(SET_URL).awaitAsOneOrNull())
    }

    @Test
    fun a_set_that_did_not_arrive_leaves_its_shelf_out_and_is_asked_for_again() = runTest {
        val withSet = file("set", source = """{"kind":"titles","setRef":"sets/x.json"}""")
        served[URL] = withSet.replace("}]}", """},{"id":"one","category":"editorial","title":{"en":"A"},"source":{"kind":"tmdbList","id":1}}]}""") to null
        lineups.refreshIfStale()
        assertEquals(listOf("one"), ids())

        served[SET_URL] = """{"schemaVersion":1,"items":[{"mediaType":"movie","tmdbId":7}]}""" to null
        lineups.refreshIfStale()
        assertEquals(listOf("set", "one"), ids())
    }

    @Test
    fun turned_off_it_asks_nothing_and_ignores_the_stored_copy() = runTest {
        served[URL] = file("one") to null
        lineups.refreshIfStale()
        config.url = null
        clock.advanceBy(7 * HOUR)
        lineups.refreshIfStale()

        assertEquals(1, requests.size)
        assertEquals(BuiltinShelf.entries.size, ids().size)
    }

    @Test
    fun an_answer_that_lands_after_delete_all_data_is_not_stored() = runTest {
        served[URL] = file("one") to null
        onRequest = { erasures.erase { database.lineupCacheQueries.deleteAll() } }

        lineups.refreshIfStale()

        assertNull(database.lineupCacheQueries.selectByUrl(URL).awaitAsOneOrNull())
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val URL = "https://example.org/lineup/v1.json"
        const val SET_URL = "https://example.org/lineup/sets/x.json"
    }
}
