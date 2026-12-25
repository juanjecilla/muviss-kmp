package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.AppSettingsQueries
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeState
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * The desktop update notice's columns on the singleton `appSettings` row (#82, ADR 0041). Per device: it is never
 * synced or exported, and Delete all data removes the row, so these defaults come back with it.
 *
 * The switch is written through [erasures], the same fence Device Backup's toggle uses, so a toggle tapped before
 * Delete all data cannot recreate the row after it. Turning the switch off advances [switchGeneration] in memory, so
 * an answer requested before the Off, or before an Off and an On, is refused even though the row says "on" again. A
 * request never outlives the process, so nothing needs to survive a restart.
 */
class SqlDelightUpdateNoticeStore(
    private val settingsQueries: AppSettingsQueries,
    private val dispatchers: AppDispatchers,
    private val erasures: DeviceBackupWrites,
) : UpdateNoticeStore {

    // Orders an Off's generation bump against the claim and the answer write, so neither can interleave with it.
    private val lock = Mutex()

    @Volatile
    private var offs = 0L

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

    override suspend fun setEnabled(enabled: Boolean) {
        // Captured before any dispatcher hop: a toggle tapped before an erase is refused by the fence, not applied after it.
        val requestedAt = erasures.request()
        withContext(dispatchers.io + NonCancellable) {
            erasures.write(requestedAt) {
                lock.withLock {
                    settingsQueries.ensureRow()
                    settingsQueries.updateUpdateCheckEnabled(enabled)
                    if (!enabled) offs++
                }
            }
        }
    }

    // NonCancellable for the claim and the answer: a claim made before the request must stick even if the Settings
    // screen is left while it runs, so a closed window does not ask again within the day. Neither creates the row.
    override suspend fun claimAttempt(now: Long, dueBefore: Long, futureAfter: Long): Long? = withContext(dispatchers.io + NonCancellable) {
        lock.withLock {
            val generation = offs
            val claimed = settingsQueries.claimUpdateCheck(now = now, dueBefore = dueBefore, futureAfter = futureAfter) > 0L
            if (claimed) generation else null
        }
    }

    override suspend fun recordLatestVersion(claimedAt: Long, generation: Long, version: String): Boolean = withContext(dispatchers.io + NonCancellable) {
        lock.withLock {
            generation == offs && settingsQueries.recordUpdateLatestVersion(latestVersion = version, claimedAt = claimedAt) > 0L
        }
    }
}
