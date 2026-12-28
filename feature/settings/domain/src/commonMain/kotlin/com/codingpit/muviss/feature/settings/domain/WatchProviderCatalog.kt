package com.codingpit.muviss.feature.settings.domain

import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.WatchProvider

/** The streaming services a source lists for one media type in one region. Needs the network (#585). */
interface WatchProviderCatalog {
    suspend fun providers(type: MediaType, region: String): Result<List<WatchProvider>>
}

/**
 * The service choices the Taste Profile editor offers for [region] (#585): the most common services
 * TMDB lists for movies and for series, merged by id. TMDB lists far more (channels, storefronts), so
 * each type is cut to [perType] in TMDB's order; a service a person likes outside that cut is kept by
 * the editor, never dropped here.
 *
 * A failure, or a region TMDB lists nothing for, is a failed [Result]: the caller keeps the fixed list.
 */
class LoadServiceCatalogUseCase(
    private val catalog: WatchProviderCatalog,
    private val perType: Int = SERVICES_PER_TYPE,
) {
    suspend operator fun invoke(region: String): Result<List<TasteItem>> {
        val movies = catalog.providers(MediaType.MOVIE, region)
        val series = catalog.providers(MediaType.TV, region)
        if (movies.isFailure && series.isFailure) {
            return Result.failure(movies.exceptionOrNull() ?: IllegalStateException("no service catalogue"))
        }
        val merged = listOf(movies, series)
            .flatMap { it.getOrNull()?.filterNot { provider -> provider.id in TRANSACTIONAL_STOREFRONTS }?.take(perType).orEmpty() }
            .distinctBy { it.id }
            .map { TasteItem(TasteKind.SERVICE, it.id, it.name) }
        return if (merged.isEmpty()) {
            Result.failure(IllegalStateException("no services listed for region"))
        } else {
            Result.success(merged)
        }
    }

    companion object {
        /** How many of TMDB's most common services per media type the editor offers. */
        const val SERVICES_PER_TYPE = 40

        /**
         * TMDB provider ids of transactional storefronts: services that only rent or sell titles, never stream them.
         * They are left out of the editor because "only my services" asks discover for `flatrate` availability
         * (`TmdbDiscoverParameters`), so a person who likes one would get no picks from it. Each id is listed by TMDB's
         * `/watch/providers` (checked live against the TMDB catalogue, Dec 2026), named as below. Ids 2 and 10 are listed in
         * both the US and ES catalogues; 3 was seen in the US catalogue only. A region that does not list an id simply
         * never offers it.
         * - 2 "Apple TV Store"
         * - 3 "Google Play Movies"
         * - 10 "Amazon Video"
         *
         * A storefront that is also a subscription under another id (Apple TV 350, Prime Video 9/119, YouTube Premium 188)
         * is not here: those stream titles and stay offered.
         */
        val TRANSACTIONAL_STOREFRONTS: Set<String> = setOf("2", "3", "10")
    }
}
