@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.core.common.flags.FeatureFlags
import com.codingpit.muviss.core.common.flags.SnoozePeriod
import com.codingpit.muviss.core.common.flags.SnoozePlacement
import com.codingpit.muviss.core.common.flags.TriageControlScheme
import com.codingpit.muviss.core.common.notifications.NotificationPermissionRequester
import com.codingpit.muviss.feature.settings.domain.AppSettings
import com.codingpit.muviss.feature.settings.domain.AppTheme
import com.codingpit.muviss.feature.settings.domain.LocalDataEraser
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.models.GenreKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeSettingsRepository(initial: AppSettings = AppSettings()) : SettingsRepository {
    val flow = MutableStateFlow(initial)
    var exportResult: Result<String> = Result.success("""{"collection":[],"progress":[]}""")

    var failure: Throwable? = null

    override fun observeSettings(): Flow<AppSettings> = failure?.let { kotlinx.coroutines.flow.flow { throw it } } ?: flow
    override suspend fun setTheme(theme: AppTheme) {
        flow.value = flow.value.copy(theme = theme)
    }

    override suspend fun setLanguage(language: String) {
        flow.value = flow.value.copy(language = language)
    }

    override suspend fun setRegion(region: String) {
        flow.value = flow.value.copy(region = region)
    }

    override suspend fun setNotificationsEnabled(enabled: Boolean) {
        flow.value = flow.value.copy(notificationsEnabled = enabled)
    }

    override suspend fun setCrashReportsEnabled(enabled: Boolean) {
        flow.value = flow.value.copy(crashReportsEnabled = enabled)
    }

    override suspend fun setDeviceBackupEnabled(enabled: Boolean) {
        flow.value = flow.value.copy(deviceBackupEnabled = enabled)
    }

    override suspend fun setGenreMuted(key: GenreKey, name: String, muted: Boolean) {
        val kept = flow.value.mutedGenres.filterNot { it.key == key }
        flow.value = flow.value.copy(mutedGenres = if (muted) kept + MutedGenreEntry(key, name) else kept)
    }

    override suspend fun setMutedGenresInSearch(enabled: Boolean) {
        flow.value = flow.value.copy(mutedGenresInSearch = enabled)
    }

    override suspend fun exportData(): String = exportResult.getOrThrow()
}

internal class FakeEraser : LocalDataEraser {
    var calls = 0
        private set

    override suspend fun deleteAllData() {
        calls++
    }
}

internal class FakePermission(var answer: Boolean = true) : NotificationPermissionRequester {
    var asked = 0
        private set

    override suspend fun request(): Boolean {
        asked++
        return answer
    }
}

internal class FakeFeatureFlags : FeatureFlags {
    private val scheme = MutableStateFlow(TriageControlScheme.DEFAULT)
    val animations = MutableStateFlow(true)
    val deckAnimations = MutableStateFlow(true)
    val tickAnims = MutableStateFlow(true)

    override val triageControlScheme: Flow<TriageControlScheme> = scheme
    override val animationsEnabled: Flow<Boolean> = animations
    override val triageDeckAnimations: Flow<Boolean> = deckAnimations
    override val tickAnimations: Flow<Boolean> = tickAnims
    val autoSync = MutableStateFlow(false)
    override val syncAutomatically: Flow<Boolean> = autoSync
    override val byokEnabled: Flow<Boolean> = MutableStateFlow(false)
    val snoozePeriod = MutableStateFlow(SnoozePeriod.DEFAULT)
    val snoozePlacement = MutableStateFlow(SnoozePlacement.DEFAULT)
    override val triageSnoozePeriod: Flow<SnoozePeriod> = snoozePeriod
    override val triageSnoozePlacement: Flow<SnoozePlacement> = snoozePlacement
    override val completionPromptEnabled: Flow<Boolean> = MutableStateFlow(true)

    override suspend fun setCompletionPromptEnabled(enabled: Boolean) = Unit
    val countSpecials = MutableStateFlow(false)
    override val countSpecialsTowardProgress: Flow<Boolean> = countSpecials
    override suspend fun setCountSpecialsTowardProgress(enabled: Boolean) {
        countSpecials.value = enabled
    }

    override suspend fun setTriageSnoozePeriod(period: SnoozePeriod) {
        snoozePeriod.value = period
    }

    override suspend fun setTriageSnoozePlacement(placement: SnoozePlacement) {
        snoozePlacement.value = placement
    }

    override suspend fun setSyncAutomatically(enabled: Boolean) {
        autoSync.value = enabled
    }

    override suspend fun setTriageControlScheme(scheme: TriageControlScheme) {
        this.scheme.value = scheme
    }

    override suspend fun setAnimationsEnabled(enabled: Boolean) {
        animations.value = enabled
    }

    override suspend fun setTriageDeckAnimations(enabled: Boolean) {
        deckAnimations.value = enabled
    }

    override suspend fun setTickAnimations(enabled: Boolean) {
        tickAnims.value = enabled
    }
}
