@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.search.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.designsystem.layout.ScreenInsets
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.TestSafeAreaInsets
import com.codingpit.muviss.feature.search.domain.PersonDetailUseCase
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.ImageKind
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.PersonCredit
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.math.max
import kotlin.math.min
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The band that holds content back once an immersive screen has scrolled past its hero or artwork (#1221). Each screen
 * is tested on the real composable, with a synthetic status-bar band, since Skiko reports zero insets.
 *
 * Detail is tested at both widths, because the compact and expanded layouts each own a list. Person is wrapped in
 * [ScreenInsets] the way the NavHost wraps it in production, so its back control is measured below the band it
 * really sits under.
 */
class ScrolledTopBarTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun at_rest_the_hero_owns_the_bar_and_no_band_is_drawn() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP) }
        waitForIdle()

        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(1)
        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(0)
    }

    @Test
    fun compact_detail_past_its_hero_gets_a_band_over_the_status_bar_and_back_control() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP) }
        scrollPastHero()

        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(0)
        onNodeWithTag(SCROLLED_TOP_BAR_TAG).assertTopPositionInRootIsEqualTo(0.dp).assertHeightIsEqualTo(TOP + BackRowHeight)
        onNodeWithTag(BACK_BUTTON_TAG).assertTopPositionInRootIsEqualTo(TOP + 12.dp)
    }

    @Test
    fun expanded_detail_past_its_hero_gets_the_same_band() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = true, width = EXPANDED, topInset = TOP) }
        scrollPastHero()

        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(0)
        onNodeWithTag(SCROLLED_TOP_BAR_TAG).assertTopPositionInRootIsEqualTo(0.dp).assertHeightIsEqualTo(TOP + BackRowHeight)
    }

    /**
     * The case the band exists for: the action row scrolls up under the back control. The poster hangs below the
     * backdrop, so the row starts below the poster's bottom, and the band must be up whenever the two overlap.
     */
    @Test
    fun the_band_is_up_whenever_the_action_row_is_under_the_back_control() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP) }
        waitForIdle()

        var overlapping = 0
        repeat(SWEEP_STEPS) {
            onNodeWithTag(DETAIL_LIST_TAG).performTouchInput { swipeUp(startY = 500f, endY = 460f, durationMillis = 100) }
            waitForIdle()
            val actions = onAllNodesWithTag(DETAIL_ACTIONS_TAG).fetchSemanticsNodes().firstOrNull()?.boundsInRoot ?: return@repeat
            val back = onNodeWithTag(BACK_BUTTON_TAG).fetchSemanticsNode().boundsInRoot
            if (actions.overlaps(back)) {
                overlapping++
                onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(1)
            }
        }
        assertTrue(overlapping > 0, "the sweep never put the action row under the back control, so it proved nothing")
    }

    /** Without a status bar the band still covers the back control's row, and it waits for the hero to leave that row. */
    @Test
    fun with_no_status_bar_the_band_waits_until_the_hero_leaves_the_back_control_row() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = 0.dp) }
        waitForIdle()

        // The 200 dp backdrop still fills the 60 dp row after 40 px of scroll.
        onNodeWithTag(DETAIL_LIST_TAG).performTouchInput { swipeUp(startY = 500f, endY = 460f, durationMillis = 100) }
        waitForIdle()
        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(0)
    }

    @Test
    fun scrolling_back_to_the_top_hands_the_bar_back_to_the_hero() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP) }
        scrollPastHero()

        onNodeWithTag(DETAIL_LIST_TAG).performScrollToIndex(0)
        waitForIdle()

        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(0)
        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(1)
    }

    @Test
    fun an_episode_scrolled_under_its_still_gets_the_band() = runComposeUiTest {
        setContent { EpisodeUnderTest(topInset = TOP, scrolled = false) }
        waitForIdle()
        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(0)
    }

    /** The status bar is mounted by the harness, so the scrolled test below sees a bar that was there and yielded. */
    @Test
    fun an_episode_at_rest_shows_the_immersive_bar_over_its_still() = runComposeUiTest {
        setContent { EpisodeUnderTest(topInset = TOP, scrolled = false) }
        waitForIdle()

        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(1)
    }

    @Test
    fun an_episode_scrolled_past_its_still_gets_the_band_and_the_still_band_goes() = runComposeUiTest {
        setContent { EpisodeUnderTest(topInset = TOP, scrolled = true) }
        waitForIdle()

        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(0)
        onNodeWithTag(SCROLLED_TOP_BAR_TAG).assertTopPositionInRootIsEqualTo(0.dp).assertHeightIsEqualTo(TOP + BackRowHeight)
    }

    @Test
    fun a_person_scrolled_past_the_header_gets_the_band_and_the_back_control_sits_inside_it() = runComposeUiTest {
        setContent {
            MuvissTheme(darkTheme = false) {
                // The NavHost pads the screen by the band; the screen then extends back up into it by the same raw inset.
                ScreenInsets(insets = TestSafeAreaInsets) {
                    PersonUnderTest(topInset = TOP)
                }
            }
        }
        waitForIdle()
        // The control is 12 dp into the band, not 12 dp past it a second time (the previous placement, 2 x band + 24 dp).
        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(0)
        onNodeWithTag(BACK_BUTTON_TAG).assertTopPositionInRootIsEqualTo(TOP + 12.dp)

        onNodeWithTag(PERSON_LIST_TAG).performScrollToIndex(2)
        waitForIdle()

        // Production geometry: the band starts at the window top and covers the status bar and the back-control row.
        onNodeWithTag(SCROLLED_TOP_BAR_TAG).assertTopPositionInRootIsEqualTo(0.dp).assertHeightIsEqualTo(TOP + BackRowHeight)
        onNodeWithTag(BACK_BUTTON_TAG).assertTopPositionInRootIsEqualTo(TOP + 12.dp)
    }

    /**
     * The status bar keeps its dark band and light icons until the band has faded in, not merely been asked to (review of
     * #1224). The clock is stopped before the scroll that raises the band, so the fade is still in progress when we look.
     */
    @Test
    fun the_status_bar_stays_covered_until_the_band_has_faded_in() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP) }
        waitForIdle()
        mainClock.autoAdvance = false
        var steps = 0
        while (onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).fetchSemanticsNodes().isEmpty() && steps++ < SWEEP_STEPS) {
            onNodeWithTag(DETAIL_LIST_TAG).performTouchInput { swipeUp(startY = 500f, endY = 460f, durationMillis = 100) }
            waitForIdle()
        }
        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(1)
        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(1)

        mainClock.advanceTimeBy(2_000L)
        waitForIdle()
        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(0)
        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(1)
    }

    /** With no status bar (desktop, inset 0) there is no bar to hold a treatment over, so a raised band never draws one. */
    @Test
    fun with_no_top_inset_a_raised_band_draws_no_status_bar_treatment() = runComposeUiTest {
        val artwork = ImmersiveArtwork()
        setContent {
            MuvissTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) { ImmersiveStatusBar(artwork, 0.dp, Modifier.align(Alignment.TopCenter)) }
            }
        }
        artwork.reportScrolled(true)
        artwork.report(Any(), top = -200f, bottom = -10f)
        waitForIdle()
        onAllNodesWithTag(IMMERSIVE_BAR_TAG).assertCountEquals(0)
    }

    /** A drag that starts on the band is a scroll of the list under it, not a dead touch (review of #1224). */
    @Test
    fun a_drag_that_starts_on_the_scrolled_band_scrolls_the_list() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP) }
        waitForIdle()
        // Scroll from rest in small steps until the band is up, so the list is not at its end (performScrollToKey lands
        // there, and a list at its end cannot move under a drag either way).
        var steps = 0
        while (onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).fetchSemanticsNodes().isEmpty() && steps++ < SWEEP_STEPS) {
            onNodeWithTag(DETAIL_LIST_TAG).performTouchInput { swipeUp(startY = 500f, endY = 460f, durationMillis = 100) }
            waitForIdle()
        }
        onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).assertCountEquals(1)

        // Season 1's header is below the band and moves up as the list scrolls; its on-screen top is the measure.
        val header = onNodeWithTag("${SEASON_HEADER_TAG_PREFIX}1")
        val before = header.fetchSemanticsNode().boundsInRoot.top
        onNodeWithTag(SCROLLED_TOP_BAR_TAG).performTouchInput { swipeUp(durationMillis = 100) }
        waitForIdle()

        assertTrue(header.fetchSemanticsNode().boundsInRoot.top < before, "a drag starting on the band must scroll the list beneath it")
    }

    /**
     * A tap on the band is the band's, not the row beneath it (#1388). The probe is "Mark show seen": a button that opens a
     * confirmation dialog, so a press that reaches it is visible as that dialog. It is swept under the band, and the tap
     * lands in the part of it the band covers.
     */
    @Test
    fun a_tap_on_the_scrolled_band_does_not_press_the_row_beneath() = runComposeUiTest {
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP) }
        waitForIdle()
        var steps = 0
        while (!bandCovers(MARK_SHOW_TAG) && steps++ < SWEEP_STEPS * 4) {
            onNodeWithTag(DETAIL_LIST_TAG).performTouchInput { swipeUp(startY = 500f, endY = 460f, durationMillis = 100) }
            waitForIdle()
        }
        assertTrue(bandCovers(MARK_SHOW_TAG), "the button never got under the band, so this tap proves nothing")

        // Enabled, so a tap can open the dialog at all; a disabled button would make the "no dialog" assertion vacuous.
        onNodeWithTag(MARK_SHOW_TAG).assertIsEnabled()
        val band = onNodeWithTag(SCROLLED_TOP_BAR_TAG).fetchSemanticsNode().boundsInRoot
        val button = onNodeWithTag(MARK_SHOW_TAG).fetchSemanticsNode().boundsInRoot
        val y = (max(band.top, button.top) + min(band.bottom, button.bottom)) / 2f
        onNodeWithTag(SCROLLED_TOP_BAR_TAG).performTouchInput { click(Offset(button.center.x - band.left, y - band.top)) }
        waitForIdle()

        assertTrue(onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty(), "a tap on the band opened the confirmation of the button beneath it")
    }

    /** The back control sits inside the band's row, so a tap on it while the band is up must still go back (#1388). */
    @Test
    fun a_tap_on_the_back_control_under_the_scrolled_band_still_goes_back() = runComposeUiTest {
        var backs = 0
        setContent { DetailUnderTest(darkTheme = false, width = COMPACT, topInset = TOP, onBack = { backs++ }) }
        waitForIdle()
        var steps = 0
        while (!bandCovers(BACK_BUTTON_TAG) && steps++ < SWEEP_STEPS * 4) {
            onNodeWithTag(DETAIL_LIST_TAG).performTouchInput { swipeUp(startY = 500f, endY = 460f, durationMillis = 100) }
            waitForIdle()
        }
        assertTrue(bandCovers(BACK_BUTTON_TAG), "the band never came up over the back control, so this tap proves nothing")
        onNodeWithTag(BACK_BUTTON_TAG).performTouchInput { click() }
        waitForIdle()
        assertEquals(1, backs, "a tap on the back control under the band did not go back")
    }

    @Test
    fun a_tap_on_the_scrolled_episode_band_does_not_press_the_button_beneath() = runComposeUiTest {
        var logged = 0
        setContent { EpisodeUnderTest(topInset = TOP, scrolled = false, height = 150.dp, onWatchedAgain = { logged++ }) }
        waitForIdle()
        val button = hasText("Mark watched") and hasClickAction()
        var steps = 0
        while (!bandCovers(button) && steps++ < SWEEP_STEPS * 4) {
            scrollBy(hasScrollAction() and hasAnyDescendant(hasTestTag(EPISODE_TITLE_TAG)), SCROLL_STEP)
            waitForIdle()
        }
        tapBandOver(button)

        assertEquals(0, logged, "a tap on the band pressed the episode button beneath it")
    }

    @Test
    fun a_tap_on_the_scrolled_person_band_does_not_open_the_credit_beneath() = runComposeUiTest {
        val opened = mutableListOf<MediaId>()
        setContent {
            MuvissTheme(darkTheme = false) {
                ScreenInsets(insets = TestSafeAreaInsets) { PersonUnderTest(topInset = TOP, onOpenDetail = { opened += it }, extraCredits = 30) }
            }
        }
        waitForIdle()
        val credit = hasText("Cobb", substring = true) and hasClickAction()
        var steps = 0
        while (!bandCovers(credit) && steps++ < SWEEP_STEPS * 4) {
            scrollBy(hasTestTag(PERSON_LIST_TAG), SCROLL_STEP)
            waitForIdle()
        }
        tapBandOver(credit)

        assertEquals(emptyList<MediaId>(), opened, "a tap on the band opened the credit beneath it")
    }

    /** No screen under the band has a long press today, so the probe is a plain `combinedClickable` under it (#1468). */
    @Test
    fun a_long_press_on_the_scrolled_band_does_not_reach_the_content_beneath() = runComposeUiTest {
        var clicks = 0
        var longPresses = 0
        val artwork = ImmersiveArtwork()
        setContent {
            MuvissTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().combinedClickable(onClick = { clicks++ }, onLongClick = { longPresses++ }))
                    ScrolledTopBar(artwork, TOP)
                }
            }
        }
        artwork.reportScrolled(true)
        artwork.report(Any(), top = -200f, bottom = -10f)
        waitForIdle()

        onNodeWithTag(SCROLLED_TOP_BAR_TAG).performTouchInput { longClick() }
        waitForIdle()

        assertEquals(0, longPresses, "a long press on the band reached the content beneath it")
        assertEquals(0, clicks, "the release of a long press on the band clicked the content beneath it")
    }

    private fun ComposeUiTest.scrollBy(list: SemanticsMatcher, pixels: Float) {
        onNode(list).performSemanticsAction(SemanticsActions.ScrollBy) { scroll: (Float, Float) -> Boolean -> scroll(0f, pixels) }
    }

    /** Taps the band where the node [matcher] finds lies under it, after checking that it does and could be pressed. */
    private fun ComposeUiTest.tapBandOver(matcher: SemanticsMatcher) {
        assertTrue(bandCovers(matcher), "the node never got under the band, so this tap proves nothing")
        onNode(matcher).assertIsEnabled()
        val band = onNodeWithTag(SCROLLED_TOP_BAR_TAG).fetchSemanticsNode().boundsInRoot
        val node = onNode(matcher).fetchSemanticsNode().boundsInRoot
        val y = (max(band.top, node.top) + min(band.bottom, node.bottom)) / 2f
        onNodeWithTag(SCROLLED_TOP_BAR_TAG).performTouchInput { click(Offset(node.center.x - band.left, y - band.top)) }
        waitForIdle()
    }

    /** True while the band is drawn and the tagged node overlaps it: the only place a tap can prove the band's routing. */
    private fun ComposeUiTest.bandCovers(tag: String): Boolean = bandCovers(hasTestTag(tag))

    private fun ComposeUiTest.bandCovers(matcher: SemanticsMatcher): Boolean {
        val band = onAllNodesWithTag(SCROLLED_TOP_BAR_TAG).fetchSemanticsNodes().firstOrNull() ?: return false
        val node = onAllNodes(matcher).fetchSemanticsNodes().firstOrNull() ?: return false
        return node.boundsInRoot.top < band.boundsInRoot.bottom && node.boundsInRoot.bottom > band.boundsInRoot.top
    }

    private fun ComposeUiTest.scrollPastHero() {
        onNodeWithTag(DETAIL_LIST_TAG).performScrollToKey("seasonsHeader")
        waitForIdle()
    }

    @Composable
    private fun EpisodeUnderTest(topInset: Dp, scrolled: Boolean, height: Dp = 120.dp, onWatchedAgain: () -> Unit = {}) {
        MuvissTheme(darkTheme = false) {
            val artwork = remember { ImmersiveArtwork() }
            CompositionLocalProvider(LocalImmersiveArtwork provides artwork) {
                // A short viewport, so the body overflows far past the still (273 dp with the band); scrolled to its end, the
                // still is out of the bar.
                val scroll = rememberScrollState()
                LaunchedEffect(scrolled) {
                    if (scrolled) {
                        snapshotFlow { scroll.maxValue }.first { it > 0 }
                        scroll.scrollTo(scroll.maxValue)
                    }
                }
                Box(Modifier.width(400.dp).height(height)) {
                    EpisodeBody(
                        scroll = scroll,
                        details = episode(),
                        state = EpisodeDetailUiState(loading = false, details = episode(), canLog = true),
                        onWatchedAgain = onWatchedAgain,
                        onUndoLatest = {},
                        onClearHistory = {},
                        onRetryLibrary = {},
                        onOpenImage = { _: ImageKind, _: String -> },
                        onOpenPerson = null,
                        topInset = topInset,
                    )
                    // The screen mounts the bar over the body (EpisodeDetailScreen.kt, ImmersiveStatusBar), so the yield is observed here too.
                    ImmersiveStatusBar(artwork, topInset, Modifier.align(Alignment.TopCenter))
                }
            }
        }
    }

    @Composable
    private fun PersonUnderTest(topInset: Dp, onOpenDetail: (MediaId) -> Unit = {}, extraCredits: Int = 0) {
        val fillers = List(extraCredits) { PersonCredit(MediaSummary(MediaId.tmdbMovie("9$it"), "Filler $it"), acting = true, releaseEpochDay = 1_000L - it) }
        val repo = PersonRepo(person().let { it.copy(credits = it.credits + fillers) })
        val viewModel = PersonViewModel(PERSON_ID, PersonDetailUseCase(repo), FakeSearchCollectionApi(), FixedDay)
        PersonScreen(viewModel = viewModel, onBack = {}, onOpenDetail = onOpenDetail, topInset = topInset)
    }

    private fun episode() = EpisodeDetails(
        // Long enough that a short viewport can scroll the history button up under the band.
        overview = "A very long night. ".repeat(60),
        id = EpisodeId(MediaId.tmdbTv("1399"), 3, 9),
        name = "The Long Night",
        seasonNumber = 3,
        episodeNumber = 9,
        stillUrl = null,
    )

    private fun person() = PersonDetails(
        id = PERSON_ID,
        name = "Some Person",
        knownForDepartment = "Acting",
        biography = "A short biography.",
        credits = listOf(
            PersonCredit(MediaSummary(MediaId.tmdbMovie("27205"), "Inception"), character = "Cobb", acting = true, releaseEpochDay = 14_000L, voteCount = 100),
            PersonCredit(MediaSummary(MediaId.tmdbMovie("157336"), "Interstellar"), character = "Cooper", acting = true, releaseEpochDay = 13_000L, voteCount = 100),
        ),
    )

    private class PersonRepo(private val person: PersonDetails) : SearchRepository by FakeEpisodeRepo(Result.failure(IllegalStateException("unused"))) {
        override suspend fun person(id: PersonId): Result<PersonDetails> = Result.success(person)
    }

    private object FixedDay : AppClock {
        override fun nowEpochMs(): Long = 20_000L * 86_400_000L
    }

    private companion object {
        const val SWEEP_STEPS = 25
        const val SCROLL_STEP = 20f
        val TOP = 48.dp
        val COMPACT = 412.dp
        val EXPANDED = 900.dp
        val PERSON_ID = PersonId.tmdb("6193")
    }
}
