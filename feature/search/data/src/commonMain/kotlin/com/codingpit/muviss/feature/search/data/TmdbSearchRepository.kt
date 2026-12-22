package com.codingpit.muviss.feature.search.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.DiscoverSort
import com.codingpit.muviss.core.network.MetadataLocale
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.core.network.TitleChart
import com.codingpit.muviss.feature.search.domain.ChipFilters
import com.codingpit.muviss.feature.search.domain.FoundEntities
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.feature.search.domain.ShelfFilters
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.TitleImages
import com.codingpit.muviss.models.WatchProviders
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Routes discovery calls to the correct [MetadataProvider] via the registry.
 * Search/trending/discover/genres default to TMDB; detail and watch-provider
 * lookups route by the id's own source, so a future provider works with no
 * change here. [locale] supplies the region used for watch-provider lookups
 * (see [MetadataLocale]).
 */
class TmdbSearchRepository(
    private val registry: MetadataProviderRegistry,
    private val dispatchers: AppDispatchers,
    private val locale: MetadataLocale,
) : SearchRepository {

    override suspend fun search(query: String, page: Int): Result<PagedResult<MediaSummary>> = runOnIo { registry.require(SourceId.TMDB).search(query, page) }

    override suspend fun entities(query: String): FoundEntities = withContext(dispatchers.io) {
        val provider = registry.require(SourceId.TMDB)
        coroutineScope {
            val people = async { foundOrNone { provider.searchPeople(query) } }
            val keywords = async { foundOrNone { provider.searchKeywords(query) } }
            val series = async { foundOrNone { provider.searchFilmSeries(query) } }
            val studios = async { foundOrNone { provider.searchCompanies(query) } }
            FoundEntities(people.await(), keywords.await(), series.await(), studios.await())
        }
    }

    private suspend fun <T> foundOrNone(find: suspend () -> List<T>): List<T> = try {
        find()
    } catch (_: MetadataError) {
        emptyList()
    }

    override suspend fun trending(): Result<List<MediaSummary>> = runOnIo { registry.require(SourceId.TMDB).trending() }

    override suspend fun details(id: MediaId): Result<MediaDetails> = runOnIo { registry.forId(id).details(id) }

    override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean): Result<PagedResult<MediaSummary>> = runOnIo { registry.require(SourceId.TMDB).discover(type, page, genreId, excludedGenreIds, fresh) }

    override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>): Result<PagedResult<MediaSummary>> = runOnIo {
        // The same filter Next Pick's "only my services" sends (DiscoverSource): provider ids need the region.
        registry.require(SourceId.TMDB).discoverFiltered(
            type,
            page,
            DiscoverFilters(excludedGenreIds = excludedGenreIds, watchProviderIds = services, watchRegion = locale.region),
        )
    }

    override suspend fun discoverByChips(type: MediaType, page: Int, filters: ChipFilters): Result<PagedResult<MediaSummary>> = runOnIo {
        registry.require(SourceId.TMDB).discoverFiltered(
            type,
            page,
            DiscoverFilters(
                genreIds = filters.genreIds,
                excludedGenreIds = filters.excludedGenreIds,
                allKeywordIds = filters.keywordIds,
                personIds = filters.personIds,
                companyIds = filters.studioIds,
                originalLanguage = filters.originalLanguage,
                releasedOnOrAfterEpochDay = filters.releasedOnOrAfterEpochDay,
                releasedOnOrBeforeEpochDay = filters.releasedOnOrBeforeEpochDay,
                watchProviderIds = filters.services,
                watchRegion = locale.region,
                minRating = filters.minRating,
                minVoteCount = filters.minVoteCount,
            ),
        )
    }

    override suspend fun shelf(source: ShelfSource, page: Int): Result<PagedResult<MediaSummary>> = runOnIo {
        val provider = registry.require(SourceId.TMDB)
        when (source) {
            is ShelfSource.Titles -> titles(provider, source.ids, page)
            is ShelfSource.Discover -> provider.discoverFresh(source.type, page, source.filters.toDiscoverFilters(locale.region))
            is ShelfSource.Chart -> provider.chart(TitleChart.valueOf(source.chart.name), source.type, page, locale.region)
            is ShelfSource.TmdbCollection -> PagedResult(provider.collection(source.id), page = 1, totalPages = 1)
            is ShelfSource.TmdbList -> provider.list(source.id, page)
            is ShelfSource.Person, is ShelfSource.Builtin -> error("Not a source of titles on its own")
        }
    }

    /**
     * One summary per title, [TITLES_PER_PAGE] at a time. A title TMDB has deleted is left out; any other failure fails
     * the page, so a page missing half its titles is never stored as if it were whole.
     */
    private suspend fun titles(provider: MetadataProvider, ids: List<MediaId>, page: Int): PagedResult<MediaSummary> = coroutineScope {
        val pages = ids.chunked(TITLES_PER_PAGE)
        val summaries = pages.getOrNull(page - 1).orEmpty().map { id ->
            async {
                try {
                    provider.summary(id)
                } catch (_: MetadataError.NotFound) {
                    null
                }
            }
        }
        PagedResult(summaries.awaitAll().filterNotNull(), page = page, totalPages = pages.size)
    }

    private fun ShelfFilters.toDiscoverFilters(region: String) = DiscoverFilters(
        genreIds = genreIds,
        keywordIds = keywordIds,
        companyIds = companyIds,
        networkIds = networkIds,
        originalLanguage = originalLanguage,
        releasedOnOrAfterEpochDay = releasedOnOrAfterEpochDay,
        releasedOnOrBeforeEpochDay = releasedOnOrBeforeEpochDay,
        watchProviderIds = watchProviderIds,
        watchRegion = region,
        minVoteCount = minVoteCount,
        sort = DiscoverSort.valueOf(sort.name),
    )

    override suspend fun genres(type: MediaType, fresh: Boolean): Result<List<Genre>> = runOnIo { registry.require(SourceId.TMDB).genres(type, fresh) }

    override suspend fun watchProviders(id: MediaId): Result<WatchProviders> = runOnIo { registry.forId(id).watchProviders(id, locale.region) }

    override suspend fun recommendations(id: MediaId, page: Int, fresh: Boolean): Result<PagedResult<MediaSummary>> = runOnIo { registry.forId(id).recommendations(id, page, fresh) }

    override suspend fun similar(id: MediaId, page: Int, fresh: Boolean): Result<PagedResult<MediaSummary>> = runOnIo { registry.forId(id).similar(id, page, fresh) }

    override suspend fun episodeDetails(episodeId: EpisodeId): Result<EpisodeDetails> = runOnIo {
        registry.forId(episodeId.show).episodeDetails(episodeId)
            // Only a provider with no episode endpoint returns null (the
            // interface default); surfacing it as a failure lets the screen
            // show its error state rather than an empty one.
            ?: error("This source has no episode details")
    }

    override suspend fun images(id: MediaId): Result<TitleImages> = runOnIo { registry.forId(id).images(id) }

    override suspend fun episodeImages(episodeId: EpisodeId): Result<TitleImages> = runOnIo { registry.forId(episodeId.show).episodeImages(episodeId) }

    override suspend fun person(id: PersonId): Result<PersonDetails> = runOnIo {
        registry.require(id.source).person(id)
            // Same as episodes: only a provider with no people endpoint returns null.
            ?: error("This source has no person details")
    }

    private suspend fun <T> runOnIo(block: suspend () -> T): Result<T> = withContext(dispatchers.io) { runCatching { block() } }

    private companion object {
        /** As many as a TMDB page holds. Each is a request, and the provider keeps four in flight at most. */
        const val TITLES_PER_PAGE = 20
    }
}
