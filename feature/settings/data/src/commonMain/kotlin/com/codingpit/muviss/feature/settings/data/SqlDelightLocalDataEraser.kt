package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.DeviceBackupExclusion
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.network.tmdb.OwnTmdbKey
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncIdleLock
import com.codingpit.muviss.feature.settings.domain.LocalDataEraser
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
) : LocalDataEraser {

    // Signs out first, so once the erase starts nothing can pull the library back (#645), and does
    // both with no sync cycle in flight: one already running could otherwise apply a pulled page
    // after the erase. Non-cancellable once started: the person confirmed it, and a screen closed
    // mid-way must not leave the secrets or the Own TMDB key behind.
    // Under the Device Backup lock: a toggle tapped before this cannot recreate the row after it.
    override suspend fun deleteAllData() = eraseWithSyncIdle {
        signOut()
        deviceBackupWrites.erase { eraseEverythingEndingSession() }
    }

    // After a confirmed account deletion (#1442). The backend has ended the deleted account's session
    // already, and only if it was still that account's; a sign-in since then is another account's, so
    // nothing here signs out or clears the session row. The rest is the same erase Delete all data runs.
    // A session clear that failed after the confirmation (SyncDeletionCleanupException) leaves its row
    // here too: the row cannot be told apart from a sign-in that replaced it, so it is left for the next
    // sync to reject.
    override suspend fun eraseAfterAccountDeletion() = eraseWithSyncIdle {
        deviceBackupWrites.erase { eraseEverythingKeepingSession() }
    }

    private suspend fun eraseWithSyncIdle(block: suspend () -> Unit) = withContext(dispatchers.io + NonCancellable) {
        syncIdle.runIdle(block)
    }

    // Never fails the erase: a sign-out the server could not confirm still ends the session locally
    // (SupabaseSyncBackend does that itself), and the session row is cleared below regardless.
    private suspend fun signOut() {
        runCatching { syncBackend.signOut() }
    }

    private suspend fun eraseEverythingEndingSession() = eraseEverything {
        // The persisted session: a restart must not restore it when the remote sign-out failed.
        database.syncAccountQueries.clearSession()
    }

    private suspend fun eraseEverythingKeepingSession() = eraseEverything {}

    // `sessionRow` runs inside the same transaction as the rows, so the session and the library go together.
    private suspend fun eraseEverything(sessionRow: suspend () -> Unit) {
        // The Own TMDB Key (EPIC 46) is not in the database. `clear` also drops the copy the
        // provider holds in memory, so the next request is Muviss's; `clearAll` then wipes the
        // store and its key material, which on iOS is a Keychain item that outlives an uninstall.
        // Both sit inside the fence with the rows: a key save or a fetch requested before this
        // erase is then dropped by it, and cannot store its answer after the store is wiped (#1056).
        erasures.erase {
            eraseRows(sessionRow)
            ownTmdbKey.clear()
            secrets.clearAll()
        }
        widgetRefresher.refresh()
        // The settings row is gone, so Device Backup is back to its default, off (ADR 0034). The OS
        // exclusion follows it: an iOS directory left un-excluded would back a deleted library up. Last,
        // because it can throw; the data is already gone by then, and the next open applies it again.
        DeviceBackupExclusion.apply(enabled = false)
    }

    private suspend fun eraseRows(sessionRow: suspend () -> Unit) {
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
            sessionRow()
        }
    }
}
