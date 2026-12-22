package com.codingpit.muviss.feature.progress.ui.accessibility

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.FakeFeatureFlags
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.progress.domain.CompletionDetector
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogCache
import com.codingpit.muviss.feature.progress.domain.FetchEpisodeCatalogUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveLastWatchedAtUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveSeenEpisodesUseCase
import com.codingpit.muviss.feature.progress.domain.TickEpisodeUseCase
import com.codingpit.muviss.feature.progress.domain.ToggleEpisodeSeenUseCase
import com.codingpit.muviss.feature.progress.domain.WatchNextUseCase
import com.codingpit.muviss.feature.progress.ui.FakeCollectionApi
import com.codingpit.muviss.feature.progress.ui.FakeEpisodeCatalogSource
import com.codingpit.muviss.feature.progress.ui.FakeProgressRepository
import com.codingpit.muviss.feature.progress.ui.FakeUpcomingCatalogSource
import com.codingpit.muviss.feature.progress.ui.FakeUpcomingCollectionApi
import com.codingpit.muviss.feature.progress.ui.InMemoryEpisodeCatalogStore
import com.codingpit.muviss.feature.progress.ui.ProgressScreen
import com.codingpit.muviss.feature.progress.ui.ProgressViewModel
import com.codingpit.muviss.feature.progress.ui.UpcomingViewModel
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/** Accessibility Test Framework over the Progress tab (#1483), with one show waiting in Watch Next. */
class ProgressAccessibilityTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        compose.enableAccessibilityChecks()
    }

    /** A check over a screen with nothing clickable would pass for the wrong reason, so that is asserted first. */
    private fun check(what: String) {
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isNotEmpty(), "$what has no clickable node")
        compose.onRoot().tryPerformAccessibilityChecks()
    }

    @Test
    fun progressTabPassesAccessibilityChecks() {
        val show = MediaId.tmdbTv("1399")
        val episodes = listOf(1, 2).map { Episode(id = EpisodeId(show, 1, it), seasonNumber = 1, episodeNumber = it, name = "Episode $it", airDateEpochDay = 50L) }
        val clock = FakeClock(100L * 86_400_000L)
        val collection = FakeCollectionApi(listOf(CollectionSummary(show, "Some Show", posterUrl = null, status = WatchStatus.WATCHING)))
        val progress = FakeProgressRepository()
        val cache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(FakeEpisodeCatalogSource(mapOf(show to listOf(Season(1, "Season 1", episodes))))), InMemoryEpisodeCatalogStore(), DataEraseFence())
        val watchNext = ProgressViewModel(
            WatchNextUseCase({ collection }, ObserveSeenEpisodesUseCase(progress), ObserveLastWatchedAtUseCase(progress), cache, clock),
            TickEpisodeUseCase(ToggleEpisodeSeenUseCase(progress), CompletionDetector.None),
            cache,
            FakeFeatureFlags(),
        )
        val upcomingCache = EpisodeCatalogCache(FetchEpisodeCatalogUseCase(FakeUpcomingCatalogSource(emptyMap())), InMemoryEpisodeCatalogStore(), DataEraseFence())
        val upcoming = UpcomingViewModel(FakeUpcomingCollectionApi(emptyList()), upcomingCache, clock)
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                ProgressScreen(watchNext, upcoming, onOpenDetail = {}, onOpenCoWatch = null)
            }
        }
        compose.waitUntil(LOAD_TIMEOUT_MS) { watchNext.state.value.items.isNotEmpty() }
        check("Watch Next")
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 10_000L
    }
}
