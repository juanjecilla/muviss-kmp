package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.feature.settings.domain.ObserveUpdateNoticeUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn

/**
 * The app-wide update banner's version, or null when no banner shows (#1348).
 *
 * It shows only where the platform offers the check ([platformCanCheck], which is false on Android, iOS and web), and
 * only for a version the person has not dismissed. A newer version the person dismisses stays dismissed until an even
 * newer one is found.
 */
internal fun bannerVersion(platformCanCheck: Boolean, available: String?, dismissed: String?): String? = available?.takeIf { platformCanCheck && it != dismissed }

/**
 * The desktop update banner (#1348, ADR 0041 amendment). Composed by the app shell only where [platformCanCheck] holds.
 * Dismissal is held for this session; it is not stored, so a relaunch shows the banner again while the version is newer.
 */
class UpdateBannerViewModel(
    observe: ObserveUpdateNoticeUseCase,
    private val platformCanCheck: Boolean,
) : ViewModel() {

    private val available = MutableStateFlow<String?>(null)
    private val dismissed = MutableStateFlow<String?>(null)

    /** The version to announce in the banner, or null for no banner. */
    val version: StateFlow<String?> = combine(available, dismissed) { a, d -> bannerVersion(platformCanCheck, a, d) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        observe()
            .onEach { notice -> available.value = notice.availableVersion }
            .launchInReporting(viewModelScope)
    }

    /** Dismisses the version the banner shows, so a newer one that arrived before the tap still appears. */
    fun dismiss(shownVersion: String) {
        dismissed.value = shownVersion
    }
}
