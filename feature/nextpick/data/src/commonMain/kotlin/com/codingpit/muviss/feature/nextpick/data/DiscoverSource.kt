package com.codingpit.muviss.feature.nextpick.data

import com.codingpit.muviss.core.network.DiscoverFilters
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.nextpick.api.PickCompany
import com.codingpit.muviss.feature.nextpick.api.PickCriteria
import com.codingpit.muviss.feature.nextpick.api.PickEra
import com.codingpit.muviss.feature.nextpick.api.PickRuntime
import com.codingpit.muviss.feature.nextpick.api.PickSource
import com.codingpit.muviss.feature.nextpick.domain.CandidateSource
import com.codingpit.muviss.feature.nextpick.domain.FamilyCertifications
import com.codingpit.muviss.feature.nextpick.domain.MoodGenres
import com.codingpit.muviss.feature.nextpick.domain.PickCandidate
import com.codingpit.muviss.feature.nextpick.domain.PickCandidates
import com.codingpit.muviss.feature.nextpick.domain.PickContext
import com.codingpit.muviss.feature.nextpick.domain.PickMuting
import com.codingpit.muviss.feature.nextpick.domain.effectiveMuting
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.MutedGenres
import kotlinx.coroutines.flow.first

/**
 * TMDB's `/discover` with the session's answers as filters (EPIC 51, ADR 0032). Silent offline and for
 * "my list": those have no catalogue to ask. Only page 1 is read, which is enough for an engine that
 * returns one pick or a handful.
 *
 * A result the library already holds is annotated with its status, so the engine can tell "something
 * new" from a title the person is watching or has finished.
 *
 * The Muted Genres go to TMDB as `excludedGenreIds` (#662), so a muted-heavy catalogue still fills the page.
 * A genre a mood picked is not excluded, as [effectiveMuting] says. "Only my services" (#663) goes as
 * `watchProviderIds` with the region, which TMDB filters on its side, so no title is fetched to be checked.
 * A Taste Profile with no services narrows nothing, under the same flag: the same rule `OwnServicesCandidates` applies to the library.
 *
 * A failed request ([MetadataError]: rate limited, unauthorized, an offline race) means "no catalogue
 * candidates" when the person said either is fine: the library can still answer, and one failed call must
 * not end the session. For "something new" there is nothing else to ask, so the failure stands.
 */
internal class DiscoverSource(
    private val metadata: MetadataProvider,
    private val collection: () -> CollectionApi,
    private val thisYear: () -> Int,
    private val muting: PickMuting,
    private val taste: () -> TasteProfileApi,
    private val region: () -> String,
) : PickCandidates {

    override suspend fun gather(criteria: PickCriteria, context: PickContext): List<PickCandidate> {
        if (!context.online || criteria.source == PickSource.MY_LIST) return emptyList()
        val statuses = collection().observeSummaries().first().associate { it.mediaId to it.status }
        val types = listOfNotNull(criteria.type).ifEmpty { listOf(MediaType.MOVIE, MediaType.TV) }
        val muted = effectiveMuting(criteria, muting.current())
        // One read per pick: a region change while the catalogues load must not split the ids from the watch region.
        val pickRegion = region()
        // The region's resolved ids plus the static same-service widening (#1297), as the two mechanisms are both kept.
        val services = if (criteria.onlyMyServices) serviceIdsIn(taste(), metadata, pickRegion) + serviceIds(taste()) else emptySet()
        return types.flatMap { type ->
            val page = try {
                metadata.discoverFiltered(type, page = 1, filters = filtersFor(criteria, type, muted, services, pickRegion))
            } catch (failure: MetadataError) {
                if (criteria.source == PickSource.EITHER) return@flatMap emptyList() else throw failure
            }
            page.items.map { summary ->
                PickCandidate(
                    summary = summary,
                    source = CandidateSource.DISCOVER,
                    libraryStatus = statuses[summary.id],
                )
            }
        }
    }

    private fun filtersFor(
        criteria: PickCriteria,
        type: MediaType,
        muted: MutedGenres,
        services: Set<Int>,
        region: String,
    ): DiscoverFilters {
        val runtime = runtimeBounds(criteria.runtime)
        val era = eraBounds(criteria.era)
        val certification = criteria.company?.takeIf { it == PickCompany.FAMILY }?.let { FamilyCertifications.forRegion(region, type) }
        return DiscoverFilters(
            genreIds = MoodGenres.genreIds(criteria.moods, type),
            excludedGenreIds = muted.forType(type),
            watchProviderIds = services,
            watchRegion = region.takeIf { services.isNotEmpty() },
            minRuntimeMinutes = runtime.first,
            maxRuntimeMinutes = runtime.second,
            originalLanguage = criteria.originalLanguage,
            releasedOnOrAfterEpochDay = era.first,
            releasedOnOrBeforeEpochDay = era.second,
            certificationCountry = certification?.country,
            certifications = certification?.allowed.orEmpty(),
        )
    }

    private fun runtimeBounds(runtime: PickRuntime?): Pair<Int?, Int?> = when (runtime) {
        null -> null to null
        PickRuntime.QUICK -> null to QUICK_MAX
        PickRuntime.EVENING -> null to EVENING_MAX
        PickRuntime.BINGE -> (EVENING_MAX + 1) to null
    }

    /** Epoch-day bounds for a release. "Classic" is an upper bound only; "new" a lower one. Coarse on purpose: a year is enough. */
    private fun eraBounds(era: PickEra?): Pair<Long?, Long?> {
        val year = thisYear()
        return when (era) {
            null -> null to null
            PickEra.NEW -> epochDayOf(year - NEW_YEARS) to null
            PickEra.CLASSIC -> null to epochDayOf(year - CLASSIC_YEARS)
        }
    }

    private fun epochDayOf(year: Int): Long = (year - 1970).toLong() * DAYS_PER_YEAR

    private companion object {
        const val QUICK_MAX = 100
        const val EVENING_MAX = 150
        const val NEW_YEARS = 5
        const val CLASSIC_YEARS = 25
        const val DAYS_PER_YEAR = 365L
    }
}
