package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.CivilDate
import com.codingpit.muviss.core.common.civilDateOf
import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PersonId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** What reading a Lineup file came to. */
sealed interface LineupResult {
    data class Readable(val lineup: Lineup) : LineupResult

    /** A later format than this build knows. The copy already held stays. */
    data object NewerFormat : LineupResult

    /** Not a Lineup, or one with no shelf this build can show. */
    data object Unreadable : LineupResult
}

/**
 * Reads a Lineup file (`website/lineup.schema.json`). It is served to every build ever released, so it is read one
 * shelf at a time: a shelf with a source, a filter or a category this build does not know, or with anything missing
 * or impossible, is left out and the rest are kept. A filter is never ignored on its own, because the shelf would then
 * show titles its name does not describe.
 */
object LineupParser {
    private const val FORMAT = 1
    private const val YEARLY_PARTS = 2
    private const val DATE_PARTS = 3

    /** Any leap year, so 29 February is a real yearly date. */
    private const val LEAP_YEAR = 2024
    private val FILTER_KEYS =
        setOf("genreIds", "keywordIds", "watchProviderIds", "companyIds", "networkIds", "originalLanguage", "releasedOnOrAfter", "releasedOnOrBefore", "minVoteCount", "sort")
    private val SET_REF = Regex("sets/[a-z0-9]+(-[a-z0-9]+)*\\.json")

    /** [set] returns the text of a set file by its path, or null when there is none; its shelf is then left out. */
    fun parse(text: String, set: (String) -> String? = { null }): LineupResult {
        val file = objectOf(text) ?: return LineupResult.Unreadable
        val format = file.int("schemaVersion") ?: return LineupResult.Unreadable
        if (format > FORMAT) return LineupResult.NewerFormat
        val shelves = file.array("shelves").orEmpty().mapNotNull { shelf(it as? JsonObject, set) }.distinctBy { it.id }
        return if (shelves.isEmpty()) LineupResult.Unreadable else LineupResult.Readable(Lineup(shelves))
    }

    /** The set files [text] refers to. */
    fun setRefs(text: String): Set<String> = objectOf(text)?.array("shelves").orEmpty()
        .mapNotNullTo(linkedSetOf()) { ((it as? JsonObject)?.get("source") as? JsonObject)?.string("setRef")?.takeIf(SET_REF::matches) }

    /** Whether [text] is a set file a shelf could draw from. */
    fun isSet(text: String): Boolean = !setItems(text).isNullOrEmpty()

    private fun objectOf(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (@Suppress("SwallowedException") e: SerializationException) {
        // Unreadable is the whole answer; the text is not the app's to report.
        null
    }

    @Suppress("ReturnCount") // one per thing a shelf cannot do without
    private fun shelf(shelf: JsonObject?, set: (String) -> String?): Shelf? {
        val id = shelf?.string("id")?.takeIf { it.isNotBlank() } ?: return null
        val category = ShelfCategory.entries.firstOrNull { it.key == shelf.string("category") } ?: return null
        val json = shelf["source"] as? JsonObject ?: return null
        val source = source(json, set) ?: return null
        val titles = (shelf["title"] as? JsonObject).orEmpty().mapNotNull { (language, value) -> value.text()?.takeIf { it.isNotBlank() }?.let { language to it } }.toMap()
        if (source !is ShelfSource.Builtin && "en" !in titles) return null
        val dated = "activeFrom" in shelf || "activeUntil" in shelf
        val window = if (dated) window(shelf) ?: return null else null
        val regions = if ("regions" in shelf) shelf.array("regions")?.mapNotNull { it.text() }?.toSet()?.takeIf { it.isNotEmpty() } ?: return null else emptySet()
        val set = (source as? ShelfSource.Titles)?.ids?.joinToString(",").orEmpty()
        return Shelf(id, category, titles, window, regions, source, sourceKey = "$json$set")
    }

    private fun window(shelf: JsonObject): ShelfWindow? {
        val from = shelf.string("activeFrom")
        val until = shelf.string("activeUntil")
        if ((shelf["yearly"] as? JsonPrimitive)?.booleanOrNull == true) {
            return ShelfWindow.Yearly(from?.let(::monthDay) ?: return null, until?.let(::monthDay) ?: return null)
        }
        // A date that is there but does not read must not become an open end.
        val fromDay = if ("activeFrom" in shelf) from?.let(::epochDay) ?: return null else null
        val untilDay = if ("activeUntil" in shelf) until?.let(::epochDay) ?: return null else null
        return ShelfWindow.Once(fromDay, untilDay)
    }

    private fun source(source: JsonObject, set: (String) -> String?): ShelfSource? = when (source.string("kind")) {
        "builtin" -> BuiltinShelf.entries.firstOrNull { it.key == source.string("name") }?.let(ShelfSource::Builtin)
        "titles" -> titles(source, set)
        "discover" -> discover(source)
        "person" -> person(source)
        "tmdbCollection" -> source.id("id")?.let(ShelfSource::TmdbCollection)
        "tmdbList" -> source.id("id")?.let(ShelfSource::TmdbList)
        "chart" -> ShelfChart.entries.firstOrNull { it.key == source.string("chart") }?.let { chart -> source.mediaType()?.takeIf { it in chart.types }?.let { ShelfSource.Chart(chart, it) } }
        else -> null
    }

    private fun discover(source: JsonObject): ShelfSource.Discover? {
        val type = source.mediaType() ?: return null
        val filters = filters(source["filters"] as? JsonObject) ?: return null
        // TMDB ignores the network of a film, so the shelf would show any film.
        if (filters.networkIds.isNotEmpty() && type != MediaType.TV) return null
        return ShelfSource.Discover(type, filters)
    }

    private fun person(source: JsonObject): ShelfSource.Person? {
        val id = source.id("personId") ?: return null
        val department = PersonDepartment.entries.firstOrNull { it.key == source.string("department") }
        if ("department" in source && department == null) return null
        return ShelfSource.Person(PersonId.tmdb(id.toString()), department)
    }

    private fun titles(source: JsonObject, set: (String) -> String?): ShelfSource.Titles? {
        val items = source.array("items")?.let(::items) ?: source.string("setRef")?.takeIf(SET_REF::matches)?.let(set)?.let(::setItems)
        val ordered = when (source.string("sort")) {
            null -> items.takeIf { "sort" !in source }
            "spine" -> items?.sortedBy { it.spine ?: Int.MAX_VALUE }
            else -> null
        }
        return ordered?.map { it.id }?.distinct()?.takeIf { it.isNotEmpty() }?.let(ShelfSource::Titles)
    }

    private class Item(val id: MediaId, val spine: Int?)

    private fun setItems(text: String): List<Item>? = objectOf(text)?.takeIf { it.int("schemaVersion") == FORMAT }?.array("items")?.let(::items)

    private fun items(array: JsonArray): List<Item> = array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.id("tmdbId")?.toString() ?: return@mapNotNull null
        when (item.mediaType()) {
            MediaType.MOVIE -> Item(MediaId.tmdbMovie(id), item.int("spine"))
            MediaType.TV -> Item(MediaId.tmdbTv(id), item.int("spine"))
            null -> null
        }
    }

    @Suppress("ReturnCount") // a filter that is there and does not read rules the shelf out
    private fun filters(json: JsonObject?): ShelfFilters? {
        if (json == null || !FILTER_KEYS.containsAll(json.keys)) return null
        val sort = if ("sort" in json) ShelfSort.entries.firstOrNull { it.key == json.string("sort") } ?: return null else ShelfSort.POPULARITY
        val filters = ShelfFilters(
            genreIds = json.array("genreIds").orEmpty().mapNotNull { it.text() }.toSet(),
            keywordIds = json.array("keywordIds").orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }.toSet(),
            watchProviderIds = json.array("watchProviderIds").orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }.toSet(),
            companyIds = json.array("companyIds").orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }.toSet(),
            networkIds = json.array("networkIds").orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }.toSet(),
            originalLanguage = json.string("originalLanguage"),
            releasedOnOrAfterEpochDay = json.string("releasedOnOrAfter")?.let(::epochDay),
            releasedOnOrBeforeEpochDay = json.string("releasedOnOrBefore")?.let(::epochDay),
            minVoteCount = json.int("minVoteCount"),
            sort = sort,
        )
        val read = mapOf(
            "genreIds" to filters.genreIds.isNotEmpty(),
            "keywordIds" to filters.keywordIds.isNotEmpty(),
            "watchProviderIds" to filters.watchProviderIds.isNotEmpty(),
            "companyIds" to filters.companyIds.isNotEmpty(),
            "networkIds" to filters.networkIds.isNotEmpty(),
            "originalLanguage" to (filters.originalLanguage != null),
            "releasedOnOrAfter" to (filters.releasedOnOrAfterEpochDay != null),
            "releasedOnOrBefore" to (filters.releasedOnOrBeforeEpochDay != null),
            "minVoteCount" to (filters.minVoteCount != null),
        )
        return filters.takeIf { json.keys.all { read[it] != false } }
    }

    private fun monthDay(text: String): MonthDay? = numbers(text, YEARLY_PARTS)?.let { (month, day) -> MonthDay(month, day).takeIf { realDate(LEAP_YEAR, month, day) != null } }

    private fun epochDay(text: String): Long? = numbers(text, DATE_PARTS)?.let { (year, month, day) -> realDate(year, month, day) }

    private fun numbers(text: String, count: Int): List<Int>? = text.split('-').map { it.toIntOrNull() ?: return null }.takeIf { it.size == count }

    /** The epoch day, or null for a date the calendar does not have: 31 June would otherwise read as 1 July. */
    private fun realDate(year: Int, month: Int, day: Int): Long? {
        if (month !in 1..12) return null
        return epochDayOfCivil(year, month, day).takeIf { civilDateOf(it) == CivilDate(year, month, day) }
    }

    private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.string(key: String): String? = get(key)?.text()
    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    private fun JsonObject.id(key: String): Long? = (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it > 0 }
    private fun JsonObject.array(key: String): JsonArray? = get(key) as? JsonArray
    private fun JsonObject.mediaType(): MediaType? = when (string("mediaType")) {
        "movie" -> MediaType.MOVIE
        "tv" -> MediaType.TV
        else -> null
    }
}
