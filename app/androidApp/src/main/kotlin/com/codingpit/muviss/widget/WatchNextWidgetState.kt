package com.codingpit.muviss.widget

import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.feature.progress.api.withSpecialsLeft
import com.codingpit.muviss.models.EpisodeId

/** How many rows fit, decided from the widget's measured height. */
enum class WidgetSize(val rows: Int) {
    SMALL(1),
    MEDIUM(3),
    LARGE(5),
    ;

    companion object {
        /**
         * Android reports a widget's size in dp, not in cells. These bounds
         * are the standard 1x1 / 2x2 / 4x4-ish heights on a default launcher
         * grid; anything taller than [LARGE] still shows five rows, because a
         * home screen full of one app's episodes stops being glanceable.
         */
        fun forHeightDp(heightDp: Int): WidgetSize = when {
            heightDp < MEDIUM_MIN_HEIGHT_DP -> SMALL
            heightDp < LARGE_MIN_HEIGHT_DP -> MEDIUM
            else -> LARGE
        }

        private const val MEDIUM_MIN_HEIGHT_DP = 128
        private const val LARGE_MIN_HEIGHT_DP = 220
    }
}

/** One rendered line of the widget. */
data class WidgetRow(
    val mediaId: String,
    val title: String,
    val posterUrl: String?,
    /** "S2 · E5" for a show, null when no episode can be named. */
    val episodeLabel: String?,
    val episodeName: String?,
    val progress: Float?,
    /** The episode a tick would write, or null when the row has nothing to tick. */
    val tickable: EpisodeId?,
    /** Set on the one row that was just ticked: it shows "Undo" instead of a tick button. */
    val undoable: EpisodeId?,
    /** "S1 · E3" for the episode just ticked, so the confirmation names what was marked. Null unless [undoable]. */
    val tickedLabel: String?,
    /** Only aired specials are left (#842): no episode to name or tick, and the row opens the title's Detail. */
    val specialsLeft: Boolean = false,
)

/** Everything the widget can be showing. */
sealed interface WatchNextWidgetUi {

    /** Rows to render, already truncated to the widget's height. */
    data class Rows(val rows: List<WidgetRow>) : WatchNextWidgetUi

    /**
     * Nothing to show, with the reason — the two empties are genuinely
     * different situations and telling them apart is the difference between
     * a widget that looks broken and one that tells you what to do. Each one
     * also names where tapping it goes, see [EmptyAction].
     */
    enum class Empty(val action: EmptyAction) : WatchNextWidgetUi {
        /**
         * No show is in progress. Starting one is the Pick Session's job (EPIC 51), so the
         * empty state is the way into it rather than a dead end.
         */
        NOTHING_IN_PROGRESS(EmptyAction.OPEN_NEXT_PICK),

        /**
         * Titles are in progress but no episode can be named for any of them,
         * which after an upgrade means the catalog table is still empty (ADR
         * 0013 ships no backfill). Opening the app once fills it.
         */
        NO_CATALOG_YET(EmptyAction.OPEN_APP),
    }
}

/** Where tapping an empty widget goes. */
enum class EmptyAction {
    /** The Pick Session, through `muviss://next-pick` (`MuvissDeepLinks`). */
    OPEN_NEXT_PICK,

    /** The app's start screen, as tapping any part of the widget always has. */
    OPEN_APP,
}

/**
 * Turns the shared watch-next answer into what this widget draws.
 *
 * Pure, and separate from the Glance composable on purpose: Glance renders
 * through the app-widget host rather than through Skiko, so `runComposeUiTest`
 * cannot see it and the composition itself is not testable here. Every
 * decision worth asserting — how many rows, which empty state, which row
 * offers Undo, what a row with no catalog does — lives in this function
 * instead, where a plain unit test reaches it.
 *
 * [justTicked] and [justTickedTitle] are the widget's own Undo marker (#888).
 * A tick can remove its title from Watch Next (it completes the title, or it
 * was the last regular episode and only an aired special is left), so the
 * shared list no longer has a row to hang Undo on. The widget keeps that
 * title's row for itself until the marker clears: it is put back at the top,
 * labelled with the episode it marked. [WatchNextUseCase] is unchanged.
 *
 * A title whose only unseen aired episodes are specials stays in the list as a
 * "specials left" row (#842), so it is shown rather than dropped.
 */
fun watchNextWidgetUi(
    rawItems: List<WatchNextItem>,
    size: WidgetSize,
    justTicked: EpisodeId? = null,
    justTickedTitle: String? = null,
    showSpecialsLeft: Boolean = true,
): WatchNextWidgetUi {
    val items = rawItems.withSpecialsLeft(showSpecialsLeft)
    // Checked against the shared list, before the Off filter: a title the setting hides is still there, and its row
    // is hidden on purpose. Undo must not bring it back.
    val retained = retainedTickRow(rawItems, justTicked, justTickedTitle)
    if (items.isEmpty() && retained == null) return WatchNextWidgetUi.Empty.NOTHING_IN_PROGRESS

    val shownItems = promoteMarked(items, justTicked, size.rows - (if (retained != null) 1 else 0))
    val itemRows = shownItems.map { item -> item.toRow(justTicked) }

    // Every shown title unnamed AND without a loaded catalog means the catalog has not arrived. A loaded catalog
    // with no next episode is either caught up or a title whose only unseen episodes are specials (#842); neither
    // reads as "open the app", because the catalog is loaded.
    val catalogMissing = retained == null && shownItems.zip(itemRows).all { (item, row) ->
        row.episodeLabel == null && row.undoable == null && !item.catalogLoaded
    }
    if (catalogMissing) {
        return WatchNextWidgetUi.Empty.NO_CATALOG_YET
    }
    return WatchNextWidgetUi.Rows(listOfNotNull(retained) + itemRows)
}

/**
 * The first [limit] items, with the just-ticked title moved to the front when it would otherwise fall past the
 * limit. A title still in the shared list carries its own Undo row, so the truncation must not be allowed to drop
 * it (the marker outlives the tick until the widget's own Undo or the next write clears it). Order is unchanged
 * when the marked row is already visible.
 */
private fun promoteMarked(items: List<WatchNextItem>, justTicked: EpisodeId?, limit: Int): List<WatchNextItem> {
    if (justTicked == null) return items.take(limit)
    val index = items.indexOfFirst { it.mediaId == justTicked.show }
    if (index < 0 || index < limit) return items.take(limit)
    return (listOf(items[index]) + items.filterIndexed { i, _ -> i != index }).take(limit)
}

/**
 * The just-ticked title's row, kept by the widget once the tick has taken it out of the shared list. Null while
 * the list still has the title (its own row carries the Undo) or when the marker has no title to show. [items] is the
 * shared list, not the filtered one: a title hidden by the setting is still in it.
 */
private fun retainedTickRow(items: List<WatchNextItem>, justTicked: EpisodeId?, justTickedTitle: String?): WidgetRow? {
    if (justTicked == null || justTickedTitle == null) return null
    if (items.any { it.mediaId == justTicked.show }) return null
    return WidgetRow(
        mediaId = justTicked.show.toString(),
        title = justTickedTitle,
        posterUrl = null,
        episodeLabel = null,
        episodeName = null,
        progress = null,
        tickable = null,
        undoable = justTicked,
        tickedLabel = seasonEpisodeLabel(justTicked),
    )
}

private fun WatchNextItem.toRow(justTicked: EpisodeId?): WidgetRow {
    // The ticked episode is gone from `nextEpisode` the moment the write
    // lands, so the banner is matched against the row's title rather than its
    // episode: it is that show's row that must keep offering Undo.
    val undoable = justTicked?.takeIf { it.show == mediaId }
    return WidgetRow(
        mediaId = mediaId.toString(),
        title = title,
        posterUrl = posterUrl,
        episodeLabel = nextEpisode?.let { "S${it.seasonNumber} · E${it.episodeNumber}" },
        episodeName = nextEpisode?.name,
        progress = progress,
        tickable = nextEpisode?.id,
        undoable = undoable,
        tickedLabel = undoable?.let(::seasonEpisodeLabel),
        specialsLeft = hasOnlySpecialsLeft,
    )
}

/** "S2 · E5": the one spelling of an episode label the widget uses. */
private fun seasonEpisodeLabel(episode: EpisodeId): String = "S${episode.seasonNumber} · E${episode.episodeNumber}"
