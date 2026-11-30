package com.codingpit.muviss.feature.progress.api

import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Season

/** What a tick made on a title's own screen marks seen; see [ProgressApi.tickAddingToLibrary]. */
sealed interface LibraryTick {
    /** [ProgressApi.tickEpisode] with the catalog on screen. */
    data class Single(val episodeId: EpisodeId) : LibraryTick

    /** [ProgressApi.tickMovie]. */
    data object Movie : LibraryTick

    /** [ProgressApi.markSeasonAiredSeen]. */
    data class SeasonAired(val season: Season, val todayEpochDay: Long) : LibraryTick

    /** [ProgressApi.markShowAiredSeen]. */
    data class ShowAired(val seasons: List<Season>, val todayEpochDay: Long) : LibraryTick

    /** [ProgressApi.markPreviousSeen]. */
    data class UpTo(val seasons: List<Season>, val target: EpisodeId) : LibraryTick

    /** [ProgressApi.recordPlay]. */
    data class Rewatch(val episodeId: EpisodeId) : LibraryTick
}

/** [addedEntry]: the tick put the title in the library, so its Undo may take it back. [written]: the episodes it ticked. */
data class LibraryTickResult(val addedEntry: Boolean, val written: List<EpisodeId>)
