package com.codingpit.muviss.feature.triage.domain

import com.codingpit.muviss.core.common.flags.SnoozePlacement
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Which slice of the catalogue the deck is drawing from. */
data class DeckFilter(
    /** null = both, interleaved. */
    val type: MediaType? = null,
    val genreId: String? = null,
    /**
     * Genres left out of the deck (Muted Genres, ADR 0031), already resolved against the "show muted"
     * chip. Not a *selection* like [type] and [genreId]: it never counts as a filter the user applied.
     */
    val muted: MutedGenres = MutedGenres.NONE,
) {
    /** The user narrowed the deck by type or genre. Muting alone does not count. */
    val isNarrowed: Boolean get() = type != null || genreId != null
}

/** How far into each catalogue the deck has read. Opaque to the UI; just pass it back. */
data class DeckCursor(
    val moviePage: Int = 1,
    val tvPage: Int = 1,
    val moviesExhausted: Boolean = false,
    val tvExhausted: Boolean = false,
) {
    fun exhaustedFor(filter: DeckFilter): Boolean = when (filter.type) {
        MediaType.MOVIE -> moviesExhausted
        MediaType.TV -> tvExhausted
        null -> moviesExhausted && tvExhausted
    }

    /** The next page to read for [type]. */
    fun pageFor(type: MediaType): Int = if (type == MediaType.MOVIE) moviePage else tvPage
}

/**
 * The Snoozes that have come due, and where they should re-enter the deck
 * (EPIC 42, ADR 0023). One value rather than two parameters: the cards and the
 * policy for placing them are only ever meaningful together.
 */
data class DueSnoozes(
    val cards: List<MediaSummary> = emptyList(),
    val placement: SnoozePlacement = SnoozePlacement.DEFAULT,
)

/**
 * A batch of cards plus where to resume.
 *
 * [overflow] is what the batch read beyond what was asked for. The cursor has already moved past those
 * pages, so the caller must keep them (#722): dropping them would lose titles the catalogue will not
 * offer again from this cursor. [pageOf] gives the catalogue page each card came from, so a checkpoint
 * can record the earliest page still holding a card the person has not acted on. [pagesRead] is what the
 * refill budget counts.
 */
data class DeckBatch(
    val cards: List<MediaSummary>,
    val cursor: DeckCursor,
    val overflow: List<MediaSummary> = emptyList(),
    val pageOf: Map<MediaId, Int> = emptyMap(),
    val pagesRead: Int = 0,
) {
    val exhausted: Boolean get() = cards.isEmpty()
}

/**
 * The seam onto whatever supplies candidate titles. One implementation today
 * (`TmdbDeckSource`, TMDB's `/discover` ordered by popularity — dense with
 * titles a user certainly has an opinion about, which is what makes the
 * backfill phase work). Kept an interface so a taste-blended feed can be
 * swapped in without [DeckLoader] or the UI changing.
 */
interface DeckSource {
    /** [excludedGenreIds] are this [type]'s muted genre ids, sent to the source so a page is not thinned afterwards. */
    suspend fun page(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String> = emptySet()): Result<PagedResult<MediaSummary>>

    /** Genres to narrow the deck by. Failure is not fatal — the deck just offers no genre chips. */
    suspend fun genres(type: MediaType): Result<List<Genre>>

    /** The current card for [id], for a due Snooze's refresh (#1137). Failure keeps the stored card. */
    suspend fun summary(id: MediaId): Result<MediaSummary>
}

/**
 * Turns pages of catalogue into a deck: interleaves movies and TV, drops
 * anything the user has already ruled on or already has in their collection,
 * and keeps reading until it has enough cards to hand over.
 *
 * The refill loop is bounded by [MAX_PAGES_PER_BATCH]. Without it, a user deep
 * into their backfill — where nearly every candidate on every page is already
 * decided — would silently walk the entire catalogue in one call. A short
 * batch (or none) is returned with the advanced cursor; an empty batch does
 * not mean the catalogue is spent — [DeckCursor.exhaustedFor] does. The deck
 * view model calls again until it has cards or the cursor is exhausted.
 *
 * Since EPIC 42 it also merges in Snoozes that have come due. They are a
 * second source, not a filter: the catalogue is TMDB `/discover` by
 * popularity, so a title snoozed three months ago will not be on page 1 when
 * it comes back and there is no way to reach it except by holding onto it.
 */
class DeckLoader(private val source: DeckSource) {

    suspend fun load(
        filter: DeckFilter,
        cursor: DeckCursor,
        excluded: Set<MediaId>,
        dueSnoozes: DueSnoozes = DueSnoozes(),
        wanted: Int = DEFAULT_BATCH_SIZE,
    ): Result<DeckBatch> {
        val collected = mutableListOf<MediaSummary>()
        val seen = excluded.toMutableSet()
        val pageOf = mutableMapOf<MediaId, Int>()
        var pagesRead = 0
        var current = cursor
        val placement = dueSnoozes.placement

        // Due Snoozes obey the filter like anything else: narrowing the deck to
        // comedies should not smuggle a snoozed horror film back in.
        val returning = dueSnoozes.cards
            .filter { it.matches(filter) && seen.add(it.id) }
            .let { if (placement == SnoozePlacement.MIXED_IN) it.take(MAX_SNOOZES_PER_BATCH) else it.take(wanted) }

        // FIRST fills the batch before the catalogue is asked for anything, so
        // a short batch of returning titles is a complete answer.
        if (placement == SnoozePlacement.FIRST) collected += returning

        repeat(MAX_PAGES_PER_BATCH) {
            if (collected.size >= wanted || current.exhaustedFor(filter)) return@repeat
            val type = current.nextType(filter) ?: return@repeat
            val pageNumber = current.pageFor(type)

            // Browsing a genre shows it even when it is muted (ADR 0031), so the explicit pick is lifted
            // from the muted set; every other muted genre still applies inside it.
            val muted = filter.muted.without(type, filter.genreId)
            val page = source.page(type, pageNumber, filter.genreId, muted.forType(type))
                .getOrElse { return Result.failure(it) }
            pagesRead++

            // The source already excluded them; this is for a source that cannot (and for a row whose
            // genres TMDB filled in after the query). Only fresh candidates are filtered: due Snoozes
            // above are the user's own postponement and carry no genres.
            page.items
                .filter { !muted.hides(it) && seen.add(it.id) }
                .forEach {
                    collected += it
                    pageOf[it.id] = pageNumber
                }

            current = current.advance(type, lastPage = page.page >= page.totalPages)
        }

        // Fresh titles beyond the room left for them are not lost: they go back as overflow (#722), since
        // the cursor has already moved past their pages.
        val room = (wanted - returning.size).coerceAtLeast(0)
        val (merged, spill) = when (placement) {
            // Already at the front.
            SnoozePlacement.FIRST -> collected to emptyList()

            SnoozePlacement.LAST -> collected.take(room).plus(returning) to collected.drop(room)

            // Trimmed to leave room *before* mixing, so the truncation below
            // can never be what drops a returning title.
            SnoozePlacement.MIXED_IN -> collected.take(room).mixIn(returning) to collected.drop(room)
        }

        return Result.success(
            DeckBatch(
                cards = merged.take(wanted),
                cursor = current,
                overflow = merged.drop(wanted) + spill,
                pageOf = pageOf.toMap(),
                pagesRead = pagesRead,
            ),
        )
    }

    /**
     * Spreads [returning] through [this] at even intervals rather than
     * clustering them, so a long absence drains a couple of cards at a time
     * instead of burying discovery under everything that came due at once —
     * the failure ADR 0010 calls "a tidied-up library resurfacing card by
     * card". With an empty catalogue side this degrades to the returning
     * titles alone, which is correct: they are still the honest answer.
     *
     * Slots are computed over the merged length so every returning title lands
     * *inside* the batch. Appending the remainder instead put the last one past
     * `wanted`, where the caller's `take` silently dropped it.
     */
    private fun List<MediaSummary>.mixIn(returning: List<MediaSummary>): List<MediaSummary> {
        if (returning.isEmpty()) return this
        if (isEmpty()) return returning

        val total = size + returning.size
        // Never slot 0: the first card of a refill should be a new one, or
        // opening the deck looks like nothing has changed.
        val slots = returning.indices.map { i -> maxOf(1, ((i + 1) * total) / (returning.size + 1)) }.toSet()
        val fresh = ArrayDeque(this)
        val queue = ArrayDeque(returning)
        return (0 until total).map { index ->
            val takeReturning = index in slots && queue.isNotEmpty()
            if (takeReturning || fresh.isEmpty()) queue.removeFirst() else fresh.removeFirst()
        }
    }

    /**
     * The current card for the Snoozes at the head of [due] (#1137), keyed by id. Bounded like everything a due
     * Snooze costs: at most [MAX_SNOOZES_PER_BATCH] lookups, all in flight together. Each lookup has its own
     * [REFRESH_BUDGET_MS] deadline, and all of them start together, so the wait is still bounded by one budget. A
     * lookup that fails, or has not answered at its deadline, is simply absent, while the lookups that did answer
     * are kept: one slow title must not discard its siblings' fresh cards. The caller then keeps the stored card for
     * the absent ones. Snoozes past the head keep their stored cards until they reach it on a later refill.
     */
    suspend fun currentCards(due: List<TriageSnooze>): Map<MediaId, MediaSummary> {
        val head = due.take(MAX_SNOOZES_PER_BATCH)
        if (head.isEmpty()) return emptyMap()
        return coroutineScope {
            head.map { snooze ->
                async {
                    val card = withTimeoutOrNull(REFRESH_BUDGET_MS) { source.summary(snooze.mediaId).getOrNull() }
                    card?.let { snooze.mediaId to it }
                }
            }.awaitAll().filterNotNull().toMap()
        }
    }

    private fun MediaSummary.matches(filter: DeckFilter): Boolean = filter.type == null || filter.type == type

    /**
     * Alternates movie/TV so a mixed deck never shows ten films in a row.
     * Falls back to whichever side still has pages once the other runs dry.
     */
    private fun DeckCursor.nextType(filter: DeckFilter): MediaType? = when (filter.type) {
        MediaType.MOVIE -> MediaType.MOVIE.takeUnless { moviesExhausted }

        MediaType.TV -> MediaType.TV.takeUnless { tvExhausted }

        null -> when {
            moviesExhausted && tvExhausted -> null
            moviesExhausted -> MediaType.TV
            tvExhausted -> MediaType.MOVIE
            moviePage <= tvPage -> MediaType.MOVIE
            else -> MediaType.TV
        }
    }

    private fun DeckCursor.advance(type: MediaType, lastPage: Boolean): DeckCursor = when (type) {
        MediaType.MOVIE -> copy(moviePage = moviePage + 1, moviesExhausted = lastPage)
        MediaType.TV -> copy(tvPage = tvPage + 1, tvExhausted = lastPage)
    }

    companion object {
        /** Enough to swipe through without a visible refill, small enough to load fast. */
        const val DEFAULT_BATCH_SIZE = 10

        /** Bounds one `load` call when almost everything on a page is already decided. */
        const val MAX_PAGES_PER_BATCH = 5

        /**
         * How many due Snoozes one MIXED_IN batch may carry. Two of ten: enough
         * that a backlog visibly drains, few enough that the deck still feels
         * like discovery rather than a replay of everything postponed.
         */
        const val MAX_SNOOZES_PER_BATCH = 2

        /**
         * How long a deck refill may wait on the card refresh of its due Snoozes (#1137). A slow or offline TMDB
         * costs this much at most, then the stored cards are shown; the deck is never held for longer.
         */
        const val REFRESH_BUDGET_MS = 2_000L
    }
}
