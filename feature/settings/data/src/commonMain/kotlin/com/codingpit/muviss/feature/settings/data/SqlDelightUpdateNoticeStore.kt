package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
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

/**
 * The desktop update notice's columns on the singleton `appSettings` row (#82, ADR 0041). Per device: it is never
 * synced or exported, and Delete all data removes the row, so these defaults come back with it.
 *
 * The database is the arbiter, because two desktop processes on one profile share nothing else:
 * - A switch tap stamps when it was made. An On is dropped when `localErase` says Delete all data ran at or after
 *   that, or another tap made after it has been written, in any process (see [CLOCK_SKEW_TOLERANCE_MS]). An Off
 *   is never dropped by the database: withdrawing consent must not depend on the clock. [erasures], the fence Device
 *   Backup's toggle uses, still orders taps against an erase in this process.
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
            erasures.write(request.erasures) {
                // One transaction, so an erase in another process lands wholly before or wholly after this.
                database.transaction {
                    val now = clock.nowEpochMs()
                    if (enabled) {
                        // Only an On is fenced: an Off withdraws consent, and must apply whatever the clock says.
                        val lastErase = database.localEraseQueries.selectLastErase().awaitAsOneOrNull()
                        if (lastErase != null && lastErase >= request.atEpochMs && lastErase <= now + CLOCK_SKEW_TOLERANCE_MS) return@transaction
                        settingsQueries.ensureRow()
                        settingsQueries.enableUpdateCheck(tappedAt = request.atEpochMs, now = now, tolerance = CLOCK_SKEW_TOLERANCE_MS)
                    } else {
                        settingsQueries.ensureRow()
                        settingsQueries.disableUpdateCheck(tappedAt = request.atEpochMs, now = now, tolerance = CLOCK_SKEW_TOLERANCE_MS)
                    }
                }
            }
        }
    }

    // NonCancellable for the claim and the answer: a claim made before the request must stick even if the Settings
    // screen is left while it runs, so a closed window does not ask again within the day. Neither creates the row.
    override suspend fun claimAttempt(now: Long, dueBefore: Long, futureAfter: Long): Long? = withContext(dispatchers.io + NonCancellable) {
        val claim = random.nextLong()
        val claimed = settingsQueries.claimUpdateCheck(now = now, claim = claim, dueBefore = dueBefore, futureAfter = futureAfter) > 0L
        if (claimed) claim else null
    }

    override suspend fun isClaimCurrent(claim: Long): Boolean = withContext(dispatchers.io) {
        settingsQueries.countCurrentUpdateClaim(claim).awaitAsOne() > 0L
    }

    override suspend fun recordLatestVersion(claim: Long, version: String): Boolean = withContext(dispatchers.io + NonCancellable) {
        settingsQueries.recordUpdateLatestVersion(latestVersion = version, claim = claim) > 0L
    }
}
