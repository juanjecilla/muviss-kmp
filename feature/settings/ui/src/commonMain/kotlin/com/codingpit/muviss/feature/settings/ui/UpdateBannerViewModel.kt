package com.codingpit.muviss.feature.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.settings.domain.DismissUpdateBannerUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveUpdateNoticeUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach

/**
 * The desktop update banner (#1348, ADR 0041 amendment). Composed by the app shell only where [platformCanCheck] holds,
 * and it shows nothing elsewhere. A dismissal is stored on the device, so a dismissed version stays dismissed across
 * launches until a newer one is found (#1464).
 */
class UpdateBannerViewModel(
    observe: ObserveUpdateNoticeUseCase,
    private val dismissBanner: DismissUpdateBannerUseCase,
    platformCanCheck: Boolean,
) : ViewModel() {

    private val _version = MutableStateFlow<String?>(null)

    /** The version to announce in the banner, or null for no banner. */
    val version: StateFlow<String?> = _version.asStateFlow()

    init {
        if (platformCanCheck) {
            // The version and its dismissal come from one stored row, so a dismissed one never flashes at launch.
            observe()
                .onEach { _version.value = it.bannerVersion }
                .launchInReporting(viewModelScope)
        }
    }

    fun dismiss() {
        val shown = _version.value ?: return
        viewModelScope.launchReporting { dismissBanner(shown) }
    }
}
