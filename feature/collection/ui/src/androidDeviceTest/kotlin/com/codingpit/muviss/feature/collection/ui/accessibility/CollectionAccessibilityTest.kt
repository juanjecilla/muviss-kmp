package com.codingpit.muviss.feature.collection.ui.accessibility

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.feature.collection.domain.CollectionRefreshThrottle
import com.codingpit.muviss.feature.collection.domain.ListsUseCases
import com.codingpit.muviss.feature.collection.domain.ObserveCollectionUseCase
import com.codingpit.muviss.feature.collection.domain.RefreshCollectionSnapshotsUseCase
import com.codingpit.muviss.feature.collection.domain.ToggleFavoriteUseCase
import com.codingpit.muviss.feature.collection.ui.CollectionScreen
import com.codingpit.muviss.feature.collection.ui.CollectionViewModel
import com.codingpit.muviss.feature.collection.ui.FakeCollectionRepository
import com.codingpit.muviss.feature.collection.ui.FakeListsRepository
import com.codingpit.muviss.feature.collection.ui.ListsViewModel
import com.codingpit.muviss.feature.collection.ui.NoopSnapshotSource
import com.codingpit.muviss.feature.collection.ui.entry
import com.codingpit.muviss.models.MediaId
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

/** Accessibility Test Framework over the Library (#1483), with two saved titles. */
class CollectionAccessibilityTest {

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
    fun libraryPassesAccessibilityChecks() {
        val repository = FakeCollectionRepository(listOf(entry(MediaId.tmdbMovie("603"), favorite = true), entry(MediaId.tmdbTv("1399"))))
        val viewModel = CollectionViewModel(
            ObserveCollectionUseCase(repository),
            ToggleFavoriteUseCase(repository),
            RefreshCollectionSnapshotsUseCase(repository, NoopSnapshotSource()),
            // Claims the automatic refresh, so no "refreshing" indicator keeps the screen busy.
            CollectionRefreshThrottle(FakeClock(0L)).apply { recordRefresh() },
        )
        val lists = ListsViewModel(ListsUseCases(FakeListsRepository()))
        compose.setContent {
            MuvissTheme(darkTheme = false) {
                CollectionScreen(viewModel = viewModel, listsViewModel = lists, onOpenDetail = {}, onOpenList = {})
            }
        }
        compose.waitUntil(LOAD_TIMEOUT_MS) { !viewModel.state.value.loading }
        check("the Library")
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 10_000L
    }
}
