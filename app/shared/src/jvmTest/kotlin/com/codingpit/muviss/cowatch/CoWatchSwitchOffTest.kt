@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.cowatch

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.codingpit.muviss.CoWatchSwitchGuard
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.cowatch.ui.CompanionsRoute
import com.codingpit.muviss.feature.cowatch.ui.ShortlistRoute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test

/**
 * #1245: co-watch switched off remotely must not leave a co-watch screen on the back stack. The guard is the
 * part of MuvissScaffold that watches the switch; the co-watch screens here are placeholders, because the real
 * ones need a running Koin graph that this test does not build.
 *
 * The tab structure mirrors the app: a root (Search in the app) with two tabs above it, and `navigateTo`'s
 * save/restore, so a tab switch can bring a co-watch screen back onto the stack.
 */
private const val HOME = "home"
private const val PROFILE = "profile"
private const val OTHER = "other"

class CoWatchSwitchOffTest {

    @Test
    fun switching_co_watch_off_on_its_screen_lands_on_the_previous_screen() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(true)
        setContent { Host(switch) }
        waitForIdle()

        onNodeWithText("open profile").performClick()
        onNodeWithText("open companions").performClick()
        onNodeWithText("companions screen").assertIsDisplayed()

        switch.value = false
        waitForIdle()

        onNodeWithText("profile screen").assertIsDisplayed()
    }

    @Test
    fun switching_co_watch_off_on_a_shortlist_pops_the_companions_screen_beneath_it() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(true)
        setContent { Host(switch) }
        waitForIdle()

        onNodeWithText("open profile").performClick()
        onNodeWithText("open companions").performClick()
        onNodeWithText("open shortlist").performClick()
        onNodeWithText("shortlist screen").assertIsDisplayed()

        switch.value = false
        waitForIdle()

        onNodeWithText("profile screen").assertIsDisplayed()
    }

    @Test
    fun an_unknown_switch_state_leaves_a_co_watch_screen_already_open() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(true)
        setContent { Host(switch) }
        waitForIdle()

        onNodeWithText("open profile").performClick()
        onNodeWithText("open companions").performClick()
        waitForIdle()

        // Companions is on the stack before the switch turns unknown. `enabled != true` would pop it here.
        switch.value = null
        waitForIdle()

        onNodeWithText("companions screen").assertIsDisplayed()
    }

    @Test
    fun switching_co_watch_back_on_does_not_reopen_the_screens() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(true)
        setContent { Host(switch) }
        waitForIdle()

        onNodeWithText("open profile").performClick()
        onNodeWithText("open companions").performClick()
        switch.value = false
        waitForIdle()
        switch.value = true
        waitForIdle()

        onNodeWithText("profile screen").assertIsDisplayed()
    }

    @Test
    fun a_restored_tab_stack_with_companions_on_top_is_popped_while_the_switch_is_off() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(true)
        setContent { Host(switch) }
        waitForIdle()

        onNodeWithText("open profile").performClick()
        onNodeWithText("open companions").performClick()
        // Leave the Profile tab with Companions on its stack, as navigateTo does: the stack is saved.
        onNodeWithText("open other tab").performClick()
        onNodeWithText("other screen").assertIsDisplayed()

        // Off while Profile's stack is saved: nothing is on the active stack for the guard to pop.
        switch.value = false
        waitForIdle()

        // Returning restores Profile's stack with Companions on top. The switch did not change, so only the
        // navigation re-checks it.
        onNodeWithText("open profile tab").performClick()
        waitForIdle()

        onAllNodesWithText("companions screen").assertCountEquals(0)
        onNodeWithText("profile screen").assertIsDisplayed()
    }

    @androidx.compose.runtime.Composable
    private fun Host(switch: MutableStateFlow<Boolean?>) {
        MuvissTheme(darkTheme = false) {
            val navController: NavHostController = rememberNavController()
            val enabled by switch.collectAsState()
            CoWatchSwitchGuard(enabled = enabled, navController = navController)
            // Same shape as navigateTo: save the tab's stack up to the root, restore the other one.
            fun tab(route: String) = navController.navigate(route) {
                popUpTo(HOME) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
            NavHost(navController = navController, startDestination = HOME) {
                composable(HOME) {
                    Column {
                        Text("home screen")
                        Button(onClick = { navController.navigate(PROFILE) }) { Text("open profile") }
                    }
                }
                composable(PROFILE) {
                    Column {
                        Text("profile screen")
                        Button(onClick = { navController.navigate(CompanionsRoute) }) { Text("open companions") }
                        Button(onClick = { tab(OTHER) }) { Text("open other tab") }
                    }
                }
                composable(OTHER) {
                    Column {
                        Text("other screen")
                        Button(onClick = { tab(PROFILE) }) { Text("open profile tab") }
                    }
                }
                composable<CompanionsRoute> {
                    Column {
                        Text("companions screen")
                        Button(onClick = { navController.navigate(ShortlistRoute("friend")) }) { Text("open shortlist") }
                        Button(onClick = { tab(OTHER) }) { Text("open other tab") }
                    }
                }
                composable<ShortlistRoute> { Text("shortlist screen") }
            }
        }
    }
}
