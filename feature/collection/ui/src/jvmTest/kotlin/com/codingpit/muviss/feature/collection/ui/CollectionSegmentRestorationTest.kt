@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.domain.CollectionRefreshThrottle
import com.codingpit.muviss.feature.collection.domain.ListsUseCases
import com.codingpit.muviss.feature.collection.domain.MediaList
import com.codingpit.muviss.feature.collection.domain.ObserveCollectionUseCase
import com.codingpit.muviss.feature.collection.domain.RefreshCollectionSnapshotsUseCase
import com.codingpit.muviss.feature.collection.domain.ToggleFavoriteUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Opening a list pushes [ListContentsRoute], which takes the Collection destination out of
 * composition; Back composes it again. The Library/Lists choice has to survive that, or Back
 * from a list lands on Library instead of the Lists view it came from.
 */
class CollectionSegmentRestorationTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun the_lists_segment_is_still_selected_after_the_screen_leaves_and_returns() = runComposeUiTest {
        var shown by mutableStateOf(true)
        val repository = FakeCollectionRepository(emptyList())
        val viewModel = CollectionViewModel(
            ObserveCollectionUseCase(repository),
            ToggleFavoriteUseCase(repository),
            RefreshCollectionSnapshotsUseCase(repository, NoopSnapshotSource()),
            CollectionRefreshThrottle(FakeClock(0L)).apply { recordRefresh() },
        )
        val listsViewModel = ListsViewModel(ListsUseCases(FakeListsRepository(listOf(MediaList("1", "Weekend", 0L, 0L)))))
        setContent {
            // What NavHost does for a destination: its saved state outlives its composition.
            val holder = rememberSaveableStateHolder()
            MuvissTheme(darkTheme = false) {
                if (shown) {
                    holder.SaveableStateProvider("collection") {
                        CollectionScreen(
                            viewModel = viewModel,
                            listsViewModel = listsViewModel,
                            onOpenDetail = {},
                            onOpenList = {},
                            onOpenNextPick = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Lists").performClick()
        waitForIdle()
        onNodeWithText("Weekend").assertExists()

        runOnIdle { shown = false }
        waitForIdle()
        runOnIdle { shown = true }
        waitForIdle()

        onNodeWithText("Weekend").assertExists()
    }
}
