@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss.cowatch

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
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
 */
private const val PROFILE = "profile"

class CoWatchSwitchOffTest {

    @Test
    fun switching_co_watch_off_on_its_screen_lands_on_the_previous_screen() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(true)
        setContent { Host(switch) }
        waitForIdle()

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

        onNodeWithText("open companions").performClick()
        onNodeWithText("open shortlist").performClick()
        onNodeWithText("shortlist screen").assertIsDisplayed()

        switch.value = false
        waitForIdle()

        onNodeWithText("profile screen").assertIsDisplayed()
    }

    @Test
    fun an_unknown_switch_state_leaves_co_watch_where_it_is() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(null)
        setContent { Host(switch) }
        waitForIdle()

        onNodeWithText("open companions").performClick()
        waitForIdle()

        onNodeWithText("companions screen").assertIsDisplayed()
    }

    @Test
    fun switching_co_watch_back_on_does_not_reopen_the_screens() = runComposeUiTest {
        val switch = MutableStateFlow<Boolean?>(true)
        setContent { Host(switch) }
        waitForIdle()

        onNodeWithText("open companions").performClick()
        switch.value = false
        waitForIdle()
        switch.value = true
        waitForIdle()

        onNodeWithText("profile screen").assertIsDisplayed()
    }

    @androidx.compose.runtime.Composable
    private fun Host(switch: MutableStateFlow<Boolean?>) {
        MuvissTheme(darkTheme = false) {
            val navController: NavHostController = rememberNavController()
            val enabled by switch.collectAsState()
            CoWatchSwitchGuard(enabled = enabled, navController = navController)
            NavHost(navController = navController, startDestination = PROFILE) {
                composable(PROFILE) {
                    Column {
                        Text("profile screen")
                        Button(onClick = { navController.navigate(CompanionsRoute) }) { Text("open companions") }
                    }
                }
                composable<CompanionsRoute> {
                    Column {
                        Text("companions screen")
                        Button(onClick = { navController.navigate(ShortlistRoute("friend")) }) { Text("open shortlist") }
                    }
                }
                composable<ShortlistRoute> { Text("shortlist screen") }
            }
        }
    }
}
