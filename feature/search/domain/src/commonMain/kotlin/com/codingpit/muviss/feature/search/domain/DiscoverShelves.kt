package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.localTodayEpochDay
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonSummary

/** What a shelf's stored titles are filed under: the shelf, and the source and region that produced them. */
data class ShelfKey(val shelfId: String, val source: String)

/**
 * The Lineup's shelves and their titles (EPIC 54), with Discover's own cache policy ([DiscoverFeed]): each page is
 * stored raw for [DiscoverFeed.TTL_MS], and Muted Genres are applied at read, so a mute change needs no request and
 * an old copy still shows offline. A builtin shelf has no titles here: Discover already loads those sections.
 *
 * One instance for the app: it remembers the shelves on screen, which a shelf's own page is opened from.
 */
class DiscoverShelves(
    private val lineups: LineupRepository,
    private val repository: SearchRepository,
    private val cache: DiscoverCache,
    private val clock: AppClock,
    private val erasures: DataEraseFence = DataEraseFence(),
) {
    /**
     * The people shelves' answers. Memory only, on purpose: nothing about a Person is stored (#1138), so these have no
     * Shelf Copy and a first load offline draws no row.
     */
    private val people = mutableMapOf<Pair<ShelfKey, String>, Saved<List<PersonSummary>>>()

    /** The shelves [onShow] last answered with. */
    private var shown: List<Shelf> = emptyList()

    /** The language the shelves are named and filled in now. */
    fun language(): String = cache.language()

    /** The region that decides which shelves show, and what charts and streaming services answer. */
    fun region(): String = lineups.region()

    /** The shelves on show today, in the person's region, in the Lineup's order. */
    suspend fun onShow(): List<Shelf> {
        val lineup = lineups.lineup()
        val today = clock.localTodayEpochDay()
        val region = lineups.region()
        return lineup.shelves.filter { it.isOnShow(today, region) }.also { shown = it }
    }

    /**
     * The shelf [id] as Discover shows it, even when a Lineup stored since has changed or dropped it: the row and its
     * page must agree. After a restart nothing has been shown yet, so it is read from the Lineup, whatever its dates.
     */
    suspend fun shelf(id: String): Shelf? = shown.firstOrNull { it.id == id } ?: lineups.lineup().shelves.firstOrNull { it.id == id }

    /** Fetches a newer Lineup if one is due. It shows the next time [onShow] is read, never under the person's finger. */
    suspend fun refreshLineup() = lineups.refreshIfStale()

    /** [shelf]'s row from the stored copy alone, of any age. Empty when there is none, or too little of it to show. */
    suspend fun stored(shelf: Shelf, muted: MutedGenres): List<MediaSummary> {
        val language = cache.language()
        val pages = readPages(muted) { page -> cache.shelf(keyOf(shelf), page, language)?.value }
        return row(pages, muted)
    }

    /**
     * [shelf]'s row, asking TMDB for the pages that are missing or past their time, or for all of them when [forced].
     * A page that fails keeps its stored copy. Fails only when there is nothing at all to show for the first page.
     */
    suspend fun load(shelf: Shelf, muted: MutedGenres, forced: Boolean = false): Result<List<MediaSummary>> {
        val run = startRun()
        var failure: Throwable? = null
        val pages = readPages(muted) { page -> page(run, shelf, page, forced).onFailure { failure = it }.getOrNull() }
        failure?.let { if (pages.isEmpty()) return Result.failure(it) }
        return Result.success(row(pages, muted))
    }

    /** [shelf]'s faces from memory, of any age. Empty when there is none, or too few to show. */
    fun heldPeople(shelf: Shelf): List<PersonSummary> = people[keyOf(shelf) to cache.language()]?.value.orEmpty().faces()

    /**
     * The faces of a [ShelfSource.TrendingPeople] shelf, asking TMDB when the held answer is missing or past its time,
     * or when [forced]. A failed request keeps the held answer, and fails only when there is none. Muted Genres say
     * nothing about a person, so they are not applied.
     */
    suspend fun loadPeople(shelf: Shelf, forced: Boolean = false): Result<List<PersonSummary>> {
        val source = shelf.source as ShelfSource.TrendingPeople
        val key = keyOf(shelf) to cache.language()
        val held = people[key]
        val now = clock.nowEpochMs()
        if (held != null && !forced && now - held.fetchedAtEpochMs in 0..DiscoverFeed.TTL_MS) return Result.success(held.value.faces())
        val answer = repository.trendingPeople(source.window).onSuccess { people[key] = Saved(it, now) }
        return (if (held != null && answer.isFailure) Result.success(held.value) else answer).map { it.faces() }
    }

    private fun List<PersonSummary>.faces() = takeIf { it.size >= MIN_TITLES }.orEmpty()

    /** One page of [shelf]'s grid. The pages the row reads come from the same copy; later ones are not stored. */
    suspend fun gridPage(shelf: Shelf, page: Int, muted: MutedGenres): Result<PagedResult<MediaSummary>> = page(startRun(), shelf, page, forced = false)
        .map { it.copy(items = it.items.distinctBy(MediaSummary::id).filterNot(muted::hides)) }

    private fun startRun() = DiscoverRun(cache.language(), erasures.request(), clock.nowEpochMs())

    /** Reads pages until the row is full enough after muting, there are no more, or the budget is spent. */
    private suspend fun readPages(muted: MutedGenres, read: suspend (Int) -> PagedResult<MediaSummary>?): List<PagedResult<MediaSummary>> {
        val pages = mutableListOf<PagedResult<MediaSummary>>()
        do {
            pages += read(pages.size + 1) ?: break
            val enough = visible(pages, muted).size >= DiscoverFeed.SHELF_MIN_TITLES
        } while (!enough && pages.last().hasMore && pages.size < DiscoverFeed.MAX_SHELF_PAGES)
        return pages
    }

    private fun visible(pages: List<PagedResult<MediaSummary>>, muted: MutedGenres) = pages.flatMap { it.items }.distinctBy { it.id }.filterNot(muted::hides)

    private fun row(pages: List<PagedResult<MediaSummary>>, muted: MutedGenres) = visible(pages, muted).takeIf { it.size >= MIN_TITLES }.orEmpty()

    private suspend fun page(run: DiscoverRun, shelf: Shelf, page: Int, forced: Boolean): Result<PagedResult<MediaSummary>> {
        val key = keyOf(shelf)
        val stored = cache.shelf(key, page, run.language)
        val now = run.startedAtEpochMs
        // A stamp from the future (the clock was set back) is not a fresh one.
        if (stored != null && !forced && now - stored.fetchedAtEpochMs in 0..DiscoverFeed.TTL_MS) return Result.success(stored.value)
        val answer = fetch(shelf.source, page)
        answer.onSuccess { result ->
            if (page > DiscoverFeed.MAX_SHELF_PAGES) return@onSuccess
            erasures.write(run.erasure) {
                cache.saveShelf(key, page, result, now, run.language)
                if (page == 1) cache.pruneShelves(olderThanEpochMs = now - KEPT_FOR_MS)
            }
        }
        return if (answer.isFailure && stored != null) Result.success(stored.value) else answer
    }

    private suspend fun fetch(source: ShelfSource, page: Int): Result<PagedResult<MediaSummary>> = when (source) {
        is ShelfSource.Person -> repository.person(source.id).map { PagedResult(work(it, source.department), page = 1, totalPages = 1) }
        else -> repository.shelf(source, page)
    }

    /** The person's released titles in [department], or in their main one, the most voted first. */
    private fun work(person: PersonDetails, department: PersonDepartment?): List<MediaSummary> {
        val filmography = FilmographyOrganizer.organize(person, clock.localTodayEpochDay())
        val credits = when (department) {
            null -> if (filmography.startsOnActing) filmography.acting else filmography.crew
            PersonDepartment.ACTING -> filmography.acting
            else -> filmography.crew.filter { entry -> entry.roles.any { it in department.jobs } }
        }
        return credits.filter { it.releaseEpochDay != null && !it.upcoming }.sortedByDescending { it.voteCount }.map { it.title }
    }

    /** The region is part of it: charts and streaming services answer differently in each. */
    private fun keyOf(shelf: Shelf) = ShelfKey(shelf.id, "${shelf.sourceKey}|${lineups.region()}")

    companion object {
        /** A row with fewer titles, or faces, than this hides. `scripts/lineup/validate.rb` refuses a list that starts out shorter. */
        const val MIN_TITLES = 6

        /** Stored shelves older than this belong to a season or a Lineup that is over. */
        private const val KEPT_FOR_MS = 30L * 24 * 60 * 60 * 1000
    }
}
