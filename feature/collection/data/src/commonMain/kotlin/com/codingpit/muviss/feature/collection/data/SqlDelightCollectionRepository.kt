package com.codingpit.muviss.feature.collection.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.epochMsAtStartOfDay
import com.codingpit.muviss.core.common.localEpochDayOf
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.core.common.widget.AppWidgets
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.common.widget.refreshingAfter
import com.codingpit.muviss.core.database.CollectionEntryQueries
import com.codingpit.muviss.feature.collection.domain.CollectionEntry
import com.codingpit.muviss.feature.collection.domain.CollectionRepository
import com.codingpit.muviss.feature.collection.domain.MembershipState
import com.codingpit.muviss.feature.collection.domain.Presence
import com.codingpit.muviss.feature.collection.domain.airedEpisodeCount
import com.codingpit.muviss.feature.collection.domain.countsAreComplete
import com.codingpit.muviss.feature.collection.domain.totalEpisodeCount
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import com.codingpit.muviss.core.database.CollectionEntry as StoredEntry

/**
 * SQLDelight-backed [CollectionRepository] over `CollectionEntry.sq`.
 * [upsertSnapshot] merges into any existing row: re-saving a removed title
 * un-deletes it, and saving a title that is already in the library preserves
 * its favorite flag, rating, note, and original add date. [refreshSnapshot] is
 * the provider-data half on its own, and is not a synced write (EPIC 39).
 *
 * [seenEpisodes][CollectionEntry.seenEpisodes] is never stored here: both
 * reads join it in from `episodeProgress` in SQL (`selectAllWithSeen`), so
 * [CollectionEntry.status] reflects real ticks (ADR 0005) and the Library is
 * one query per invalidation however large it is (EPIC 28, #70). It used to
 * open one `ProgressApi.observeSeenEpisodes` Flow per entry. Like the data
 * export, this reads the shared table rather than the progress feature's
 * `:api`: a count over `:core:database`'s rows, not progress's domain.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SqlDelightCollectionRepository(
    private val queries: CollectionEntryQueries,
    private val dispatchers: AppDispatchers,
    private val clock: AppClock,
    // Membership changes (add, remove, restore) change what "Watch next" shows, so each wakes the widgets (#1375).
    private val widgetRefresher: WidgetRefresher = AppWidgets,
) : CollectionRepository {

    /** The membership writes go through here, so the widget refresh has one place to live (#1375). */
    private suspend fun <T> mutate(block: suspend () -> T): T = widgetRefresher.refreshingAfter(dispatchers.io, block)

    // The day an episode counts as aired for the specials counts (#938). Fixed per subscription, as the aired counts are
    // fixed at write time; the Flow re-runs on every table this query reads, so a tick or a setting change refreshes it.
    // The aired day is the day an episode counts as aired for the specials counts (#938). Each query re-runs when the
    // local day changes (#951), so a special that airs at midnight is counted without waiting for a write.
    override fun observeAll(): Flow<List<CollectionEntry>> = localDays().distinctUntilChanged().flatMapLatest { today ->
        queries.selectAllWithSeen(today, ::entryOf)
            .asFlow()
            .mapToList(dispatchers.io)
    }

    override fun observeEntry(mediaId: MediaId): Flow<CollectionEntry?> = localDays().distinctUntilChanged().flatMapLatest { today ->
        queries.selectByIdWithSeen(today, mediaId.toString(), ::visibleEntryOf)
            .asFlow()
            .mapToOneOrNull(dispatchers.io)
            .map { it?.entry }
    }

    /**
     * The local epoch day now, then again after each timer wake. The timer is scheduled for the next local midnight, but
     * a wake can arrive without the day having moved, so this flow emits repeated days. It does not filter them itself.
     *
     * `observeAll()` and `observeEntry()` both apply `distinctUntilChanged` to this stream before their `flatMapLatest`.
     * A repeated same-day emission therefore does not start a new query subscription. Table changes still re-run the
     * active query any number of times per day. Without the filter, a restart on every same-day emission would keep the
     * first result from ever arriving under a test's virtual clock, where the sleep to midnight returns at once (#1130).
     */
    private fun localDays(): Flow<Long> = flow {
        while (true) {
            val now = clock.nowEpochMs()
            val today = clock.todayEpochDay()
            emit(today)
            delay((nextLocalMidnightMs(clock, now, today) - now).coerceAtLeast(1L))
        }
    }

    /**
     * A re-save of a live title refreshes the widgets too: it is an idempotent add, rare on a user path, and cheaper to
     * refresh than to split the branch around the transaction seam.
     */
    override suspend fun upsertSnapshot(details: MediaDetails) = mutate {
        val id = details.summary.id.toString()
        val existing = queries.selectById(id).awaitAsOneOrNull()
        // A title that is already in the library changes nothing the user said
        // by being "saved" again, so it takes the refresh path and is not synced.
        if (existing != null && !existing.deleted) {
            refreshCounted(details)
            return@mutate
        }
        val now = clock.nowEpochMs()
        // A removed title keeps its ticks, so the counts it comes back with are floored at them, as
        // `updateSnapshot` does: the provider can report fewer aired episodes than this device already
        // ticked (a stale or partial catalog), and seen > aired throws in WatchProgress.
        val ticked = queries.seenCountFor(id).awaitAsOne()
        val full = withCachedSeasons(details)
        val counts = snapshotCounts(full, details.unavailableSeasons, existing)
        queries.upsert(
            mediaId = id,
            mediaType = details.type.wireName,
            title = details.summary.title,
            posterUrl = details.summary.posterUrl,
            releaseYear = details.summary.year?.toLong(),
            productionStatus = details.productionStatus.name,
            totalEpisodes = maxOf(counts.total, ticked),
            airedEpisodes = maxOf(counts.aired, ticked),
            favorite = existing?.favorite ?: false,
            genres = details.genres.joinToString(","),
            genreIds = details.summary.genreIds.joinToString(","),
            runtimeMinutes = details.estimatedRuntimeMinutes()?.toLong(),
            // A re-add of a removed title is a new add, so it gets a new stamp. Triage's undo compares this
            // stamp to decide whether the entry is still the one a verdict created (#902), so keeping the old
            // one here would let undo remove an entry the person removed and added back. Undoing a removal
            // (`restore`) keeps the original stamp, which is the path that is meant to.
            addedAtEpochMs = now,
            // A genuine user action — a new title, or a removed one added back — so it is stamped and synced.
            updatedAtEpochMs = now,
            isDirty = true,
            deleted = false,
            notificationsMuted = existing?.notificationsMuted ?: false,
            rating = existing?.rating,
            note = existing?.note,
            // Same category as rating/note: the user's own answers survive a
            // title being removed and added back (EPIC 41, ADR 0022).
            revisitWillingness = existing?.revisitWillingness,
            coWatchPinned = existing?.coWatchPinned ?: false,
        )
        // The floor above was read before the insert; a tick in between is caught here, in one statement.
        queries.raiseAiredToSeen(listOf(id))
        Unit
    }

    override suspend fun refreshSnapshot(details: MediaDetails) = withContext(dispatchers.io) {
        refreshCounted(details)
        Unit
    }

    override suspend fun refreshSnapshotCounted(details: MediaDetails): MediaDetails = withContext(dispatchers.io) {
        refreshCounted(details)
    }

    /**
     * Writes only what the provider said, to a row that is live. The row's stamp
     * and dirty flag are deliberately left alone (see `updateSnapshot` in
     * `CollectionEntry.sq`): a refresh is not a user edit and must not compete
     * with one in last-write-wins.
     *
     * Reads the catalog once ([withCachedSeasons]) and counts and stores from that read. Returns the filled details,
     * so a caller that diffs against the stored counts sees the same seasons they were counted from.
     *
     * The stored counts are never read here: a refresh writes them in one statement (see "The snapshot counts" on
     * [snapshotCounts]), so a count read before a concurrent refresh raised it cannot be written back over the raise.
     */
    private suspend fun refreshCounted(details: MediaDetails): MediaDetails {
        val id = details.summary.id.toString()
        val full = withCachedSeasons(details)
        val counted = countedFrom(full)
        val title = details.summary.title
        val posterUrl = details.summary.posterUrl
        val year = details.summary.year?.toLong()
        val status = details.productionStatus.name
        val genres = details.genres.joinToString(",")
        val genreIds = details.summary.genreIds.joinToString(",")
        val runtime = details.estimatedRuntimeMinutes()?.toLong()
        if (details.unavailableSeasons.none { it >= 1 }) {
            queries.updateSnapshot(
                title = title, posterUrl = posterUrl, releaseYear = year, productionStatus = status,
                totalEpisodes = counted.total, airedEpisodes = counted.aired,
                genres = genres, genreIds = genreIds, runtimeMinutes = runtime, mediaId = id,
            )
        } else {
            // A regular season is out: raise only. Without the season in the catalog the count is short, so it raises
            // nothing (0); with it, the count from the catalog may raise the stored one.
            val raiseTo = if (full.countsAreComplete) counted else SnapshotCounts(0, 0)
            queries.updateSnapshotRaisingCounts(
                title = title, posterUrl = posterUrl, releaseYear = year, productionStatus = status,
                totalEpisodes = raiseTo.total, airedEpisodes = raiseTo.aired,
                genres = genres, genreIds = genreIds, runtimeMinutes = runtime, mediaId = id,
            )
        }
        return full
    }

    private class SnapshotCounts(val total: Long, val aired: Long)

    private fun countedFrom(full: MediaDetails) = SnapshotCounts(full.totalEpisodeCount().toLong(), full.airedEpisodeCount(clock.todayEpochDay()).toLong())

    /**
     * The counts [upsertSnapshot] inserts for [full] over the [existing] row (absent or removed; a live row takes
     * [refreshCounted]). A season the source could not serve (#1781) is counted from the stored catalog, and the stored
     * counts are never lowered while one is out: a lower count would show the title as watched, and its old episodes
     * would be reported as new when the season returns. When the catalog does not have the season, the stored counts
     * stay as they are. A new title ([existing] null) has no counts to keep and is stored short; `NewEpisodesCalculator`
     * never reports an episode that aired by its add day, so that season's return is not announced.
     *
     * ## The snapshot counts (`totalEpisodes`, `airedEpisodes`)
     *
     * Every write, what may lower a count, and what feeds it:
     *
     * | Write | Query | May lower? | Fed by |
     * |---|---|---|---|
     * | Complete refresh (no regular season out) | `updateSnapshot` | Yes, to the provider's count (a season the show no longer lists), never below the regular ticks | the provider + catalog, no stored read |
     * | Outage refresh (a regular season out) | `updateSnapshotRaisingCounts` | No: `MAX(candidate, stored, ticks)`, candidate 0 when the catalog lacks the season | the provider + catalog; the stored count is read inside the statement |
     * | Add or re-add | `upsert` (INSERT OR REPLACE), then `raiseAiredToSeen` | Replaces a removed row's counts with [snapshotCounts] | a read of the removed row and the ticks |
     * | Tick outran the snapshot | `raiseSnapshotAired` (progress) | No (`WHERE airedEpisodes < :aired`) | the tick's own transaction |
     * | Sync pull of a title absent here, backup restore | `upsert` (`RemoteApplier`, `SqlDelightBackupRestorer`) | Inserts the other copy's counts; a winning pulled row keeps the local counts (`applyRemoteUserFields`) | the pulled or restored row, in the pull's or restore's transaction |
     * | Sync pull, backup restore (after applying) | `raiseAiredToSeen` | No (`WHERE airedEpisodes < ticks`) | the ticks, inside the statement |
     *
     * Concurrency: no refresh reads a stored count before writing one, so two refreshes of one title end with the
     * later statement's answer for a complete one, and never below the other's for an outage one. The one remaining
     * read-then-write is the add: it reads a removed row that no refresh writes (both refresh queries match
     * `deleted = 0` only), so only another membership change can race it, and that is last-writer-wins for every
     * column. Its ticks floor is re-applied in SQL after the insert (`raiseAiredToSeen`), so a tick landing between
     * the read and the insert cannot leave more seen than aired. There is deliberately no transaction on the refresh
     * path: a single statement needs none, and a transaction's END can be left unawaited by a cancelled caller on the
     * web driver (#1406).
     */
    private fun snapshotCounts(full: MediaDetails, unavailableSeasons: Set<Int>, existing: StoredEntry?): SnapshotCounts {
        val counted = countedFrom(full)
        return when {
            existing == null || unavailableSeasons.none { it >= 1 } -> counted
            !full.countsAreComplete -> SnapshotCounts(existing.totalEpisodes, existing.airedEpisodes)
            else -> SnapshotCounts(maxOf(counted.total, existing.totalEpisodes), maxOf(counted.aired, existing.airedEpisodes))
        }
    }

    override suspend fun withCachedSeasons(details: MediaDetails): MediaDetails = withContext(dispatchers.io) {
        val missing = details.unavailableSeasons - details.seasons.map { it.number }.toSet()
        if (missing.isEmpty()) return@withContext details
        val cached = queries.cachedSeasonEpisodes(details.id.toString(), missing.map { it.toLong() }).awaitAsList()
            .groupBy { it.seasonNumber.toInt() }
            .map { (number, rows) ->
                Season(
                    number = number,
                    name = rows.first().seasonName,
                    episodes = rows.map { Episode(EpisodeId.parse(it.episodeId), number, it.episodeNumber.toInt(), it.name, it.airDateEpochDay) },
                )
            }
        details.copy(seasons = (details.seasons + cached).sortedBy { it.number })
    }

    override suspend fun remove(mediaId: MediaId) = mutate {
        queries.softDelete(now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    /**
     * Answers from a read of the row, not from the UPDATE's row count: the web driver reports 0 changed for an UPDATE
     * that changed one (#1213). The guarded UPDATE removes only a row whose stamp is still [addedAtEpochMs]. A re-added
     * entry with a different stamp is left alone. A re-add that gets the same stamp (same millisecond as the original
     * add, or a clock stepped back to it: `upsertSnapshot` takes the wall clock and does not force a unique stamp) is
     * indistinguishable from the original and is removed. Qualified in ADR 0037 (#1405).
     *
     * This opens no transaction: the read and the UPDATE are two statements, each atomic. A transaction here would add
     * an END await that a cancelled caller can leave unprotected on the web driver (#1406), for a removal that needs
     * none. Between the read and the UPDATE a remove and re-add gives the entry a new stamp, so the UPDATE matches
     * nothing and the new entry is left alone, but the return value still says `true`.
     *
     * Returns `true` when the row's stamp matched [addedAtEpochMs] when it was read, on every driver. That is not proof
     * this call removed the row: a concurrent remove and re-add between the read and the UPDATE gives the entry a new
     * stamp, so the UPDATE leaves it and the answer is still `true`. A re-add that gets the same stamp (same millisecond,
     * or a clock stepped back) is indistinguishable and is removed (ADR 0037, #1405).
     */
    override suspend fun removeIfAddedAt(mediaId: MediaId, addedAtEpochMs: Long): Boolean = withContext(dispatchers.io) {
        val id = mediaId.toString()
        val live = queries.selectById(id).awaitAsOneOrNull()
            ?.let { !it.deleted && it.addedAtEpochMs == addedAtEpochMs } == true
        if (live) queries.softDeleteIfAddedAt(now = clock.nowEpochMs(), mediaId = id, addedAtEpochMs = addedAtEpochMs)
        live
    }

    override suspend fun presence(mediaId: MediaId): Presence = withContext(dispatchers.io) {
        // A one-shot read, not a Flow: it may run inside the progress or triage transaction (ADR 0010, #1076).
        val row = queries.selectById(mediaId.toString()).awaitAsOneOrNull()
        when {
            row == null -> Presence(MembershipState.ABSENT, null)
            row.deleted -> Presence(MembershipState.REMOVED, row.addedAtEpochMs)
            else -> Presence(MembershipState.SAVED, row.addedAtEpochMs)
        }
    }

    override suspend fun removedDetails(mediaId: MediaId): MediaDetails? = withContext(dispatchers.io) {
        // The row as remove() left it: the snapshot columns are kept, so the title can be shown read-only offline (#1256).
        val row = queries.selectById(mediaId.toString()).awaitAsOneOrNull()?.takeIf { it.deleted } ?: return@withContext null
        MediaDetails(
            summary = MediaSummary(id = mediaId, title = row.title, year = row.releaseYear?.toInt(), posterUrl = row.posterUrl),
            genres = row.genres.toGenreList(),
            runtimeMinutes = row.runtimeMinutes?.toInt(),
            productionStatus = ProductionStatus.valueOf(row.productionStatus),
        )
    }

    override suspend fun restore(mediaId: MediaId) = mutate {
        queries.undelete(now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) = withContext(dispatchers.io) {
        queries.setFavorite(favorite = favorite, now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = withContext(dispatchers.io) {
        queries.setNotificationsMuted(muted = muted, now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun setRating(mediaId: MediaId, rating: Int?) = withContext(dispatchers.io) {
        queries.setRating(rating = rating?.toLong(), now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun setNote(mediaId: MediaId, note: String?) = withContext(dispatchers.io) {
        queries.setNote(note = note, now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = withContext(dispatchers.io) {
        queries.setRevisitWillingness(willing = willing, now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = withContext(dispatchers.io) {
        queries.setCoWatchPinned(pinned = pinned, now = clock.nowEpochMs(), mediaId = mediaId.toString())
        Unit
    }

    /** A row of `selectByIdWithSeen`, with a deleted entry read as absent. A wrapper because a query mapper cannot return null. */
    private class Visible(val entry: CollectionEntry?)

    @Suppress("LongParameterList", "UNUSED_PARAMETER") // the query's columns, in order; the sync bookkeeping ones are not the domain's
    private fun visibleEntryOf(
        mediaId: String,
        mediaType: String,
        title: String,
        posterUrl: String?,
        releaseYear: Long?,
        productionStatus: String,
        totalEpisodes: Long,
        airedEpisodes: Long,
        favorite: Boolean,
        genres: String,
        runtimeMinutes: Long?,
        addedAtEpochMs: Long,
        updatedAtEpochMs: Long,
        isDirty: Boolean,
        deleted: Boolean,
        notificationsMuted: Boolean,
        rating: Long?,
        note: String?,
        revisitWillingness: Boolean?,
        coWatchPinned: Boolean,
        genreIds: String,
        seenCount: Long,
        specialsSeen: Long,
        specialsAired: Long,
        countSpecials: Long,
    ): Visible = Visible(
        entry = if (deleted) {
            null
        } else {
            entryOf(
                mediaId, mediaType, title, posterUrl, releaseYear, productionStatus, totalEpisodes, airedEpisodes,
                favorite, genres, runtimeMinutes, addedAtEpochMs, updatedAtEpochMs, isDirty, deleted,
                notificationsMuted, rating, note, revisitWillingness, coWatchPinned, genreIds, seenCount,
                specialsSeen, specialsAired, countSpecials,
            )
        },
    )

    @Suppress("LongParameterList", "UNUSED_PARAMETER") // the query's columns, in order; the sync bookkeeping ones are not the domain's
    private fun entryOf(
        mediaId: String,
        mediaType: String,
        title: String,
        posterUrl: String?,
        releaseYear: Long?,
        productionStatus: String,
        totalEpisodes: Long,
        airedEpisodes: Long,
        favorite: Boolean,
        genres: String,
        runtimeMinutes: Long?,
        addedAtEpochMs: Long,
        updatedAtEpochMs: Long,
        isDirty: Boolean,
        deleted: Boolean,
        notificationsMuted: Boolean,
        rating: Long?,
        note: String?,
        revisitWillingness: Boolean?,
        coWatchPinned: Boolean,
        genreIds: String,
        seenCount: Long,
        specialsSeen: Long,
        specialsAired: Long,
        countSpecials: Long,
    ): CollectionEntry = CollectionEntry(
        mediaId = MediaId.parse(mediaId),
        title = title,
        posterUrl = posterUrl,
        releaseYear = releaseYear?.toInt(),
        productionStatus = ProductionStatus.valueOf(productionStatus),
        // The stored counts are written on the day of a save or a refresh. A tick on a later local day can see an
        // episode the stored count does not yet include (#675), so the read floors them at what has been ticked.
        // WatchProgress requires seen <= aired and throws otherwise, and the Library reads on every change.
        totalEpisodes = maxOf(totalEpisodes, airedEpisodes, seenCount).toInt(),
        airedEpisodes = maxOf(airedEpisodes, seenCount).toInt(),
        favorite = favorite,
        addedAtEpochMs = addedAtEpochMs,
        seenEpisodes = seenCount.toInt(),
        specialsSeen = specialsSeen.toInt(),
        specialsAired = specialsAired.toInt(),
        countSpecials = countSpecials != 0L,
        genres = genres.toGenreList(),
        genreIds = genreIds.toGenreList(),
        runtimeMinutes = runtimeMinutes?.toInt(),
        notificationsMuted = notificationsMuted,
        rating = rating?.toInt(),
        note = note,
        revisitWillingness = revisitWillingness,
        coWatchPinned = coWatchPinned,
    )
}

/** Both the names and the ids are stored comma-joined; neither can contain a comma. */
private fun String.toGenreList(): List<String> = if (isBlank()) emptyList() else split(",")

/**
 * The value stored in `collectionEntry.runtimeMinutes` for stats' hours-watched
 * estimate: a movie's own runtime, or a TV show's average per-episode runtime
 * across whichever episodes TMDB reported one for (not every episode always
 * carries it) — null if none do, so the profile feature falls back to a fixed
 * default per episode (see `ProfileStatsCalculator`).
 */
private fun MediaDetails.estimatedRuntimeMinutes(): Int? = when (type) {
    MediaType.MOVIE -> runtimeMinutes

    // Regular seasons only, like every snapshot count: a special's runtime is not the show's (#938).
    MediaType.TV -> seasons.filter { it.number >= 1 }.flatMap { it.episodes }.mapNotNull { it.runtimeMinutes }.averageOrNull()
}

private fun List<Int>.averageOrNull(): Int? = if (isEmpty()) null else (sum().toDouble() / size).roundToInt()

/**
 * The instant the local day after [today] begins, for the wake-up of [localDays] (#951). It is the local midnight, read
 * with the offset in force at that midnight rather than at [nowMs]: a switch between the two moves it. When the clock
 * jumps over the midnight itself (a gap, so no midnight exists), the day begins at the jump. That instant is found by
 * search, not guessed, so the wake-up is never late and never a spin.
 */
internal fun nextLocalMidnightMs(clock: AppClock, nowMs: Long, today: Long): Long {
    val tomorrow = epochMsAtStartOfDay(today + 1)
    val firstGuess = tomorrow - clock.utcOffsetMsAt(nowMs)
    val midnight = tomorrow - clock.utcOffsetMsAt(firstGuess)
    if (clock.localEpochDayOf(midnight) > today) return midnight

    // The midnight is in a gap. The new day starts at the first instant after now whose local day has advanced.
    var lo = nowMs
    var hi = maxOf(firstGuess, nowMs + 1)
    if (clock.localEpochDayOf(hi) <= today) return hi
    while (hi - lo > 1) {
        val mid = lo + (hi - lo) / 2
        if (clock.localEpochDayOf(mid) > today) hi = mid else lo = mid
    }
    return hi
}
