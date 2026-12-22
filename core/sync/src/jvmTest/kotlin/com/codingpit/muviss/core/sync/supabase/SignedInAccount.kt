package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncPullReport
import com.codingpit.muviss.core.sync.SyncTable
import kotlinx.coroutines.flow.first

/*
 * Test-only conveniences for driving [SupabaseSyncBackend] directly. A sync cycle pins the account it
 * started for (#1313), so production code must call the account-pinned [SupabaseSyncBackend.push] and
 * [SupabaseSyncBackend.pull]. These resolve to whoever is signed in right now, which is what a test with
 * no second account wants, and what no production caller may ever do.
 */

/** A push for the account signed in right now. */
internal suspend fun SupabaseSyncBackend.push(changes: SyncChangeSet): Result<Unit> = push(changes, signedInUserId())

/** A pull for the account signed in right now. */
internal suspend fun SupabaseSyncBackend.pull(
    after: Map<SyncTable, SyncCursor>,
    onPage: suspend (SyncPage) -> Unit,
): Result<SyncPullReport> = pull(after, signedInUserId(), onPage)

private suspend fun SupabaseSyncBackend.signedInUserId(): String = session.first()?.userId ?: error("Sync attempted while signed out")

/** The grant of the account signed in right now; null when nothing is signed in, as the engine reads it. */
internal suspend fun SupabaseSyncBackend.syncGrantedUntil(): Long? = session.first()?.userId?.let { syncGrantedUntil(it) }

/** The entitlement of the account signed in right now. */
internal suspend fun SupabaseSyncBackend.fetchEntitlement(): Result<com.codingpit.muviss.core.sync.ServerEntitlement?> = fetchEntitlement(signedInUserId())
