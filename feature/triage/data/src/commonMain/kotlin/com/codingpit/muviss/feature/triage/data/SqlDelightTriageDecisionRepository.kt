package com.codingpit.muviss.feature.triage.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.stampAfter
import com.codingpit.muviss.core.database.TriageDecisionQueries
import com.codingpit.muviss.feature.triage.api.TriageVerdict
import com.codingpit.muviss.feature.triage.domain.TriageDecision
import com.codingpit.muviss.feature.triage.domain.TriageDecisionRepository
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.codingpit.muviss.core.database.TriageDecision as TriageDecisionRow

/**
 * SQLDelight-backed decision log over `TriageDecision.sq`.
 *
 * Every write stamps `updatedAtEpochMs` and sets `isDirty`, the change-log
 * discipline ADR 0002 put on every user-owned table; `restore` soft-deletes
 * rather than deleting so the tombstone reaches other devices.
 *
 * A row whose stored `verdict` string is unrecognised — written by a newer
 * build, or pulled from one — is dropped from reads rather than crashing.
 * It still counts as decided (`observeDecidedIds` reads ids straight from
 * SQL), which is the conservative choice: an unreadable decision should keep
 * a title out of the deck, not put it back in.
 */
class SqlDelightTriageDecisionRepository(
    private val queries: TriageDecisionQueries,
    private val dispatchers: AppDispatchers,
    private val clock: AppClock,
) : TriageDecisionRepository {

    override fun observeByVerdict(verdict: TriageVerdict): Flow<List<TriageDecision>> = queries.selectByVerdict(verdict.name)
        .asFlow()
        .mapToList(dispatchers.io)
        .map { rows -> rows.mapNotNull { it.toDomain() } }

    override fun observeDecidedIds(): Flow<Set<MediaId>> = queries.selectDecidedIds()
        .asFlow()
        .mapToList(dispatchers.io)
        .map { ids -> ids.mapNotNullTo(mutableSetOf()) { it.toMediaIdOrNull() } }

    override fun observeDecision(mediaId: MediaId): Flow<TriageDecision?> = queries.selectById(mediaId.toString())
        .asFlow()
        .mapToOneOrNull(dispatchers.io)
        .map { row -> row?.takeUnless { it.deleted }?.toDomain() }

    override suspend fun record(decision: TriageDecision) = withContext(dispatchers.io) {
        // Read tombstones included: deciding again after a restore edits that row.
        val held = queries.selectById(decision.mediaId.toString()).awaitAsOneOrNull()
        queries.upsert(
            mediaId = decision.mediaId.toString(),
            mediaType = decision.mediaId.type.wireName,
            verdict = decision.verdict.name,
            title = decision.title,
            posterUrl = decision.posterUrl,
            decidedAtEpochMs = decision.decidedAtEpochMs,
            resolved = decision.resolved,
            updatedAtEpochMs = clock.stampAfter(held?.updatedAtEpochMs),
            isDirty = true,
            // Re-triaging a restored title revives its row rather than
            // leaving a tombstone that would hide the new decision.
            deleted = false,
            createdEntry = decision.createdEntry,
            entryAddedAtEpochMs = decision.entryAddedAtEpochMs,
            // The column keeps its name (32.sqm); what it holds is now play ids, see toPlayIds.
            tickedEpisodeIds = decision.tickedPlayIds.joinToString(separator = TICKED_SEPARATOR),
        )
        Unit
    }

    override suspend fun markResolved(mediaId: MediaId, resolved: Boolean) = withContext(dispatchers.io) {
        queries.markResolved(resolved = resolved, now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun restore(mediaId: MediaId) = withContext(dispatchers.io) {
        queries.softDelete(now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun unresolved(): List<TriageDecision> = withContext(dispatchers.io) {
        queries.selectUnresolved().awaitAsList().mapNotNull { it.toDomain() }
    }

    private fun TriageDecisionRow.toDomain(): TriageDecision? {
        val id = mediaId.toMediaIdOrNull() ?: return null
        val parsed = TriageVerdict.fromStored(verdict) ?: return null
        return TriageDecision(
            mediaId = id,
            verdict = parsed,
            title = title,
            posterUrl = posterUrl,
            decidedAtEpochMs = decidedAtEpochMs,
            resolved = resolved,
            createdEntry = createdEntry,
            entryAddedAtEpochMs = entryAddedAtEpochMs,
            tickedPlayIds = tickedEpisodeIds.toPlayIds(),
        )
    }

    private fun String.toMediaIdOrNull(): MediaId? = runCatching { MediaId.parse(this) }.getOrNull()

    // A play id is `EpisodeId@watchedAtEpochMs` and never contains a comma. A piece without the '@' is a legacy bare
    // episode id, written by a build before viewing ids. It is dropped here rather than kept: undo would find no
    // viewing for it and do nothing, but the list should hold only what a verdict actually wrote.
    private fun String.toPlayIds(): List<String> = if (isEmpty()) {
        emptyList()
    } else {
        split(TICKED_SEPARATOR).filter { it.contains(PLAY_ID_MARK) }
    }

    private companion object {
        const val TICKED_SEPARATOR = ","
        const val PLAY_ID_MARK = '@'
    }
}
