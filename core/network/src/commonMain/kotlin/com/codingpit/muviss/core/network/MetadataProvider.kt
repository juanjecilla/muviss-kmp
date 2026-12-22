package com.codingpit.muviss.core.network

import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.FilmSeries
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.TitleImages
import com.codingpit.muviss.models.WatchProvider
import com.codingpit.muviss.models.WatchProviders

/**
 * The extensibility seam for external media sources. TMDB is the only
 * implementation today ([com.codingpit.muviss.core.network.tmdb.TmdbProvider]);
 * TVmaze/Trakt/etc. plug in later by implementing this interface and registering
 * with the [MetadataProviderRegistry] — no change to the domain or UI.
 *
 * [discover], [genres], [watchProviders], [recommendations] and [similar]
 * default to an empty result so a provider that has no equivalent (e.g. one
 * with no watch-provider data) need not implement them; TMDB overrides all
 * five.
 */
interface MetadataProvider {
    val source: SourceId

    suspend fun search(query: String, page: Int = 1): PagedResult<MediaSummary>

    /**
     * What else [search]'s text can name: people, keywords, film series and production companies, the first page of
     * each in the source's own order. Four calls, so a caller can show the ones that answered. Default to empty, so a
     * source with no such search need not implement them.
     */
    suspend fun searchPeople(query: String): List<PersonSummary> = emptyList()

    suspend fun searchKeywords(query: String): List<Keyword> = emptyList()

    suspend fun searchFilmSeries(query: String): List<FilmSeries> = emptyList()

    suspend fun searchCompanies(query: String): List<Company> = emptyList()

    suspend fun trending(): List<MediaSummary>

    suspend fun details(id: MediaId): MediaDetails

    /**
     * The card for [id] (title, year, poster, overview, rating, genres) and nothing else: one request for
     * the title, with no appended seasons, credits or external ids, so it costs the same for a show as for
     * a film. [details] is the full page; this is what a stored snapshot needs to be brought up to date
     * (EPIC 54's Lineup, #1137's due Snoozes).
     *
     * Only [MetadataError][com.codingpit.muviss.models.MetadataError] is thrown, as every other call on this
     * interface does, so a caller can keep a stored copy on any failure without special-casing.
     */
    suspend fun summary(id: MediaId): MediaSummary

    /**
     * Popularity-sorted browse for [type], optionally narrowed to one of [genres]' ids. [excludedGenreIds]
     * (this [type]'s ids only) are left out server-side, so a page is not thinned after the fact; an id
     * equal to [genreId] is ignored, because choosing a genre explicitly wins over muting it.
     *
     * [fresh] asks the source for a current answer, past any cache it keeps in memory: a TTL refresh and a
     * pull-to-refresh pass it, so a stale in-memory copy cannot answer them (#922). Ignored by a source with no cache.
     */
    suspend fun discover(type: MediaType, page: Int = 1, genreId: String? = null, excludedGenreIds: Set<String> = emptySet(), fresh: Boolean = false): PagedResult<MediaSummary> = PagedResult(emptyList(), page = page, totalPages = page)

    /**
     * [discover] with the full set of filters a Pick Session can ask for. A separate method with a
     * default, not more parameters on [discover], so the hand-written fakes that override [discover]
     * (seven of them, ADR 0031's lesson) keep compiling: a provider that does not know the extra
     * filters answers with the genre-only browse. [TmdbProvider] overrides it.
     *
     * That browse takes one genre, so with several it narrows to the first rather than dropping the
     * genre constraint: a smaller page inside the selection, never titles outside it.
     */
    suspend fun discoverFiltered(type: MediaType, page: Int = 1, filters: DiscoverFilters): PagedResult<MediaSummary> = discover(type, page, filters.genreIds.firstOrNull(), filters.excludedGenreIds)

    /**
     * [discoverFiltered] past any in-memory cache, for a caller that keeps its own copy (#922). An overload with a
     * default, so the fakes that override [discoverFiltered] keep compiling.
     */
    suspend fun discoverFresh(type: MediaType, page: Int, filters: DiscoverFilters): PagedResult<MediaSummary> = discoverFiltered(type, page, filters)

    /** One of the source's own [charts][TitleChart], paged, past any in-memory cache. [region] matters to what is in cinemas. */
    suspend fun chart(chart: TitleChart, type: MediaType, page: Int, region: String): PagedResult<MediaSummary> = PagedResult(emptyList(), page = page, totalPages = page)

    /** The films of a series, in release order, past any in-memory cache. */
    suspend fun collection(id: Long): List<MediaSummary> = emptyList()

    /** A list somebody published on the source, paged, past any in-memory cache. */
    suspend fun list(id: Long, page: Int): PagedResult<MediaSummary> = PagedResult(emptyList(), page = page, totalPages = page)

    /** Localized genre list for [type], used to populate discover's filter chips. */
    suspend fun genres(type: MediaType, fresh: Boolean = false): List<Genre> = emptyList()

    /** Streaming/rent/buy availability for [id] in [region] (ISO 3166-1 alpha-2). */
    suspend fun watchProviders(id: MediaId, region: String): WatchProviders = WatchProviders()

    /**
     * The streaming services the source lists for [type] in [region] (ISO 3166-1 alpha-2), in the source's
     * own order, most common first (#585). The Taste Profile editor offers these as its service choices, so
     * they are the services a person can actually have, not a list typed in. Defaults to empty, which a caller
     * reads as "no catalogue here" and answers with its own fixed list.
     */
    suspend fun watchProviderCatalog(type: MediaType, region: String): List<WatchProvider> = emptyList()

    /** Titles the source recommends alongside [id] (EPIC 16's "More like this"), paged. */
    suspend fun recommendations(id: MediaId, page: Int = 1, fresh: Boolean = false): PagedResult<MediaSummary> = PagedResult(emptyList(), page = page, totalPages = page)

    /** Titles similar to [id] by genre/keyword overlap, paged — the Detail screen's fallback when [recommendations] is thin. */
    suspend fun similar(id: MediaId, page: Int = 1, fresh: Boolean = false): PagedResult<MediaSummary> = PagedResult(emptyList(), page = page, totalPages = page)

    /**
     * Resolves an external id from another source (currently only IMDb ids,
     * e.g. `tt0944947`) to this source's own [MediaSummary] — the EPIC 18
     * import seam: a Trakt/TV Time export carries IMDb ids, not this source's
     * native ids, so a title has to be looked up before it can become a
     * [MediaId]. [type] narrows the search when the caller already knows
     * movie vs TV (most import rows do); left null, an implementation should
     * return whichever match it finds first. Defaults to null (unsupported)
     * so a provider with no equivalent lookup need not implement it — TMDB
     * overrides it via `/find/{external_id}`.
     */
    suspend fun findByExternalId(externalId: String, type: MediaType? = null): MediaSummary? = null

    /**
     * Everything about one episode — overview, guest cast, crew, public
     * average — for the episode detail screen.
     *
     * A dedicated call rather than a richer [details] response: the
     * season/episode structure is fetched for every show in the library on
     * every refresh, and this data is read one episode at a time. Defaults to
     * null (unsupported) so a provider without an episode endpoint need not
     * implement it.
     */
    suspend fun episodeDetails(episodeId: EpisodeId): EpisodeDetails? = null

    /**
     * Every backdrop and poster the source has for [id], best first, for the Image Viewer's Gallery.
     * A dedicated call, not part of [details]: most visits never open the viewer, and the list can
     * run to a hundred entries. Defaults to empty, so the fakes that predate it keep compiling.
     */
    suspend fun images(id: MediaId): TitleImages = TitleImages()

    /** The stills the source has for one episode, best first. Defaults to empty, as [images] does. */
    suspend fun episodeImages(episodeId: EpisodeId): TitleImages = TitleImages()

    /**
     * One person and everything they are credited on, for the Person screen. Defaults to null
     * (unsupported) so a provider with no people endpoint need not implement it.
     */
    suspend fun person(id: PersonId): PersonDetails? = null
}

/** The charts TMDB keeps. Not every one exists for both types: cinemas are for films, airings for shows. */
enum class TitleChart { TRENDING_DAY, TRENDING_WEEK, TOP_RATED, UPCOMING, NOW_PLAYING, AIRING_TODAY, ON_THE_AIR }

/**
 * Resolves a [MetadataProvider] for a given [SourceId] so callers can work with
 * any source uniformly. A [MediaId] carries its own source, so lookups route to
 * the right provider automatically.
 */
class MetadataProviderRegistry(providers: Iterable<MetadataProvider>) {
    private val bySource: Map<SourceId, MetadataProvider> = providers.associateBy { it.source }

    fun require(source: SourceId): MetadataProvider = bySource[source] ?: error("No MetadataProvider registered for source '$source'")

    fun forId(id: MediaId): MetadataProvider = require(id.source)

    val all: Collection<MetadataProvider> get() = bySource.values
}
