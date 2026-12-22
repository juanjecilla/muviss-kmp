@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.data

import app.cash.sqldelight.db.QueryResult
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.DiscoverSort
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.core.network.MutableMetadataLocale
import com.codingpit.muviss.core.network.TitleChart
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.feature.search.domain.ShelfChart
import com.codingpit.muviss.feature.search.domain.ShelfFilters
import com.codingpit.muviss.feature.search.domain.ShelfKey
import com.codingpit.muviss.feature.search.domain.ShelfSort
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.WatchProviders
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** EPIC 54: a shelf's source, turned into provider calls, and its pages, stored. */
class TmdbShelfTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val dispatchers = object : AppDispatchers {
        override val default = dispatcher
        override val io = dispatcher
    }

    private class Provider : MetadataProvider {
        override val source = SourceId.TMDB
        var failing: Map<String, MetadataError> = emptyMap()
        var filters: DiscoverFilters? = null
        var chart: Pair<TitleChart, String>? = null
        override suspend fun summary(id: MediaId): MediaSummary = failing[id.external]?.let { throw it } ?: MediaSummary(id, "Title ${id.external}")
        override suspend fun discoverFresh(type: MediaType, page: Int, filters: DiscoverFilters): PagedResult<MediaSummary> {
            this.filters = filters
            return PagedResult(emptyList(), page = page, totalPages = page)
        }
        override suspend fun chart(chart: TitleChart, type: MediaType, page: Int, region: String): PagedResult<MediaSummary> {
            this.chart = chart to region
            return PagedResult(emptyList(), page = page, totalPages = page)
        }
        override suspend fun search(query: String, page: Int): PagedResult<MediaSummary> = error("unused")
        override suspend fun trending(): List<MediaSummary> = error("unused")
        override suspend fun details(id: MediaId): MediaDetails = error("unused")
        override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean): PagedResult<MediaSummary> = error("unused")
        override suspend fun genres(type: MediaType, fresh: Boolean): List<Genre> = error("unused")
        override suspend fun watchProviders(id: MediaId, region: String): WatchProviders = error("unused")
        override suspend fun recommendations(id: MediaId, page: Int, fresh: Boolean): PagedResult<MediaSummary> = error("unused")
        override suspend fun similar(id: MediaId, page: Int, fresh: Boolean): PagedResult<MediaSummary> = error("unused")
    }

    private val provider = Provider()
    private val locale = MutableMetadataLocale()
    private val repository = TmdbSearchRepository(MetadataProviderRegistry(listOf(provider)), dispatchers, locale)
    private val twentyFive = ShelfSource.Titles((1..25).map { MediaId.tmdbMovie("$it") })

    @Test
    fun named_titles_come_in_order_twenty_to_a_page() = runTest {
        val first = repository.shelf(twentyFive, 1).getOrThrow()
        val second = repository.shelf(twentyFive, 2).getOrThrow()

        assertEquals((1..25).map { "$it" }, (first.items + second.items).map { it.id.external })
        assertEquals(20, first.items.size)
        assertEquals(listOf(true, false), listOf(first.hasMore, second.hasMore))
        assertTrue(repository.shelf(twentyFive, 3).getOrThrow().items.isEmpty())
    }

    @Test
    fun a_deleted_title_is_left_out_but_any_other_failure_fails_the_page() = runTest {
        provider.failing = mapOf("3" to MetadataError.NotFound())
        assertEquals(19, repository.shelf(twentyFive, 1).getOrThrow().items.size)

        provider.failing = mapOf("3" to MetadataError.Offline())
        assertTrue(repository.shelf(twentyFive, 1).isFailure)
    }

    @Test
    fun filters_and_charts_use_the_persons_region() = runTest {
        repository.shelf(ShelfSource.Discover(MediaType.MOVIE, ShelfFilters(keywordIds = setOf(3335), watchProviderIds = setOf(258), companyIds = setOf(3), networkIds = setOf(49), sort = ShelfSort.RATING)), 1)
        repository.shelf(ShelfSource.Chart(ShelfChart.NOW_PLAYING, MediaType.MOVIE), 1)

        assertEquals(DiscoverFilters(keywordIds = setOf(3335), watchProviderIds = setOf(258), companyIds = setOf(3), networkIds = setOf(49), watchRegion = locale.region, sort = DiscoverSort.RATING), provider.filters)
        assertEquals(TitleChart.NOW_PLAYING to locale.region, provider.chart)
    }

    @Test
    fun every_chart_and_sort_has_its_counterpart_in_the_network_layer() {
        assertEquals(ShelfChart.entries.map { it.name }, TitleChart.entries.map { it.name })
        ShelfSort.entries.forEach { DiscoverSort.valueOf(it.name) }
    }

    @Test
    fun a_long_source_is_hashed_into_the_stored_key() = runTest {
        val driver = inMemoryDriver()
        val database = MuvissDatabase(driver)
        val cache = SqlDelightDiscoverCache(database.discoverCacheQueries, database.forYouCacheQueries, locale, dispatchers)
        // As long as the Criterion set's: the Lineup's own text must not become part of a row's key.
        val key = ShelfKey("criterion", "x".repeat(21_000))
        cache.saveShelf(key, 1, PagedResult(emptyList<MediaSummary>(), page = 1, totalPages = 1), fetchedAtEpochMs = 5, "en-US")

        val stored = driver.executeQuery(
            null,
            "SELECT cacheKey FROM discoverCache",
            { cursor ->
                cursor.next()
                QueryResult.Value(cursor.getString(0).orEmpty())
            },
            0,
        ).value
        assertTrue(stored.startsWith("shelf:criterion:") && stored.length < 64, stored.take(100))
        assertNull(cache.shelf(key.copy(source = key.source.dropLast(1) + "y"), 1, "en-US"))
    }

    @Test
    fun a_stored_page_reads_back_by_source_page_and_language_and_old_ones_are_pruned() = runTest {
        val database = inMemoryDatabase()
        val cache = SqlDelightDiscoverCache(database.discoverCacheQueries, database.forYouCacheQueries, locale, dispatchers)
        val key = ShelfKey("classics", "source")
        val page = PagedResult(listOf(MediaSummary(MediaId.tmdbMovie("1"), "One")), page = 1, totalPages = 3)
        cache.saveShelf(key, 1, page, fetchedAtEpochMs = 5, "en-US")
        cache.saveGenres(MediaType.TV, listOf(Genre("18", "Drama")), fetchedAtEpochMs = 5, "en-US")

        assertEquals(page, cache.shelf(key, 1, "en-US")?.value)
        assertNull(cache.shelf(key, 2, "en-US"))
        assertNull(cache.shelf(key, 1, "es-ES"))
        assertNull(cache.shelf(key.copy(source = "edited"), 1, "en-US"))

        cache.pruneShelves(olderThanEpochMs = 5)
        assertNotNull(cache.shelf(key, 1, "en-US"))
        cache.pruneShelves(olderThanEpochMs = 6)
        assertNull(cache.shelf(key, 1, "en-US"))
        assertNotNull(cache.genres(MediaType.TV, "en-US"))
    }
}
