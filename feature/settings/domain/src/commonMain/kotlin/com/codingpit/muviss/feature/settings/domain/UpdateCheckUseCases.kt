package com.codingpit.muviss.feature.settings.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.update.platformCanCheckForUpdates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** At most one request per this many milliseconds (#82: "at most daily"). */
const val UPDATE_CHECK_INTERVAL_MS: Long = 24L * 60 * 60 * 1000

/**
 * Settings' view of the notice: whether it is on, and the newer version to announce, if there is one. A switched-off
 * notice announces nothing, so no version is offered while it is off, whatever an earlier check stored (the banner
 * and the Settings row both read [UpdateNotice.availableVersion]).
 */
class ObserveUpdateNoticeUseCase(
    private val store: UpdateNoticeStore,
    private val appVersion: AppVersion,
) {
    // No duplicate filter here: Settings also re-reads the row on open (another process's writes are not announced),
    // so a filter on this flow could hold a value the screen no longer shows and drop the next real change (#82).
    operator fun invoke(): Flow<UpdateNotice> = store.observe().map { state ->
        UpdateNotice(
            enabled = state.enabled,
            availableVersion = state.latestVersion
                ?.takeIf { state.enabled && UpdateVersions.isNewer(it, appVersion.versionName) },
        )
    }
}

class SetUpdateCheckEnabledUseCase(private val store: UpdateNoticeStore) {
    /** Called when the tap happens, before it waits for any earlier tap to be written. */
    fun request(): UpdateSwitchRequest = store.switchRequest()

    suspend operator fun invoke(enabled: Boolean, request: UpdateSwitchRequest) = store.setEnabled(enabled, request)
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
        val claim = store.claimAttempt(
            now = now,
            dueBefore = now - UPDATE_CHECK_INTERVAL_MS,
            futureAfter = now + UPDATE_CHECK_INTERVAL_MS,
        ) ?: return
        // An Off, an erase or a newer claim that committed after the claim, in any process, stops the request here. The
        // gap between this read and the request leaving the machine cannot be closed (#1935), and a request already on
        // the wire cannot be recalled; the write below is refused after any of them, so such an answer is not kept.
        if (!store.isClaimCurrent(claim)) return
        val tag = UpdateVersions.validTag(source.latestStableVersion()) ?: return
        // The answer arrived but could not be written: give the day's stamp back so a later visit asks again.
        try {
            store.recordLatestVersion(claim = claim, version = tag)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            store.releaseClaim(claim)
        }
    }
}
