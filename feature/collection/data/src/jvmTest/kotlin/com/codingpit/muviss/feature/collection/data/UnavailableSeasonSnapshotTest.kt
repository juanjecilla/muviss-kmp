@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.collection.domain.CollectionEntry
import com.codingpit.muviss.feature.collection.domain.MediaSnapshotSource
import com.codingpit.muviss.feature.collection.domain.NewEpisodeNotification
import com.codingpit.muviss.feature.collection.domain.RefreshAndFindNewEpisodesUseCase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A season answered with 404 (#1781) must not lower the stored counts, so nothing reads as new or as watched. */
class UnavailableSeasonSnapshotTest {

    private val show = MediaId.tmdbTv("1")
    private lateinit var database: MuvissDatabase
    private lateinit var repository: SqlDelightCollectionRepository
    private lateinit var answer: MediaDetails
    private lateinit var refresh: RefreshAndFindNewEpisodesUseCase
    private val clock = FakeClock(100L * 86_400_000L)

    @BeforeTest
    fun setUp() {
        database = inMemoryDatabase()
        repository = SqlDelightCollectionRepository(database.collectionEntryQueries, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)
        val source = object : MediaSnapshotSource {
            override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> = Result.success(answer)
        }
        refresh = RefreshAndFindNewEpisodesUseCase(repository, source, clock)
    }

    @Test
    fun without_a_stored_catalog_the_previous_counts_stay_and_the_return_is_not_news() = runTest {
        repository.upsertSnapshot(details(season(1, 2), season(2, 2)))
        tick(season(1, 2))

        assertEquals(emptyList(), refreshWith(details(season(1, 2), unavailable = setOf(2))))
        assertCounts(aired = 4, total = 4)
        assertEquals(WatchStatus.WATCHING, entry().status)

        assertEquals(emptyList(), refreshWith(details(season(1, 2), season(2, 2))))
        assertCounts(aired = 4, total = 4)
    }

    @Test
    fun without_a_stored_catalog_new_episodes_elsewhere_are_reported_once_the_season_returns() = runTest {
        repository.upsertSnapshot(details(season(1, 2), season(2, 2)))
        clock.advanceTo(LATER_MS)

        assertEquals(emptyList(), refreshWith(details(season(1, 2, new = 3), unavailable = setOf(2))))
        assertCounts(aired = 4, total = 4)

        assertEquals(listOf(3), refreshWith(details(season(1, 2, new = 3), season(2, 2))).map { it.newEpisodeCount })
    }

    @Test
    fun a_stored_season_is_counted_so_new_episodes_elsewhere_are_reported_once() = runTest {
        repository.upsertSnapshot(details(season(1, 2), season(2, 2)))
        store(season(2, 2))
        clock.advanceTo(LATER_MS)
        val outage = details(season(1, 2, new = 1), unavailable = setOf(2))

        assertEquals(listOf(1), refreshWith(outage).map { it.newEpisodeCount })
        assertCounts(aired = 5, total = 5)

        assertEquals(emptyList(), refreshWith(details(season(1, 2, new = 1), season(2, 2))))
    }

    @Test
    fun a_title_added_during_the_outage_does_not_announce_the_old_episodes_of_the_returning_season() = runTest {
        repository.upsertSnapshot(details(season(1, 2), unavailable = setOf(2)))
        assertCounts(aired = 2, total = 2)
        clock.advanceTo(LATER_MS)

        assertEquals(emptyList(), refreshWith(details(season(1, 2), unavailable = setOf(2))))
        assertEquals(emptyList(), refreshWith(details(season(1, 2), season(2, 2))))
        assertCounts(aired = 4, total = 4)
    }

    @Test
    fun a_title_added_during_the_outage_announces_an_episode_that_aired_after_it_was_added() = runTest {
        repository.upsertSnapshot(details(season(1, 2), unavailable = setOf(2)))
        clock.advanceTo(LATER_MS)

        assertEquals(emptyList(), refreshWith(details(season(1, 2, new = 1), unavailable = setOf(2))))
        assertEquals(listOf(1), refreshWith(details(season(1, 2, new = 1), season(2, 2))).map { it.newEpisodeCount })
        assertCounts(aired = 5, total = 5)

        assertEquals(listOf(1), refreshWith(details(season(1, 2, new = 2), season(2, 2))).map { it.newEpisodeCount })
    }

    @Test
    fun a_stored_catalog_behind_the_snapshot_does_not_lower_the_counts() = runTest {
        repository.upsertSnapshot(details(season(1, 2), season(2, 3)))
        store(season(2, 1))

        assertEquals(emptyList(), refreshWith(details(season(1, 2), unavailable = setOf(2))))
        assertCounts(aired = 5, total = 5)
    }

    @Test
    fun a_screen_refresh_during_the_outage_keeps_the_counts() = runTest {
        repository.upsertSnapshot(details(season(1, 2), season(2, 2)))

        repository.refreshSnapshot(details(season(1, 2), unavailable = setOf(2)))
        repository.upsertSnapshot(details(season(1, 2), unavailable = setOf(2)))

        assertCounts(aired = 4, total = 4)
    }

    @Test
    fun refreshSnapshotCounted_returns_the_seasons_its_counts_were_taken_from() = runTest {
        repository.upsertSnapshot(details(season(1, 2), season(2, 2)))
        store(season(2, 2))

        val counted = repository.refreshSnapshotCounted(details(season(1, 3), unavailable = setOf(2)))

        assertEquals(listOf(1, 2), counted.seasons.map { it.number })
        assertEquals(5, counted.seasons.sumOf { it.episodes.size })
        assertCounts(aired = 5, total = 5)
    }

    @Test
    fun a_season_the_show_no_longer_lists_still_lowers_the_counts() = runTest {
        repository.upsertSnapshot(details(season(1, 2), season(2, 2)))

        repository.refreshSnapshot(details(season(1, 2)))

        assertCounts(aired = 2, total = 2)
    }

    private suspend fun refreshWith(details: MediaDetails): List<NewEpisodeNotification> {
        answer = details
        return refresh()
    }

    private suspend fun entry(): CollectionEntry = repository.observeAll().first().single()

    private suspend fun assertCounts(aired: Int, total: Int) {
        val entry = entry()
        assertEquals(aired to total, entry.airedEpisodes to entry.totalEpisodes)
    }

    private fun details(vararg seasons: Season, unavailable: Set<Int> = emptySet()) = MediaDetails(
        MediaSummary(show, "Show"),
        productionStatus = ProductionStatus.RETURNING,
        seasons = seasons.toList(),
        unavailableSeasons = unavailable,
    )

    /** [episodes] aired on day 1, before the title is added on day 100; [new] more aired on [NEW_AIR_DAY], after it. */
    private fun season(number: Int, episodes: Int, new: Int = 0) = Season(
        number,
        "Season $number",
        (1..episodes + new).map {
            Episode(EpisodeId(show, number, it), number, it, "Episode $it", airDateEpochDay = if (it <= episodes) 1L else NEW_AIR_DAY)
        },
    )

    private suspend fun store(season: Season) = season.episodes.forEach {
        database.episodeQueries.upsert(it.id.toString(), show.toString(), season.number.toLong(), season.name, it.episodeNumber.toLong(), it.name, it.airDateEpochDay, null, null, 0L)
    }

    private suspend fun tick(season: Season) = season.episodes.forEach {
        database.episodeProgressQueries.upsert(it.id.toString(), show.toString(), season.number.toLong(), it.episodeNumber.toLong(), true, 1L, false)
    }
}

private const val NEW_AIR_DAY = 150L
private const val LATER_MS = 200L * 86_400_000L
