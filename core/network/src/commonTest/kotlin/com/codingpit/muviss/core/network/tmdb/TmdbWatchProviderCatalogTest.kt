package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Shaped like TMDB's `/watch/providers/{movie|tv}` (entries deliberately out of priority order). */
private const val CATALOG_JSON = """{"results":[
    {"provider_id":119,"provider_name":"Amazon Prime Video","logo_path":"/p.jpg","display_priority":2},
    {"provider_id":8,"provider_name":"Netflix","logo_path":"/n.jpg","display_priority":1},
    {"provider_id":2241,"provider_name":"Movistar Plus+","logo_path":null,"display_priority":5},
    {"provider_id":2,"provider_name":"Apple TV Store","logo_path":"/a.jpg","display_priority":2}
]}"""

class TmdbWatchProviderCatalogTest {

    @Test
    fun the_catalogue_is_one_request_to_the_media_type_endpoint_with_the_region() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(CATALOG_JSON) })

        fixture.provider.watchProviderCatalog(MediaType.TV, "ES")

        val request = fixture.requests.single()
        assertEquals("/3/watch/providers/tv", request.url.encodedPath)
        assertEquals("ES", request.url.parameters["watch_region"])
    }

    @Test
    fun the_movie_endpoint_is_used_for_movies() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(CATALOG_JSON) })

        fixture.provider.watchProviderCatalog(MediaType.MOVIE, "US")

        assertEquals("/3/watch/providers/movie", fixture.requests.single().url.encodedPath)
    }

    @Test
    fun services_come_back_in_tmdb_display_priority_order_with_logos_and_string_ids() = runTest {
        val list = ProviderFixture(handler = { respondJson(CATALOG_JSON) }).provider.watchProviderCatalog(MediaType.TV, "ES")

        assertEquals(listOf("8", "119", "2", "2241"), list.map { it.id })
        assertEquals("Netflix", list.first().name)
        assertEquals("https://image.tmdb.org/t/p/w92/n.jpg", list.first().logoUrl)
        assertNull(list.last().logoUrl)
    }

    @Test
    fun a_second_call_for_the_same_region_and_type_is_answered_from_memory() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(CATALOG_JSON) })

        val first = fixture.provider.watchProviderCatalog(MediaType.TV, "ES")
        val second = fixture.provider.watchProviderCatalog(MediaType.TV, "ES")

        assertEquals(1, fixture.requests.size)
        assertEquals(first, second)
    }

    @Test
    fun each_region_and_each_media_type_is_cached_separately() = runTest {
        val fixture = ProviderFixture(handler = { respondJson(CATALOG_JSON) })

        fixture.provider.watchProviderCatalog(MediaType.TV, "ES")
        fixture.provider.watchProviderCatalog(MediaType.TV, "US")
        fixture.provider.watchProviderCatalog(MediaType.MOVIE, "ES")

        assertEquals(3, fixture.requests.size)
    }

    @Test
    fun a_failed_fetch_is_not_cached_so_the_next_call_asks_again() = runTest {
        var attempt = 0
        val fixture = ProviderFixture(
            handler = {
                attempt++
                if (attempt == 1) respondJson("""{"status_code":34}""", io.ktor.http.HttpStatusCode.NotFound) else respondJson(CATALOG_JSON)
            },
        )

        assertFailsWith<MetadataError> { fixture.provider.watchProviderCatalog(MediaType.TV, "ES") }
        val list = fixture.provider.watchProviderCatalog(MediaType.TV, "ES")

        assertEquals(2, fixture.requests.size)
        assertEquals(4, list.size)
    }
}
