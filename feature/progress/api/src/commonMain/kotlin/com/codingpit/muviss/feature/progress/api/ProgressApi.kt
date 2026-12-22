package com.codingpit.muviss.feature.progress.api

import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * How a title was completed (EPIC 51, ADR 0032). [FINISHED] is a movie watched or a show that has
 * ended and is fully seen; [CAUGHT_UP] is a show that is still airing and has no aired episode left
 * unseen. Same moment, different sentence: "you finished it" against "you're caught up".
 */
enum class CompletionKind { FINISHED, CAUGHT_UP }

/**
 * A title became Watched or Finished because the person ticked it in the app. Never emitted for an
 * import, a sync pull, a restore, reconciliation, a widget, Triage or any bulk mark: the person did
 * not just finish anything. Derived from the change in `WatchStatus`, never stored.
 */
data class Completion(val mediaId: MediaId, val kind: CompletionKind)

/**
 * One viewing of one episode (or of a movie, via [EpisodeId.forMovie]).
 *
 * Watching something again used to be unrepresentable — re-ticking a seen
 * episode simply un-ticked it. Each viewing is now its own row carrying the
 * moment it happened, which is what lets the app answer "how many times, and
 * when" rather than only "yes or no". See ADR 0011.
 */
data class EpisodePlay(
    val episodeId: EpisodeId,
    val watchedAtEpochMs: Long,
) {
    companion object {
        /**
         * The id of the viewing of [episodeId] at [watchedAtEpochMs] (ADR 0013). Derived rather than allocated, so the
         * same viewing has the same id on every device, and a caller can name a viewing before it is written (#790).
         */
        fun idOf(episodeId: EpisodeId, watchedAtEpochMs: Long): String = "$episodeId@$watchedAtEpochMs"
    }
}

/**
 * One title the user is part-way through, with the next episode they have not
 * seen — the answer to "what do I watch next".
 *
 * Public as of EPIC 22 because three surfaces now render it: the Progress
 * tab, the Android widget and the iOS widget. It was a `:ui` type while the
 * Progress screen was the only caller; leaving it there would have meant each
 * new surface rebuilding the collection × catalog × ticks join for itself,
 * and three answers to a question that has one.
 *
 * [nextEpisode] is null both for a title fully caught up and for one whose
 * catalog is not available yet — a distinction no caller has needed, and one
 * a widget deliberately blurs into "open the app". A title whose only unseen
 * aired episodes are specials is not returned at all (see [hasOnlySpecialsLeft]).
 */
data class WatchNextItem(
    val mediaId: MediaId,
    val title: String,
    val posterUrl: String?,
    val nextEpisode: Episode?,
    val seenCount: Int = 0,
    val airedCount: Int = 0,
    /**
     * Whether this title's episode catalog is available (in memory or stored). False means the catalog has not
     * arrived yet, so [nextEpisode] and [airedCount] are unknown rather than "nothing": a widget says "open the
     * app" then, and never mistakes it for a caught-up title.
     */
    val catalogLoaded: Boolean = false,
) {
    /** Fraction of aired episodes seen, for the row's progress bar; null when nothing aired. */
    val progress: Float? get() = if (airedCount > 0) seenCount / airedCount.toFloat() else null

    /**
     * True when the catalog has loaded and the only aired episodes left unseen are season 0 specials (ADR 0037).
     * [nextEpisode] is then null, so there is nothing to name, and Watch Next and the Progress tab leave the title
     * out rather than prompt for a special. An unloaded catalog is never "only specials".
     */
    val hasOnlySpecialsLeft: Boolean get() = catalogLoaded && nextEpisode == null && airedCount > seenCount
}

/**
 * A title's "next" answer for one screen (Detail's primary button, ADR 0037): [aired] is the next aired episode
 * still unseen, which is what a tick writes; [announced] is the next unseen episode whose air date is still ahead.
 */
data class NextEpisodes(
    val aired: Episode?,
    val announced: Episode?,
    /** The first aired season-0 special not yet seen, when every regular episode is (ADR 0037, #797). Never [aired]. */
    val unseenSpecial: Episode? = null,
    /** Whether any episode, special or regular, has aired by today. Zero aired means "not aired yet", not caught up. */
    val anyAired: Boolean = false,
) {
    companion object {
        val NONE = NextEpisodes(aired = null, announced = null)

        /** The one derivation every "next" answer goes through, so Detail and Progress read the same ordering. */
        fun of(seasons: List<Season>, seen: Set<EpisodeId>, todayEpochDay: Long): NextEpisodes = NextEpisodes(
            aired = EpisodeOrdering.nextUnseen(seasons, seen, todayEpochDay),
            announced = EpisodeOrdering.nextAnnounced(seasons, seen, todayEpochDay),
            unseenSpecial = EpisodeOrdering.firstUnseenSpecial(seasons, seen, todayEpochDay),
            anyAired = EpisodeOrdering.airedBy(seasons, todayEpochDay).isNotEmpty(),
        )
    }
}

/**
 * Public contract of the progress feature. Peers (search's `DetailScreen`,
 * collection's status derivation) depend on this module only — never
 * progress's domain/data/ui — to tick episodes and read watched state without
 * knowing anything about how progress is stored.
 */
interface ProgressApi {
    /** Seen episode ids for [mediaId] (movies use the single id from [EpisodeId.forMovie]). */
    fun observeSeenEpisodes(mediaId: MediaId): Flow<Set<EpisodeId>>

    /**
     * The next-episode answer for a title whose [seasons] the caller already holds (Detail reads them from
     * TMDB, which can be fresher than the stored catalog), against its [seen] set. Pure: no read, no write.
     *
     * It is the same ordering [observeWatchNext] uses ([EpisodeOrdering]), so Detail's button and the Progress
     * tab cannot disagree about which episode is next. Specials are never returned.
     */
    fun nextEpisodes(seasons: List<Season>, seen: Set<EpisodeId>, todayEpochDay: Long): NextEpisodes = NextEpisodes.of(seasons, seen, todayEpochDay)

    /**
     * Every title currently being watched, each with its next unseen aired
     * episode, ordered as the Progress tab orders them.
     *
     * Reactive end to end: ticking an episode — from any surface — advances
     * the item, and a title leaving `Watching` drops out. The catalog behind
     * it is read from local storage before the network (ADR 0015), so this
     * answers offline, which is the only reason a home-screen widget can
     * render at all.
     */
    fun observeWatchNext(): Flow<List<WatchNextItem>>

    /**
     * Re-fetches and stores the episode catalog of every title being
     * watched — the background-refresh entry point (ADR 0015).
     *
     * Called from the platform hosts' existing 12-hour refresh, so the
     * widgets keep naming the right episode as new ones air without the app
     * ever being opened. Failures are absorbed per title: a catalog that
     * cannot be refreshed keeps the one already stored.
     */
    suspend fun refreshWatchNextCatalogs()

    /**
     * [mediaId]'s stored episode catalog (the `episode` cache, ADR 0015), or
     * null when nothing is stored — what offline-first Detail renders before
     * the network answers (EPIC 30, #73). Never fetches.
     */
    suspend fun storedSeasons(mediaId: MediaId): List<Season>? = null

    /**
     * Every distinct epoch-day (the person's local day, [com.codingpit.muviss.core.common.todayEpochDay]'s
     * convention, #675) carrying at least one recorded viewing, across every title —
     * the raw calendar the profile feature derives its watch-streak stat from.
     *
     * Read from the play history (ADR 0011), not from tick timestamps. Under
     * the old reading, watching an old episode again *moved* its day to today
     * instead of adding one, silently erasing a past streak day; now each
     * viewing contributes its own. Undoing a viewing still removes its day if
     * nothing else shares it.
     */
    fun observeSeenActivityEpochDays(): Flow<Set<Long>>

    /** How many times each episode of [mediaId] has been watched; absent means never. */
    fun observePlayCounts(mediaId: MediaId): Flow<Map<EpisodeId, Int>>

    /** Every recorded viewing of [episodeId], newest first — episode detail's watch history. */
    fun observePlays(episodeId: EpisodeId): Flow<List<EpisodePlay>>

    /**
     * How many *rewatches* each title has accumulated since [sinceEpochMs]
     * (0 for all time) — the profile's "most rewatched" ranking.
     *
     * A rewatch is a viewing that has an earlier viewing of the same episode
     * behind it, at any date. The bound applies to the rewatch itself and
     * never to the first viewing, so an episode first seen last December and
     * watched again in March counts as a rewatch *in March* rather than
     * disappearing at the year boundary. A show's number therefore counts
     * episode rewatches and a film's counts viewings beyond the first; a
     * first watch-through scores zero however long the show is. See ADR 0012.
     *
     * Titles no longer in the library are still reported here — filtering to
     * the library is the caller's decision, and the profile ranking makes it
     * by joining these counts onto what the collection holds.
     */
    fun observeRewatchCounts(sinceEpochMs: Long): Flow<Map<MediaId, Int>>

    /**
     * The timestamp of every rewatch since [sinceEpochMs], across every
     * title — the raw input the profile's rewatch trend buckets into months.
     * Same definition of "rewatch" as [observeRewatchCounts].
     */
    fun observeRewatchTimestamps(sinceEpochMs: Long): Flow<List<Long>>

    /**
     * Ticks a single episode, e.g. a per-episode checkmark in Detail.
     *
     * `true` records a first viewing and is idempotent — re-asserting "seen"
     * is not the same as saying "watched again", which is [recordPlay].
     * `false` clears the episode's history outright.
     */
    suspend fun setEpisodeSeen(episodeId: EpisodeId, seen: Boolean)

    /** "I watched this again": adds a viewing, leaving the ones before it intact. */
    suspend fun recordPlay(episodeId: EpisodeId)

    /**
     * "I ticked that by mistake": drops the most recent viewing only. An
     * episode watched three times goes to two and stays seen; one watched
     * once becomes unseen. Never destroys history behind the mistake — that
     * is [clearPlays], which episode detail offers explicitly.
     */
    suspend fun removeLatestPlay(episodeId: EpisodeId)

    /** Forgets every viewing of [episodeId] and un-ticks it. */
    suspend fun clearPlays(episodeId: EpisodeId)

    /**
     * Ticks each of [episodeIds] as seen. An episode with no viewing yet gets one, stamped [watchedAtEpochMs], whose id
     * is [EpisodePlay.idOf] of the same arguments: a caller that records that id before calling can take exactly this
     * viewing back with [removePlay] (triage undo, #790). An episode that already has a viewing is only re-asserted seen.
     */
    suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long)

    /**
     * Takes back the one viewing whose id is [playId] and nothing else (#790). Soft, so the removal syncs and a later
     * rewatch of the same episode survives. The episode is un-ticked only when no other viewing of it remains. An id
     * that names no live viewing, such as one already removed or a legacy id, changes nothing.
     */
    suspend fun removePlay(playId: String)

    /**
     * Marks every episode of [season] that has aired by [todayEpochDay] as
     * seen, and only those, returning the ids it actually ticked so an undo
     * can take back exactly that.
     *
     * Aired-only is not a nicety. Ticking a season's unaired episodes makes
     * `seenEpisodes` exceed `airedEpisodes`, and
     * [WatchProgress][com.codingpit.muviss.core.model.WatchProgress]
     * `require`s otherwise — so the library screen would throw the next time
     * it derived that title's status. Already-seen episodes are skipped
     * rather than re-played: catching up on a season is not a rewatch.
     */
    suspend fun markSeasonAiredSeen(season: Season, todayEpochDay: Long): List<EpisodeId>

    /** [markSeasonAiredSeen] across every season of a show — the "mark whole show seen" action. */
    suspend fun markShowAiredSeen(seasons: List<Season>, todayEpochDay: Long): List<EpisodeId>

    /** Reverses [markSeasonAiredSeen]: drops the most recent viewing of each seen episode in [season]. */
    suspend fun unmarkSeason(season: Season)

    /** Reverses [markShowAiredSeen] across every season. */
    suspend fun unmarkShow(seasons: List<Season>)

    /** Takes back exactly the ids a bulk mark reported writing — the undo snackbar's action. */
    suspend fun undoBulkMark(episodeIds: List<EpisodeId>)

    /**
     * Marks every episode at or before [target] across [seasons] that has aired as seen — the "catch me up" action —
     * and returns exactly the ids it ticked, so its undo can take back those and nothing else. Unaired and undated
     * episodes are never ticked (ADR 0005, #1215). Already-seen episodes keep the history they have and are not in the
     * result, so a catch-up that ticks nothing returns an empty list.
     */
    suspend fun markPreviousSeen(seasons: List<Season>, target: EpisodeId): List<EpisodeId>

    /**
     * Marks every episode that has aired by [todayEpochDay] as seen, and
     * nothing else — the "I am fully up to date" action triage's `CaughtUp`
     * verdict uses. Unlike [markPreviousSeen] this never ticks an unaired or
     * undated episode, which would make seen exceed aired and break status
     * derivation (ADR 0005).
     */
    suspend fun markAllAiredSeen(seasons: List<Season>, todayEpochDay: Long)

    /**
     * Un-ticks every episode (or the movie tick) for [mediaId]. Triage's undo
     * uses it to reverse the progress a verdict wrote; without it, taking back
     * a "caught up" swipe would leave the title reading as fully watched.
     */
    suspend fun clearProgress(mediaId: MediaId)

    /** Toggles a movie's watched flag. */
    suspend fun setMovieWatched(mediaId: MediaId, watched: Boolean)

    /**
     * What [tickEpisode] and [tickMovie] emit when the tick finished a title: one [Completion] per
     * completing tick, nothing for anything else. Hot and shared; the app shell collects it for the
     * store review prompt (#410). A Completion nobody is collecting for is dropped, not queued.
     */
    val completions: Flow<Completion> get() = emptyFlow()

    /**
     * [setEpisodeSeen] for a tick the person makes by hand in the app (the Progress tab, Detail's
     * checkmark). The only difference is that finishing the title emits a [Completion]. The widgets,
     * Triage, import and every bulk write keep calling [setEpisodeSeen], which is silent by
     * construction rather than by a filter someone has to keep right.
     */
    suspend fun tickEpisode(episodeId: EpisodeId, seen: Boolean) = setEpisodeSeen(episodeId, seen)

    /**
     * [tickEpisode] for a screen that shows the title's catalog: the library snapshot's aired count is raised
     * to cover [displayed] (which can be newer than the stored catalog) in the same transaction as the tick
     * (ADR 0037, #1125). Unticking never raises.
     */
    suspend fun tickEpisode(episodeId: EpisodeId, seen: Boolean, displayed: List<Season>) = tickEpisode(episodeId, seen)

    /**
     * Applies [tick] to [mediaId], bringing the title into the library first when it is absent (from [details]) or back
     * when it was removed (its row is restored), in one transaction: a failure leaves neither (ADR 0037). [details] may
     * be null only for a title that is saved or removed. Returns null, and writes nothing, when the title is absent and
     * [details] is null: there is nothing to add it from (#1183). Single and movie ticks report a Completion as
     * [tickEpisode] and [tickMovie] do. Fakes that never tick an unsaved title need not implement it.
     */
    suspend fun tickAddingToLibrary(mediaId: MediaId, details: MediaDetails?, tick: LibraryTick, catalog: CatalogToken? = null): LibraryTickResult? = throw UnsupportedOperationException("tickAddingToLibrary")

    /**
     * Publishes [seasons] as [mediaId]'s episode catalog, to the stored copy and to What's next, under [token] (see
     * [CatalogToken]). Called after the write that displayed the catalog has committed (ADR 0037, #1273).
     * [unavailableSeasons] are the details' `unavailableSeasons`, whose stored episodes are kept (ADR 0015, #1781). Fakes
     * that have no catalog need not implement it.
     */
    suspend fun publishCatalog(mediaId: MediaId, seasons: List<Season>, unavailableSeasons: Set<Int>, token: CatalogToken): Unit = throw UnsupportedOperationException("publishCatalog")

    /** The catalog token for [mediaId], taken now. A screen takes it before its details load and passes it to [tickAddingToLibrary]. */
    fun catalogToken(mediaId: MediaId): CatalogToken = CatalogToken(mediaId, erasures = 0L, revision = UNKNOWN_REVISION)

    /**
     * Runs [block] as one database transaction that the progress writes inside it join (ADR 0010, #1076). The triage
     * verdict uses it to add, claim and tick together. [block] stays on the database dispatcher: no network, no Flow
     * collection, no dispatcher switch. Fakes that have no database need not override it.
     */
    suspend fun <T> inTransaction(block: suspend () -> T): T = block()

    /** [setMovieWatched] for a tick the person makes by hand; see [tickEpisode]. */
    suspend fun tickMovie(mediaId: MediaId, watched: Boolean) = setMovieWatched(mediaId, watched)
}
