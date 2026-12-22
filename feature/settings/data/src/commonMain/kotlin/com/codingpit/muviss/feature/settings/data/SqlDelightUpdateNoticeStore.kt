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
import kotlinx.coroutines.withContext

/**
 * The desktop update notice's columns on the singleton `appSettings` row (#82, ADR 0041). Per device: it is never
 * synced or exported, and Delete all data removes the row, so these defaults come back with it.
 */
class SqlDelightUpdateNoticeStore(
    private val settingsQueries: AppSettingsQueries,
    private val dispatchers: AppDispatchers,
) : UpdateNoticeStore {

    override fun observe(): Flow<UpdateNoticeState> = settingsQueries.selectUpdateNotice()
        .asFlow()
        .mapToOneOrNull(dispatchers.io)
        .map { row ->
            UpdateNoticeState(
                enabled = row?.updateCheckEnabled ?: false,
                checkedAtEpochMs = row?.updateCheckedAtEpochMs,
                latestVersion = row?.updateLatestVersion,
                dismissedVersion = row?.updateDismissedVersion,
            )
        }

    override suspend fun setEnabled(enabled: Boolean) {
        withContext(dispatchers.io) {
            settingsQueries.ensureRow()
            settingsQueries.updateUpdateCheckEnabled(enabled)
        }
    }

    // NonCancellable for the two writes around a request: an attempt stamped before the request must stick even if
    // the Settings screen is left while it runs, so a closed window does not ask again within the day.
    override suspend fun recordAttempt(checkedAtEpochMs: Long) {
        withContext(dispatchers.io + NonCancellable) {
            settingsQueries.ensureRow()
            settingsQueries.recordUpdateCheckAttempt(checkedAtEpochMs = checkedAtEpochMs, latestVersion = null)
        }
    }

    override suspend fun recordLatestVersion(version: String) {
        withContext(dispatchers.io + NonCancellable) {
            settingsQueries.recordUpdateLatestVersion(latestVersion = version)
        }
    }

    override suspend fun dismissBanner(version: String) {
        withContext(dispatchers.io) {
            settingsQueries.ensureRow()
            settingsQueries.updateUpdateDismissedVersion(version)
        }
    }
}
