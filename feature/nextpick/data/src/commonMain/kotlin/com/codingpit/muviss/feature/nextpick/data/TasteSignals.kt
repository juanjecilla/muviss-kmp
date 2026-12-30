package com.codingpit.muviss.feature.nextpick.data

import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.feature.nextpick.api.PickCompany
import com.codingpit.muviss.feature.nextpick.api.PickCriteria
import com.codingpit.muviss.feature.nextpick.domain.PickHistory
import com.codingpit.muviss.feature.nextpick.domain.PickHistoryReader
import com.codingpit.muviss.feature.nextpick.domain.PickQuestion
import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.flow.first

/**
 * The TMDB provider ids of the person's streaming services in the Taste Profile (#663). Services are keyed
 * by provider id, so a non-numeric value is not a service and is skipped rather than guessed at.
 *
 * A saved id is widened to every id that is the same service in another region (#1297): a choice saved as
 * Amazon `9` in Spain (saved before #1285) also matches `119`, the id Spain lists. The stored value is not
 * rewritten. Both consumers filter by region, so an id the region does not list matches nothing.
 */
internal suspend fun serviceIds(taste: TasteProfileApi): Set<Int> = taste.observe().first()
    .filter { it.kind == TasteKind.SERVICE }
    .mapNotNullTo(linkedSetOf()) { it.value.toIntOrNull() }
    .flatMapTo(linkedSetOf()) { TasteChoices.sameService(it) }

/**
 * The person's services as the TMDB provider ids of [region] (cross-region fix, #585). TMDB gives one service a
 * different provider id in another region (Prime Video is 119 in Spain and 9 in the United States), and
 * `/discover` and the cached flatrate lists are keyed by the region's ids, so a like saved in another region would
 * match nothing here.
 *
 * Per liked service: the saved id when [region] lists it (id first); otherwise the region's service with the same
 * name, trimmed and case-insensitive; otherwise the saved id as before, so a service the region does not list keeps
 * behaving as it always did. A value that is not a numeric id is skipped, as in [serviceIds]. The region's list is
 * read through [MetadataProvider.watchProviderCatalog] (one request per type per region a day, cached by the
 * provider). If it cannot be read, the saved ids stand: nothing is lost offline.
 */
internal suspend fun serviceIdsIn(taste: TasteProfileApi, metadata: MetadataProvider, region: String): Set<Int> {
    val liked = taste.observe().first().filter { it.kind == TasteKind.SERVICE }
    if (liked.isEmpty()) return emptySet()
    val listed = listOf(MediaType.MOVIE, MediaType.TV).flatMap { regionServices(metadata, it, region) }
    val listedIds = listed.mapTo(hashSetOf()) { it.id }
    val idByName = HashMap<String, String>()
    listed.forEach { idByName.getOrPut(normalizedName(it.name)) { it.id } }
    return liked.mapNotNullTo(linkedSetOf()) { item ->
        val saved = item.value.toIntOrNull() ?: return@mapNotNullTo null
        when {
            item.value in listedIds -> saved
            else -> idByName[normalizedName(item.label)]?.toIntOrNull() ?: saved
        }
    }
}

/** A type's catalogue for [region], or nothing when TMDB cannot supply it (the saved ids stand then). */
private suspend fun regionServices(metadata: MetadataProvider, type: MediaType, region: String): List<WatchProvider> = try {
    metadata.watchProviderCatalog(type, region)
} catch (@Suppress("SwallowedException") unavailable: MetadataError) {
    emptyList()
}

private fun normalizedName(name: String): String = name.trim().lowercase()

/**
 * The Taste Profile's liked genres as Muted Genre keys (#584). [TasteProfileApi.observe] already drops a
 * genre that is muted now (ObserveTasteProfileUseCase, ADR 0031), so a liked-then-muted genre cannot shape a
 * pick here. A value that is not `<movie|tv>:<id>` is ignored.
 */
internal suspend fun likedGenreKeys(taste: TasteProfileApi): Set<GenreKey> = taste.observe().first()
    .filter { it.kind == TasteKind.GENRE }
    .mapNotNullTo(linkedSetOf(), ::genreKeyOf)

/** Mirrors `TasteRules.genreKeyOf` in `:feature:settings:domain`, which this module may not depend on. */
private fun genreKeyOf(item: TasteItem): GenreKey? {
    val type = MediaType.entries.firstOrNull { it.wireName == item.value.substringBefore(':', "") } ?: return null
    val id = item.value.substringAfter(':', "")
    return if (id.isEmpty()) null else GenreKey(type, id)
}

/**
 * What the Taste Profile answers before a Pick Session opens (#741): the questions it settles, and the criteria
 * it contributes. Both go into `PickContext`, which the session reads.
 */
internal data class ProfileAnswers(val answered: Set<PickQuestion>, val criteria: PickCriteria)

/**
 * Turns the liked formats, languages and companies into [ProfileAnswers] (#741). One liked value of a kind is
 * an answer; two or more are not, because no single one of them says what the person wants tonight, so the
 * question stays open. A value the rule does not know is skipped, as an unknown genre or service is.
 *
 * - **Format** (`MOVIE`, `SERIES`, `LIMITED_SERIES`) answers [PickQuestion.FORMAT_AND_TIME] with a movie or a show.
 *   The question is one screen, so its runtime half is settled with it, as the session already treats it.
 * - **Language** (an ISO 639-1 code) sets the original language. [PickQuestion.ERA_AND_SERVICES] stays asked, for
 *   its era and services, and keeps the language through its answer (`PickAnswer.EraAndServices`).
 * - **Company** (`ALONE`, `PARTNER`, `FAMILY`) answers [PickQuestion.COMPANY].
 */
internal fun profileAnswers(items: List<TasteItem>): ProfileAnswers {
    val answered = mutableSetOf<PickQuestion>()
    var criteria = PickCriteria()

    items.valuesOf(TasteKind.FORMAT).mapNotNull(::formatType).singleOrNull()?.let { type ->
        answered += PickQuestion.FORMAT_AND_TIME
        criteria = criteria.copy(type = type)
    }
    items.valuesOf(TasteKind.LANGUAGE).singleOrNull()?.let { code ->
        criteria = criteria.copy(originalLanguage = code)
    }
    items.valuesOf(TasteKind.COMPANY).mapNotNull(::companyOf).singleOrNull()?.let { company ->
        answered += PickQuestion.COMPANY
        criteria = criteria.copy(company = company)
    }
    return ProfileAnswers(answered, criteria)
}

private fun List<TasteItem>.valuesOf(kind: TasteKind): List<String> = filter { it.kind == kind }.map { it.value }.filter { it.isNotBlank() }

/** `SERIES` and `LIMITED_SERIES` are both shows: the commitment a limited series implies is its own question. */
private fun formatType(value: String): MediaType? = when (value) {
    "MOVIE" -> MediaType.MOVIE
    "SERIES", "LIMITED_SERIES" -> MediaType.TV
    else -> null
}

private fun companyOf(value: String): PickCompany? = PickCompany.entries.firstOrNull { it.name == value }

/** Adds the Taste Profile's liked genres to the history another reader built (#584). */
internal class TasteHistoryReader(
    private val inner: PickHistoryReader,
    private val taste: () -> TasteProfileApi,
) : PickHistoryReader {
    override suspend fun read(criteria: PickCriteria): PickHistory = inner.read(criteria).copy(likedGenres = likedGenreKeys(taste()))
}
