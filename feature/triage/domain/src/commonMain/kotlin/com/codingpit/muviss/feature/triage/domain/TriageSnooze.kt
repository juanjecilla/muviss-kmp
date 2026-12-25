package com.codingpit.muviss.feature.triage.domain

import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType

/**
 * One postponed decision (EPIC 42, ADR 0023).
 *
 * The absence of a [com.codingpit.muviss.feature.triage.api.TriageVerdict],
 * not one of them: a [TriageDecision] says the user ruled, this says they
 * declined to and when they want to be asked again. A title never holds both
 * — recording a verdict clears any Snooze on it.
 *
 * Carries the whole card ([title]/[year]/[posterUrl]/[overview]) rather than
 * just an id, so the deck can render it offline. When it comes due the card is
 * brought up to date through `MetadataProvider.summary(id)` (#1137, see
 * `DeckLoader.currentCards`); if that lookup fails the stored card is shown.
 *
 * [dueAtEpochDay] is an epoch DAY on the person's **local** calendar
 * (`localTodayEpochDay`), so a title comes back for the whole of its due date
 * rather than at an instant. Rows written before that rule were counted on the
 * UTC day; each is at most one day off, once, and only for a Snooze in flight
 * at the upgrade (#656).
 */
data class TriageSnooze(
    val mediaId: MediaId,
    val title: String,
    val year: Int?,
    val posterUrl: String?,
    val overview: String?,
    val snoozedAtEpochMs: Long,
    val dueAtEpochDay: Long,
) {
    val type: MediaType get() = mediaId.type

    /** Back to the card the deck renders. The snapshot is the whole point of this table. */
    fun toSummary(): MediaSummary = MediaSummary(
        id = mediaId,
        title = title,
        year = year,
        posterUrl = posterUrl,
        overview = overview,
    )

    fun isDueBy(today: Long): Boolean = dueAtEpochDay <= today

    /** This Snooze with its card replaced by [card]; the due date and the time it was snoozed stay as they were. */
    fun withCard(card: MediaSummary): TriageSnooze = copy(title = card.title, year = card.year, posterUrl = card.posterUrl, overview = card.overview)

    companion object {
        fun of(summary: MediaSummary, nowEpochMs: Long, dueAtEpochDay: Long): TriageSnooze = TriageSnooze(
            mediaId = summary.id,
            title = summary.title,
            year = summary.year,
            posterUrl = summary.posterUrl,
            overview = summary.overview,
            snoozedAtEpochMs = nowEpochMs,
            dueAtEpochDay = dueAtEpochDay,
        )
    }
}
