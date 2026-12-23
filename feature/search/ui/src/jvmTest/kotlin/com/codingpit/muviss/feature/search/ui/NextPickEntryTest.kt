@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.NoDiscoverCache
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * "What's next?" (EPIC 51, #545) on the two search-feature screens that offer it: Discover, and the Detail of a
 * Watched or Finished title. A null callback draws nothing at all, which is how a peer without the Pick Session
 * (or a test) gets no entry.
 */
class NextPickEntryTest {

    private val mediaId = MediaId.tmdbMovie("603")

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun discover_offers_what_s_next_and_opening_it_calls_back() = runComposeUiTest {
        var opened = 0
        setContent { DiscoverWithEntry(onOpenNextPick = { opened++ }) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertExists().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun discover_without_a_callback_draws_no_entry() = runComposeUiTest {
        setContent { DiscoverWithEntry(onOpenNextPick = null) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertDoesNotExist()
    }

    @Test
    fun a_watched_title_offers_what_s_next_and_opening_it_calls_back() = runComposeUiTest {
        var opened = 0
        setContent { DetailWithEntry(WatchStatus.WATCHED, onOpenNextPick = { opened++ }) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertExists().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun a_finished_title_opens_the_session_anchored_on_itself() = runComposeUiTest {
        // "More like the one you just finished" (#664): the entry hands back the title it is on.
        val anchors = mutableListOf<MediaId>()
        setContent { DetailWithEntry(WatchStatus.FINISHED, onOpenNextPick = { anchors += it }) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertExists().performClick()
        assertEquals(listOf(MediaId.tmdbMovie("603")), anchors)
    }

    @Test
    fun a_finished_title_offers_what_s_next() = runComposeUiTest {
        setContent { DetailWithEntry(WatchStatus.FINISHED, onOpenNextPick = {}) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertExists()
    }

    @Test
    fun a_title_still_being_watched_offers_no_what_s_next() = runComposeUiTest {
        setContent { DetailWithEntry(WatchStatus.WATCHING, onOpenNextPick = {}) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertDoesNotExist()
    }

    @Test
    fun a_title_outside_the_library_offers_no_what_s_next() = runComposeUiTest {
        setContent { DetailWithEntry(status = null, onOpenNextPick = {}) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertDoesNotExist()
    }

    @Test
    fun a_watched_title_without_a_callback_draws_no_entry() = runComposeUiTest {
        setContent { DetailWithEntry(WatchStatus.WATCHED, onOpenNextPick = null) }
        waitForIdle()

        onNodeWithTag(NEXT_PICK_ENTRY_TAG).assertDoesNotExist()
    }
}

/** The behaviour tests' frame: the screen under its own theme. */
@Composable
internal fun DiscoverWithEntry(onOpenNextPick: (() -> Unit)?, darkTheme: Boolean = false) {
    MuvissTheme(darkTheme = darkTheme) { DiscoverWithEntryContent(onOpenNextPick) }
}

/**
 * The screen without a theme, for [NextPickEntryGoldenTest], which installs its own around `GoldenSurface`. A theme
 * inside the frame would replace the pinned typography and leave the frame's background unpainted.
 */
@Composable
internal fun DiscoverWithEntryContent(onOpenNextPick: (() -> Unit)?) {
    val repo = FakeRepo()
    val viewModel = SearchViewModel(
        SearchMediaUseCase(repo),
        DiscoverMediaUseCase(repo),
        RecommendationsUseCase(repo),
        FakeSearchCollectionApi(),
        FakeTriageApi(),
        FakeMutingApi(),
        DiscoverFeed(repo, NoDiscoverCache, FakeClock(epochMs = 0L)),
    )
    SearchScreen(viewModel = viewModel, onOpenDetail = {}, onOpenTriage = {}, onOpenNextPick = onOpenNextPick)
}

/** The behaviour tests' frame: the screen under its own theme. */
@Composable
internal fun DetailWithEntry(status: WatchStatus?, onOpenNextPick: ((MediaId) -> Unit)?, darkTheme: Boolean = false) {
    MuvissTheme(darkTheme = darkTheme) { DetailWithEntryContent(status, onOpenNextPick) }
}

/** The screen without a theme; see [DiscoverWithEntryContent]. */
@Composable
internal fun DetailWithEntryContent(status: WatchStatus?, onOpenNextPick: ((MediaId) -> Unit)?) {
    val mediaId = MediaId.tmdbMovie("603")
    val repo = FakeDetailRepo(details = MediaDetails(MediaSummary(mediaId, "The Matrix", year = 1999)))
    val collection = FakeCollectionApi()
    if (status != null) collection.setStatus(mediaId, status)
    val viewModel = DetailViewModel(
        mediaId,
        MediaDetailUseCase(repo),
        DetailPeers(collection, FakeProgressApi().over(collection), FakeTriageApi(), FakeMutingApi()),
        WatchProvidersUseCase(repo),
        MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
        FakeClock(0L),
    )
    DetailScreen(viewModel = viewModel, onBack = {}, onOpenDetail = {}, onOpenEpisode = {}, onOpenNextPick = onOpenNextPick)
}
