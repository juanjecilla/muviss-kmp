@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.notifications.NotificationPermissionRequester
import com.codingpit.muviss.feature.settings.domain.ExportDataUseCase
import com.codingpit.muviss.feature.settings.domain.GenreCatalog
import com.codingpit.muviss.feature.settings.domain.LoadGenresUseCase
import com.codingpit.muviss.feature.settings.domain.MutedGenresActions
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.SetCrashReportsEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetDeviceBackupEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetLanguageUseCase
import com.codingpit.muviss.feature.settings.domain.SetNotificationsEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetRegionUseCase
import com.codingpit.muviss.feature.settings.domain.SetThemeUseCase
import com.codingpit.muviss.feature.settings.domain.SettingsActions
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression for #1319: [MutedGenresViewModel] starts its first browse from init. Its job field must be declared
 * above init, or the property initializer resets it to null afterwards and the browse cannot be cancelled.
 * The main dispatcher is eager (as Main.immediate is on a real main thread), so the browse is held in init.
 * Web (JS/Wasm) emits the `= null` initializer as an assignment; the JVM backend omits it, so this test
 * reproduces on jsBrowserTest and wasmJsBrowserTest rather than on jvmTest.
 */
class MutedGenresInitOrderTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun the_browse_started_by_init_is_cancelled_when_another_type_is_browsed() = runTest {
        var tvCancelled = false
        val tvGate = CompletableDeferred<Unit>()
        val genres = object : GenreCatalog {
            override suspend fun genres(type: MediaType): Result<List<Genre>> = when (type) {
                MediaType.TV -> try {
                    tvGate.await()
                    Result.success(listOf(Genre("10767", "Talk")))
                } catch (e: CancellationException) {
                    tvCancelled = true
                    throw e
                }

                MediaType.MOVIE -> Result.success(listOf(Genre("99", "Documentary")))
            }

            override suspend fun examples(type: MediaType, genreId: String, limit: Int) = Result.success(emptyList<MediaSummary>())
        }
        val repository = FakeSettingsRepository()
        val actions = SettingsActions(
            SetThemeUseCase(repository),
            SetLanguageUseCase(repository),
            SetRegionUseCase(repository),
            SetNotificationsEnabledUseCase(repository, NotificationPermissionRequester.Granted),
            SetCrashReportsEnabledUseCase(repository),
            MutedGenresActions(repository),
            ExportDataUseCase(repository, DataEraseFence()),
            SetDeviceBackupEnabledUseCase(repository),
        )
        val vm = MutedGenresViewModel(ObserveSettingsUseCase(repository), actions, LoadGenresUseCase(genres))

        // init's TV browse is still held; browsing movies must cancel it.
        vm.browse(MediaType.MOVIE)

        assertTrue(tvCancelled)
        assertEquals(listOf(GenreKey(MediaType.MOVIE, "99")), vm.state.value.available.map { it.key })
    }
}
