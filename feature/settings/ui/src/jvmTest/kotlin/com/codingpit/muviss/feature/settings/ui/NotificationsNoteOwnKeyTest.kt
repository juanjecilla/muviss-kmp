@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.feature.settings.api.SaveTmdbKeyResult
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import com.codingpit.muviss.feature.settings.api.TmdbKeyApi
import com.codingpit.muviss.feature.settings.domain.ClearTmdbKeyUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveTmdbDataSourceUseCase
import com.codingpit.muviss.feature.settings.domain.SaveTmdbKeyUseCase
import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_desktop
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_desktop_own_key
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_windows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.jetbrains.compose.resources.getString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** #1803: the closed-app check does nothing for someone using their own TMDB key, and the notifications row says so. */
class NotificationsNoteOwnKeyTest {

    private val source = MutableStateFlow(TmdbDataSource.MUVISS)
    private val keyApi = object : TmdbKeyApi {
        override fun observeSource() = source
        override suspend fun save(raw: String) = SaveTmdbKeyResult.SAVED
        override suspend fun clear() = Unit
    }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun each_desktop_says_only_what_it_does() {
        for (os in listOf("Mac OS X", "Linux")) {
            assertEquals(Res.string.notifications_note_desktop, desktopNotificationsNote(os, ownTmdbKey = false))
            assertEquals(Res.string.notifications_note_desktop_own_key, desktopNotificationsNote(os, ownTmdbKey = true))
        }
        // No schedule there with either key, so nothing to take back.
        assertEquals(Res.string.notifications_note_windows, desktopNotificationsNote("Windows 11", ownTmdbKey = true))
    }

    @Test
    fun the_row_follows_the_key_in_use() = runComposeUiTest {
        val key = TmdbKeyViewModel(ObserveTmdbDataSourceUseCase(keyApi), NoFlags, SaveTmdbKeyUseCase(keyApi), ClearTmdbKeyUseCase(keyApi))
        setContent { MuvissTheme(darkTheme = false) { SettingsScreen(settingsViewModel(FakeRepository()), {}, {}, {}, tmdbKey = key) } }
        val shared = runBlocking { getString(notificationsSupportNote(ownTmdbKey = false)) }
        val own = runBlocking { getString(notificationsSupportNote(ownTmdbKey = true)) }
        onNodeWithText(shared).assertExists()

        source.value = TmdbDataSource.YOURS
        waitForIdle()

        onNodeWithText(own).assertExists()
    }
}
