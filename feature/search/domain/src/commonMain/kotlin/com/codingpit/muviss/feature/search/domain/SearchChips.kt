package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Ten years of releases, from [startYear]. */
data class Decade(val startYear: Int) {
    val firstEpochDay: Long get() = epochDayOfCivil(startYear, 1, 1)
    val lastEpochDay: Long get() = epochDayOfCivil(startYear + YEARS - 1, 12, 31)

    companion object {
        private const val YEARS = 10
        private const val EARLIEST = 1920

        /** The decades to offer, [year]'s first. */
        fun upTo(year: Int): List<Decade> = (year / YEARS * YEARS downTo EARLIEST step YEARS).map(::Decade)
    }
}

/**
 * The Search Chips in force (EPIC 55): what to list, as the person put it together. People and keywords narrow (a title
 * has all of them); studios and genres widen (any of them). [genres] are [type]'s own.
 */
data class SearchChips(
    val type: MediaType = MediaType.MOVIE,
    val people: List<PersonSummary> = emptyList(),
    val keywords: List<Keyword> = emptyList(),
    val studios: List<Company> = emptyList(),
    val genres: List<Genre> = emptyList(),
    val decade: Decade? = null,
    val minRating: Int? = null,
    /** The original language, as an ISO 639-1 code. */
    val language: String? = null,
    val onMyServices: Boolean = false,
) {
    /**
     * Shows with a person: TMDB cannot filter shows by person, so the list is drawn from their Filmography. That has a
     * genre, a date and votes for each show but no keywords, studio, language or services, so those chips do nothing.
     */
    val fromFilmography: Boolean get() = type == MediaType.TV && people.isNotEmpty()

    /** The studio, when it is the only thing typed text was turned into: its own page can be opened. */
    val onlyStudio: Company? get() = studios.singleOrNull()?.takeIf { people.isEmpty() && keywords.isEmpty() }

    fun plus(person: PersonSummary): SearchChips = copy(people = (people + person).distinctBy { it.id })

    fun plus(keyword: Keyword): SearchChips = copy(keywords = (keywords + keyword).distinctBy { it.id })

    fun plus(studio: Company): SearchChips = copy(studios = (studios + studio).distinctBy { it.id })

    fun toggle(genre: Genre): SearchChips = copy(genres = if (genres.any { it.id == genre.id }) genres.filterNot { it.id == genre.id } else genres + genre)

    /**
     * The same chips over [type]. TMDB numbers each type's genres apart, so only the ones [offered] for it stay; a chip
     * that does nothing there is kept, for when the person switches back. With [offered] null, its list has not loaded:
     * every genre stays until [offering] can tell which ones it has.
     */
    fun over(type: MediaType, offered: List<Genre>?): SearchChips = when {
        type == this.type -> this
        offered == null -> copy(type = type)
        else -> copy(type = type).offering(offered)
    }

    /** The same chips with only the genres [offered] for [type]. */
    fun offering(offered: List<Genre>): SearchChips = copy(genres = offered.filter { o -> genres.any { it.id == o.id } })

    /** What to ask for, with [services] the person's own and [muted] what typed search leaves out. A chosen genre is never muted. */
    fun plan(services: Set<Int>, muted: MutedGenres): ChipPlan {
        val left = MutedGenres(muted.keys - genres.map { GenreKey(type, it.id) }.toSet())
        val minVotes = MIN_VOTES.takeIf { minRating != null }
        if (fromFilmography) return ChipPlan.PeoplesShows(people.map { it.id }, genres.map { it.id }.toSet(), decade, minRating, minVotes, left)
        return ChipPlan.Discover(
            type,
            ChipFilters(
                genreIds = genres.mapTo(linkedSetOf()) { it.id },
                excludedGenreIds = left.forType(type),
                personIds = people.mapTo(linkedSetOf()) { it.id },
                keywordIds = keywords.mapTo(linkedSetOf()) { it.id },
                studioIds = studios.mapTo(linkedSetOf()) { it.id },
                originalLanguage = language,
                releasedOnOrAfterEpochDay = decade?.firstEpochDay,
                releasedOnOrBeforeEpochDay = decade?.lastEpochDay,
                minRating = minRating,
                minVoteCount = minVotes,
                services = if (onMyServices) services else emptySet(),
            ),
            left,
        )
    }

    companion object {
        /** The ratings to offer, out of ten. */
        val RATINGS = listOf(6, 7, 8)

        /** A rating from fewer votes than this says little, so a title below it does not pass a rating chip. */
        const val MIN_VOTES = 50
    }
}

/** Where the titles for some [SearchChips] come from. Its own type, so that shows with a person can never reach `/discover`. */
sealed interface ChipPlan {
    val muted: MutedGenres

    data class Discover(val type: MediaType, val filters: ChipFilters, override val muted: MutedGenres) : ChipPlan

    /** The shows every one of [people] worked on, narrowed by what a Filmography knows about each. */
    data class PeoplesShows(
        val people: List<PersonId>,
        val genreIds: Set<String>,
        val decade: Decade?,
        val minRating: Int?,
        val minVoteCount: Int?,
        override val muted: MutedGenres,
    ) : ChipPlan
}

/** A chip search as `/discover` takes it. The watch region is not among them: it is always the person's. */
data class ChipFilters(
    /** Any of. */
    val genreIds: Set<String> = emptySet(),
    val excludedGenreIds: Set<String> = emptySet(),
    /** All of, films only. */
    val personIds: Set<PersonId> = emptySet(),
    /** All of. */
    val keywordIds: Set<Long> = emptySet(),
    /** Any of. */
    val studioIds: Set<Long> = emptySet(),
    val originalLanguage: String? = null,
    val releasedOnOrAfterEpochDay: Long? = null,
    val releasedOnOrBeforeEpochDay: Long? = null,
    val minRating: Int? = null,
    val minVoteCount: Int? = null,
    /** TMDB provider ids, any of. */
    val services: Set<Int> = emptySet(),
)

/** One page of the titles some chips ask for, most popular first. `shown` is the ids already on screen; see [withoutShown]. */
class ChipSearchUseCase(private val repository: SearchRepository) {
    suspend operator fun invoke(plan: ChipPlan, page: Int = 1, shown: Set<MediaId> = emptySet()): Result<PagedResult<MediaSummary>> {
        val answer = when (plan) {
            is ChipPlan.Discover -> repository.discoverByChips(plan.type, page, plan.filters)
            is ChipPlan.PeoplesShows -> peoplesShows(plan)
        }
        return answer.map { found -> found.copy(items = found.items.filterNot(plan.muted::hides).withoutShown(shown)) }
    }

    /** All of them at once: a person's credits come whole. The most voted first, which is as near to popular as credits get. */
    private suspend fun peoplesShows(plan: ChipPlan.PeoplesShows): Result<PagedResult<MediaSummary>> {
        val people = coroutineScope { plan.people.map { async { repository.person(it) } }.awaitAll() }
            .map { answer -> answer.getOrElse { return Result.failure(it) } }
        val shows = people
            .map { person -> person.credits.filter { it.title.type == MediaType.TV }.distinctBy { it.title.id } }
            .reduce { shared, next -> shared.filter { credit -> next.any { it.title.id == credit.title.id } } }
            .filter { credit ->
                val day = credit.releaseEpochDay
                (plan.genreIds.isEmpty() || credit.title.genreIds.any { it in plan.genreIds }) &&
                    (plan.decade == null || (day != null && day in plan.decade.firstEpochDay..plan.decade.lastEpochDay)) &&
                    (plan.minRating == null || (credit.title.rating ?: 0.0) >= plan.minRating) &&
                    credit.voteCount >= (plan.minVoteCount ?: 0)
            }
            .sortedByDescending { it.voteCount }
        return Result.success(PagedResult(shows.map { it.title }, page = 1, totalPages = 1))
    }
}

/** What typed text could become a chip or open a page. Asked for from [MIN_LENGTH] characters: a shorter text names too much. */
class SearchEntitiesUseCase(private val repository: SearchRepository) {
    suspend operator fun invoke(query: String): FoundEntities = query.trim().let { if (it.length < MIN_LENGTH) FoundEntities() else repository.entities(it) }

    companion object {
        const val MIN_LENGTH = 3
    }
}
