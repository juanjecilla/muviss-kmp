package com.codingpit.muviss.core.network

import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.SourceId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A provider written before `summary` existed implements only the four abstract members. It must still
 * compile and answer `summary` from its own `details`, so existing implementations are not broken.
 */
class MetadataProviderSummaryDefaultTest {

    private class DetailsOnlyProvider(private val card: MediaSummary) : MetadataProvider {
        var detailsCalls = 0
        override val source: SourceId = SourceId.TMDB
        override suspend fun search(query: String, page: Int): PagedResult<MediaSummary> = PagedResult(emptyList(), page = page, totalPages = page)
        override suspend fun trending(): List<MediaSummary> = emptyList()
        override suspend fun details(id: MediaId): MediaDetails {
            detailsCalls++
            return MediaDetails(summary = card)
        }
    }

    @Test
    fun summary_defaults_to_the_summary_of_details() = runTest {
        val card = MediaSummary(id = MediaId(SourceId.TMDB, MediaType.MOVIE, "42"), title = "Heat", year = 1995)
        val provider = DetailsOnlyProvider(card)

        assertEquals(card, provider.summary(card.id))
        assertEquals(1, provider.detailsCalls)
    }
}
