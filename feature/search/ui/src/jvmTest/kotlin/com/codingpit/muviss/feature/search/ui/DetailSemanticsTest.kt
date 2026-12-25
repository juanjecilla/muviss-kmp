@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What a screen reader is told on Detail, read from the semantics tree (#1222).
 *
 * This is the part of the TalkBack pass an agent can check without a device: the order the focusable
 * nodes come in, that the section heading is a heading, that the season toggle is a button whose state
 * is spoken and that the state changes when it is used. It does not hear anything. What a person still
 * has to listen for is in docs/ACCESSIBILITY.md ("Screen reader semantics on Detail").
 *
 * The test locale is en-US (CLAUDE.md), so the spoken state is asserted as its English text.
 */
class DetailSemanticsTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun the_seasons_header_is_a_heading_that_says_how_many_seasons_there_are() = runComposeUiTest {
        setContent { DetailSemanticsUnderTest(twoSeasonShow()) }
        waitForIdle()

        onNodeWithTag(DETAIL_LIST_TAG).performScrollToKey("seasonsHeader")
        onNode(headingWithText("Seasons (2)")).assertExists()
    }

    @Test
    fun the_season_toggle_is_a_button_and_speaks_whether_it_is_open() = runComposeUiTest {
        setContent { DetailSemanticsUnderTest(twoSeasonShow()) }
        waitForIdle()

        onNodeWithTag(DETAIL_LIST_TAG).performScrollToKey("seasonsHeader")
        val toggle = onNodeWithTag(SEASON_ONE_TAG)
        toggle.assertRoleIs(Role.Button)
        val before = toggle.spokenState()
        assertTrue(before == "Expanded" || before == "Collapsed", "season toggle speaks no open/closed state: $before")
    }

    @Test
    fun using_the_season_toggle_changes_the_spoken_state() = runComposeUiTest {
        setContent { DetailSemanticsUnderTest(twoSeasonShow()) }
        waitForIdle()

        onNodeWithTag(DETAIL_LIST_TAG).performScrollToKey("seasonsHeader")
        val toggle = onNodeWithTag(SEASON_ONE_TAG)
        val before = toggle.spokenState()
        toggle.performClick()
        waitForIdle()

        val after = onNodeWithTag(SEASON_ONE_TAG).spokenState()
        assertNotEquals(before, after, "tapping the season toggle did not change what it says")
        assertTrue(after == "Expanded" || after == "Collapsed", "season toggle speaks no open/closed state: $after")
    }

    /**
     * Read without scrolling: the primary action is the first row of the list, and the first season is
     * composed under it. A lazy list does not compose a row scrolled off, so this does not scroll.
     */
    @Test
    fun the_primary_action_comes_before_the_season_toggles_in_reading_order() = runComposeUiTest {
        setContent { DetailSemanticsUnderTest(twoSeasonShow()) }
        waitForIdle()

        val order = focusOrder()
        val primary = order.indexOfFirst { it == PRIMARY_ACTION_TAG }
        val season = order.indexOfFirst { it == SEASON_ONE_TAG }
        assertTrue(primary >= 0, "the primary action is not in the focus order: $order")
        assertTrue(season >= 0, "the season toggle is not in the focus order: $order")
        assertTrue(primary < season, "the season toggle is read before the primary action: $order")
    }

    /**
     * Observed, not endorsed. The Back button is the last focusable node in the semantics tree, after the
     * season rows, so a screen reader reaches it only after the whole list. #459 item 1 asks whether that
     * is a traversal bug. This pins what the tree does today, so a change is noticed; whether Back should
     * move is a decision for a person on a device. If it moves, update this test with the new order.
     */
    @Test
    fun the_back_button_is_read_last_on_detail_today() = runComposeUiTest {
        setContent { DetailSemanticsUnderTest(twoSeasonShow()) }
        waitForIdle()

        val order = focusOrder()
        assertEquals(BACK_LABEL, order.last(), "Back is no longer the last focusable node: $order")
    }

    private fun headingWithText(text: String) = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText(text)

    private fun SemanticsNodeInteraction.assertRoleIs(role: Role) {
        assertTrue(
            fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role) == role,
            "expected role $role",
        )
    }

    private fun SemanticsNodeInteraction.spokenState(): String? = fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    /**
     * The clickable nodes in the order the semantics tree lists them, which is the order a screen reader
     * walks them. Each is named by its test tag, else its content description, else its text.
     */
    private fun androidx.compose.ui.test.ComposeUiTest.focusOrder(): List<String?> = onAllNodes(hasClickAction()).fetchSemanticsNodes().map { it.label() }

    private fun SemanticsNode.label(): String? = config.getOrNull(SemanticsProperties.TestTag)
        ?: config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        ?: config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
}

private const val BACK_LABEL = "Back"
private const val SEASON_ONE_TAG = "${SEASON_HEADER_TAG_PREFIX}1"

/** Epoch day 20_000 is "today"; every episode below has aired so nothing blocks the controls. */
private const val TODAY_EPOCH_DAY = 20_000L

private class SemanticsClock : AppClock {
    override fun nowEpochMs(): Long = TODAY_EPOCH_DAY * 86_400_000L
}

private val semanticsShow = MediaId.tmdbTv("5150")

private fun twoSeasonShow() = MediaDetails(
    summary = MediaSummary(id = semanticsShow, title = "Semantics Show", year = 2025, overview = "A show.", rating = 7.0),
    genres = listOf("Drama"),
    seasons = listOf(
        Season(1, "Season 1", listOf(aired(1, 1), aired(1, 2))),
        Season(2, "Season 2", listOf(aired(2, 1))),
    ),
)

private fun aired(season: Int, number: Int) = Episode(
    EpisodeId(semanticsShow, season, number),
    season,
    number,
    "Episode $number",
    airDateEpochDay = TODAY_EPOCH_DAY - 30,
)

@Composable
private fun DetailSemanticsUnderTest(details: MediaDetails) {
    val repo = FakeDetailRepo(details = details)
    val collection = FakeCollectionApi().apply { runBlocking { add(details) } }
    val progress = FakeProgressApi().apply { seenReady.value = true }
    val viewModel = DetailViewModel(
        semanticsShow,
        MediaDetailUseCase(repo),
        DetailPeers(collection, progress.over(collection), FakeTriageApi(), FakeMutingApi()),
        WatchProvidersUseCase(repo),
        MoreLikeThisUseCase(RecommendationsUseCase(repo), SimilarMediaUseCase(repo)),
        SemanticsClock(),
    )
    MuvissTheme(darkTheme = false) {
        GoldenSurface {
            DetailScreen(viewModel = viewModel, onBack = {}, onOpenDetail = {}, onOpenEpisode = {})
        }
    }
}
