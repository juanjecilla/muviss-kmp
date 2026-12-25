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
 * Delete all data cannot recreate the row after it. Every claim and every Off advances an in-memory generation, and an
 * answer is kept only if its claim is still the newest generation: an answer from before an Off, an On, an erase or a
 * repeated timestamp is refused. A request never outlives the process, so the generation does not need to survive a
 * restart.
 */
class SqlDelightUpdateNoticeStore(
    private val settingsQueries: AppSettingsQueries,
    private val dispatchers: AppDispatchers,
    private val erasures: DeviceBackupWrites,
) : UpdateNoticeStore {

    // Orders the generation's changes (a claim, an Off) against the answer write, so neither can interleave with them.
    private val lock = Mutex()

    @Volatile
    private var generation = 0L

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

    override fun switchRequest(): Long = erasures.request()

    override suspend fun setEnabled(enabled: Boolean, requestedAt: Long) {
        withContext(dispatchers.io + NonCancellable) {
            erasures.write(requestedAt) {
                lock.withLock {
                    settingsQueries.ensureRow()
                    settingsQueries.updateUpdateCheckEnabled(enabled)
                    if (!enabled) generation++
                }
            }
        }
    }

    // NonCancellable for the claim and the answer: a claim made before the request must stick even if the Settings
    // screen is left while it runs, so a closed window does not ask again within the day. Neither creates the row.
    override suspend fun claimAttempt(now: Long, dueBefore: Long, futureAfter: Long): Long? = withContext(dispatchers.io + NonCancellable) {
        lock.withLock {
            val claimed = settingsQueries.claimUpdateCheck(now = now, dueBefore = dueBefore, futureAfter = futureAfter) > 0L
            // Every claim owns a generation of its own, so a repeated timestamp after an erase cannot match an old claim.
            if (claimed) ++generation else null
        }
    }

    override suspend fun recordLatestVersion(claimedAt: Long, generation: Long, version: String): Boolean = withContext(dispatchers.io + NonCancellable) {
        lock.withLock {
            generation == this@SqlDelightUpdateNoticeStore.generation && settingsQueries.recordUpdateLatestVersion(latestVersion = version, claimedAt = claimedAt) > 0L
        }
    }
}
