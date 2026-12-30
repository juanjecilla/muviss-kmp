package com.codingpit.muviss.feature.nextpick.data

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.localEpochDayOf
import com.codingpit.muviss.core.common.localTodayEpochDay
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.nextpick.api.PickCriteria
import com.codingpit.muviss.feature.nextpick.api.PickSource
import com.codingpit.muviss.feature.nextpick.domain.CandidateSource
import com.codingpit.muviss.feature.nextpick.domain.PickCandidate
import com.codingpit.muviss.feature.nextpick.domain.PickCandidates
import com.codingpit.muviss.feature.nextpick.domain.PickContext
import com.codingpit.muviss.feature.nextpick.domain.PickHistory
import com.codingpit.muviss.feature.nextpick.domain.PickHistoryReader
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.flow.first

/**
 * The library's own titles as pick candidates (EPIC 51, ADR 0032). Nothing here reaches the network for
 * the titles themselves, so it answers offline. The engine filters by status and by Muted Genres; this
 * adapter narrows by the format the person asked for, which the engine does not look at, and gives each
 * title its TMDB genre ids (#565): the ids stored on the row, or for a row without them the ids its
 * stored genre names map to (#547), so Muted Genres and mood matching reach library titles.
 */
internal class CollectionBacklogCandidates(
    private val collection: () -> CollectionApi,
    private val genreIds: LibraryGenreIds,
    private val clock: AppClock,
) : PickCandidates {

    override suspend fun gather(criteria: PickCriteria, context: PickContext): List<PickCandidate> {
        if (criteria.source == PickSource.SOMETHING_NEW) return emptyList()
        val summaries = collection().observeSummaries().first()
            .filter { criteria.type == null || it.mediaId.type == criteria.type }
        val ids = summaries.genreIdsByTitle(genreIds, context.online)
        return summaries.map { it.toCandidate(ids.getValue(it.mediaId)) }
    }

    private fun CollectionSummary.toCandidate(ids: List<String>): PickCandidate = PickCandidate(
        summary = MediaSummary(
            id = mediaId,
            title = title,
            posterUrl = posterUrl,
            genreIds = ids,
        ),
        source = CandidateSource.BACKLOG,
        libraryStatus = status,
        runtimeMinutes = runtimeMinutes,
        favorite = favorite,
        userRating = rating,
        addedOnEpochDay = addedAtEpochMs.takeIf { it > 0 }?.let { clock.localEpochDayOf(it) },
    )
}

/**
 * The library's own history as the ranker reads it: the day, genre affinity, and the anchor's title and genres
 * (#548). A genre's rating is the average of the person's ratings of the library titles that carry it, so it
 * reads only what they rated on purpose (ADR 0032). Genre names map to ids as [CollectionBacklogCandidates]
 * maps them (#547). Everything is read from the library, so no request is made for the anchor.
 */
internal class CollectionHistoryReader(
    private val clock: AppClock,
    private val collection: () -> CollectionApi,
    private val connectivity: ConnectivityMonitor,
    private val genreIds: LibraryGenreIds,
) : PickHistoryReader {

    override suspend fun read(criteria: PickCriteria): PickHistory {
        val online = connectivity.isOnline.first()
        val library = collection().observeSummaries().first()
        val anchor = criteria.anchor?.let { wanted -> library.firstOrNull { it.mediaId == wanted.mediaId } }
        val rated = library.mapNotNull { summary -> summary.rating?.let { summary to it } }
        // Only the titles this read looks at: the rated ones and the anchor. Their ids come from the row when stored.
        val ids = (rated.map { it.first } + listOfNotNull(anchor)).distinctBy { it.mediaId }.genreIdsByTitle(genreIds, online)
        val ratingsByGenre = rated
            .flatMap { (summary, rating) ->
                ids.getValue(summary.mediaId).map { id -> id to rating.toDouble() }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, ratings) -> ratings.average() }
        return PickHistory(
            genreRatings = ratingsByGenre,
            anchorGenreIds = anchor?.let { ids.getValue(it.mediaId).toSet() }.orEmpty(),
            anchorTitle = anchor?.title,
            todayEpochDay = clock.localTodayEpochDay(),
        )
    }
}
