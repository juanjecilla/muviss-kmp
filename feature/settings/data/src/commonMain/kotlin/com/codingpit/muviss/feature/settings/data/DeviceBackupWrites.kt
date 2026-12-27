package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.erase.EraseGeneration
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Orders Device Backup writes against Delete all data (ADR 0034), shared by
 * [SqlDelightSettingsRepository] and [SqlDelightLocalDataEraser] through Koin.
 *
 * A toggle's write cannot be cancelled once tapped (it runs `NonCancellable`, so
 * leaving the screen does not drop it), which means one tapped just before Delete
 * all data could otherwise run after it: its `ensureRow` would recreate the
 * settings row with the switch on, and the next open would apply it. So a write
 * remembers which erase it was asked before ([request]), and runs only if no
 * erase has happened since; both run under one lock, so neither interleaves.
 */
class DeviceBackupWrites(
    // The count lives in :core:common so the AppFunctions read can compare against the same erases (#2008).
    private val generation: EraseGeneration = EraseGeneration(),
) {
    private val lock = Mutex()

    /** Called when the choice is made, before any dispatcher hop: the erase count it was made under. */
    fun request(): Long = generation.current()

    /**
     * Runs [block] unless Delete all data has run since [requestedAt]; reports whether it ran. A request taken while
     * an erase was running never matches, because the erase moves the count again as it ends, under this lock.
     */
    suspend fun write(requestedAt: Long, block: suspend () -> Unit): Boolean = lock.withLock {
        if (requestedAt != generation.current()) return@withLock false
        block()
        true
    }

    /**
     * Runs [block] after any erase in progress, for a choice that turns something off; reports whether it ran. It
     * lands even when the erase it waited for failed and left the setting as it was. It is dropped only when an
     * erase that began after [requestedAt] completed: that erase deleted the row it was about, whose default is
     * already off, and a newer choice made for the library that followed must not be overwritten by it.
     */
    suspend fun revoke(requestedAt: Long, block: suspend () -> Unit): Boolean = lock.withLock {
        if (generation.completedSince(requestedAt)) return@withLock false
        block()
        true
    }

    suspend fun <T> erase(block: suspend () -> T): T = lock.withLock {
        generation.running(block)
    }
}
