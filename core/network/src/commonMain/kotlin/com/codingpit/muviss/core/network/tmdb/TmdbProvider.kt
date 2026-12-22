package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.common.SystemClock
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.network.DefaultMetadataLocale
import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.MetadataLocale
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.core.network.MuvissBuildConfig
import com.codingpit.muviss.core.network.TitleChart
import com.codingpit.muviss.core.network.muvissJson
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
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.TitleImages
import com.codingpit.muviss.models.WatchProvider
import com.codingpit.muviss.models.WatchProviders
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.cache.InvalidCacheStateException
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * TMDB implementation of [MetadataProvider].
 *
 * **Errors.** Every failure leaves this class as a [MetadataError] with fixed
 * text and no cause (see [tmdbCall]); a caller can show `userMessage` and
 * never has to look at, or scrub, an exception message that may contain the
 * request URL.
 *
 * **Credentials.** The v4 read token (`TMDB_READ_TOKEN`) is sent as a bearer
 * header when configured; otherwise the v3 key (`TMDB_API_KEY`) goes in the
 * `api_key` query parameter. See [TmdbCredentials].
 *
 * **Concurrency.** At most [maxConcurrentRequests] requests are in flight at
 * once *for this provider*, whoever is asking — the foreground screens, the
 * library refresh, the background worker. Callers may fan out freely; the
 * limit is here so it holds for all of them at once, which a semaphore inside
 * each caller cannot promise.
 *
 * **Seasons.** A TV title is one request for the show and then one more per 20
 * seasons (`append_to_response=season/1,...`), not one per season.
 *
 * [client] is the app's shared client; this class derives its own policy layer
 * from it ([withTmdbPolicy]) and leaves the original untouched.
 */
class TmdbProvider internal constructor(
    client: HttpClient,
    private val credentialSource: TmdbCredentialSource,
    private val locale: MetadataLocale,
    retryPolicy: TmdbRetryPolicy,
    maxConcurrentRequests: Int,
    private val failureTrace: TmdbFailureTrace = TmdbFailureTrace.None,
) : MetadataProvider {

    constructor(
        client: HttpClient,
        remoteConfig: RemoteConfig,
        ownKey: OwnTmdbKey? = null,
        locale: MetadataLocale = DefaultMetadataLocale(),
        failureTrace: TmdbFailureTrace = TmdbFailureTrace.None,
    ) : this(
        client = client,
        credentialSource = ChainedTmdbCredentialSource(
            ownKey,
            remoteConfig,
            TmdbCredentials(MuvissBuildConfig.TMDB_READ_TOKEN, MuvissBuildConfig.TMDB_API_KEY),
        ),
        locale = locale,
        retryPolicy = TmdbRetryPolicy(),
        maxConcurrentRequests = DEFAULT_MAX_CONCURRENT_REQUESTS,
        failureTrace = failureTrace,
    )

    private val cachedClient: HttpClient = client.withTmdbPolicy(retryPolicy, cached = true)

    // Title details feed the library refresh and the new-episode check, whose
    // whole job is to notice that TMDB's answer changed. A cache that honours
    // TMDB's own `max-age` would hand back the pre-refresh answer, so details
    // (and their appended seasons) use a client with the same policies minus
    // the cache. Everything else is safe to serve from it.
    private val freshClient: HttpClient = client.withTmdbPolicy(retryPolicy, cached = false)
    private val inFlight = Semaphore(maxConcurrentRequests)
    private val catalogCache = WatchProviderCatalogCache(SystemClock())

    override val source: SourceId = SourceId.TMDB

    override suspend fun search(query: String, page: Int): PagedResult<MediaSummary> {
        val dto: TmdbPageDto = get("search/multi") {
            parameter("language", locale.language)
            parameter("query", query)
            parameter("page", page)
            parameter("include_adult", false)
        }
        return TmdbMapper.searchPageToPagedResult(dto)
    }

    override suspend fun searchPeople(query: String): List<PersonSummary> = TmdbMapper.foundPeople(searchFor("person", query))

    override suspend fun searchKeywords(query: String): List<Keyword> = TmdbMapper.foundKeywords(searchFor("keyword", query))

    override suspend fun searchFilmSeries(query: String): List<FilmSeries> = TmdbMapper.foundFilmSeries(searchFor("collection", query))

    override suspend fun searchCompanies(query: String): List<Company> = TmdbMapper.foundCompanies(searchFor("company", query))

    /** Cached like [search]: typing the same text again, or deleting a letter, costs no request while the answer is in memory. */
    private suspend inline fun <reified T> searchFor(kind: String, query: String): T = get("search/$kind") {
        parameter("language", locale.language)
        parameter("query", query)
        parameter("include_adult", false)
    }

    override suspend fun trending(): List<MediaSummary> {
        val dto: TmdbPageDto = get("trending/all/week") { parameter("language", locale.language) }
        return dto.results.mapNotNull(TmdbMapper::resultToSummary)
    }

    override suspend fun details(id: MediaId): MediaDetails = when (id.type) {
        MediaType.MOVIE -> movieDetails(id.external)
        MediaType.TV -> tvDetails(id.external)
    }

    /**
     * One request for the bare title. Cached like search and discover, not fresh like [details]: a summary
     * is not read to detect that TMDB changed, so a copy `HttpCache` may still hold is an acceptable answer.
     * Reuses the details mapping, so a summary carries exactly what the details page's header does.
     */
    override suspend fun summary(id: MediaId): MediaSummary = when (id.type) {
        MediaType.MOVIE -> {
            val dto: TmdbMovieDetailDto = get("movie/${id.external}") { parameter("language", locale.language) }
            TmdbMapper.movieToDetails(dto).summary
        }

        MediaType.TV -> {
            val dto: TmdbTvDetailDto = get("tv/${id.external}") { parameter("language", locale.language) }
            TmdbMapper.tvToDetails(dto, seasons = emptyList()).summary
        }
    }

    override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean): PagedResult<MediaSummary> = discoverPage(type, page, DiscoverFilters(genreIds = setOfNotNull(genreId), excludedGenreIds = excludedGenreIds), fresh)

    override suspend fun discoverFiltered(type: MediaType, page: Int, filters: DiscoverFilters): PagedResult<MediaSummary> = discoverPage(type, page, filters, fresh = false)

    override suspend fun discoverFresh(type: MediaType, page: Int, filters: DiscoverFilters): PagedResult<MediaSummary> = discoverPage(type, page, filters, fresh = true)

    override suspend fun chart(chart: TitleChart, type: MediaType, page: Int, region: String): PagedResult<MediaSummary> {
        val path = when (chart) {
            TitleChart.TRENDING_DAY -> "trending/${type.tmdbPath}/day"
            TitleChart.TRENDING_WEEK -> "trending/${type.tmdbPath}/week"
            else -> "${type.tmdbPath}/${chart.name.lowercase()}"
        }
        val dto: TmdbPageDto = get(path, fresh = true) {
            parameter("language", locale.language)
            parameter("page", page)
            if (chart == TitleChart.UPCOMING || chart == TitleChart.NOW_PLAYING) parameter("region", region)
        }
        return TmdbMapper.discoverPageToPagedResult(type, dto)
    }

    override suspend fun collection(id: Long): List<MediaSummary> {
        val dto: TmdbCollectionDto = get("collection/$id", fresh = true) { parameter("language", locale.language) }
        return TmdbMapper.collectionToSummaries(dto)
    }

    override suspend fun list(id: Long, page: Int): PagedResult<MediaSummary> {
        val dto: TmdbListDto = get("list/$id", fresh = true) {
            parameter("language", locale.language)
            parameter("page", page)
        }
        return TmdbMapper.listToPagedResult(dto, page)
    }

    private suspend fun discoverPage(type: MediaType, page: Int, filters: DiscoverFilters, fresh: Boolean): PagedResult<MediaSummary> {
        val dto: TmdbPageDto = get("discover/${type.tmdbPath}", fresh = fresh) {
            parameter("language", locale.language)
            parameter("sort_by", filters.sort.tmdbValue(type))
            parameter("page", page)
            applyDiscoverFilters(type, filters)
        }
        return TmdbMapper.discoverPageToPagedResult(type, dto)
    }

    override suspend fun genres(type: MediaType, fresh: Boolean): List<Genre> {
        val dto: TmdbGenreListDto = get("genre/${type.tmdbPath}/list", fresh = fresh) { parameter("language", locale.language) }
        return TmdbMapper.genreListToModels(dto)
    }

    override suspend fun watchProviders(id: MediaId, region: String): WatchProviders {
        val dto: TmdbWatchProvidersResponseDto = get("${id.type.tmdbPath}/${id.external}/watch/providers")
        return TmdbMapper.watchProvidersToModel(dto.results[region])
    }

    override suspend fun watchProviderCatalog(type: MediaType, region: String): List<WatchProvider> = catalogCache.getOrFetch("${type.tmdbPath}:$region") {
        val dto: TmdbWatchProviderCatalogDto = get("watch/providers/${type.tmdbPath}") { parameter("watch_region", region) }
        TmdbMapper.watchProviderCatalogToModel(dto)
    }

    override suspend fun recommendations(id: MediaId, page: Int, fresh: Boolean): PagedResult<MediaSummary> {
        val dto: TmdbPageDto = get("${id.type.tmdbPath}/${id.external}/recommendations", fresh = fresh) {
            parameter("language", locale.language)
            parameter("page", page)
        }
        return TmdbMapper.discoverPageToPagedResult(id.type, dto)
    }

    override suspend fun similar(id: MediaId, page: Int, fresh: Boolean): PagedResult<MediaSummary> {
        val dto: TmdbPageDto = get("${id.type.tmdbPath}/${id.external}/similar", fresh = fresh) {
            parameter("language", locale.language)
            parameter("page", page)
        }
        return TmdbMapper.discoverPageToPagedResult(id.type, dto)
    }

    override suspend fun findByExternalId(externalId: String, type: MediaType?): MediaSummary? {
        val dto: TmdbFindResponseDto = get("find/$externalId") {
            parameter("language", locale.language)
            parameter("external_source", "imdb_id")
        }
        return TmdbMapper.findResponseToSummary(dto, type)
    }

    /**
     * One request per episode. `guest_stars` and `crew` come back on this
     * endpoint without an `append_to_response`, so the whole detail screen is
     * a single round trip.
     */
    override suspend fun episodeDetails(episodeId: EpisodeId): EpisodeDetails {
        val show = episodeId.show
        val dto: TmdbEpisodeDetailDto =
            get("tv/${show.external}/season/${episodeId.seasonNumber}/episode/${episodeId.episodeNumber}") {
                parameter("language", locale.language)
            }
        return TmdbMapper.episodeDetailToModel(episodeId, dto)
    }

    override suspend fun images(id: MediaId): TitleImages {
        val dto: TmdbImagesDto = get("${id.type.tmdbPath}/${id.external}/images") { parameter("include_image_language", imageLanguages()) }
        return TmdbMapper.imagesToModel(dto)
    }

    override suspend fun episodeImages(episodeId: EpisodeId): TitleImages {
        val dto: TmdbImagesDto = get("tv/${episodeId.show.external}/season/${episodeId.seasonNumber}/episode/${episodeId.episodeNumber}/images") {
            parameter("include_image_language", imageLanguages())
        }
        return TmdbMapper.imagesToModel(dto)
    }

    /**
     * TMDB drops every image whose language is not listed: art with no text on it is `null`, and English is the common fallback.
     * `locale.language` is a BCP 47 tag ("es-ES"); this parameter wants the bare ISO 639-1 code, so a regional tag matches nothing.
     */
    private fun imageLanguages(): String = listOf(locale.language.substringBefore('-'), "null", "en").distinct().joinToString(",")

    /**
     * One request for the person and their whole filmography. A biography that is blank in the app's
     * language costs one more, in English; most people TMDB has translated nothing for would otherwise
     * show an empty page.
     */
    override suspend fun person(id: PersonId): PersonDetails {
        val dto: TmdbPersonDto = get("person/${id.external}") {
            parameter("language", locale.language)
            parameter("append_to_response", "combined_credits,external_ids")
        }
        val needsFallback = dto.biography.isNullOrBlank() && !locale.language.startsWith("en")
        // The page is worth showing without the English text, so only a MetadataError is swallowed
        // here: a cancellation must still cancel.
        val english = if (needsFallback) {
            try {
                get<TmdbPersonDto>("person/${id.external}") { parameter("language", "en-US") }.biography
            } catch (_: MetadataError) {
                null
            }
        } else {
            null
        }
        return TmdbMapper.personToDetails(dto, english)
    }

    private suspend fun movieDetails(externalId: String): MediaDetails {
        val dto: TmdbMovieDetailDto = get("movie/$externalId", fresh = true) {
            parameter("language", locale.language)
            parameter("append_to_response", "external_ids,credits")
        }
        return TmdbMapper.movieToDetails(dto)
    }

    private suspend fun tvDetails(externalId: String): MediaDetails {
        val show: TmdbTvDetailDto = get("tv/$externalId", fresh = true) {
            parameter("language", locale.language)
            parameter("append_to_response", "external_ids,aggregate_credits")
        }
        val showId = MediaId.tmdbTv(externalId)
        val listed = show.seasons.map { it.seasonNumber }
        // Specials (season 0) get their own request, made only when TMDB lists the season (#938). They are
        // never appended with the numbered seasons, whose append keys are for the regular run only.
        val specials = if (SPECIALS_SEASON_NUMBER in listed) {
            listOf(TmdbMapper.seasonToModel(showId, seasonDetail(externalId, SPECIALS_SEASON_NUMBER)))
        } else {
            emptyList()
        }
        val regular = listed
            .filter { it > 0 }
            .chunked(MAX_APPENDED_SEASONS)
            .flatMap { chunk -> seasonsOf(externalId, showId, chunk) }
        return TmdbMapper.tvToDetails(show, specials + regular)
    }

    /**
     * Fetches [numbers] in one `/tv/{id}?append_to_response=season/N,...`
     * request. The appended seasons come back as top-level keys literally named
     * `season/N`, which cannot be modelled as DTO fields, so the body is read as
     * a [JsonObject] and each key decoded on its own.
     *
     * A season that is absent from the response, or does not decode, is
     * fetched through its own `/tv/{id}/season/{n}` endpoint instead — the
     * pre-EPIC-27 path, kept so a shape TMDB changes or a season it declines to
     * append degrades to more requests, not to a show with missing episodes.
     */
    private suspend fun seasonsOf(externalId: String, showId: MediaId, numbers: List<Int>): List<Season> {
        val appended: JsonObject = get("tv/$externalId", fresh = true) {
            parameter("language", locale.language)
            parameter("append_to_response", numbers.joinToString(",") { "season/$it" })
        }
        return numbers.map { number ->
            val detail = appended["season/$number"]?.decodeSeasonOrNull() ?: seasonDetail(externalId, number)
            TmdbMapper.seasonToModel(showId, detail)
        }
    }

    private suspend fun seasonDetail(externalId: String, number: Int): TmdbSeasonDetailDto = get("tv/$externalId/season/$number", fresh = true) { parameter("language", locale.language) }

    private fun JsonElement.decodeSeasonOrNull(): TmdbSeasonDetailDto? = runCatching { muvissJson.decodeFromJsonElement<TmdbSeasonDetailDto>(this) }.getOrNull()

    /**
     * The one place a TMDB request is made: takes a slot from [inFlight],
     * attaches the credential, and converts every failure to a [MetadataError].
     *
     * A cached request that fails with [InvalidCacheStateException] is made once
     * more on [freshClient]. Ktor's `HttpCache` throws it when it revalidates a
     * stale entry, the server answers 304, and no stored entry can be found for
     * the 304. Ktor 3.5 also threw it for a 304 whose `Vary` differed from the
     * stored response's; Ktor 3.6 answers that case from the stored entry instead
     * (see `TmdbCacheTest`). The entry stays in memory, so without this fallback
     * the same call would fail the same way until the process dies — which
     * shipped as a Search screen that said "offline" on a phone that was online.
     */
    private suspend inline fun <reified T> get(
        path: String,
        fresh: Boolean = false,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ): T = inFlight.withPermit {
        val resolved = credentialSource.current()
        try {
            tmdbCall(onFailure = { failure, mapped -> failureTrace.record(tmdbFailureLine(path, failure, mapped)) }) {
                request(path, fresh, resolved.credentials) { configure() }.body<T>()
            }
        } catch (rejected: MetadataError.Unauthorized) {
            // ADR 0027: a rejected Own TMDB Key is reported as such and is never retried under ours.
            throw if (resolved.origin == TmdbCredentialOrigin.User) MetadataError.OwnKeyRejected() else rejected
        }
    }

    private suspend fun request(
        path: String,
        fresh: Boolean,
        credentials: TmdbCredentials,
        configure: HttpRequestBuilder.() -> Unit,
    ): HttpResponse {
        suspend fun HttpClient.fetch() = get("$BASE/$path") {
            authorize(credentials)
            configure()
        }
        if (fresh) return freshClient.fetch()
        return try {
            cachedClient.fetch()
        } catch (_: InvalidCacheStateException) {
            freshClient.fetch()
        }
    }

    companion object {
        const val BASE = "https://api.themoviedb.org/3"

        /** How many requests one provider keeps in flight; TMDB throttles, and the point is to overlap latency, not flood. */
        const val DEFAULT_MAX_CONCURRENT_REQUESTS = 4

        /**
         * TMDB's cap on `append_to_response` entries per request. `external_ids`
         * is fetched on the show request, so a season chunk has all 20 to itself.
         */
        const val MAX_APPENDED_SEASONS = 20

        /** TMDB's season number for "Specials" (ADR 0037). Loaded on its own request and never counted by default (#938). */
        const val SPECIALS_SEASON_NUMBER = 0
    }
}

/** TMDB's URL segment for a [MediaType] ("movie"/"tv"), shared by discover, genre and watch-provider calls. */
private val MediaType.tmdbPath: String
    get() = when (this) {
        MediaType.MOVIE -> "movie"
        MediaType.TV -> "tv"
    }
