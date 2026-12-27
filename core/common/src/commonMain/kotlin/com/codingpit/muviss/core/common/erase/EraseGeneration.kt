package com.codingpit.muviss.core.common.erase

import kotlin.concurrent.Volatile

/**
 * Counts Delete all data runs in this process. The count moves twice per erase: once when it **begins** and once
 * when it **ends**, whether it succeeded or not. An odd count means an erase is running; an even one means none is.
 *
 * A reader takes [current] before it reads and compares it after. It may trust what it read only when the count it
 * took was [settled] and has not moved since: an erase that was running when it started may not have deleted its
 * rows yet, and one that began during the read may have left them behind. A choice made while an erase runs (an odd
 * count) can never match the count it finds afterwards, so it is not applied to the library that follows.
 *
 * The owner runs every erase through [running] under its own lock, so erases never overlap and the count is never
 * moved twice at once. [completedSince] tells a request apart from one that a **successful** erase overtook: that
 * erase deleted the library the request was about, so there is nothing left for it to change.
 *
 * Shared through Koin: the eraser's owner and every reader must see the same instance (#2008).
 */
class EraseGeneration {
    @Volatile
    private var count = 0L

    // The count at the end of the last erase that returned normally; -1 before the first one.
    @Volatile
    private var lastCompleted = -1L

    /** The count now. Taken before a read and compared after it. */
    fun current(): Long = count

    /** Runs [block] as one erase: the count moves before it and again after it, even when it throws. */
    suspend fun <T> running(block: suspend () -> T): T {
        count++
        var completed = false
        try {
            return block().also { completed = true }
        } finally {
            count++
            if (completed) lastCompleted = count
        }
    }

    /** Whether an erase that began after [at] (a count from [current]) has since completed without failing. */
    fun completedSince(at: Long): Boolean = lastCompleted > at

    companion object {
        /** Whether [at], a count taken from [current], was taken while no erase was running. */
        fun settled(at: Long): Boolean = at % 2 == 0L
    }
}
