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

/** Settings' view of the notice: whether it is on, and the newer version to link, if there is one. */
class ObserveUpdateNoticeUseCase(
    private val store: UpdateNoticeStore,
    private val appVersion: AppVersion,
) {
    operator fun invoke(): Flow<UpdateNotice> = store.observe().map { state ->
        UpdateNotice(
            enabled = state.enabled,
            availableVersion = state.latestVersion?.takeIf { UpdateVersions.isNewer(it, appVersion.versionName) },
        )
    }.distinctUntilChanged()
}

class SetUpdateCheckEnabledUseCase(private val store: UpdateNoticeStore) {
    /** Called when the tap happens, before it waits for any earlier tap to be written. */
    fun request(): Long = store.switchRequest()

    suspend operator fun invoke(enabled: Boolean, requestedAt: Long) = store.setEnabled(enabled, requestedAt)
}

/**
 * Asks GitHub for the latest stable version, at most once a day, and only when the person has turned the notice on
 * and this platform offers it. The platform check comes first, then one atomic claim in the store, which also
 * requires the switch to be on: an off switch, a Delete all data (no row) or another check already claimed today
 * makes no request at all. Failure is silent: the claim stays and the last good version stays.
 */
class CheckForUpdatesUseCase(
    private val store: UpdateNoticeStore,
    private val source: LatestReleaseSource,
    private val clock: AppClock,
    private val supported: Boolean = platformCanCheckForUpdates,
) {
    suspend operator fun invoke() {
        if (!supported) return
        val now = clock.nowEpochMs()
        val generation = store.claimAttempt(
            now = now,
            dueBefore = now - UPDATE_CHECK_INTERVAL_MS,
            futureAfter = now + UPDATE_CHECK_INTERVAL_MS,
        ) ?: return
        // An Off that committed after the claim stops the request here. A request already on the wire cannot be
        // recalled, and the write below is refused after any Off, so such an answer is not kept.
        if (!store.observe().first().enabled) return
        val tag = UpdateVersions.validTag(source.latestStableVersion()) ?: return
        store.recordLatestVersion(claimedAt = now, generation = generation, version = tag)
    }
}
