package com.codingpit.muviss.feature.progress.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.laterStamp
import com.codingpit.muviss.core.common.localEpochDayOf
import com.codingpit.muviss.core.common.widget.OpenTransaction
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.common.widget.refreshingAfter
import com.codingpit.muviss.core.database.EpisodePlayQueries
import com.codingpit.muviss.core.database.EpisodeProgressQueries
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.feature.progress.domain.EpisodeProgress
import com.codingpit.muviss.feature.progress.domain.ProgressRepository
import com.codingpit.muviss.feature.progress.domain.snapshotCount
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.codingpit.muviss.core.database.EpisodeProgress as EpisodeProgressRow

/**
 * SQLDelight-backed [ProgressRepository] over `EpisodeProgress.sq` and
 * `EpisodePlay.sq`.
 *
 * Every tick goes through `upsert` (`INSERT OR REPLACE`) rather than the
 * schema's dedicated `setSeen` `UPDATE`, since the very first tick of an
 * episode has no existing row to update — `upsert` handles create-or-update
 * uniformly given the full [EpisodeId] identity a caller always has in hand.
 *
 * `seen` and the play rows are always written together, inside one
 * transaction, and only here (ADR 0011). `seen` remains the stored column —
 * status derivation and the sync change-log key off it, and un-ticking
 * propagates as `seen = 0` — while the play rows carry the history it can't
 * express. Keeping both writes in one place is what stops "seen with no
 * viewings" from ever existing.
 */
class SqlDelightProgressRepository(
    private val queries: EpisodeProgressQueries,
    private val playQueries: EpisodePlayQueries,
    private val dispatchers: AppDispatchers,
    private val clock: AppClock,
    private val widgetRefresher: WidgetRefresher,
) : ProgressRepository {

    override fun observeForMedia(mediaId: MediaId): Flow<List<EpisodeProgress>> = queries.selectForMedia(mediaId.toString())
        .asFlow()
        .mapToList(dispatchers.io)
        .map { rows -> rows.map(::toDomain) }

    override fun observeSeenCount(mediaId: MediaId): Flow<Int> = queries.countSeenForMedia(mediaId.toString())
        .asFlow()
        .mapToOne(dispatchers.io)
        .map { it.toInt() }

    override fun observeSeenActivityEpochDays(): Flow<Set<Long>> = playQueries.selectAllWatchedAt()
        .asFlow()
        .mapToList(dispatchers.io)
        .map { timestamps -> timestamps.map { clock.localEpochDayOf(it) }.toSet() }

    override fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = playQueries.countsForMedia(mediaId.toString())
        .asFlow()
        .mapToList(dispatchers.io)
        .map { rows -> rows.associate { EpisodeId.parse(it.episodeId) to it.playCount.toInt() } }

    override fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>> = playQueries.selectForEpisode(episodeId.toString())
        .asFlow()
        .mapToList(dispatchers.io)
        .map { rows -> rows.map { EpisodePlay(episodeId, it.watchedAtEpochMs) } }

    override fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = playQueries.rewatchCountsByMedia(sinceEpochMs)
        .asFlow()
        .mapToList(dispatchers.io)
        .map { rows -> rows.associate { MediaId.parse(it.mediaId) to it.rewatches.toInt() } }

    override fun observeLastWatchedAt(): Flow<Map<MediaId, Long>> = playQueries.lastWatchedAtByMedia()
        .asFlow()
        .mapToList(dispatchers.io)
        .map { rows -> rows.associate { MediaId.parse(it.mediaId) to it.lastWatchedAt } }

    override fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>> = playQueries.rewatchTimestamps(sinceEpochMs)
        .asFlow()
        .mapToList(dispatchers.io)

    override suspend fun setSeen(episodeId: EpisodeId, seen: Boolean, aired: Set<EpisodeId>?) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction {
            if (seen) recordFirstPlayIfUnseen(episodeId, now) else forget(episodeId, now)
            raiseSnapshots(listOf(episodeId), aired)
        }
    }

    override suspend fun setSeenBulk(episodeIds: List<EpisodeId>, seen: Boolean, aired: Set<EpisodeId>?) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction {
            episodeIds.forEach { episodeId ->
                if (seen) recordFirstPlayIfUnseen(episodeId, now) else forget(episodeId, now)
            }
            raiseSnapshots(episodeIds, aired)
        }
    }

    override suspend fun recordPlay(episodeId: EpisodeId, aired: Set<EpisodeId>?) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction {
            recordViewing(episodeId, watchedAtEpochMs = now, now = now, rewatch = playCountOf(episodeId) > 0L)
            raiseSnapshots(listOf(episodeId), aired)
        }
    }

    override suspend fun recordPlaysForUnseen(episodeIds: List<EpisodeId>, aired: Set<EpisodeId>?): List<EpisodeId> = mutate {
        val now = clock.nowEpochMs()
        val written = mutableListOf<EpisodeId>()
        queries.transaction {
            episodeIds.forEach { episodeId ->
                if (playCountOf(episodeId) == 0L) {
                    recordViewing(episodeId, watchedAtEpochMs = now, now = now)
                    written += episodeId
                }
            }
            raiseSnapshots(episodeIds, aired)
        }
        written
    }

    override suspend fun removeLatestPlay(episodeId: EpisodeId) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction { dropLatestPlay(episodeId, now) }
    }

    override suspend fun removeLatestPlays(episodeIds: List<EpisodeId>) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction {
            episodeIds.forEach { episodeId -> dropLatestPlay(episodeId, now) }
        }
    }

    override suspend fun clearPlays(episodeId: EpisodeId) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction { forget(episodeId, now) }
    }

    override suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long, aired: Set<EpisodeId>?) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction {
            episodeIds.forEach { episodeId ->
                recordFirstPlayIfUnseen(episodeId, now, watchedAtEpochMs)
            }
            raiseSnapshots(episodeIds, aired)
        }
    }

    override suspend fun removePlay(playId: String) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction { dropPlay(playId, now) }
    }

    override suspend fun clearForMedia(mediaId: MediaId) = mutate {
        val now = clock.nowEpochMs()
        queries.transaction {
            playQueries.deleteAllForMedia(updatedAtEpochMs = now, mediaId = mediaId.toString())
            queries.clearForMedia(now = now, mediaId = mediaId.toString())
        }
    }

    /**
     * Raises each written title's library snapshot to the size of the union of [aired] and its seen episodes
     * (ADR 0037, ADR 0038). A union, not the larger of two counts: a seen episode the catalog does not list still
     * counts. Only call it inside the write's transaction, after the write, so the seen ids include it.
     */
    private suspend fun raiseSnapshots(written: List<EpisodeId>, aired: Set<EpisodeId>?) {
        if (aired == null) return
        written.map { it.show }.distinct().forEach { show ->
            val seen = queries.selectForMedia(show.toString()).awaitAsList().filter { it.seen }.map { toDomain(it).episodeId }
            val count = snapshotCount(aired.filter { it.show == show }.toSet() + seen)
            if (count > 0) queries.raiseSnapshotAired(aired = count.toLong(), mediaId = show.toString())
        }
    }

    /**
     * Runs a write off the main thread and then tells the home-screen widgets
     * (EPIC 22).
     *
     * The refresh happens after the transaction has committed, never inside
     * it: a widget reading a half-written database would show the row it was
     * about to stop showing. It also comes after [withContext] returns rather
     * than inside it, so a platform refresher is free to touch the main
     * thread — Glance's `updateAll` and `WidgetCenter` both do.
     */
    private suspend fun <T> mutate(block: suspend () -> T): T = widgetRefresher.refreshingAfter(dispatchers.io, block)

    /** The write is one transaction; the refresh is made by [mutate] after it commits, not by the writes inside it (#1375). */
    override suspend fun <T> inTransaction(block: suspend () -> T): T = mutate {
        queries.transactionWithResult { withContext(OpenTransaction()) { block() } }
    }

    /**
     * Re-asserting "seen" is not "watched again", so this is a no-op once the
     * episode has any history — the distinct action is [recordPlay].
     */
    private suspend fun recordFirstPlayIfUnseen(episodeId: EpisodeId, now: Long, watchedAtEpochMs: Long = now) {
        if (playCountOf(episodeId) == 0L) recordViewing(episodeId, watchedAtEpochMs, now) else moveTick(episodeId, now)
    }

    /**
     * Soft-deletes the one viewing named by [playId], then sets `seen` from what remains of its episode, as
     * [dropLatestPlay] does. A viewing that is missing or already removed changes nothing, which is what a legacy
     * or stale id in a triage decision must do.
     */
    private suspend fun dropPlay(playId: String, now: Long) {
        val row = playQueries.selectById(playId).awaitAsOneOrNull() ?: return
        if (row.deleted) return
        moveTick(EpisodeId.parse(row.episodeId), now) { playQueries.deleteById(updatedAtEpochMs = now, id = playId) }
    }

    private suspend fun forget(episodeId: EpisodeId, now: Long) {
        playQueries.deleteAllForEpisode(updatedAtEpochMs = now, episodeId = episodeId.toString())
        writeSeen(episodeId, seen = false, stamp = laterStamp(now, tickStampOf(episodeId)))
    }

    /** `seen` follows the remaining history: the last viewing removed is what un-ticks the episode. */
    private suspend fun dropLatestPlay(episodeId: EpisodeId, now: Long) {
        if (playCountOf(episodeId) == 0L) return
        moveTick(episodeId, now) { playQueries.deleteLatestForEpisode(updatedAtEpochMs = now, episodeId = episodeId.toString()) }
    }

    private suspend fun playCountOf(episodeId: EpisodeId): Long = playQueries.countForEpisode(episodeId.toString()).awaitAsOne()

    /**
     * Writes a viewing and its tick with one stamp, later than both rows it may replace: the tick, and a removed
     * viewing with the same id being recorded again. Sync recognises the viewing a tick belongs to by that shared
     * stamp when the two arrive apart (`tombstoneStandInPlays`).
     *
     * A [rewatch] is also stamped after every viewing this device holds: when its clock is slow, that is how the merge
     * after a pull knows a viewing dated later is the one it repeats (#1801).
     */
    private suspend fun recordViewing(episodeId: EpisodeId, watchedAtEpochMs: Long, now: Long, rewatch: Boolean = false) {
        val id = EpisodePlay.idOf(episodeId, watchedAtEpochMs)
        val replaced = laterStamp(laterStamp(now, tickStampOf(episodeId)), playQueries.selectById(id).awaitAsOneOrNull()?.updatedAtEpochMs)
        val stamp = if (rewatch) laterStamp(replaced, playQueries.selectForEpisode(episodeId.toString()).awaitAsList().maxOfOrNull { it.updatedAtEpochMs }) else replaced
        playQueries.upsert(
            id = id,
            episodeId = episodeId.toString(),
            mediaId = episodeId.show.toString(),
            watchedAtEpochMs = watchedAtEpochMs,
            updatedAtEpochMs = stamp,
            isDirty = true,
            deleted = false,
            rewatch = rewatch,
        )
        writeSeen(episodeId, seen = true, stamp = stamp)
    }

    /**
     * Runs [edit], which may remove a viewing but not write one, and then writes the tick from what remains.
     *
     * The tick moves without a viewing, so one that was not sent yet takes over the stamp another device can date its
     * stand-in at (#1800). That is the tick's new stamp, unless a push already sent an earlier one and stopped: then it
     * is that one, which the latest viewing still has. The tick was sent if it is clean, or if an edit since then moved
     * it and left the viewings behind. A clean tick with a stamp no viewing has can be another device's, so its stamp is
     * never taken: that device's own viewing is dated there, and would be removed as a stand-in (#1966).
     */
    private suspend fun moveTick(episodeId: EpisodeId, now: Long, edit: suspend () -> Unit = {}) {
        val held = tickOf(episodeId)
        val shared = playQueries.latestStampForEpisode(episodeId.toString()).awaitAsOne().latestStamp
        edit()
        val stamp = laterStamp(now, held?.updatedAtEpochMs)
        val seen = playCountOf(episodeId) > 0L
        writeSeen(episodeId, seen, stamp)
        if (!seen) return
        val unsent = held == null || (held.isDirty && held.updatedAtEpochMs == shared)
        playQueries.carryTickStamp(tickStamp = if (unsent) stamp else shared ?: stamp, episodeId = episodeId.toString())
    }

    private suspend fun tickStampOf(episodeId: EpisodeId): Long? = tickOf(episodeId)?.updatedAtEpochMs

    private suspend fun tickOf(episodeId: EpisodeId): EpisodeProgressRow? = queries.selectByEpisodeId(episodeId.toString()).awaitAsOneOrNull()

    private suspend fun writeSeen(episodeId: EpisodeId, seen: Boolean, stamp: Long) {
        queries.upsert(
            episodeId = episodeId.toString(),
            mediaId = episodeId.show.toString(),
            seasonNumber = episodeId.seasonNumber.toLong(),
            episodeNumber = episodeId.episodeNumber.toLong(),
            seen = seen,
            updatedAtEpochMs = stamp,
            isDirty = true,
        )
    }

    private fun toDomain(row: EpisodeProgressRow): EpisodeProgress = EpisodeProgress(
        episodeId = EpisodeId(
            show = MediaId.parse(row.mediaId),
            seasonNumber = row.seasonNumber.toInt(),
            episodeNumber = row.episodeNumber.toInt(),
        ),
        seen = row.seen,
        updatedAtEpochMs = row.updatedAtEpochMs,
    )
}
