package com.codingpit.muviss.feature.progress.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.feature.progress.api.EpisodeOrdering
import com.codingpit.muviss.feature.progress.api.EpisodePlay
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Observes every progress row for a title, e.g. to render per-episode checkmarks. */
class ObserveEpisodeProgressUseCase(private val repository: ProgressRepository) {
    operator fun invoke(mediaId: MediaId): Flow<List<EpisodeProgress>> = repository.observeForMedia(mediaId)
}

/** Observes the set of seen episode ids for a title — the shape watch-next and Detail need. */
class ObserveSeenEpisodesUseCase(private val repository: ProgressRepository) {
    operator fun invoke(mediaId: MediaId): Flow<Set<EpisodeId>> = repository.observeForMedia(mediaId)
        .map { rows -> rows.filter { it.seen }.map { it.episodeId }.toSet() }
}

/** Observes the seen-episode count for a title — feeds [com.codingpit.muviss.core.model.WatchStatusCalculator]. */
class ObserveSeenCountUseCase(private val repository: ProgressRepository) {
    operator fun invoke(mediaId: MediaId): Flow<Int> = repository.observeSeenCount(mediaId)
}

/** Observes every distinct day with watch activity — the profile feature's streak input. */
class ObserveSeenActivityEpochDaysUseCase(private val repository: ProgressRepository) {
    operator fun invoke(): Flow<Set<Long>> = repository.observeSeenActivityEpochDays()
}

/**
 * What a progress write for one title should count as aired when it raises the library snapshot (ADR 0037, #1115,
 * #1125): the stored catalog's aired episodes plus [shown], what the caller knows has aired (a bulk mark's seasons,
 * Detail's displayed catalog, the episode being ticked). The repository adds the seen episodes and writes the count in
 * the same transaction as the progress. [None] knows only what the caller shows.
 */
fun interface AiredCoverage {
    suspend fun of(mediaId: MediaId, shown: Collection<EpisodeId>): Set<EpisodeId>

    /** Whether [episodeId] is known to have not aired. False when nothing is known about it: the catalog is a cache. */
    suspend fun knowsUnaired(episodeId: EpisodeId): Boolean = false

    companion object {
        val None: AiredCoverage = AiredCoverage { _, shown -> shown.toSet() }
    }
}

/** [AiredCoverage] over the stored catalog. */
class CatalogAiredCoverage(
    private val catalog: EpisodeCatalogStore,
    private val clock: AppClock,
) : AiredCoverage {
    override suspend fun of(mediaId: MediaId, shown: Collection<EpisodeId>): Set<EpisodeId> {
        val stored = catalog.load(listOf(mediaId))[mediaId]?.let { EpisodeOrdering.airedBy(it, clock.todayEpochDay()) }.orEmpty()
        return stored.toSet() + shown
    }

    // A movie has no catalog rows, so it is never known as unaired.
    override suspend fun knowsUnaired(episodeId: EpisodeId): Boolean {
        val episode = catalog.load(listOf(episodeId.show))[episodeId.show]?.flatMap { it.episodes }?.firstOrNull { it.id == episodeId }
        return episode != null && !EpisodeOrdering.hasAired(episode, clock.todayEpochDay())
    }
}

/**
 * How many of [episodes] belong in a snapshot's counts (ADR 0038): regular episodes only, so a special never raises the
 * count whatever the device's specials setting. A movie's sentinel is season 0 episode 0, which is kept. The same
 * predicate `raiseAiredToSeen` and `upsertSnapshot` apply in SQL.
 */
fun snapshotCount(episodes: Collection<EpisodeId>): Int = episodes.count { it.seasonNumber != 0 || it.episodeNumber == 0 }

/** [AiredCoverage] for the aired episodes of [seasons]; null when none has aired, so there is no title to raise. */
private suspend fun AiredCoverage.ofSeasons(seasons: List<Season>, todayEpochDay: Long): Set<EpisodeId>? {
    val aired = EpisodeOrdering.airedBy(seasons, todayEpochDay)
    return aired.firstOrNull()?.let { of(it.show, aired) }
}

/** Ticks one episode, raising a stale library snapshot in the same write; unticking never raises. */
class ToggleEpisodeSeenUseCase(
    private val repository: ProgressRepository,
    private val coverage: AiredCoverage = AiredCoverage.None,
) {
    suspend operator fun invoke(episodeId: EpisodeId, seen: Boolean, shown: Collection<EpisodeId> = emptyList()) {
        val aired = if (seen) coverage.of(episodeId.show, shown + episodeId) else null
        repository.setSeen(episodeId, seen, aired)
    }

    /**
     * Whether ticking [episodeId] finds aired episodes still unseen, so the title was not complete whatever its stale
     * snapshot says. Read before the write, because the write raises the snapshot together with the tick.
     */
    suspend fun leavesBehind(episodeId: EpisodeId, shown: Collection<EpisodeId> = emptyList()): Boolean {
        val aired = coverage.of(episodeId.show, shown + episodeId)
        val seen = repository.observeForMedia(episodeId.show).first().filter { it.seen }.map { it.episodeId }.toSet()
        return snapshotCount(aired + seen) > snapshotCount(seen)
    }
}

/**
 * Marks every episode of [season] that has aired as seen, and only those,
 * returning the ids it actually ticked.
 *
 * The aired filter is load-bearing, not tidiness. Ticking a currently-airing
 * season's unaired episodes pushes `seenEpisodes` past `airedEpisodes`, and
 * [WatchProgress][com.codingpit.muviss.core.model.WatchProgress] `require`s
 * the opposite — so the library screen threw the next time it derived that
 * title's status. This is the same trap [MarkAllAiredSeenUseCase] documents
 * for triage; see [EpisodeOrdering.airedBy].
 *
 * Episodes already seen are skipped rather than replayed: catching up on a
 * season is not a claim to have rewatched it.
 */
class MarkSeasonAiredSeenUseCase(private val repository: ProgressRepository, private val coverage: AiredCoverage = AiredCoverage.None) {
    suspend operator fun invoke(season: Season, todayEpochDay: Long): List<EpisodeId> = repository.recordPlaysForUnseen(
        EpisodeOrdering.airedBy(listOf(season), todayEpochDay),
        coverage.ofSeasons(listOf(season), todayEpochDay),
    )
}

/** [MarkSeasonAiredSeenUseCase] across every season — "mark the whole show seen". */
class MarkShowAiredSeenUseCase(private val repository: ProgressRepository, private val coverage: AiredCoverage = AiredCoverage.None) {
    suspend operator fun invoke(seasons: List<Season>, todayEpochDay: Long): List<EpisodeId> = repository.recordPlaysForUnseen(
        EpisodeOrdering.airedBy(seasons, todayEpochDay),
        coverage.ofSeasons(seasons, todayEpochDay),
    )
}

/**
 * Reverses a bulk mark by dropping the most recent viewing of each episode in
 * [seasons] — the mirror of the single-episode "I ticked that by mistake".
 *
 * Episodes with no viewings are untouched, and one genuinely watched three
 * times drops to two rather than being wiped, so the toggle may legitimately
 * not clear a season outright. Losing real rewatch history to a toggle would
 * be the worse failure.
 */
class UnmarkSeasonsUseCase(private val repository: ProgressRepository) {
    suspend operator fun invoke(seasons: List<Season>) = repository.removeLatestPlays(EpisodeOrdering.flatten(seasons).map { it.id })
}

/** Takes back exactly the ids a bulk mark reported writing — the undo snackbar. */
class UndoBulkMarkUseCase(private val repository: ProgressRepository) {
    suspend operator fun invoke(episodeIds: List<EpisodeId>) = repository.removeLatestPlays(episodeIds)
}

/**
 * "I watched this again": records another viewing without disturbing the ones before it.
 *
 * Refuses a first viewing of an episode the stored catalog says has not aired, so seen cannot pass aired whichever
 * surface asks (ADR 0005, #1615). What the caller's screen lists wins over the stored date: [shown] has aired, and
 * [shownUnaired] has not, even when the catalog, a cache, lacks the episode (#1805).
 * An episode already watched is not refused: another viewing leaves the seen count as it is.
 * Returns whether the viewing was written.
 */
class RecordPlayUseCase(private val repository: ProgressRepository, private val coverage: AiredCoverage = AiredCoverage.None) {
    /** Whether [invoke] would write nothing. Safe inside [ProgressRepository.inTransaction]. */
    suspend fun refuses(episodeId: EpisodeId, shown: Collection<EpisodeId> = emptyList(), shownUnaired: Boolean = false): Boolean = episodeId !in shown && (shownUnaired || coverage.knowsUnaired(episodeId)) && !repository.hasPlay(episodeId)

    suspend operator fun invoke(episodeId: EpisodeId, shown: Collection<EpisodeId> = emptyList(), shownUnaired: Boolean = false): Boolean {
        if (refuses(episodeId, shown, shownUnaired)) return false
        repository.recordPlay(episodeId, coverage.of(episodeId.show, listOf(episodeId)))
        return true
    }
}

/** "I ticked that by mistake": drops the newest viewing only. */
class RemoveLatestPlayUseCase(private val repository: ProgressRepository) {
    suspend operator fun invoke(episodeId: EpisodeId) = repository.removeLatestPlay(episodeId)
}

/** Forgets an episode's whole watch history — episode detail's explicit "clear". */
class ClearPlaysUseCase(private val repository: ProgressRepository) {
    suspend operator fun invoke(episodeId: EpisodeId) = repository.clearPlays(episodeId)
}

/** Ticks episodes as seen, giving each one with no viewing yet a viewing stamped [watchedAtEpochMs] (#790). */
class RecordFirstPlaysUseCase(private val repository: ProgressRepository, private val coverage: AiredCoverage = AiredCoverage.None) {
    suspend operator fun invoke(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long) {
        val aired = episodeIds.groupBy { it.show }.flatMap { (show, ids) -> coverage.of(show, ids) }.toSet()
        repository.recordFirstPlays(episodeIds, watchedAtEpochMs, aired)
    }
}

/** Takes back one viewing by id, and only that one (#790). */
class RemovePlayUseCase(private val repository: ProgressRepository) {
    suspend operator fun invoke(playId: String) = repository.removePlay(playId)
}

/** How many times each episode of a title has been watched. */
class ObservePlayCountsUseCase(private val repository: ProgressRepository) {
    operator fun invoke(mediaId: MediaId): Flow<Map<EpisodeId, Int>> = repository.observePlayCounts(mediaId)
}

/** One episode's viewings, newest first. */
class ObservePlaysUseCase(private val repository: ProgressRepository) {
    operator fun invoke(episodeId: EpisodeId): Flow<List<EpisodePlay>> = repository.observePlays(episodeId)
}

/** Rewatches per title since a bound (0 = all time) — the profile ranking's input. */
class ObserveRewatchCountsUseCase(private val repository: ProgressRepository) {
    operator fun invoke(sinceEpochMs: Long): Flow<Map<MediaId, Int>> = repository.observeRewatchCounts(sinceEpochMs)
}

/** When each title was last watched (its newest live Play) — what orders Watch Next. */
class ObserveLastWatchedAtUseCase(private val repository: ProgressRepository) {
    operator fun invoke(): Flow<Map<MediaId, Long>> = repository.observeLastWatchedAt()
}

/** Every rewatch's timestamp since a bound — the profile trend's input. */
class ObserveRewatchTimestampsUseCase(private val repository: ProgressRepository) {
    operator fun invoke(sinceEpochMs: Long): Flow<List<Long>> = repository.observeRewatchTimestamps(sinceEpochMs)
}

/**
 * Marks every *aired* episode at or before [target] (inclusive, across all of
 * [seasons]) as seen — the "I'm caught up through here" catch-up action — and
 * returns exactly the ids it ticked. Like [MarkSeasonAiredSeenUseCase], it
 * writes one first viewing per episode that has none, so an undo can drop
 * precisely those viewings.
 *
 * [EpisodeOrdering.upToInclusive] walks a contiguous prefix, so it would also
 * reach an undated or unaired episode positioned before the target. Ticking one
 * pushes seen past aired and `WatchProgress` throws (ADR 0005), so the prefix is
 * filtered by the same air-date rule [MarkAllAiredSeenUseCase] uses (#1215).
 * Callers need no guard of their own.
 */
class MarkPreviousSeenUseCase(
    private val repository: ProgressRepository,
    private val clock: AppClock,
    private val coverage: AiredCoverage = AiredCoverage.None,
) {
    suspend operator fun invoke(seasons: List<Season>, target: EpisodeId): List<EpisodeId> {
        val today = clock.todayEpochDay()
        val aired = EpisodeOrdering.airedBy(seasons, today).toSet()
        val catchUp = EpisodeOrdering.upToInclusive(seasons, target).filter { it in aired }
        return repository.recordPlaysForUnseen(catchUp, coverage.ofSeasons(seasons, today))
    }
}

/**
 * Marks exactly the episodes that have aired by `todayEpochDay` as seen —
 * "I am completely up to date with this show". Triage's `CaughtUp` verdict
 * writes progress through this rather than through [MarkPreviousSeenUseCase];
 * see [EpisodeOrdering.airedBy] for why the difference matters.
 */
class MarkAllAiredSeenUseCase(private val repository: ProgressRepository, private val coverage: AiredCoverage = AiredCoverage.None) {
    suspend operator fun invoke(seasons: List<Season>, todayEpochDay: Long) {
        val aired = coverage.ofSeasons(seasons, todayEpochDay)
        repository.setSeenBulk(EpisodeOrdering.airedBy(seasons, todayEpochDay), seen = true, aired)
    }
}

/** Un-ticks everything for one title — used to take back a triage verdict. */
class ClearProgressUseCase(private val repository: ProgressRepository) {
    suspend operator fun invoke(mediaId: MediaId) = repository.clearForMedia(mediaId)
}

/**
 * Toggles a movie's single watched tick (see [EpisodeId.forMovie]).
 *
 * A TV id is a programmer error, not a user error: [EpisodeId.forMovie] would write a synthetic 0/0 episode
 * for the show, which can push `seenEpisodes` past `airedEpisodes` and make `WatchProgress` throw later.
 * So the id is rejected before anything is written. Callers report the exception (`launchReporting`).
 */
class SetMovieWatchedUseCase(private val repository: ProgressRepository) {
    suspend operator fun invoke(mediaId: MediaId, watched: Boolean) {
        require(mediaId.type == MediaType.MOVIE) { "SetMovieWatchedUseCase needs a movie id, got $mediaId" }
        val movie = EpisodeId.forMovie(mediaId)
        repository.setSeen(movie, watched, if (watched) setOf(movie) else null)
    }
}

/** Fetches a show's season/episode structure, e.g. to compute watch-next. */
class FetchEpisodeCatalogUseCase(private val source: EpisodeCatalogSource) {
    suspend operator fun invoke(mediaId: MediaId): Result<List<Season>> = source.fetch(mediaId)
}

/**
 * The write half of [com.codingpit.muviss.feature.progress.api.ProgressApi],
 * bundled so `DefaultProgressApi`'s constructor stays inside detekt's
 * `LongParameterList` budget — the same trick collection's `CollectionToggles`
 * uses.
 */
class ProgressMutations(
    val toggleEpisodeSeen: ToggleEpisodeSeenUseCase,
    val clearProgress: ClearProgressUseCase,
    val setMovieWatched: SetMovieWatchedUseCase,
    val plays: ProgressPlayMutations,
    val bulk: ProgressBulkMutations,
)

/** The per-episode rewatch writes (ADR 0011), grouped for the same budget reason as [ProgressMutations]. */
class ProgressPlayMutations(
    val recordPlay: RecordPlayUseCase,
    val removeLatestPlay: RemoveLatestPlayUseCase,
    val clearPlays: ClearPlaysUseCase,
    val recordFirstPlays: RecordFirstPlaysUseCase,
    val removePlay: RemovePlayUseCase,
)

/** Every write that covers more than one episode, and their reversals, grouped likewise. */
class ProgressBulkMutations(
    val markSeasonAiredSeen: MarkSeasonAiredSeenUseCase,
    val markShowAiredSeen: MarkShowAiredSeenUseCase,
    val unmarkSeasons: UnmarkSeasonsUseCase,
    val undoBulkMark: UndoBulkMarkUseCase,
    val markPreviousSeen: MarkPreviousSeenUseCase,
    val markAllAiredSeen: MarkAllAiredSeenUseCase,
)
