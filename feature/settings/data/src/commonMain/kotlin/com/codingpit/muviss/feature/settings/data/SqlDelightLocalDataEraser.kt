package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.SystemClock
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.erase.ExportedFiles
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.DeviceBackupExclusion
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.network.tmdb.OwnTmdbKey
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncIdleLock
import com.codingpit.muviss.feature.settings.domain.LocalDataEraser
import com.codingpit.muviss.feature.settings.domain.SupportedLocales
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Hard deletes, in one transaction, every row a fresh install would not have.
 *
 * Hard rather than the soft deletes the rest of the app writes: a tombstone is
 * a message to the other devices, and this is not one (see
 * [LocalDataEraser]). The singleton rows (`appSettings`, `profile`,
 * `syncState`) are deleted too; every reader runs its `ensureRow` first, so
 * they come back as their defaults on the next read.
 *
 * Every screen observes its tables, so nothing needs restarting: the Library
 * empties, Settings shows the defaults and Discover shows its first-run intro.
 * The home-screen widgets observe nothing (they render outside the app), so
 * they are told explicitly once everything is gone (#317), the same push
 * `SqlDelightProgressRepository` makes after every progress write.
 */
@Suppress("LongParameterList") // one Koin binding per dependency; a parameter object would only rename them
class SqlDelightLocalDataEraser(
    private val database: MuvissDatabase,
    private val dispatchers: AppDispatchers,
    private val ownTmdbKey: OwnTmdbKey,
    private val secrets: SecretStore,
    private val deviceBackupWrites: DeviceBackupWrites = DeviceBackupWrites(),
    private val widgetRefresher: WidgetRefresher,
    private val syncBackend: SyncBackend,
    private val syncIdle: SyncIdleLock = SyncIdleLock.None,
    // Fences the erase against the writers of fetched local data (For you, Discover) that may still be in flight (#965).
    private val erasures: DataEraseFence,
    private val exportedFiles: ExportedFiles = ExportedFiles.None,
    // Stamps `localErase`, which a settings write requested before this erase compares against, in any process (#82).
    private val clock: AppClock = SystemClock(),
    /** The region the re-seeded settings row starts on, as on a fresh install (#1304). */
    private val newRowRegion: () -> String = { SupportedLocales.DEFAULT_REGION },
) : LocalDataEraser {

    // Signs out first, so once the erase starts nothing can pull the library back (#645), and does
    // both with no sync cycle in flight: one already running could otherwise apply a pulled page
    // after the erase. Non-cancellable once started: the person confirmed it, and a screen closed
    // mid-way must not leave the secrets or the Own TMDB key behind.
    // Under the Device Backup lock: a toggle tapped before this cannot recreate the row after it.
    override suspend fun deleteAllData() = withContext(dispatchers.io + NonCancellable) {
        syncIdle.runIdle {
            signOut()
            deviceBackupWrites.erase { eraseEverything() }
        }
    }

    // Never fails the erase: a sign-out the server could not confirm still ends the session locally
    // (SupabaseSyncBackend does that itself), and the session row is cleared below regardless.
    private suspend fun signOut() {
        runCatching { syncBackend.signOut() }
    }

    private suspend fun eraseEverything() {
        // The Own TMDB Key (EPIC 46) is not in the database. `clear` also drops the copy the
        // provider holds in memory, so the next request is Muviss's; `clearAll` then wipes the
        // store and its key material, which on iOS is a Keychain item that outlives an uninstall.
        // Both sit inside the fence with the rows: a key save or a fetch requested before this
        // erase is then dropped by it, and cannot store its answer after the store is wiped (#1056).
        // Every step runs even when an earlier one fails, and the first failure is thrown once they have all
        // run, with the later ones attached to it. The last export is a full copy of the library (#1547), so
        // it goes first, inside the fence: an export requested after the erase count moves cannot lose its
        // file to this cleanup, and a process death after the rows commit cannot strand a copy behind an
        // empty library (the copy is gone before the rows are).
        var failure: Throwable? = null
        var rowsErased = false
        erasures.erase {
            failure = attempt(failure) { exportedFiles.clear() }
            failure = attempt(failure) {
                eraseRows()
                rowsErased = true
                // Before the steps below can fail: a choice made for the deleted row must not land after this.
                deviceBackupWrites.rowsDeleted()
            }
            failure = attempt(failure) { ownTmdbKey.clear() }
            failure = attempt(failure) { secrets.clearAll() }
        }
        // After the fence, and run even when a step above failed, so a failed file cleanup cannot skip them.
        failure = attempt(failure) { widgetRefresher.refresh() }
        // The OS exclusion follows the settings row, which only went with the rows. A failed row erase keeps
        // the stored setting, so the exclusion is left as it was. An iOS directory left un-excluded would back
        // a deleted library up, so this step runs before the failure is thrown.
        if (rowsErased) failure = attempt(failure) { DeviceBackupExclusion.apply(enabled = false) }
        failure?.let { throw it }
    }

    // Runs one step of the erase even when an earlier one failed. Keeps the first failure; a later one is
    // attached to it, so the caller sees the original exception and nothing is lost.
    private suspend fun attempt(failure: Throwable?, step: suspend () -> Unit): Throwable? {
        val thrown = runCatching { step() }.exceptionOrNull() ?: return failure
        return failure?.also { it.addSuppressed(thrown) } ?: thrown
    }

    private suspend fun eraseRows() {
        database.transaction {
            // The user's own data — the set sync's "discard local data" deletes.
            database.collectionEntryQueries.deleteAll()
            database.episodeProgressQueries.deleteAll()
            database.episodePlayQueries.deleteAll()
            database.mediaListQueries.deleteAllLists()
            database.mediaListQueries.deleteAllEntries()
            database.triageDecisionQueries.deleteAll()
            database.triageSnoozeQueries.deleteAll()
            database.tasteProfileQueries.deleteAll()
            // The Triage deck's saved position (#722): this device's deck, not a message to the others.
            database.triageDeckCursorQueries.deleteAll()
            // Muted Genres decisions and the choice marker (ADR 0036): user data, not a cache.
            database.mutedGenreQueries.deleteAll()
            database.mutedGenreChoiceQueries.deleteAll()
            database.profileQueries.deleteRow()
            database.appSettingsQueries.deleteRow()
            // Kept, not deleted: when this erase ran, so a switch tapped before it, in this process or another on the
            // same profile, cannot put the settings row back afterwards (#82, `LocalErase.sq`).
            database.localEraseQueries.recordErase(clock.nowEpochMs())
            // Co-watch's local copies (EPIC 41).
            database.companionLinkQueries.deleteAll()
            database.companionPoolQueries.deleteAllOut()
            database.companionPoolQueries.deleteAllIn()
            // Caches of TMDB's data.
            database.episodeQueries.deleteAll()
            database.titleWatchProvidersQueries.deleteAll()
            // The last remote config (EPIC 45): a fresh install has none.
            database.remoteConfigCacheQueries.deleteAll()
            // Discover's stored TMDB answers (#724): a cache of what this install looked at.
            database.discoverCacheQueries.deleteAll()
            // And "For you"'s copy of the recommendations for the library it was built from (#785).
            database.forYouCacheQueries.deleteAll()
            // Whose library this was, and how far it had pulled.
            database.syncCursorQueries.deleteAll()
            database.syncStateQueries.deleteRow()
            // The persisted session: a restart must not restore it when the remote sign-out failed.
            database.syncAccountQueries.clearSession()
            // Delete all data leaves a fresh install behind, so the row comes back seeded as one is (#1304). After
            // `syncCursorQueries.deleteAll()`, which would otherwise drop the record that the region is a seed.
            database.appSettingsQueries.ensureRowForRegion(newRowRegion()).await()
        }
    }
}
