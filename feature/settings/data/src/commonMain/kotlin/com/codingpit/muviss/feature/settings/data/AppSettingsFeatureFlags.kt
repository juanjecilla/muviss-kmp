package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.flags.FeatureFlags
import com.codingpit.muviss.core.common.flags.SnoozePeriod
import com.codingpit.muviss.core.common.flags.SnoozePlacement
import com.codingpit.muviss.core.common.flags.TriageControlScheme
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.common.widget.refreshingAfter
import com.codingpit.muviss.core.database.AppSettingsQueries
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import com.codingpit.muviss.core.database.AppSettings as AppSettingsRow

/**
 * The local [FeatureFlags] source: flags are columns on the singleton
 * `appSettings` row, so they are per-device preferences the user sets in
 * Settings rather than anything served to them.
 *
 * Bound here, in the module that owns `appSettings`, even though most flags
 * today belong to triage — a flag registry is app-global by nature, and
 * settings is also the screen that has to render the toggles. A remote source
 * replaces this binding without any caller changing.
 *
 * Mirrors [SqlDelightSettingsRepository]'s `ensureRow` discipline: the row is
 * created on demand before every read and write, because `generateAsync`
 * (EPIC 13) made that a `suspend fun` and it can no longer run from `init`.
 */
class AppSettingsFeatureFlags(
    private val queries: AppSettingsQueries,
    private val dispatchers: AppDispatchers,
    remoteConfig: RemoteConfig,
    private val clock: AppClock,
    /** Woken after a switch that changes what the home-screen widgets show (#842). */
    private val widgets: WidgetRefresher = NoOpWidgetRefresher,
    // The erase ordering shared with Device Backup (ADR 0034): a write asked before Delete all data is dropped.
    private val deviceBackupWrites: DeviceBackupWrites = DeviceBackupWrites(),
) : FeatureFlags {

    override val triageControlScheme: Flow<TriageControlScheme> = settings()
        .map { row -> TriageControlScheme.fromStored(row?.triageControlScheme) }

    override val animationsEnabled: Flow<Boolean> = settings().map { row -> row?.animationsEnabled ?: true }

    override val triageDeckAnimations: Flow<Boolean> = settings().map { row -> row?.triageDeckAnimations ?: true }

    override val tickAnimations: Flow<Boolean> = settings().map { row -> row?.tickAnimations ?: true }

    // Off when the row is missing: a read that loses a race with `ensureRow`
    // must not look like the person asked for background sync.
    override val syncAutomatically: Flow<Boolean> = settings().map { row -> row?.syncAutomatically ?: false }

    // Both fall back to their own DEFAULT rather than a literal, so the
    // documented default lives in one place and a value written by a newer
    // build is tolerated rather than crashing.
    override val triageSnoozePeriod: Flow<SnoozePeriod> = settings()
        .map { row -> SnoozePeriod.fromStored(row?.triageSnoozePeriod) }

    override val triageSnoozePlacement: Flow<SnoozePlacement> = settings()
        .map { row -> SnoozePlacement.fromStored(row?.triageSnoozePlacement) }

    // Off only when the row is missing would hide the prompt from a person who never turned it off; the column's own
    // DEFAULT is on, and so is this fallback, so a read that loses a race with `ensureRow` shows the same answer.
    override val completionPromptEnabled: Flow<Boolean> = settings().map { row -> row?.completionPromptEnabled ?: true }

    // Off when the row is missing: specials are not counted until the person asks, so a race with `ensureRow` must not count them.
    override val countSpecialsTowardProgress: Flow<Boolean> = settings().map { row -> row?.countSpecialsTowardProgress ?: false }

    // On when the row is missing: this is the Watch Next behaviour #842 shipped with, so a race with `ensureRow` keeps it.
    override val showSpecialsLeft: Flow<Boolean> = settings().map { row -> row?.showSpecialsLeft ?: true }

    // Off when the row is missing, like the assistant's default: a race with `ensureRow` must not expose a title to it.
    override val specialsLeftInAssistant: Flow<Boolean> = settings().map { row -> row?.specialsLeftInAssistant ?: false }

    // Not a column: served to every install, so nothing local can write it.
    override val byokEnabled: Flow<Boolean> = remoteConfig.values.map { it.byokEnabled }.distinctUntilChanged()

    override suspend fun setTriageControlScheme(scheme: TriageControlScheme) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateTriageControlSchemeStamped(scheme.name, clock.nowEpochMs())
        Unit
    }

    // A Display Preference (ADR 0036): stamped with its value. The OS reduce-motion default does not come
    // through here (`ApplySystemMotionDefault` writes the column directly), because it is not a change.
    override suspend fun setAnimationsEnabled(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateAnimationsEnabledStamped(enabled, clock.nowEpochMs())
        Unit
    }

    override suspend fun setTriageDeckAnimations(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateTriageDeckAnimationsStamped(enabled, clock.nowEpochMs())
        Unit
    }

    override suspend fun setTickAnimations(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateTickAnimationsStamped(enabled, clock.nowEpochMs())
        Unit
    }

    override suspend fun setSyncAutomatically(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateSyncAutomatically(enabled)
        Unit
    }

    override suspend fun setTriageSnoozePeriod(period: SnoozePeriod) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateTriageSnoozePeriodStamped(period.name, clock.nowEpochMs())
        Unit
    }

    override suspend fun setTriageSnoozePlacement(placement: SnoozePlacement) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateTriageSnoozePlacementStamped(placement.name, clock.nowEpochMs())
        Unit
    }

    override suspend fun setCompletionPromptEnabled(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateCompletionPromptEnabled(enabled)
        Unit
    }

    override suspend fun setCountSpecialsTowardProgress(enabled: Boolean) = withContext(dispatchers.io) {
        ensureRow()
        queries.updateCountSpecialsTowardProgress(enabled)
        Unit
    }

    // The app and both widgets render this, so a switch wakes the widgets, the same as a progress write does.
    override suspend fun setShowSpecialsLeft(enabled: Boolean) {
        widgets.refreshingAfter(dispatchers.io) {
            ensureRow()
            queries.updateShowSpecialsLeft(enabled)
        }
    }

    // Fenced against Delete all data (#2008 is the rest of the appSettings setters): this one lets an authorized
    // AppFunctions caller see titles that have only specials left, so a tap made before an erase must not turn it on
    // in the row the erase leaves behind, and neither may one made while an erase runs. The choice is taken before the
    // hop, as Device Backup's is. An Off waits for the erase and is written unless an erase completed after it was
    // made: a failed erase cannot leave the switch on, and an old Off cannot undo a choice made for the next library.
    override suspend fun setSpecialsLeftInAssistant(enabled: Boolean) {
        val requestedAt = deviceBackupWrites.request()
        withContext(dispatchers.io + NonCancellable) {
            val write: suspend () -> Unit = {
                ensureRow()
                queries.updateSpecialsLeftInAssistant(enabled)
            }
            if (enabled) deviceBackupWrites.write(requestedAt, write) else deviceBackupWrites.revoke(requestedAt, write)
        }
    }

    // The motion flags default to true when the row is somehow missing: the
    // app has always animated, and a read that loses a race with `ensureRow`
    // must not look like the user asked for motion to stop.
    private fun settings(): Flow<AppSettingsRow?> = queries.selectSettings()
        .asFlow()
        .mapToOneOrNull(dispatchers.io)
        .onStart { ensureRow() }

    private suspend fun ensureRow() = withContext(dispatchers.io) { queries.ensureRow() }
}
