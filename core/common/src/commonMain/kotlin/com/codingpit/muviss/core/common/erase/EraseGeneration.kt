package com.codingpit.muviss.core.common.erase

import kotlin.concurrent.Volatile

/**
 * Counts Delete all data runs in this process. The count moves twice per erase: once when it **begins** and once
 * when it **ends**, whether it succeeded or not. An odd count means an erase is running; an even one means none is.
 *
 * A reader takes [current] before it reads and compares it after. It may trust what it read only when the count it
 * took was [settled] and has not moved since: an erase that was running when it started may not have deleted its
 * rows yet, and one that began during the read may have left them behind.
 *
 * A settings write asks a narrower question, [rowsDeletedSince]: was the row it was meant for deleted after the
 * choice was made? An erase that deletes the rows says so ([rowsDeleted]) the moment they commit, so a later step
 * failing does not hide it, and one that returns normally has deleted them too. An erase that failed before its
 * rows went leaves the library in place, and a choice made for it still applies.
 *
 * The owner runs every erase through [running] under its own lock, so erases never overlap and the count is never
 * moved twice at once. Shared through Koin: the eraser's owner and every reader must see the same instance (#2008).
 */
class EraseGeneration {
    @Volatile
    private var count = 0L

    // The count (odd) while the latest erase whose rows were deleted was running; -1 before the first one.
    @Volatile
    private var rowsDeletedDuring = -1L

    /** The count now. Taken before a read, or when a choice is made, and compared after it. */
    fun current(): Long = count

    /** Runs [block] as one erase: the count moves before it and again after it, even when it throws. */
    suspend fun <T> running(block: suspend () -> T): T {
        count++
        val erase = count
        var completed = false
        try {
            return block().also { completed = true }
        } finally {
            if (completed) rowsDeletedDuring = erase
            count++
        }
    }

    /** Called by the running erase once its row deletion has committed, before any later step can fail. */
    fun rowsDeleted() {
        if (!settled(count)) rowsDeletedDuring = count
    }

    /**
     * Whether the rows were deleted by an erase that was running at [at] or began after it, [at] being a count from
     * [current]. A choice made while an erase runs belongs to the library that erase is deleting.
     */
    fun rowsDeletedSince(at: Long): Boolean = rowsDeletedDuring >= at

    companion object {
        /** Whether [at], a count taken from [current], was taken while no erase was running. */
        fun settled(at: Long): Boolean = at % 2 == 0L
    }
}
