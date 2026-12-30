package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MetadataError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fixtures follow TMDB's documented `/movie/{id}` and `/tv/{id}` shapes, not a live capture. */
class TmdbSummaryTest {

    private val movieJson = """{"id":603,"title":"The Matrix","release_date":"1999-03-31","poster_path":"/m.jpg",
        "backdrop_path":"/b.jpg","overview":"A hacker learns the truth.","vote_average":8.2,
        "genres":[{"id":28,"name":"Action"},{"id":878,"name":"Science Fiction"}],
        "runtime":136,"status":"Released",
        "credits":{"cast":[{"id":1,"name":"Someone","character":"Neo","order":0}],"crew":[]},
        "external_ids":{"imdb_id":"tt0133093"}}"""

    private val showJson = """{"id":1399,"name":"Show","first_air_date":"2011-04-17","poster_path":"/s.jpg",
        "overview":"Seven kingdoms.","vote_average":8.4,"status":"Ended",
        "genres":[{"id":10765,"name":"Sci-Fi & Fantasy"}],
        "number_of_seasons":8,"seasons":[{"season_number":1,"name":"Season 1","episode_count":10}],
        "aggregate_credits":{"cast":[],"crew":[]},"external_ids":{"imdb_id":"tt0944947"}}"""

    @Test
    fun a_movie_summary_is_one_bare_request_with_no_appended_items() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(movieJson) })

        fixture.provider.summary(MediaId.tmdbMovie("603"))

        assertEquals(1, fixture.requests.size)
        val url = fixture.requests.single().url
        assertEquals("/3/movie/603", url.encodedPath)
        assertNull(url.parameters["append_to_response"])
    }

    @Test
    fun a_tv_summary_is_one_bare_request_and_never_asks_for_seasons() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(showJson) })

        fixture.provider.summary(MediaId.tmdbTv("1399"))

        assertEquals(1, fixture.requests.size)
        val url = fixture.requests.single().url
        assertEquals("/3/tv/1399", url.encodedPath)
        assertNull(url.parameters["append_to_response"])
    }

    @Test
    fun a_movie_summary_carries_the_card_and_its_genres_but_no_credits() = runTest {
        val summary = ProviderFixture(handler = { respondJson(movieJson) }).provider.summary(MediaId.tmdbMovie("603"))

        assertEquals(MediaId.tmdbMovie("603"), summary.id)
        assertEquals("The Matrix", summary.title)
        assertEquals(1999, summary.year)
        assertTrue(summary.posterUrl!!.endsWith("/m.jpg"))
        assertEquals("A hacker learns the truth.", summary.overview)
        assertEquals(listOf("28", "878"), summary.genreIds)
    }

    @Test
    fun a_tv_summary_takes_the_show_name_and_first_air_year() = runTest {
        val summary = ProviderFixture(handler = { respondJson(showJson) }).provider.summary(MediaId.tmdbTv("1399"))

        assertEquals("Show", summary.title)
        assertEquals(2011, summary.year)
        assertEquals("Seven kingdoms.", summary.overview)
        assertEquals(listOf("10765"), summary.genreIds)
    }

    @Test
    fun a_summary_request_is_served_from_the_cache_within_the_servers_max_age() = runTest {
        val fixture = ProviderFixture {
            respondJson(movieJson) { append(HttpHeaders.CacheControl, "public, max-age=3600") }
        }

        val first = fixture.provider.summary(MediaId.tmdbMovie("603"))
        val second = fixture.provider.summary(MediaId.tmdbMovie("603"))

        assertEquals(first, second)
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun a_missing_title_is_NotFound_and_not_retried() = runTest {
        val fixture = ProviderFixture { respondJson("""{"status_code":34}""", HttpStatusCode.NotFound) }

        val error = assertFailsWith<MetadataError.NotFound> { fixture.provider.summary(MediaId.tmdbMovie("1")) }

        assertEquals(1, fixture.requests.size)
        assertNull(error.cause)
    }

    @Test
    fun a_failure_is_only_ever_a_MetadataError() = runTest {
        val fixture = ProviderFixture { respondJson("{}", HttpStatusCode.Unauthorized) }

        assertFailsWith<MetadataError.Unauthorized> { fixture.provider.summary(MediaId.tmdbTv("1399")) }
    }
}
