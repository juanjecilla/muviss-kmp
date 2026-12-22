@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.collection.domain.ListsRepository
import com.codingpit.muviss.feature.collection.domain.ListsUseCases
import com.codingpit.muviss.feature.collection.domain.MediaList
import com.codingpit.muviss.feature.collection.domain.MediaListItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A list's contents screen sits on the shared top bar (#1229): its title is the list's name and its back
 * action is the shared navigation icon, which pops the screen.
 */
class ListContentsScreenTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun the_top_bar_shows_the_list_name_and_back_leaves_the_screen() = runComposeUiTest {
        val list = MediaList("list-1", "Weekend marathons", 0L, 0L)
        val repository = object : ListsRepository by FakeListsRepository(listOf(list)) {
            override fun observeListContents(listId: String): Flow<List<MediaListItem>> = flowOf(emptyList())
        }
        val vm = ListContentsViewModel("list-1", ListsUseCases(repository))
        var backs = 0
        setContent {
            MuvissTheme(darkTheme = false) {
                ListContentsScreen(name = list.name, viewModel = vm, onBack = { backs++ }, onOpenDetail = {})
            }
        }
        waitForIdle()

        onNodeWithText("Weekend marathons").assertIsDisplayed()
        // The bar names the list as a heading, so a screen reader jumps to it (MuvissTopBar).
        onNode(hasText("Weekend marathons") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        onNodeWithContentDescription("Back").performClick()
        waitForIdle()
        assertEquals(1, backs)
    }
}
