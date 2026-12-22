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
 * TMDB's live service catalogue for [region], merged across movies and series by id, in TMDB's order (#585).
 *
 * This is the full list, with storefronts and channels in it, and nothing is cut or filtered here (owner decision
 * on #1286, 2026-12-05). The Taste Profile editor and onboarding offer the curated per-region list first
 * (`TasteChoices.servicesFor`) and show this one only behind "More services", so a storefront appears only when
 * the person opens it. A service the person likes is kept by the editor either way.
 *
 * A failure, or a region TMDB lists nothing for, is a failed [Result]: the caller keeps the curated list alone.
 */
class LoadServiceCatalogUseCase(
    private val catalog: WatchProviderCatalog,
) {
    suspend operator fun invoke(region: String): Result<List<TasteItem>> {
        val movies = catalog.providers(MediaType.MOVIE, region)
        val series = catalog.providers(MediaType.TV, region)
        if (movies.isFailure && series.isFailure) {
            return Result.failure(movies.exceptionOrNull() ?: IllegalStateException("no service catalogue"))
        }
        val merged = listOf(movies, series)
            .flatMap { it.getOrNull().orEmpty() }
            .distinctBy { it.id }
            .map { TasteItem(TasteKind.SERVICE, it.id, it.name) }
        return if (merged.isEmpty()) {
            Result.failure(IllegalStateException("no services listed for region"))
        } else {
            Result.success(merged)
        }
    }
}
