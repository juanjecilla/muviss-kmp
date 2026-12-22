package com.codingpit.muviss.core.network

import com.codingpit.muviss.models.MediaType

/** How TMDB orders a discover page. The date sort is named per type, like the date filters. */
enum class DiscoverSort(private val movieValue: String, private val tvValue: String = movieValue) {
    POPULARITY("popularity.desc"),
    RATING("vote_average.desc"),
    NEWEST_FIRST("primary_release_date.desc", "first_air_date.desc"),
    ;

    /** TMDB's `sort_by` value for a `/discover/{movie|tv}` request. */
    fun tmdbValue(type: MediaType): String = if (type == MediaType.MOVIE) movieValue else tvValue
}

/**
 * Everything a Next Pick session can ask `/discover` for (EPIC 51, ADR 0032). Plain data; every field
 * defaults to "no constraint", so an empty [DiscoverFilters] is today's popular-titles browse.
 *
 * Dates are epoch days, like everywhere else in the app (there is no date-time library); the provider
 * formats them the way TMDB wants. Not every filter exists for both types: TMDB has no certification
 * filter for shows, and the provider leaves it out rather than guess (see [certifications]).
 */
data class DiscoverFilters(
    /** Titles in *any* of these genres (TMDB's `|`). */
    val genreIds: Set<String> = emptySet(),
    /** Left out server-side, so a page is not thinned after the fact. An id also in [genreIds] is ignored: choosing a genre beats muting it. */
    val excludedGenreIds: Set<String> = emptySet(),
    /** Titles tagged with *any* of these TMDB keywords. */
    val keywordIds: Set<Long> = emptySet(),
    /** Titles made by *any* of these production companies. */
    val companyIds: Set<Long> = emptySet(),
    /** Shows first aired on *any* of these networks. TMDB has no such filter for films, so none is sent for them. */
    val networkIds: Set<Long> = emptySet(),
    val minRuntimeMinutes: Int? = null,
    val maxRuntimeMinutes: Int? = null,
    /** An ISO 639-1 code, matched against the title's original language. */
    val originalLanguage: String? = null,
    /** First release (a film) or first air date (a show), inclusive. */
    val releasedOnOrAfterEpochDay: Long? = null,
    val releasedOnOrBeforeEpochDay: Long? = null,
    /**
     * Streaming providers, TMDB ids, any of, counting subscription availability only (not rent or buy).
     * Needs [watchRegion]; without it TMDB ignores them, so the provider sends neither.
     */
    val watchProviderIds: Set<Int> = emptySet(),
    val watchRegion: String? = null,
    /** Films only: `certification_country` plus these ratings, any of. Shows have no such filter on TMDB. */
    val certificationCountry: String? = null,
    val certifications: Set<String> = emptySet(),
    /** Drops titles with too few votes to mean anything. */
    val minVoteCount: Int? = null,
    val sort: DiscoverSort = DiscoverSort.POPULARITY,
)
