@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.MetadataLocale
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.feature.search.domain.ChipFilters
import com.codingpit.muviss.feature.search.domain.FoundEntities
import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.FilmSeries
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import com.codingpit.muviss.models.SourceId
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The lookups beside a typed search (EPIC 55): four requests, and none can take the others down. */
class TmdbSearchEntitiesTest {

    private object Provider : MetadataProvider {
        override val source = SourceId.TMDB
        override suspend fun search(query: String, page: Int): PagedResult<MediaSummary> = error("not used")
        override suspend fun trending(): List<MediaSummary> = error("not used")
        override suspend fun details(id: MediaId): MediaDetails = error("not used")
        override suspend fun summary(id: MediaId): MediaSummary = error("not used")

        var lastFilters: DiscoverFilters? = null

        override suspend fun discoverFiltered(type: MediaType, page: Int, filters: DiscoverFilters): PagedResult<MediaSummary> {
            lastFilters = filters
            return PagedResult(emptyList(), page, page)
        }

        override suspend fun searchPeople(query: String): List<PersonSummary> = throw MetadataError.RateLimited()
        override suspend fun searchKeywords(query: String) = listOf(Keyword(1, query))
        override suspend fun searchFilmSeries(query: String) = listOf(FilmSeries(2, query))
        override suspend fun searchCompanies(query: String) = listOf(Company(3, query))
    }

    private fun TestScope.repository(): TmdbSearchRepository {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dispatchers = object : AppDispatchers {
            override val default = dispatcher
            override val io = dispatcher
        }
        val locale = object : MetadataLocale {
            override val language = "en-US"
            override val region = "ES"
        }
        return TmdbSearchRepository(MetadataProviderRegistry(listOf(Provider)), dispatchers, locale)
    }

    @Test
    fun chips_become_discover_filters_in_the_persons_region() = runTest {
        repository().discoverByChips(
            MediaType.MOVIE,
            page = 2,
            ChipFilters(setOf("18"), setOf("99"), setOf(PersonId.tmdb("1")), setOf(2), setOf(3), "ja", 4, 5, 6, 7, setOf(8)),
        )

        assertEquals(
            DiscoverFilters(
                genreIds = setOf("18"),
                excludedGenreIds = setOf("99"),
                personIds = setOf(PersonId.tmdb("1")),
                allKeywordIds = setOf(2),
                companyIds = setOf(3),
                originalLanguage = "ja",
                releasedOnOrAfterEpochDay = 4,
                releasedOnOrBeforeEpochDay = 5,
                minRating = 6,
                minVoteCount = 7,
                watchProviderIds = setOf(8),
                watchRegion = "ES",
            ),
            Provider.lastFilters,
        )
    }

    @Test
    fun a_lookup_that_fails_leaves_the_others() = runTest {
        assertEquals(
            FoundEntities(keywords = listOf(Keyword(1, "alien")), series = listOf(FilmSeries(2, "alien")), studios = listOf(Company(3, "alien"))),
            repository().entities("alien"),
        )
    }
}
