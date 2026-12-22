package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.DiscoverSort
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a Pick Session's filters turn into on the wire (EPIC 51, #399). */
class TmdbDiscoverFiltersTest {
    private fun fixture() = ProviderFixture(handler = { respondJson(EMPTY_PAGE) })

    private suspend fun ask(type: MediaType, filters: DiscoverFilters) = fixture().let { f ->
        f.provider.discoverFiltered(type, page = 1, filters = filters)
        f.requests.single().url.parameters
    }

    @Test
    fun no_filters_is_the_plain_popular_browse() = runTest {
        val params = ask(MediaType.MOVIE, DiscoverFilters())

        assertEquals("popularity.desc", params["sort_by"])
        listOf("with_genres", "without_genres", "with_runtime.gte", "with_original_language", "with_watch_providers", "certification", "vote_count.gte").forEach {
            assertNull(params[it], "$it should not be sent")
        }
    }

    @Test
    fun genres_are_any_of_and_an_included_genre_is_never_also_excluded() = runTest {
        val params = ask(MediaType.MOVIE, DiscoverFilters(genreIds = setOf("35", "16"), excludedGenreIds = setOf("16", "10767")))

        assertEquals("35|16", params["with_genres"])
        assertEquals("10767", params["without_genres"])
    }

    @Test
    fun companies_are_any_of_and_a_network_is_sent_for_shows_only() = runTest {
        assertEquals("3|420", ask(MediaType.MOVIE, DiscoverFilters(companyIds = linkedSetOf(3L, 420L)))["with_companies"])
        assertEquals("49", ask(MediaType.TV, DiscoverFilters(networkIds = setOf(49)))["with_networks"])
        assertNull(ask(MediaType.MOVIE, DiscoverFilters(networkIds = setOf(49)))["with_networks"])
    }

    @Test
    fun people_are_all_of_and_never_sent_for_shows() = runTest {
        val filters = DiscoverFilters(
            personIds = linkedSetOf(PersonId.tmdb("45400"), PersonId.tmdb("1190668")),
            castIds = setOf(PersonId.tmdb("1")),
            crewIds = setOf(PersonId.tmdb("2")),
        )

        val movie = ask(MediaType.MOVIE, filters)
        assertEquals(listOf("45400,1190668", "1", "2"), listOf("with_people", "with_cast", "with_crew").map { movie[it] })

        val tv = ask(MediaType.TV, filters)
        assertEquals(listOf(null, null, null), listOf("with_people", "with_cast", "with_crew").map { tv[it] })
    }

    @Test
    fun required_keywords_are_all_of_and_replace_the_any_of_list() = runTest {
        assertEquals("4379,9951", ask(MediaType.TV, DiscoverFilters(allKeywordIds = linkedSetOf(4379L, 9951L)))["with_keywords"])
        assertEquals("4379", ask(MediaType.TV, DiscoverFilters(keywordIds = setOf(1), allKeywordIds = setOf(4379)))["with_keywords"])
    }

    @Test
    fun a_minimum_rating_goes_with_its_vote_floor() = runTest {
        val params = ask(MediaType.MOVIE, DiscoverFilters(minRating = 7, minVoteCount = 200))

        assertEquals("7" to "200", params["vote_average.gte"] to params["vote_count.gte"])
    }

    @Test
    fun runtime_language_and_votes_are_sent_as_given() = runTest {
        val params = ask(
            MediaType.TV,
            DiscoverFilters(minRuntimeMinutes = 20, maxRuntimeMinutes = 45, originalLanguage = "es", minVoteCount = 100, sort = DiscoverSort.RATING),
        )

        assertEquals("20", params["with_runtime.gte"])
        assertEquals("45", params["with_runtime.lte"])
        assertEquals("es", params["with_original_language"])
        assertEquals("100", params["vote_count.gte"])
        assertEquals("vote_average.desc", params["sort_by"])
    }

    @Test
    fun release_dates_use_the_films_or_the_shows_parameter() = runTest {
        val from = epochDayOfCivil(2020, 1, 5)
        val to = epochDayOfCivil(2024, 12, 31)

        val movie = ask(MediaType.MOVIE, DiscoverFilters(releasedOnOrAfterEpochDay = from, releasedOnOrBeforeEpochDay = to))
        assertEquals("2020-01-05", movie["primary_release_date.gte"])
        assertEquals("2024-12-31", movie["primary_release_date.lte"])
        assertNull(movie["first_air_date.gte"])

        val tv = ask(MediaType.TV, DiscoverFilters(releasedOnOrAfterEpochDay = from))
        assertEquals("2020-01-05", tv["first_air_date.gte"])
        assertNull(tv["primary_release_date.gte"])
    }

    @Test
    fun watch_providers_need_a_region_and_are_dropped_without_one() = runTest {
        val with = ask(MediaType.MOVIE, DiscoverFilters(watchProviderIds = setOf(8, 337), watchRegion = "ES"))
        assertEquals("8|337", with["with_watch_providers"])
        assertEquals("ES", with["watch_region"])
        assertEquals("flatrate", with["with_watch_monetization_types"])

        val without = ask(MediaType.MOVIE, DiscoverFilters(watchProviderIds = setOf(8)))
        assertNull(without["with_watch_providers"])
        assertNull(without["watch_region"])
        assertNull(without["with_watch_monetization_types"])
    }

    @Test
    fun certification_is_a_film_only_filter() = runTest {
        val filters = DiscoverFilters(certificationCountry = "US", certifications = setOf("G", "PG"))

        val movie = ask(MediaType.MOVIE, filters)
        assertEquals("US", movie["certification_country"])
        assertEquals("G|PG", movie["certification"])

        val tv = ask(MediaType.TV, filters)
        assertNull(tv["certification"])
        assertNull(tv["certification_country"])
    }

    @Test
    fun the_old_discover_call_sends_what_it_always_did() = runTest {
        val f = fixture()
        f.provider.discover(MediaType.TV, page = 2, genreId = "10764", excludedGenreIds = setOf("10767"))

        val params = f.requests.single().url.parameters
        assertEquals("10764", params["with_genres"])
        assertEquals("10767", params["without_genres"])
        assertEquals("2", params["page"])
        assertEquals("popularity.desc", params["sort_by"])
    }

    @Test
    fun newest_first_uses_the_films_or_the_shows_date() = runTest {
        assertEquals("primary_release_date.desc", ask(MediaType.MOVIE, DiscoverFilters(sort = DiscoverSort.NEWEST_FIRST))["sort_by"])
        assertEquals("first_air_date.desc", ask(MediaType.TV, DiscoverFilters(sort = DiscoverSort.NEWEST_FIRST))["sort_by"])
    }

    @Test
    fun a_provider_without_filters_keeps_a_genre_when_several_are_chosen() = runTest {
        var asked: String? = null
        val genreOnly = object : MetadataProvider by fixture().provider {
            override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean): PagedResult<MediaSummary> {
                asked = genreId
                return PagedResult(emptyList(), page = page, totalPages = page)
            }

            // Delegation would forward this to TmdbProvider's override; the interface default is what is under test.
            override suspend fun discoverFiltered(type: MediaType, page: Int, filters: DiscoverFilters): PagedResult<MediaSummary> = super<MetadataProvider>.discoverFiltered(type, page, filters)
        }
        genreOnly.discoverFiltered(MediaType.MOVIE, filters = DiscoverFilters(genreIds = linkedSetOf("35", "16")))
        assertEquals("35", asked)
    }
}
