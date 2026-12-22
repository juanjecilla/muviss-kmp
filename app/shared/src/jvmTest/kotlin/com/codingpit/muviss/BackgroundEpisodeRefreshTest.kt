@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.locale.SystemLocale
import com.codingpit.muviss.core.network.MutableMetadataLocale
import com.codingpit.muviss.feature.settings.data.SettingsLocaleSync
import com.codingpit.muviss.feature.settings.domain.AppSettings
import com.codingpit.muviss.feature.settings.domain.AppTheme
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.models.GenreKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** #1762: a cold-started background run must not ask TMDB before the stored language has applied. */
class BackgroundEpisodeRefreshTest {

    private val storedSettings = CompletableDeferred<AppSettings>()
    private val locale = MutableMetadataLocale()
    private val asked = mutableListOf<String>()

    @Test
    fun nothing_asks_TMDB_until_the_stored_language_has_applied() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val localeSync = SettingsLocaleSync(
            SlowSettings(storedSettings),
            locale,
            object : AppDispatchers {
                override val default = dispatcher
                override val io = dispatcher
            },
            object : SystemLocale {
                override val languageTag: String? = null
            },
        )

        launch {
            runBackgroundEpisodeRefresh(
                awaitLocale = localeSync::awaitApplied,
                sync = { asked += "sync ${locale.language}" },
                refreshCatalogs = { asked += "catalogs ${locale.language}" },
                notificationsEnabled = { true },
                findNewEpisodes = {
                    asked += "episodes ${locale.language}"
                    emptyList<Unit>()
                },
            )
        }
        advanceUntilIdle()
        assertEquals(emptyList(), asked)

        storedSettings.complete(AppSettings(language = "es-ES"))
        advanceUntilIdle()

        assertEquals(listOf("sync es-ES", "catalogs es-ES", "episodes es-ES"), asked)
    }
}

/** Settings whose first read has not come back yet, as on a cold start. */
private class SlowSettings(private val stored: CompletableDeferred<AppSettings>) : SettingsRepository {
    override fun observeSettings(): Flow<AppSettings> = flow { emit(stored.await()) }
    override suspend fun setTheme(theme: AppTheme) = error("not used")
    override suspend fun setLanguage(language: String) = error("not used")
    override suspend fun setRegion(region: String) = error("not used")
    override suspend fun setNotificationsEnabled(enabled: Boolean) = error("not used")
    override suspend fun setCrashReportsEnabled(enabled: Boolean) = error("not used")
    override suspend fun setGenreMuted(key: GenreKey, name: String, muted: Boolean) = error("not used")
    override suspend fun setDeviceBackupEnabled(enabled: Boolean) = error("not used")
    override suspend fun setMutedGenresInSearch(enabled: Boolean) = error("not used")
    override suspend fun exportData(): String = error("not used")
}
