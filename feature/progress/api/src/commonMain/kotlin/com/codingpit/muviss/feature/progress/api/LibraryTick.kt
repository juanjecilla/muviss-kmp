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

    /**
     * No tick: only puts the title in the library, or back in it (the Add button, ADR 0037). It is the same add-or-restore
     * a tick makes, so Add never rebuilds a removed title's row from the details on screen (#1181).
     */
    data object Add : LibraryTick
}

/**
 * [addedEntry]: the tick put the title in the library, either as a new entry or by restoring a removed one, so its Undo
 * may take it back again (a soft delete for a restore, as ADR 0037 says). [written]: the episodes it ticked.
 */
data class LibraryTickResult(val addedEntry: Boolean, val written: List<EpisodeId>)
