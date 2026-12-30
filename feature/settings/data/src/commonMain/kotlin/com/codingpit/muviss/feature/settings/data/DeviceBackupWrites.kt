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
 * remembers the erase count it was asked under ([request]), and runs only if the
 * settings row has not been deleted since; both run under one lock, so neither
 * interleaves.
 */
class DeviceBackupWrites(
    // The count lives in :core:common so the AppFunctions read can compare against the same erases (#2008).
    private val generation: EraseGeneration = EraseGeneration(),
) {
    private val lock = Mutex()

    /** Called when the choice is made, before any dispatcher hop: the erase count it was made under. */
    fun request(): Long = generation.current()

    /**
     * Runs [block] unless Delete all data deleted the settings row after [requestedAt]; reports whether it ran. It is
     * the same rule for turning something on and off. A choice made before or during an erase that deleted the row
     * was about the library that is gone: an On must not become permission for the next one, and an Off must not
     * undo a choice made for it (the new row's default is off already). A choice made during an erase that failed
     * before deleting the row still lands, after the erase, on the row that survived.
     */
    suspend fun write(requestedAt: Long, block: suspend () -> Unit): Boolean = lock.withLock {
        if (generation.rowsDeletedSince(requestedAt)) return@withLock false
        block()
        true
    }

    /** Runs [block] as one Delete all data, under the lock every write takes. */
    suspend fun <T> erase(block: suspend () -> T): T = lock.withLock {
        generation.running(block)
    }

    /** Called by the erase inside [erase] once its row deletion has committed, before any later step can fail. */
    fun rowsDeleted() = generation.rowsDeleted()
}
