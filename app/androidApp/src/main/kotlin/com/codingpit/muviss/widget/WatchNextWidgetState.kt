package com.codingpit.muviss.widget

import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.models.EpisodeId
import kotlin.math.ceil

/** How many rows fit whole, decided from the widget's measured height and the font scale. */
enum class WidgetSize(val rows: Int) {
    ONE(1),
    TWO(2),
    THREE(3),
    FOUR(4),
    FIVE(5),
    ;

    companion object {
        /**
         * Android reports a widget's size in dp, not in cells. A count is chosen only when that many rows,
         * the gaps between them and the padding fit, so no row is cut off (#1718). Never more than five:
         * a home screen full of one app's episodes stops being glanceable.
         */
        fun forHeightDp(heightDp: Int, fontScale: Float = 1f): WidgetSize {
            val row = rowHeightDp(fontScale)
            val fit = (heightDp - 2 * WIDGET_PADDING_DP + ROW_GAP_DP) / (row + ROW_GAP_DP)
            return entries.lastOrNull { it.rows <= fit } ?: ONE
        }
    }
}

internal const val WIDGET_PADDING_DP = 12
internal const val ROW_GAP_DP = 8

/**
 * A row is its 48 dp button and 4 dp above and below, until the two lines of text (34 dp at scale 1, measured)
 * outgrow the button.
 */
private fun rowHeightDp(fontScale: Float): Int = maxOf(MIN_ROW_HEIGHT_DP, ceil(TEXT_HEIGHT_DP * fontScale).toInt() + 2 * ROW_PADDING_DP)

private const val MIN_ROW_HEIGHT_DP = 56
private const val TEXT_HEIGHT_DP = 34
private const val ROW_PADDING_DP = 4

/** The outer padding, shrunk when the widget is too short to hold it around one row. */
internal fun widgetVerticalPaddingDp(heightDp: Int, fontScale: Float = 1f): Int = ((heightDp - rowHeightDp(fontScale)) / 2).coerceIn(0, WIDGET_PADDING_DP)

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
 */
fun watchNextWidgetUi(
    items: List<WatchNextItem>,
    size: WidgetSize,
    justTicked: EpisodeId? = null,
    justTickedTitle: String? = null,
): WatchNextWidgetUi {
    val retained = retainedTickRow(items, justTicked, justTickedTitle)
    if (items.isEmpty() && retained == null) return WatchNextWidgetUi.Empty.NOTHING_IN_PROGRESS

    val shownItems = items.take(size.rows - (if (retained != null) 1 else 0))
    val itemRows = shownItems.map { item -> item.toRow(justTicked) }

    // Every shown title unnamed AND without a loaded catalog means the catalog has not arrived. A loaded catalog
    // with no next episode is a title whose only unseen episodes are specials; WatchNextUseCase drops that one,
    // so it never reaches here as a row that would read as "open the app".
    val catalogMissing = retained == null && shownItems.zip(itemRows).all { (item, row) ->
        row.episodeLabel == null && row.undoable == null && !item.catalogLoaded
    }
    if (catalogMissing) {
        return WatchNextWidgetUi.Empty.NO_CATALOG_YET
    }
    return WatchNextWidgetUi.Rows(listOfNotNull(retained) + itemRows)
}

/**
 * The just-ticked title's row, kept by the widget once the tick has taken it out of the shared list. Null while
 * the list still has the title (its own row carries the Undo) or when the marker has no title to show.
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
    )
}

/** "S2 · E5": the one spelling of an episode label the widget uses. */
private fun seasonEpisodeLabel(episode: EpisodeId): String = "S${episode.seasonNumber} · E${episode.episodeNumber}"
