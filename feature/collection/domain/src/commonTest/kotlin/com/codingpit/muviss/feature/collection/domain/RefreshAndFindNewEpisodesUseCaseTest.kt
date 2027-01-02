package com.codingpit.muviss.feature.collection.domain

import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val TODAY_EPOCH_DAY = 100L
private const val TODAY_EPOCH_MS = TODAY_EPOCH_DAY * 86_400_000L

/** Test double for [MediaSnapshotSource]: each media id resolves to a canned [MediaDetails] (or a failure). */
private class FakeMediaSnapshotSource(private val detailsByMediaId: Map<MediaId, Result<MediaDetails>>) : MediaSnapshotSource {
    override suspend fun fetch(mediaId: MediaId): Result<MediaDetails> = detailsByMediaId[mediaId] ?: error("No fixture for $mediaId")
}

/** Test double for [CollectionRepository]: [refreshSnapshot] just records what it was called with. */
private class FakeCollectionRepository(entries: List<CollectionEntry>) : CollectionRepository {
    private val state = MutableStateFlow(entries)
    val upsertedDetails = mutableListOf<MediaDetails>()

    override fun observeAll(): Flow<List<CollectionEntry>> = state
    override fun observeEntry(mediaId: MediaId): Flow<CollectionEntry?> = error("not used")

    // A refresh must not go through the add path: that one is a synced write (EPIC 39).
    override suspend fun upsertSnapshot(details: MediaDetails) = error("a refresh must use refreshSnapshot")

    override suspend fun refreshSnapshot(details: MediaDetails) {
        upsertedDetails += details
    }

    /** What the first catalog read saw, when a test needs it to differ from the details passed in (a write raced it). */
    var firstRead: MediaDetails? = null

    /** What the snapshot counted, when a test needs it to differ from what the first read saw. */
    var counted: MediaDetails? = null

    override suspend fun withCachedSeasons(details: MediaDetails): MediaDetails = firstRead ?: details

    override suspend fun refreshSnapshotCounted(details: MediaDetails): MediaDetails {
        val result = counted ?: details
        refreshSnapshot(result)
        return result
    }

    override suspend fun remove(mediaId: MediaId) = error("not used")
    override suspend fun setFavorite(mediaId: MediaId, favorite: Boolean) = error("not used")
    override suspend fun setNotificationsMuted(mediaId: MediaId, muted: Boolean) = error("not used")
    override suspend fun setRating(mediaId: MediaId, rating: Int?) = error("not used")
    override suspend fun setNote(mediaId: MediaId, note: String?) = error("not used")

    override suspend fun setRevisitWillingness(mediaId: MediaId, willing: Boolean?) = error("not used")

    override suspend fun setCoWatchPinned(mediaId: MediaId, pinned: Boolean) = error("not used")
}

/**
 * Exercises the actual wiring [feature.collection.api.CollectionApi.refreshAndFindNewEpisodes]
 * runs in production: read the saved library, re-fetch each title, upsert
 * the refreshed snapshot (same as `RefreshCollectionSnapshotsUseCase`), then
 * diff — proving muted-show exclusion and the fetch/upsert loop compose
 * correctly with [NewEpisodesCalculator], not just the calculator alone.
 */
class RefreshAndFindNewEpisodesUseCaseTest {

    private val severance = MediaId.tmdbTv("95396")
    private val theBear = MediaId.tmdbTv("136315")

    private fun entry(mediaId: MediaId, title: String, airedEpisodes: Int, muted: Boolean = false, addedAtEpochMs: Long = 0L) = CollectionEntry(
        mediaId = mediaId,
        title = title,
        posterUrl = null,
        releaseYear = null,
        productionStatus = ProductionStatus.RETURNING,
        totalEpisodes = 10,
        airedEpisodes = airedEpisodes,
        favorite = false,
        addedAtEpochMs = addedAtEpochMs,
        notificationsMuted = muted,
    )

    /**
     * A show's fresh TMDB snapshot: [priorAiredCount] filler episodes that
     * already aired plus one new one at [newSeason]/[newNumber] airing
     * today — the aired *count* the use case diffs against [priorAiredCount]
     * is the sum of all of them, matching a real TMDB response's whole
     * season/episode catalog rather than just what's new.
     */
    private fun tvDetailsWithNewEpisode(mediaId: MediaId, title: String, priorAiredCount: Int, newSeason: Int, newNumber: Int): MediaDetails {
        val fillers = (1..priorAiredCount).map { number ->
            Episode(EpisodeId(mediaId, 1, number), 1, number, "Filler $number", TODAY_EPOCH_DAY - priorAiredCount + number)
        }
        val new = Episode(EpisodeId(mediaId, newSeason, newNumber), newSeason, newNumber, "New", TODAY_EPOCH_DAY)
        return MediaDetails(
            summary = MediaSummary(mediaId, title),
            productionStatus = ProductionStatus.RETURNING,
            seasons = listOf(Season(1, "S1", fillers + new)),
        )
    }

    @Test
    fun refreshes_every_saved_title_and_reports_the_ones_with_new_episodes() = runTest {
        val repository = FakeCollectionRepository(listOf(entry(severance, "Severance", airedEpisodes = 4)))
        val snapshotSource = FakeMediaSnapshotSource(
            mapOf(severance to Result.success(tvDetailsWithNewEpisode(severance, "Severance", priorAiredCount = 4, newSeason = 2, newNumber = 5))),
        )
        val useCase = RefreshAndFindNewEpisodesUseCase(repository, snapshotSource, FakeClock(TODAY_EPOCH_MS))

        val result = useCase()

        assertEquals(NewEpisodeNotification(severance, "Severance", newEpisodeCount = 1, latestEpisodeLabel = "S02E05"), result.single())
        assertEquals(1, repository.upsertedDetails.size) // the refreshed snapshot was persisted too.
    }

    /** The add day an alert is capped at is the person's local day, like `todayEpochDay` (#1781 review). */
    @Test
    fun an_episode_that_aired_on_the_local_add_day_is_not_reported_as_new() = runTest {
        // 20:00 UTC the day before today is already today at UTC+5, the day the new episode is dated.
        val addedAt = TODAY_EPOCH_MS - 4L * 3_600_000L
        val repository = FakeCollectionRepository(listOf(entry(severance, "Severance", airedEpisodes = 4, addedAtEpochMs = addedAt)))
        val snapshotSource = FakeMediaSnapshotSource(
            mapOf(severance to Result.success(tvDetailsWithNewEpisode(severance, "Severance", priorAiredCount = 4, newSeason = 2, newNumber = 5))),
        )
        val useCase = RefreshAndFindNewEpisodesUseCase(repository, snapshotSource, FakeClock(TODAY_EPOCH_MS, utcOffsetMs = 5L * 3_600_000L))

        assertEquals(emptyList(), useCase())
    }

    /**
     * A catalog save between the refresh's two reads must not drop the notification: the diff takes the seasons the
     * snapshot counted, not the ones an earlier read saw (#1781 review). The first read lacks the new season; the
     * counted read has it.
     */
    @Test
    fun a_catalog_save_between_two_reads_does_not_drop_the_notification() = runTest {
        val repository = FakeCollectionRepository(listOf(entry(severance, "Severance", airedEpisodes = 4)))
        val fetched = tvDetailsWithNewEpisode(severance, "Severance", priorAiredCount = 4, newSeason = 2, newNumber = 5)
        repository.firstRead = fetched.copy(seasons = emptyList(), unavailableSeasons = setOf(2))
        repository.counted = fetched
        val snapshotSource = FakeMediaSnapshotSource(mapOf(severance to Result.success(fetched)))
        val useCase = RefreshAndFindNewEpisodesUseCase(repository, snapshotSource, FakeClock(TODAY_EPOCH_MS))

        val result = useCase()

        assertEquals(NewEpisodeNotification(severance, "Severance", newEpisodeCount = 1, latestEpisodeLabel = "S02E05"), result.single())
        assertEquals(fetched, repository.upsertedDetails.single())
    }

    @Test
    fun muted_shows_are_excluded_from_the_result_but_still_refreshed() = runTest {
        val repository = FakeCollectionRepository(listOf(entry(severance, "Severance", airedEpisodes = 4, muted = true)))
        val snapshotSource = FakeMediaSnapshotSource(
            mapOf(severance to Result.success(tvDetailsWithNewEpisode(severance, "Severance", priorAiredCount = 4, newSeason = 2, newNumber = 5))),
        )
        val useCase = RefreshAndFindNewEpisodesUseCase(repository, snapshotSource, FakeClock(TODAY_EPOCH_MS))

        val result = useCase()

        assertTrue(result.isEmpty())
        assertEquals(1, repository.upsertedDetails.size) // muting hides the notification, not the refresh itself.
    }

    @Test
    fun a_failed_fetch_for_one_show_does_not_block_the_others() = runTest {
        val repository = FakeCollectionRepository(
            listOf(entry(severance, "Severance", airedEpisodes = 4), entry(theBear, "The Bear", airedEpisodes = 2)),
        )
        val snapshotSource = FakeMediaSnapshotSource(
            mapOf(
                severance to Result.failure(IllegalStateException("network error")),
                theBear to Result.success(tvDetailsWithNewEpisode(theBear, "The Bear", priorAiredCount = 2, newSeason = 1, newNumber = 3)),
            ),
        )
        val useCase = RefreshAndFindNewEpisodesUseCase(repository, snapshotSource, FakeClock(TODAY_EPOCH_MS))

        val result = useCase()

        assertEquals(NewEpisodeNotification(theBear, "The Bear", newEpisodeCount = 1, latestEpisodeLabel = "S01E03"), result.single())
    }
}
