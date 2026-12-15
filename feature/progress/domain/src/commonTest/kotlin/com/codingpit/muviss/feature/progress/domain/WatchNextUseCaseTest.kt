@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.progress.domain

import app.cash.turbine.test
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The watch-next join, tested where it now lives. These assertions were
 * `ProgressViewModelTest`'s until EPIC 22 moved the join into the domain so
 * the widgets could ask the same question; the ViewModel keeps only the tests
 * about being a ViewModel.
 */
class WatchNextUseCaseTest {

    private val show = MediaId.tmdbTv("1399")
    private val ep1 = EpisodeId(show, 1, 1)
    private val ep2 = EpisodeId(show, 1, 2)

    // "Today" is epoch day 100 (millis irrelevant beyond that division).
    private val today = 100L * 86_400_000L

    private val seasons = listOf(
        Season(1, "Season 1", listOf(testEpisode(show, 1, 1, 50), testEpisode(show, 1, 2, 60))),
    )

    private fun useCase(
        collectionApi: FakeCollectionApi,
        repository: FakeProgressRepository,
        catalogs: Map<MediaId, List<Season>> = mapOf(show to seasons),
        store: InMemoryEpisodeCatalogStore = InMemoryEpisodeCatalogStore(),
        countSpecials: Boolean = false,
    ) = WatchNextUseCase(
        { collectionApi },
        ObserveSeenEpisodesUseCase(repository),
        ObserveLastWatchedAtUseCase(repository),
        EpisodeCatalogCache(FetchEpisodeCatalogUseCase(MapEpisodeCatalogSource(catalogs)), store, DataEraseFence()),
        FakeClock(today),
        flowOf(countSpecials),
    )

    @Test
    fun names_the_next_unseen_episode_of_a_watching_show() = runTest {
        val watchNext = useCase(FakeCollectionApi(listOf(collectionSummary(show))), FakeProgressRepository())

        watchNext().test {
            val item = awaitItem().singleOrNull() ?: awaitItem().single()
            assertEquals(show, item.mediaId)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun ignores_titles_that_are_not_watching() = runTest {
        val notStarted = collectionSummary(MediaId.tmdbTv("2"), status = WatchStatus.NOT_STARTED)
        val watched = collectionSummary(MediaId.tmdbTv("3"), status = WatchStatus.WATCHED)
        val watchNext = useCase(FakeCollectionApi(listOf(notStarted, watched)), FakeProgressRepository())

        assertEquals(emptyList(), watchNext().first())
    }

    @Test
    fun advances_when_the_named_episode_is_ticked() = runTest {
        val repository = FakeProgressRepository()
        val watchNext = useCase(FakeCollectionApi(listOf(collectionSummary(show))), repository)

        watchNext().test {
            var item = awaitItem().firstOrNull()
            while (item?.nextEpisode == null) item = awaitItem().firstOrNull()
            assertEquals(ep1, item.nextEpisode?.id)

            repository.setSeen(ep1, true)

            var advanced = awaitItem().single()
            while (advanced.nextEpisode?.id == ep1) advanced = awaitItem().single()
            assertEquals(ep2, advanced.nextEpisode?.id)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun counts_seen_against_aired_episodes_only() = runTest {
        val repository = FakeProgressRepository()
        val unaired = listOf(
            Season(
                1,
                "Season 1",
                listOf(testEpisode(show, 1, 1, 50), testEpisode(show, 1, 2, 60), testEpisode(show, 1, 3, 900)),
            ),
        )
        val watchNext = useCase(FakeCollectionApi(listOf(collectionSummary(show))), repository, mapOf(show to unaired))

        watchNext().test {
            var item = awaitItem().firstOrNull()
            while (item?.airedCount == 0) item = awaitItem().firstOrNull()
            assertEquals(2, item?.airedCount)
            assertEquals(0, item?.seenCount)
            assertNull(item?.progress?.takeIf { it != 0f })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun names_nothing_once_every_aired_episode_is_seen() = runTest {
        val repository = FakeProgressRepository()
        repository.setSeen(ep1, true)
        repository.setSeen(ep2, true)
        val watchNext = useCase(FakeCollectionApi(listOf(collectionSummary(show))), repository)

        watchNext().test {
            var item = awaitItem().firstOrNull()
            while (item == null || item.airedCount == 0) item = awaitItem().firstOrNull()
            assertNull(item.nextEpisode)
            assertEquals(2, item.seenCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * The offline case a widget lives in: nothing has ever been fetched, but
     * the catalog is on disk, so the next episode still has a name.
     */
    @Test
    fun answers_from_the_store_with_no_source_available() = runTest {
        val repository = FakeProgressRepository()
        val store = InMemoryEpisodeCatalogStore(mapOf(show to seasons))
        val watchNext = useCase(
            FakeCollectionApi(listOf(collectionSummary(show))),
            repository,
            catalogs = emptyMap(),
            store = store,
        )

        watchNext().test {
            var item = awaitItem().firstOrNull()
            while (item?.nextEpisode == null) item = awaitItem().firstOrNull()
            assertEquals(ep1, item.nextEpisode?.id)
            assertTrue(store.savedIds.isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * A hanging provider must cost one row its episode name, never the whole
     * list — the shape of the never-ending spinner EPIC 20 had to fix.
     */
    @Test
    fun emits_rows_before_a_catalog_is_available() = runTest {
        val watchNext = useCase(
            FakeCollectionApi(listOf(collectionSummary(show, title = "Firefly"))),
            FakeProgressRepository(),
            catalogs = emptyMap(),
        )

        val first = watchNext().first()
        assertEquals(listOf("Firefly"), first.map { it.title })
        assertNull(first.single().nextEpisode)
    }

    /** A season 0 special that aired before today and was never watched (ADR 0037). */
    private val special = Season(0, "Specials", listOf(testEpisode(show, 0, 1, 40)))

    /**
     * Regular episodes all seen, one aired special unseen: nothing regular is left to name, so the title has no next
     * episode, but it stays in Watch Next in the "specials left" state so the person can see it and open Detail (#842).
     */
    @Test
    fun keeps_a_title_whose_only_unseen_aired_episodes_are_specials_in_the_specials_left_state() = runTest {
        val repository = FakeProgressRepository()
        repository.setSeen(ep1, true)
        repository.setSeen(ep2, true)
        val watchNext = useCase(
            FakeCollectionApi(listOf(collectionSummary(show))),
            repository,
            catalogs = mapOf(show to seasons + special),
            countSpecials = true,
        )

        watchNext().test {
            var items = awaitItem()
            while (items.isEmpty() || !items.single().catalogLoaded) items = awaitItem()
            val item = items.single()
            assertEquals(show, item.mediaId)
            assertNull(item.nextEpisode)
            assertTrue(item.catalogLoaded)
            assertTrue(item.hasOnlySpecialsLeft)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun a_title_with_no_unseen_aired_episodes_at_all_is_not_in_the_specials_left_state() = runTest {
        val repository = FakeProgressRepository()
        repository.setSeen(ep1, true)
        repository.setSeen(ep2, true)
        repository.setSeen(special.episodes.single().id, true)
        val watchNext = useCase(
            FakeCollectionApi(listOf(collectionSummary(show))),
            repository,
            catalogs = mapOf(show to seasons + special),
            countSpecials = true,
        )

        watchNext().test {
            var items = awaitItem()
            while (items.isEmpty() || !items.single().catalogLoaded) items = awaitItem()
            assertEquals(false, items.single().hasOnlySpecialsLeft)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun keeps_a_title_with_an_unseen_regular_episode_even_when_a_special_is_unseen() = runTest {
        val watchNext = useCase(
            FakeCollectionApi(listOf(collectionSummary(show))),
            FakeProgressRepository(),
            catalogs = mapOf(show to seasons + special),
            countSpecials = true,
        )

        watchNext().test {
            var item = awaitItem().firstOrNull()
            while (item?.nextEpisode == null) item = awaitItem().firstOrNull()
            assertEquals(ep1, item.nextEpisode?.id)
            assertEquals(3, item.airedCount)
            assertTrue(item.catalogLoaded)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** A title whose catalog has not arrived keeps its row: nothing aired is known, so it is not "only specials". */
    @Test
    fun keeps_a_title_whose_catalog_has_not_arrived() = runTest {
        // A failed fetch leaves nothing stored or cached, so the catalog is genuinely absent (not loaded but empty).
        val unavailable = object : EpisodeCatalogSource {
            override suspend fun fetch(mediaId: MediaId): Result<List<Season>> = Result.failure(IllegalStateException("catalog unavailable"))
        }
        val watchNext = WatchNextUseCase(
            { FakeCollectionApi(listOf(collectionSummary(show, title = "Firefly"))) },
            ObserveSeenEpisodesUseCase(FakeProgressRepository()),
            ObserveLastWatchedAtUseCase(FakeProgressRepository()),
            EpisodeCatalogCache(FetchEpisodeCatalogUseCase(unavailable), InMemoryEpisodeCatalogStore(), DataEraseFence()),
            FakeClock(today),
        )

        val first = watchNext().first().single()
        assertEquals(false, first.catalogLoaded)
        assertEquals(0, first.airedCount)
        assertEquals(false, first.hasOnlySpecialsLeft)
    }

    private val older = MediaId.tmdbTv("2")
    private val newer = MediaId.tmdbTv("3")

    private fun orderedIds(items: List<com.codingpit.muviss.feature.progress.api.WatchNextItem>) = items.map { it.mediaId }

    @Test
    fun orders_by_most_recent_play() = runTest {
        val repository = FakeProgressRepository()
        repository.lastWatched.value = mapOf(older to 2_000L, newer to 1_000L, show to 3_000L)
        val summaries = listOf(older, newer, show).map { collectionSummary(it) }
        val watchNext = useCase(FakeCollectionApi(summaries), repository, catalogs = emptyMap())

        assertEquals(listOf(show, older, newer), orderedIds(watchNext().first()))
    }

    @Test
    fun title_without_plays_falls_back_to_added_date() = runTest {
        val repository = FakeProgressRepository()
        repository.lastWatched.value = mapOf(older to 5_000L)
        val summaries = listOf(
            collectionSummary(show, addedAtEpochMs = 9_000L),
            collectionSummary(older),
            collectionSummary(newer, addedAtEpochMs = 4_000L),
        )
        val watchNext = useCase(FakeCollectionApi(summaries), repository, catalogs = emptyMap())

        assertEquals(listOf(show, older, newer), orderedIds(watchNext().first()))
    }

    @Test
    fun a_new_play_moves_its_title_to_the_top_and_removing_it_moves_it_back() = runTest {
        val repository = FakeProgressRepository()
        repository.lastWatched.value = mapOf(show to 1_000L, older to 2_000L)
        val summaries = listOf(show, older).map { collectionSummary(it) }
        val watchNext = useCase(FakeCollectionApi(summaries), repository, catalogs = emptyMap())

        watchNext().test {
            assertEquals(listOf(older, show), orderedIds(awaitItem()))

            repository.lastWatched.value = mapOf(show to 3_000L, older to 2_000L)
            assertEquals(listOf(show, older), orderedIds(awaitItem()))

            repository.lastWatched.value = mapOf(show to 1_000L, older to 2_000L)
            assertEquals(listOf(older, show), orderedIds(awaitItem()))
            cancelAndIgnoreRemainingEvents()
        }
    }
}
