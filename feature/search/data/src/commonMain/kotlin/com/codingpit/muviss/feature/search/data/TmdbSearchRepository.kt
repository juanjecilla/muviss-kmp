package com.codingpit.muviss.feature.search.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.MetadataLocale
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.TitleImages
import com.codingpit.muviss.models.WatchProviders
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

    override suspend fun trending(): Result<List<MediaSummary>> = runOnIo { registry.require(SourceId.TMDB).trending() }

    override suspend fun details(id: MediaId): Result<MediaDetails> = runOnIo { registry.forId(id).details(id) }

    override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean): Result<PagedResult<MediaSummary>> = runOnIo { registry.require(SourceId.TMDB).discover(type, page, genreId, excludedGenreIds, fresh) }

    override suspend fun discoverOnServices(type: MediaType, page: Int, services: Set<Int>, excludedGenreIds: Set<String>, fresh: Boolean, region: String?): Result<PagedResult<MediaSummary>> = runOnIo {
        // No services means no restriction: the TMDB builder would then drop with_watch_providers and return every title.
        if (services.isEmpty()) return@runOnIo PagedResult(items = emptyList(), page = page, totalPages = 0)
        // The same filter Next Pick's "only my services" sends (DiscoverSource): provider ids need the region.
        registry.require(SourceId.TMDB).discoverFiltered(
            type,
            page,
            DiscoverFilters(excludedGenreIds = excludedGenreIds, watchProviderIds = services, watchRegion = region ?: locale.region),
            fresh,
        )
    }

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
}
