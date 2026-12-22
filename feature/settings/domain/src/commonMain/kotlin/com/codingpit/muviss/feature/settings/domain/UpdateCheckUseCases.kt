package com.codingpit.muviss.feature.settings.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.update.platformCanCheckForUpdates
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** At most one request per this many milliseconds (#82: "at most daily"). */
const val UPDATE_CHECK_INTERVAL_MS: Long = 24L * 60 * 60 * 1000

/**
 * Settings' view of the notice: whether it is on, and the newer version to announce, if there is one. A switched-off
 * notice announces nothing, so no version is offered while it is off, whatever an earlier check stored (the banner
 * and the Settings row both start from it).
 */
class ObserveUpdateNoticeUseCase(
    private val store: UpdateNoticeStore,
    private val appVersion: AppVersion,
) {
    operator fun invoke(): Flow<UpdateNotice> = store.observe().map { state ->
        val available = state.latestVersion?.takeIf { state.enabled && UpdateVersions.isNewer(it, appVersion.versionName) }
        UpdateNotice(
            enabled = state.enabled,
            availableVersion = available,
            // Newer, not different: GitHub's latest can go back when a release is withdrawn.
            bannerVersion = available?.takeIf { state.dismissedVersion == null || UpdateVersions.isNewer(it, state.dismissedVersion) },
        )
    }.distinctUntilChanged()
}

class SetUpdateCheckEnabledUseCase(private val store: UpdateNoticeStore) {
    suspend operator fun invoke(enabled: Boolean) = store.setEnabled(enabled)
}

/** The banner's dismiss control (#1464). */
class DismissUpdateBannerUseCase(private val store: UpdateNoticeStore) {
    suspend operator fun invoke(version: String) = store.dismissBanner(version)
}

/**
 * Asks GitHub for the latest stable version, at most once a day, and only when the person has turned the notice on
 * and this platform offers it. The platform and switch checks come first, so an off switch or another platform makes
 * no request at all. Failure is silent: the attempt time is kept and the last good version stays.
 */
class CheckForUpdatesUseCase(
    private val store: UpdateNoticeStore,
    private val source: LatestReleaseSource,
    private val clock: AppClock,
    private val supported: Boolean = platformCanCheckForUpdates,
) {
    suspend operator fun invoke() {
        if (!supported) return
        val state = store.observe().first()
        if (!state.enabled) return
        val now = clock.nowEpochMs()
        if (!isDue(state.checkedAtEpochMs, now)) return
        store.recordAttempt(now)
        val version = UpdateVersions.normalise(source.latestStableVersion()) ?: return
        store.recordLatestVersion(version)
    }

    /**
     * Due when there was no check, or the last one is a day old or more. A stored time in the future (the clock
     * moved back) counts as due rather than blocking checks until the clock catches up.
     */
    internal fun isDue(checkedAtEpochMs: Long?, nowEpochMs: Long): Boolean {
        if (checkedAtEpochMs == null) return true
        val elapsed = nowEpochMs - checkedAtEpochMs
        return elapsed < 0 || elapsed >= UPDATE_CHECK_INTERVAL_MS
    }
}
