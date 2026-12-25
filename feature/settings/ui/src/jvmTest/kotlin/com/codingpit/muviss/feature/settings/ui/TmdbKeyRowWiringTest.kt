@file:OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.settings.api.SaveTmdbKeyResult
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import com.codingpit.muviss.feature.settings.api.TmdbKeyApi
import com.codingpit.muviss.feature.settings.domain.ClearTmdbKeyUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveTmdbDataSourceUseCase
import com.codingpit.muviss.feature.settings.domain.SaveTmdbKeyUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * #1374: the Settings screen itself must show the TMDB key row whenever the row is visible. The view model and the row
 * are each tested alone; nothing else rendered [SettingsScreen] with a key view model, so a wiring break went unseen.
 */
class TmdbKeyRowWiringTest {

    private class SourceOnlyTmdbKeyApi(initial: TmdbDataSource) : TmdbKeyApi {
        val source = MutableStateFlow(initial)
        override fun observeSource(): Flow<TmdbDataSource> = source
        override suspend fun save(raw: String): SaveTmdbKeyResult = SaveTmdbKeyResult.SAVED
        override suspend fun clear() {
            source.value = TmdbDataSource.MUVISS
        }
    }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        NoFlags.byokEnabled.value = false
    }

    @AfterTest
    fun tearDown() {
        NoFlags.byokEnabled.value = false
        Dispatchers.resetMain()
    }

    private fun keyViewModel(api: TmdbKeyApi) = TmdbKeyViewModel(
        ObserveTmdbDataSourceUseCase(api),
        NoFlags,
        SaveTmdbKeyUseCase(api),
        ClearTmdbKeyUseCase(api),
    )

    @Test
    fun a_saved_own_key_keeps_the_row_on_screen_when_the_offer_is_withdrawn() = runComposeUiTest {
        val keys = keyViewModel(SourceOnlyTmdbKeyApi(TmdbDataSource.YOURS))
        setContent {
            MuvissTheme(darkTheme = false) { SettingsScreen(settingsViewModel(FakeRepository()), {}, {}, {}, tmdbKey = keys) }
        }
        waitForIdle()

        assertTrue(onAllNodesWithTag(TMDB_KEY_ROW_TAG).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun the_row_is_on_screen_while_the_offer_is_on_and_no_key_is_saved() = runComposeUiTest {
        NoFlags.byokEnabled.value = true
        val keys = keyViewModel(SourceOnlyTmdbKeyApi(TmdbDataSource.MUVISS))
        setContent {
            MuvissTheme(darkTheme = false) { SettingsScreen(settingsViewModel(FakeRepository()), {}, {}, {}, tmdbKey = keys) }
        }
        waitForIdle()

        assertTrue(onAllNodesWithTag(TMDB_KEY_ROW_TAG).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun the_row_is_absent_when_the_offer_is_off_and_no_key_is_saved() = runComposeUiTest {
        val keys = keyViewModel(SourceOnlyTmdbKeyApi(TmdbDataSource.MUVISS))
        setContent {
            MuvissTheme(darkTheme = false) { SettingsScreen(settingsViewModel(FakeRepository()), {}, {}, {}, tmdbKey = keys) }
        }
        waitForIdle()

        assertTrue(onAllNodesWithTag(TMDB_KEY_ROW_TAG).fetchSemanticsNodes().isEmpty())
    }
}
