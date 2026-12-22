package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.FilmSeries
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The searches behind chips (EPIC 55). The rows are cut down from live answers of 2026-12-22. */
class TmdbEntitySearchTest {

    private fun fixture(results: String) = ProviderFixture(handler = { respondJson("""{"page":1,"results":[$results],"total_pages":1}""") })

    @Test
    fun people_come_without_adults_or_nameless_rows() = runTest {
        val f = fixture(
            """{"adult":false,"id":45400,"known_for_department":"Acting","name":"Greta Gerwig","profile_path":"/g.jpg","known_for":[{"id":1,"media_type":"movie"}]},
               {"adult":true,"id":2,"name":"Someone"},{"adult":false,"id":3,"name":""}""",
        )

        val found = f.provider.searchPeople("greta gerwig")

        assertEquals(listOf(PersonSummary(PersonId.tmdb("45400"), "Greta Gerwig", TmdbMapper.imageUrl("/g.jpg"))), found)
        val url = f.requests.single().url
        assertEquals("/3/search/person", url.encodedPath)
        assertEquals("greta gerwig" to "false", url.parameters["query"] to url.parameters["include_adult"])
    }

    @Test
    fun keywords_carry_their_id_and_name() = runTest {
        val f = fixture("""{"id":4379,"name":"time travel"}""")

        assertEquals(listOf(Keyword(4379, "time travel")), f.provider.searchKeywords("time travel"))
        assertEquals("/3/search/keyword", f.requests.single().url.encodedPath)
    }

    @Test
    fun film_series_come_from_collection_search() = runTest {
        val f = fixture("""{"adult":false,"id":8091,"name":"Alien Collection","poster_path":"/a.jpg"},{"adult":false,"id":9,"name":"Alien Sharks","poster_path":null}""")

        assertEquals(listOf(FilmSeries(8091, "Alien Collection", TmdbMapper.imageUrl("/a.jpg")), FilmSeries(9, "Alien Sharks")), f.provider.searchFilmSeries("alien"))
        assertEquals("/3/search/collection", f.requests.single().url.encodedPath)
    }

    @Test
    fun companies_of_one_name_are_told_apart_by_country() = runTest {
        val f = fixture("""{"id":293354,"name":"A24","origin_country":"GB"},{"id":41077,"name":"A24","origin_country":"US"},{"id":279130,"name":"A25","origin_country":""}""")

        assertEquals(listOf(Company(293354, "A24", "GB"), Company(41077, "A24", "US"), Company(279130, "A25")), f.provider.searchCompanies("a24"))
        assertEquals("/3/search/company", f.requests.single().url.encodedPath)
    }

    @Test
    fun the_same_text_again_is_answered_from_memory() = runTest {
        val f = ProviderFixture { respondJson(EMPTY_PAGE) { append(HttpHeaders.CacheControl, "public, max-age=3600") } }

        repeat(2) { f.provider.searchKeywords("noir") }

        assertEquals(1, f.requests.size)
    }
}
