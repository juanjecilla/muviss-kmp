package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.civilDateOf
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PersonId

/** The shelves Discover shows, in order (EPIC 54, ADR 0040). Read from a published file by [LineupParser]. */
data class Lineup(val shelves: List<Shelf>)

/** What kind of shelf it is. People will switch these off, not single shelves (#1134). */
enum class ShelfCategory(val key: String) {
    SEASONAL("seasonal"),
    EDITORIAL("editorial"),
    SPOTLIGHT("spotlight"),
    CHARTS("charts"),
    FOR_YOU("forYou"),
    GENRES("genres"),
    POPULAR("popular"),
}

/**
 * One row of Discover.
 *
 * [titles] is the name per language; a builtin shelf has none, because the app names it. An empty [regions] means
 * everywhere. [sourceKey] is the source as published, set titles included: it keys the stored titles, so an edited
 * shelf is a miss and never shows what the old source returned.
 */
data class Shelf(
    val id: String,
    val category: ShelfCategory,
    val titles: Map<String, String>,
    val window: ShelfWindow?,
    val regions: Set<String>,
    val source: ShelfSource,
    val sourceKey: String,
) {
    /** The name in [language] (a BCP 47 tag), else in its base language, else in English. */
    fun title(language: String): String? = titles[language] ?: titles[language.substringBefore('-')] ?: titles[FALLBACK_LANGUAGE]

    /** Whether the shelf is on show on the person's day [epochDay] in [region]. */
    fun isOnShow(epochDay: Long, region: String): Boolean = (regions.isEmpty() || region in regions) && window?.contains(epochDay) != false

    private companion object {
        const val FALLBACK_LANGUAGE = "en"
    }
}

/** When a shelf is on show, both ends included. Read against the person's own calendar day. */
sealed interface ShelfWindow {
    fun contains(epochDay: Long): Boolean

    /** The same days every year. One that ends before it starts wraps the year end. */
    data class Yearly(val from: MonthDay, val until: MonthDay) : ShelfWindow {
        override fun contains(epochDay: Long): Boolean {
            val day = civilDateOf(epochDay).let { MonthDay(it.month, it.day) }
            return if (from <= until) day in from..until else day >= from || day <= until
        }
    }

    /** Fixed dates. An end left out is open. */
    data class Once(val fromEpochDay: Long?, val untilEpochDay: Long?) : ShelfWindow {
        override fun contains(epochDay: Long): Boolean = (fromEpochDay == null || epochDay >= fromEpochDay) && (untilEpochDay == null || epochDay <= untilEpochDay)
    }
}

data class MonthDay(val month: Int, val day: Int) : Comparable<MonthDay> {
    override fun compareTo(other: MonthDay): Int = compareValuesBy(this, other, MonthDay::month, MonthDay::day)
}

/** Where a shelf's titles come from. */
sealed interface ShelfSource {
    /** A section the app already has. */
    data class Builtin(val section: BuiltinShelf) : ShelfSource

    /** Named titles, in the order to show them. */
    data class Titles(val ids: List<MediaId>) : ShelfSource

    data class Discover(val type: MediaType, val filters: ShelfFilters) : ShelfSource

    /** A person's released work, best known first; [department] narrows it to one kind of credit. */
    data class Person(val id: PersonId, val department: PersonDepartment?) : ShelfSource

    data class TmdbCollection(val id: Long) : ShelfSource

    data class TmdbList(val id: Long) : ShelfSource

    data class Chart(val chart: ShelfChart, val type: MediaType) : ShelfSource
}

enum class BuiltinShelf(val key: String) {
    FOR_YOU("forYou"),
    MOVIE_GENRES("movieGenres"),
    TV_GENRES("tvGenres"),
    POPULAR_MOVIES("popularMovies"),
    POPULAR_TV("popularTv"),
}

/** [types] is what TMDB has the chart for. */
enum class ShelfChart(val key: String, val types: Set<MediaType>) {
    TRENDING_DAY("trending_day", setOf(MediaType.MOVIE, MediaType.TV)),
    TRENDING_WEEK("trending_week", setOf(MediaType.MOVIE, MediaType.TV)),
    TOP_RATED("top_rated", setOf(MediaType.MOVIE, MediaType.TV)),
    UPCOMING("upcoming", setOf(MediaType.MOVIE)),
    NOW_PLAYING("now_playing", setOf(MediaType.MOVIE)),
    AIRING_TODAY("airing_today", setOf(MediaType.TV)),
    ON_THE_AIR("on_the_air", setOf(MediaType.TV)),
}

/** The crew [jobs] a department covers, as TMDB names them. Acting is not a job: it is the other half of a filmography. */
enum class PersonDepartment(val key: String, val jobs: Set<String>) {
    ACTING("Acting", emptySet()),
    DIRECTING("Directing", setOf("Director", "Co-Director", "Series Director")),
    WRITING("Writing", setOf("Writer", "Screenplay", "Story", "Teleplay", "Novel")),
}

enum class ShelfSort(val key: String) {
    POPULARITY("popularity"),
    RATING("rating"),
    NEWEST_FIRST("newest_first"),
}

/** A discover shelf's filters. The watch region is not among them: a shelf uses the person's. */
data class ShelfFilters(
    val genreIds: Set<String> = emptySet(),
    val keywordIds: Set<Long> = emptySet(),
    val watchProviderIds: Set<Int> = emptySet(),
    /** Production companies, any of. */
    val companyIds: Set<Long> = emptySet(),
    /** The networks a show first aired on. Shows only: TMDB has no such filter for films. */
    val networkIds: Set<Long> = emptySet(),
    val originalLanguage: String? = null,
    val releasedOnOrAfterEpochDay: Long? = null,
    val releasedOnOrBeforeEpochDay: Long? = null,
    val minVoteCount: Int? = null,
    val sort: ShelfSort = ShelfSort.POPULARITY,
)

/** The one production company or TV network a studio page lists (#1139). */
data class Studio(val id: Long, val type: MediaType, val isNetwork: Boolean) {
    /** Everything [id] has of [type], most popular first. */
    val source: ShelfSource.Discover
        get() = ShelfSource.Discover(type, if (isNetwork) ShelfFilters(networkIds = setOf(id)) else ShelfFilters(companyIds = setOf(id)))
}

/**
 * The studio whose page a shelf's header opens: a discover shelf of exactly one company or network. One narrowed by
 * anything but a sort or a vote floor is not the whole of a studio, so it keeps its own page.
 */
val ShelfSource.studio: Studio?
    get() {
        if (this !is ShelfSource.Discover) return null
        val named = filters.companyIds.size + filters.networkIds.size
        val others = filters.copy(companyIds = emptySet(), networkIds = emptySet(), minVoteCount = null, sort = ShelfSort.POPULARITY)
        if (named != 1 || others != ShelfFilters()) return null
        val network = filters.networkIds.singleOrNull()
        return Studio(network ?: filters.companyIds.single(), type, isNetwork = network != null)
    }

/** Where the Lineup in force comes from: the last good published copy, else the one shipped in the app. */
interface LineupRepository {
    /** The provider region the person set, which shelves are targeted by. */
    fun region(): String

    /** The Lineup to show now. Reads local copies only. */
    suspend fun lineup(): Lineup

    /** Fetches the published Lineup unless it was checked recently. Never throws for a failure: the last copy stays. */
    suspend fun refreshIfStale()
}
