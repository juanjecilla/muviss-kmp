@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.codingpit.muviss

import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.codingpit.muviss.feature.onboarding.ui.OnboardingRoute
import com.codingpit.muviss.feature.settings.ui.ImportRoute
import com.codingpit.muviss.feature.settings.ui.SettingsRoute
import kotlin.test.Test
import kotlin.test.assertTrue

/** Leaving a replayed introduction: it pops the introduction, and never a screen opened over it (#1230 review). */
class IntroductionLeaveTest {

    @Test
    fun leaving_pops_the_introduction_when_it_is_the_top_entry() = runComposeUiTest {
        lateinit var nav: NavHostController
        setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = SettingsRoute) {
                composable<SettingsRoute> {}
                composable<OnboardingRoute> {}
                composable<ImportRoute> {}
            }
        }
        waitForIdle()
        nav.navigate(OnboardingRoute(replay = true))
        waitForIdle()

        nav.leaveReplayedIntroduction()
        waitForIdle()

        assertTrue(nav.currentDestination?.hasRoute(SettingsRoute::class) == true)
    }

    @Test
    fun leaving_leaves_an_import_opened_over_the_introduction_alone() = runComposeUiTest {
        lateinit var nav: NavHostController
        setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = SettingsRoute) {
                composable<SettingsRoute> {}
                composable<OnboardingRoute> {}
                composable<ImportRoute> {}
            }
        }
        waitForIdle()
        nav.navigate(OnboardingRoute(replay = true))
        waitForIdle()
        nav.navigate(ImportRoute)
        waitForIdle()

        nav.leaveReplayedIntroduction()
        waitForIdle()

        assertTrue(nav.currentDestination?.hasRoute(ImportRoute::class) == true, "the import keeps running")
    }
}
