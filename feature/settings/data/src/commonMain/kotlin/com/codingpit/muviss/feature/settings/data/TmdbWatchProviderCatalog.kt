package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.feature.settings.domain.WatchProviderCatalog
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.withContext

internal class TmdbWatchProviderCatalog(
    private val registry: MetadataProviderRegistry,
    private val dispatchers: AppDispatchers,
) : WatchProviderCatalog {
    override suspend fun providers(type: MediaType, region: String): Result<List<WatchProvider>> = withContext(dispatchers.io) {
        runCatching { registry.require(SourceId.TMDB).watchProviderCatalog(type, region) }
    }
}
