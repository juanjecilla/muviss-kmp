package com.codingpit.muviss.feature.progress.api

import com.codingpit.muviss.models.MediaDetails

/**
 * [details] with each season its source could not serve ([MediaDetails.unavailableSeasons]) filled from the stored
 * catalog, where it has it (#1781, ADR 0015). The library counts such a season's episodes, so anything that marks a
 * show as seen must see them too, or the show stays Watching. [MediaDetails.unavailableSeasons] is left as it was.
 * Reads the store only when a season is missing. The episodes keep their air dates, so the aired-only rule still
 * applies to them.
 */
suspend fun ProgressApi.withStoredSeasons(details: MediaDetails): MediaDetails {
    val missing = details.unavailableSeasons - details.seasons.mapTo(HashSet()) { it.number }
    if (missing.isEmpty()) return details
    val stored = storedSeasons(details.id).orEmpty().filter { it.number in missing }
    return if (stored.isEmpty()) details else details.copy(seasons = (details.seasons + stored).sortedBy { it.number })
}
