package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.crash.CrashReporter
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.feature.settings.domain.WatchProviderCatalog
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.withContext

/**
 * The Taste Profile service list from TMDB. A failure is still a failed [Result] (the caller keeps the fixed
 * list), but it is also handed to [report], so repeated outages reach the crash reporter. [CrashReporter] drops
 * the routine ones (offline, source down) itself, so an ordinary connection loss reports nothing.
 */
internal class TmdbWatchProviderCatalog(
    private val registry: MetadataProviderRegistry,
    private val dispatchers: AppDispatchers,
    private val report: (Throwable) -> Unit = { CrashReporter.recordException(it) },
) : WatchProviderCatalog {
    override suspend fun providers(type: MediaType, region: String): Result<List<WatchProvider>> = withContext(dispatchers.io) {
        catchingNonCancellation { registry.require(SourceId.TMDB).watchProviderCatalog(type, region) }
            .onFailure(report)
    }
}
