package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.TitleChart
import com.codingpit.muviss.core.network.TrendingWindow
import com.codingpit.muviss.models.MediaType
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The endpoints a Lineup shelf draws from (EPIC 54). Shapes follow TMDB's documentation, not a live capture. */
class TmdbShelfSourcesTest {

    @Test
    fun each_chart_has_its_own_path_and_cinemas_take_a_region() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(EMPTY_PAGE) })

        fixture.provider.chart(TitleChart.TRENDING_WEEK, MediaType.MOVIE, page = 2, region = "ES")
        fixture.provider.chart(TitleChart.ON_THE_AIR, MediaType.TV, page = 1, region = "ES")
        fixture.provider.chart(TitleChart.NOW_PLAYING, MediaType.MOVIE, page = 1, region = "ES")

        assertEquals(listOf("/3/trending/movie/week", "/3/tv/on_the_air", "/3/movie/now_playing"), fixture.requests.map { it.url.encodedPath })
        assertEquals("2", fixture.requests.first().url.parameters["page"])
        assertEquals(listOf(null, null, "ES"), fixture.requests.map { it.url.parameters["region"] })
    }

    @Test
    fun a_collection_reads_in_release_order_with_undated_films_last() = runTest {
        val fixture = ProviderFixture(
            handler = { respondJson("""{"id":10,"name":"Saga","parts":[{"id":3,"title":"C","release_date":""},{"id":2,"title":"B","release_date":"1980-05-20"},{"id":1,"title":"A","release_date":"1977-05-25"}]}""") },
        )

        assertEquals(listOf("A", "B", "C"), fixture.provider.collection(10).map { it.title })
        assertEquals("/3/collection/10", fixture.requests.single().url.encodedPath)
    }

    @Test
    fun a_list_mixes_films_and_shows_and_drops_anything_else() = runTest {
        val fixture = ProviderFixture(
            handler = { respondJson("""{"id":"1","items":[{"id":1,"media_type":"movie","title":"A"},{"id":2,"media_type":"tv","name":"B"},{"id":3,"media_type":"person","name":"C"}],"total_pages":4}""") },
        )

        val page = fixture.provider.list(1, page = 2)

        assertEquals(listOf(MediaType.MOVIE, MediaType.TV), page.items.map { it.type })
        assertEquals(2 to 4, page.page to page.totalPages)
        assertEquals("2", fixture.requests.single().url.parameters["page"])
    }

    @Test
    fun trending_people_leave_out_adults_and_the_nameless_and_keep_one_without_a_photo() = runTest {
        val fixture = ProviderFixture(
            handler = { respondJson("""{"page":1,"results":[{"id":1,"name":"A","profile_path":"/a.jpg"},{"id":2,"name":"B","profile_path":null},{"id":3,"name":"C","adult":true},{"id":4,"name":" "}]}""") },
        )

        val people = fixture.provider.trendingPeople(TrendingWindow.DAY)
        fixture.provider.trendingPeople(TrendingWindow.WEEK)

        assertEquals(listOf("1", "2"), people.map { it.id.external })
        assertEquals(true, people[0].profileUrl?.endsWith("/a.jpg"))
        assertNull(people[1].profileUrl)
        assertEquals(listOf("/3/trending/person/day", "/3/trending/person/week"), fixture.requests.map { it.url.encodedPath })
    }

    @Test
    fun keywords_are_any_of() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(EMPTY_PAGE) })

        fixture.provider.discoverFresh(MediaType.MOVIE, page = 1, filters = DiscoverFilters(keywordIds = setOf(207317, 3335)))
        fixture.provider.discoverFresh(MediaType.MOVIE, page = 1, filters = DiscoverFilters())

        assertEquals("207317|3335", fixture.requests.first().url.parameters["with_keywords"])
        assertNull(fixture.requests.last().url.parameters["with_keywords"])
    }

    @Test
    fun a_shelfs_request_is_never_answered_from_memory() = runTest {
        val fixture = ProviderFixture { respondJson(EMPTY_PAGE) { append(HttpHeaders.CacheControl, "public, max-age=3600") } }

        repeat(2) { fixture.provider.discoverFresh(MediaType.MOVIE, page = 1, filters = DiscoverFilters()) }
        repeat(2) { fixture.provider.chart(TitleChart.TOP_RATED, MediaType.TV, page = 1, region = "ES") }

        assertEquals(4, fixture.requests.size)
    }
}
