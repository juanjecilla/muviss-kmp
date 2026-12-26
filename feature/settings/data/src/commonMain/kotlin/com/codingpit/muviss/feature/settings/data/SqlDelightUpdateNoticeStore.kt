package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.LocalEraseQueries
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeState
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeStore
import com.codingpit.muviss.feature.settings.domain.UpdateSwitchRequest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * How far ahead of the moment of a write a stored erase or tap time may be and still count as real. A real write from
 * another process is never ahead of now while the clock is stable; only a clock that was wrong when it was written puts
 * a stamp in the future, and honouring it would refuse every On until the clock caught up. How long a tap waited plays
 * no part: a pending On is refused by any erase or newer tap, however late it is written.
 */
internal const val CLOCK_SKEW_TOLERANCE_MS: Long = 5L * 60 * 1000

/** Whether Delete all data, in any process, ran at or after a choice made at [tappedAt] (see [CLOCK_SKEW_TOLERANCE_MS]). */
internal suspend fun LocalEraseQueries.erasedSince(tappedAt: Long, now: Long): Boolean {
    val lastErase = selectLastErase().awaitAsOneOrNull() ?: return false
    return lastErase >= tappedAt && lastErase <= now + CLOCK_SKEW_TOLERANCE_MS
}

/**
 * The desktop update notice's columns on the singleton `appSettings` row (#82, ADR 0041). Per device: it is never
 * synced or exported, and Delete all data removes the row, so these defaults come back with it.
 *
 * The database is the arbiter, because two desktop processes on one profile share nothing else:
 * - A switch tap stamps when it was made. An On is dropped when `localErase` says Delete all data ran at or after
 *   that, or another tap made after it has been written, in any process (see [CLOCK_SKEW_TOLERANCE_MS]). An Off
 *   is never dropped: withdrawing consent must not depend on the clock or on an erase that may yet fail. [erasures],
 *   the fence Device Backup's toggle uses, still orders an On against an erase in this process.
 * - Every claim stores a random token in the row. Off clears it, and an erase removes the row, so an answer is kept
 *   only while its own token is still there with the switch on.
 */
class SqlDelightUpdateNoticeStore(
    private val database: MuvissDatabase,
    private val dispatchers: AppDispatchers,
    private val erasures: DeviceBackupWrites,
    private val clock: AppClock,
    private val random: Random = Random.Default,
) : UpdateNoticeStore {

    private val settingsQueries = database.appSettingsQueries

    override fun observe(): Flow<UpdateNoticeState> = settingsQueries.selectUpdateNotice()
        .asFlow()
        .mapToOneOrNull(dispatchers.io)
        .map { row ->
            UpdateNoticeState(
                enabled = row?.updateCheckEnabled ?: false,
                checkedAtEpochMs = row?.updateCheckedAtEpochMs,
                latestVersion = row?.updateLatestVersion,
            )
        }

    override fun switchRequest(): UpdateSwitchRequest = UpdateSwitchRequest(erasures = erasures.request(), atEpochMs = clock.nowEpochMs())

    override suspend fun setEnabled(enabled: Boolean, request: UpdateSwitchRequest) {
        withContext(dispatchers.io + NonCancellable) {
            // Only an On is fenced. An Off withdraws consent and is always written, outside the in-process erase fence
            // too: that fence counts an erase before it commits, so a failed Delete all data would otherwise drop it.
            if (enabled) erasures.write(request.erasures) { writeOn(request) } else writeOff(request)
        }
    }

    // One transaction, so an erase or a tap in another process lands wholly before or wholly after this.
    private suspend fun writeOn(request: UpdateSwitchRequest) = database.transaction {
        val now = clock.nowEpochMs()
        if (database.localEraseQueries.erasedSince(request.atEpochMs, now)) return@transaction
        settingsQueries.ensureRow()
        settingsQueries.enableUpdateCheck(tappedAt = request.atEpochMs, now = now, tolerance = CLOCK_SKEW_TOLERANCE_MS)
    }

    private suspend fun writeOff(request: UpdateSwitchRequest) = database.transaction {
        settingsQueries.ensureRow()
        settingsQueries.disableUpdateCheck(tappedAt = request.atEpochMs, now = clock.nowEpochMs(), tolerance = CLOCK_SKEW_TOLERANCE_MS)
    }

    // NonCancellable for the claim and the answer: a claim made before the request must stick even if the Settings
    // screen is left while it runs, so a closed window does not ask again within the day. Neither creates the row.
    // The clock is read inside the transaction: after the dispatcher hop and, on desktop, under the database's write
    // lock (`BEGIN IMMEDIATE`), so a claim cannot write a stamp older than one committed while it waited (#1935).
    override suspend fun claimAttempt(intervalMs: Long): Long? = withContext(dispatchers.io + NonCancellable) {
        val claim = random.nextLong()
        database.transactionWithResult {
            val now = clock.nowEpochMs()
            val claimed = settingsQueries.claimUpdateCheck(now = now, claim = claim, dueBefore = now - intervalMs, futureAfter = now + intervalMs) > 0L
            if (claimed) claim else null
        }
    }

    override suspend fun isClaimCurrent(claim: Long): Boolean = withContext(dispatchers.io) {
        settingsQueries.countCurrentUpdateClaim(claim).awaitAsOne() > 0L
    }

    override suspend fun recordLatestVersion(claim: Long, version: String): Boolean = withContext(dispatchers.io + NonCancellable) {
        settingsQueries.recordUpdateLatestVersion(latestVersion = version, claim = claim) > 0L
    }
}
