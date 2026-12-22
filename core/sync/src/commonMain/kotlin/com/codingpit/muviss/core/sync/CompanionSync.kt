package com.codingpit.muviss.core.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * A feature whose rows travel on their own transport beside the library (co-watch, ADR 0022), run by the same
 * triggers as the library (#1437). `:core:sync` cannot depend on the feature, so the feature implements this and
 * [SyncEngine] calls it.
 *
 * The engine calls [afterLibraryCycle] once a library cycle has succeeded or failed, whether a trigger, an account
 * choice or a full resync ran it (#1802), and only after the engine's lock is released: the feature takes [SyncIdleLock] itself, which is the same mutex, so
 * calling it from inside a cycle would deadlock. The feature keeps its own gates (its switch, its grant); the
 * engine keeps the build, automatic-sync, session and entitlement gates, and a trigger it refuses never gets here.
 * A failed cycle may not have read the library's owner, so the feature checks that itself before it sends or reads.
 */
interface CompanionSync {
    /** Local rows still waiting to be sent. A local write here is a change, so it wakes the change trigger. */
    val pendingChanges: Flow<Long>

    suspend fun afterLibraryCycle()

    /** For graphs without the feature, so the engine has nothing to call. */
    object None : CompanionSync {
        override val pendingChanges: Flow<Long> = flowOf(0L)

        override suspend fun afterLibraryCycle() = Unit
    }
}
