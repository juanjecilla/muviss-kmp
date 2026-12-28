package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A TMDB stand-in whose catalogue answer is whatever the test set: a list, a failure, or a cancellation. */
private class CatalogProvider(var answer: () -> List<WatchProvider>) : MetadataProvider {
    override val source: SourceId = SourceId.TMDB
    override suspend fun search(query: String, page: Int): PagedResult<MediaSummary> = PagedResult(emptyList(), page = page, totalPages = page)
    override suspend fun trending(): List<MediaSummary> = emptyList()
    override suspend fun details(id: MediaId): MediaDetails = error("not used")
    override suspend fun watchProviderCatalog(type: MediaType, region: String): List<WatchProvider> = answer()
}

@OptIn(ExperimentalCoroutinesApi::class)
class TmdbWatchProviderCatalogTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }
    private val netflix = WatchProvider(id = "8", name = "Netflix")

    @Test
    fun a_catalogue_answer_is_a_success_and_is_not_reported() = runTest {
        val reported = mutableListOf<Throwable>()
        val provider = CatalogProvider { listOf(netflix) }
        val catalog = TmdbWatchProviderCatalog(MetadataProviderRegistry(listOf(provider)), dispatchers) { reported += it }

        assertEquals(listOf(netflix), catalog.providers(MediaType.MOVIE, "ES").getOrThrow())
        assertTrue(reported.isEmpty())
    }

    @Test
    fun a_failed_catalogue_is_a_failure_and_is_reported_once() = runTest {
        val reported = mutableListOf<Throwable>()
        val provider = CatalogProvider { throw MetadataError.RateLimited() }
        val catalog = TmdbWatchProviderCatalog(MetadataProviderRegistry(listOf(provider)), dispatchers) { reported += it }

        val result = catalog.providers(MediaType.TV, "ES")

        assertTrue(result.isFailure)
        assertEquals(1, reported.size, "an outage must reach the reporter, not only the fixed-list fallback")
        assertTrue(reported.single() is MetadataError.RateLimited)
    }

    @Test
    fun a_cancelled_catalogue_request_stays_cancelled_and_is_not_reported() = runTest {
        val reported = mutableListOf<Throwable>()
        val provider = CatalogProvider { throw CancellationException("left the screen") }
        val catalog = TmdbWatchProviderCatalog(MetadataProviderRegistry(listOf(provider)), dispatchers) { reported += it }

        assertFailsWith<CancellationException> { catalog.providers(MediaType.MOVIE, "ES") }
        assertTrue(reported.isEmpty(), "a cancelled caller is not an outage")
    }
}
