package com.codingpit.muviss.feature.settings.api

import com.codingpit.muviss.feature.nextpick.api.PickCompany
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.flow.Flow

/**
 * What a [TasteItem] is about (EPIC 51, #402, CONTEXT.md "Taste Profile"). The name is
 * what is stored and synced, so renaming a constant is a data migration, not a refactor.
 */
enum class TasteKind { GENRE, FORMAT, SERVICE, LANGUAGE, COMPANY }

/**
 * One thing the person said they like.
 *
 * [value] is the stable key within its [kind]: `movie:28` or `tv:18` for a genre
 * (the same `<type>:<tmdb id>` a Muted Genre is keyed by), a TMDB provider id for a
 * service, an ISO 639-1 code for a language, and the upper-case name for a company or
 * format. [label] is what to show, stored with the item so it reads offline.
 */
data class TasteItem(val kind: TasteKind, val value: String, val label: String) {
    /** The row key shared with the database and with sync: `KIND:value`. */
    val id: String get() = "${kind.name}:$value"
}

/**
 * The fixed options a person chooses from, shared by Settings' editor and the first-run introduction
 * (#583). Static on purpose: they are offered offline, on the first launch, before anything has loaded.
 * Genres are not here: they come from TMDB's catalogue, which needs the network.
 *
 * Services are keyed by TMDB provider id, the id `watchProviders(id, region)` reports, so a later
 * consumer matches by id and never by name. The list is curated and must be checked against
 * TMDB's own catalogue (a follow-up issue); an id that is wrong here shows a logo for the wrong
 * service rather than failing.
 */
object TasteChoices {
    /** Movies, series, or limited series. Labels are localized in the UI from these keys. */
    val formats: List<TasteItem> = listOf("MOVIE", "SERIES", "LIMITED_SERIES").map { TasteItem(TasteKind.FORMAT, it, it) }

    /** The region the fixed service list falls back to, and the one [servicesFor] uses for an unknown region. */
    const val FALLBACK_REGION: String = "US"

    /**
     * The offline service choices per region (#1285), keyed by ISO 3166-1 alpha-2 like `SupportedLocales.regions`.
     * Each id is one TMDB lists for that region on `/watch/providers/{movie,tv}?watch_region=`, checked on
     * 2026-12-05 for all eight supported regions. The ids differ by region: Amazon Prime Video is 9 in US, GB,
     * DE and JP but 119 in ES, FR, IT and BR; Paramount+ is 531 in GB, FR, DE, IT and BR, 2303 (Paramount Plus
     * Premium) in US, GB, FR and BR (the last three also list 531), and is not listed in ES or JP. A service a region
     * does not list is left out rather than offered under an id TMDB does not use there (Hulu is only in US and JP).
     * Stored choices are never rewritten: a saved service keeps its id and label and still shows in the editor whatever
     * the region.
     */
    private val servicesByRegion: Map<String, List<TasteItem>> = mapOf(
        "US" to serviceItems("8" to "Netflix", "9" to "Amazon Prime Video", "337" to "Disney+", "1899" to "Max", "350" to "Apple TV+", "15" to "Hulu", "2303" to "Paramount+"),
        "GB" to serviceItems("8" to "Netflix", "9" to "Amazon Prime Video", "337" to "Disney+", "1899" to "Max", "350" to "Apple TV+", "531" to "Paramount+"),
        "DE" to serviceItems("8" to "Netflix", "9" to "Amazon Prime Video", "337" to "Disney+", "1899" to "Max", "350" to "Apple TV+", "531" to "Paramount+"),
        "FR" to serviceItems("8" to "Netflix", "119" to "Amazon Prime Video", "337" to "Disney+", "1899" to "Max", "350" to "Apple TV+", "531" to "Paramount+"),
        "IT" to serviceItems("8" to "Netflix", "119" to "Amazon Prime Video", "337" to "Disney+", "1899" to "Max", "350" to "Apple TV+", "531" to "Paramount+"),
        "BR" to serviceItems("8" to "Netflix", "119" to "Amazon Prime Video", "337" to "Disney+", "1899" to "Max", "350" to "Apple TV+", "531" to "Paramount+"),
        "ES" to serviceItems("8" to "Netflix", "119" to "Amazon Prime Video", "337" to "Disney+", "1899" to "Max", "350" to "Apple TV+"),
        "JP" to serviceItems("8" to "Netflix", "9" to "Amazon Prime Video", "337" to "Disney+", "350" to "Apple TV+", "15" to "Hulu"),
    )

    /** The regions that have an explicit fallback list. A supported region missing here is a test failure. */
    val serviceRegions: Set<String> get() = servicesByRegion.keys

    /** The offline service choices for [region]; an unknown region gets [FALLBACK_REGION]'s list. */
    fun servicesFor(region: String): List<TasteItem> = servicesByRegion[region] ?: servicesByRegion.getValue(FALLBACK_REGION)

    /**
     * Groups of TMDB provider ids that are one service in different regions (#1297), so a saved id matches the id a
     * region lists for it. Checked on 2026-12-05 against `/watch/providers/{movie,tv}?watch_region=` for all eight
     * regions. Netflix (8), Disney+ (337), Apple TV+ (350), Max (1899) and Hulu (15) keep one id everywhere and need no
     * group. Paramount+ 2616 (Essential, an ad tier) is left out: no region's fixed list offers it.
     */
    private val sameServiceGroups: List<Set<Int>> = listOf(setOf(9, 119), setOf(531, 2303))

    /**
     * Every provider id that is the same service as [id], including [id] itself. An id with no group is its own only
     * answer. Next Pick reads a saved service through this, so a saved Amazon `9` finds `119` in Spain (#1297).
     */
    fun sameService(id: Int): Set<Int> = sameServiceGroups.firstOrNull { id in it } ?: setOf(id)

    /**
     * The TMDB provider ids to filter on for the services among [items] (#663), each widened by [sameService]
     * (#1297, #1462). Services are keyed by provider id, so a non-numeric value is not a service and is skipped
     * rather than guessed at. The stored value is not rewritten. Callers filter by region, so an id the region
     * does not list matches nothing.
     */
    fun serviceIds(items: List<TasteItem>): Set<Int> = items
        .filter { it.kind == TasteKind.SERVICE }
        .mapNotNull { it.value.toIntOrNull() }
        .flatMapTo(linkedSetOf()) { sameService(it) }

    /** The [FALLBACK_REGION] list, kept for callers that have no region (the first-run introduction). */
    val services: List<TasteItem> get() = servicesFor(FALLBACK_REGION)

    private fun serviceItems(vararg entries: Pair<String, String>): List<TasteItem> = entries.map { (id, name) -> TasteItem(TasteKind.SERVICE, id, name) }

    /**
     * The movie genres the first-run page offers offline (#807): twelve of TMDB's movie genre ids,
     * labelled with TMDB's English name, which is what a stored genre item carries. The key is built as
     * `TasteRules.genreItem` builds it, so a like from here and a like from Settings are the same row;
     * `TasteProfileDomainTest` pins that round trip.
     */
    val movieGenres: List<TasteItem> = listOf(
        "28" to "Action",
        "35" to "Comedy",
        "18" to "Drama",
        "27" to "Horror",
        "878" to "Science Fiction",
        "10749" to "Romance",
        "53" to "Thriller",
        "16" to "Animation",
        "99" to "Documentary",
        "9648" to "Mystery",
        "80" to "Crime",
        "10751" to "Family",
    ).map { (id, name) -> genreItem(MediaType.MOVIE, id, name) }

    /**
     * The TV genres the first-run page offers offline (#807), twelve of TMDB's TV genre ids. The four
     * the Muted Genres page can mute (Talk, News, Reality, Soap; ADR 0031) are left out, so a muted genre
     * is never a chip the person could not like.
     */
    val tvGenres: List<TasteItem> = listOf(
        "10759" to "Action & Adventure",
        "35" to "Comedy",
        "18" to "Drama",
        "80" to "Crime",
        "9648" to "Mystery",
        "10765" to "Sci-Fi & Fantasy",
        "16" to "Animation",
        "99" to "Documentary",
        "10751" to "Family",
        "10762" to "Kids",
        "37" to "Western",
        "10768" to "War & Politics",
    ).map { (id, name) -> genreItem(MediaType.TV, id, name) }

    private fun genreItem(type: MediaType, id: String, name: String): TasteItem = TasteItem(TasteKind.GENRE, "${type.wireName}:$id", name)

    /** Names are in each language's own script, so they need no translation. */
    val languages: List<TasteItem> = listOf(
        "en" to "English",
        "es" to "Español",
        "fr" to "Français",
        "de" to "Deutsch",
        "it" to "Italiano",
        "pt" to "Português",
        "ja" to "日本語",
        "ko" to "한국어",
        "zh" to "中文",
        "hi" to "हिन्दी",
    ).map { (code, name) -> TasteItem(TasteKind.LANGUAGE, code, name) }

    /**
     * Who the person usually watches with: the Pick Session's [PickCompany], stored by name, upper-case.
     * Derived from the enum rather than copied, so the two cannot drift apart.
     */
    val companies: List<TasteItem> = PickCompany.entries.map { TasteItem(TasteKind.COMPANY, it.name, it.name) }
}

/**
 * The Taste Profile as peers see it (EPIC 51). Read by the Pick Session and, later,
 * For you and Triage (#406); written from the Settings editor and the onboarding page.
 * Nothing here is inferred from what the person watches: it is only what they said.
 */
interface TasteProfileApi {
    /** The liked items, ordered by kind then label. Emits again on every change. */
    fun observe(): Flow<List<TasteItem>>

    /**
     * Likes or unlikes [item]. Returns false, and changes nothing, when liking a genre
     * the person has muted: a genre is liked or muted, never both (ADR 0031). Unliking
     * always succeeds.
     */
    suspend fun setLiked(item: TasteItem, liked: Boolean): Boolean

    /**
     * TMDB's full live service catalogue for [region] (#1286), storefronts included, for the "More services" action.
     * Empty when offline or TMDB lists nothing: the curated list is always offered first. The default is empty for
     * fakes; the app's implementation overrides it.
     */
    suspend fun catalogueServices(region: String): List<TasteItem> = emptyList()
}
